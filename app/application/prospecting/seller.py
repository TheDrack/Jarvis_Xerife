"""Autonomous seller: from a buyer campaign to outreach plans awaiting approval.

The seller prepares the whole sale and leaves only the "sim" for the operator.
It discovers buyer companies with the existing campaign machinery, scores each
buyer's readiness with the playbook rubric, drafts the first message from the
approved template, and creates outreach plans that stay ``pending_approval``.

It never sends, never dispatches, never promises a sale or a reply, and never
touches payment: the operator closes the sale with their own data. The channel
is the seller's choice, not the operator's: WhatsApp when a WhatsApp number is
available, e-mail otherwise. One plan per buyer per campaign, at most.

Readiness is scored only from what the registry can prove. The playbook's
five criteria are: sells B2B to construction in the region; already prospects
manually or bought a list; has someone to approach the list; decision-maker
reachable; declared pain or a visible signal. Only the first is fully
derivable from CNPJ data (fit), the third is a weak proxy (defined porte),
the fourth is a proxy (a usable company contact is not the decision-maker's
number), and the second and fifth are not derivable at all — they stay
``unknown`` and are verified in the conversation, not invented here. The
version-1 ceiling is therefore 8/10, stated plainly in every run.
"""

from __future__ import annotations

import re
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Mapping, Optional

from pydantic import BaseModel, ConfigDict, Field, model_validator

from app.application.prospecting.campaign import CampaignDefinition, run_campaign
from app.application.prospecting.outreach import (
    Channel,
    ContactAuthorization,
    OutreachService,
)
from app.application.prospecting.whatsapp_validator import (
    WhatsAppCheck,
    validate_whatsapp,
)
from app.application.prospecting.value_first import (
    TEMPLATE_APROVADO_V1,
    SegmentInsight,
    draft_value_first_message,
)
from app.domain.prospecting.contracts import ProspectCompany
from app.domain.prospecting.qualification import QualificationTier

# Readiness rubric (playbook, version 1). The two signal points are reserved
# for criteria no CNPJ field can prove; they stay 0 until a signal source
# exists, so the honest version-1 ceiling is 8/10.
_FIT_POINTS = ((90, 4), (80, 3), (70, 2), (60, 1))
_STRUCTURE_SIZES = ("01", "03", "05")
_UNKNOWN_SIGNAL_CRITERIA = (
    "prospects_manually_or_bought_list",
    "declared_pain_or_visible_signal",
)
_DEFAULT_MAX_PLANS_PER_RUN = 10
_DEFAULT_DAILY_LIMIT = 10
_DEFAULT_MIN_READINESS = 6


@dataclass(frozen=True)
class BuyerContact:
    """Enriched contact for one buyer, supplied by the caller.

    Contact values stay outside ``ProspectCompany`` by design; the seller
    receives them from the enriched campaign output, it never scrapes them.
    """

    whatsapp: str | None = None
    email: str | None = None


class SellerOffer(BaseModel):
    """What is being sold: one tier of the Prospecto price list."""

    model_config = ConfigDict(frozen=True, extra="forbid", str_strip_whitespace=True)

    offer_id: str = Field(min_length=1, max_length=120)
    name: str = Field(min_length=1, max_length=200)
    tier: str = Field(min_length=1, max_length=40)
    price_per_lead: float = Field(ge=0)
    launch_price: float = Field(ge=0)
    launch_seats: int = Field(ge=1)
    sample_leads: int = Field(ge=1, le=50)
    list_leads: int = Field(ge=1)
    list_price: float = Field(ge=0)
    sender_name: str = Field(default="Jarvis", min_length=1, max_length=120)
    sender_business: str = Field(default="Jarvis Prospecto", min_length=1, max_length=120)

    @model_validator(mode="after")
    def validate_launch_price(self) -> "SellerOffer":
        if self.launch_price > self.list_price:
            raise ValueError("launch_price must not exceed list_price")
        return self


class ReadinessBreakdown(BaseModel):
    """Explainable readiness score: which points came from where."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    fit_points: int = Field(ge=0, le=4)
    contact_points: int = Field(ge=0, le=2)
    structure_points: int = Field(ge=0, le=2)
    signal_points: int = Field(ge=0, le=2)
    unknown_criteria: tuple[str, ...] = ()
    rationale: tuple[str, ...] = ()


class BuyerCandidate(BaseModel):
    """One buyer with its score, its draft and the plan it produced (if any)."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    company: ProspectCompany
    fit_score: int = Field(ge=0, le=100)
    tier: QualificationTier
    readiness_score: int = Field(ge=0, le=10)
    breakdown: ReadinessBreakdown
    channel: Optional[Channel] = None
    destination: Optional[str] = None
    draft_message: str = Field(min_length=1)
    hook_needs_verification: bool = True
    # WhatsApp validation for the destination, when a checker ran:
    # "not_checked" (no checker), "confirmed" (API-confirmed), "likely"
    # (heuristic mobile), "unverified" (landline, heuristic cannot tell),
    # "invalid" (API-confirmed no WhatsApp; the channel fell back to e-mail).
    whatsapp_status: str = "not_checked"
    # Which first-contact template produced the draft, and the provenance
    # of the number it states (value-first only; None on the fallback).
    template_id: str = TEMPLATE_APROVADO_V1
    insight_source: Optional[str] = None
    plan_id: Optional[str] = None
    skip_reason: Optional[str] = None


class SellerRun(BaseModel):
    """Everything one seller run prepared, for the operator to approve."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    run_id: str = Field(min_length=1, max_length=64)
    campaign_id: str = Field(min_length=1, max_length=120)
    generated_at: datetime
    offer: SellerOffer
    candidates: tuple[BuyerCandidate, ...] = ()
    plans_created: int = Field(ge=0)
    skipped_no_contact: int = Field(ge=0)
    skipped_below_threshold: int = Field(ge=0)
    skipped_blocked: int = Field(ge=0)
    skipped_duplicate: int = Field(ge=0)
    skipped_daily_limit: int = Field(ge=0)
    skipped_plan_failed: int = Field(ge=0)
    # Buyers whose WhatsApp number was API-confirmed invalid and fell back
    # to e-mail (or to no channel). Zero when no validator ran.
    whatsapp_invalid: int = Field(ge=0)
    approval_checklist: tuple[str, ...] = ()


def _company_key(company: ProspectCompany) -> str:
    """Stable identity for a buyer: CNPJ digits, else the company name."""
    if company.cnpj:
        digits = re.sub(r"\D", "", company.cnpj)
        if digits:
            return digits
    return company.company_name.strip().casefold()


def _fit_points(fit_score: int) -> int:
    for threshold, points in _FIT_POINTS:
        if fit_score >= threshold:
            return points
    return 0


def score_buyer_readiness(
    company: ProspectCompany,
    *,
    fit_score: int,
    contact: BuyerContact,
) -> tuple[int, ReadinessBreakdown]:
    """Score a buyer 0-10 from what the registry can prove.

    Fit (0-4) comes from the ICP fit score. Contact (0-2) rewards a usable
    company channel: WhatsApp counts more than e-mail alone because the
    playbook opens on WhatsApp. Structure (0-2) rewards a defined porte
    (ME/EPP/demais), a weak proxy for "has someone to approach the list".
    Signal (0-2) is always 0 in version 1: whether the buyer already
    prospects, and whether it declared a pain, cannot be read from CNPJ
    data and must be verified in the conversation.
    """
    fit = _fit_points(fit_score)
    if contact.whatsapp:
        contact_points = 2
        contact_note = "WhatsApp number available"
    elif contact.email:
        contact_points = 1
        contact_note = "e-mail only, no WhatsApp number"
    else:
        contact_points = 0
        contact_note = "no usable contact"
    if company.company_size in _STRUCTURE_SIZES:
        structure_points = 2
        structure_note = f"defined porte {company.company_size}"
    else:
        structure_points = 0
        structure_note = "porte undefined or outside 01/03/05"
    rationale = (
        f"fit {fit_score} -> {fit} points",
        contact_note,
        structure_note,
        "signal criteria not derivable from CNPJ data (version 1 ceiling 8/10)",
    )
    breakdown = ReadinessBreakdown(
        fit_points=fit,
        contact_points=contact_points,
        structure_points=structure_points,
        signal_points=0,
        unknown_criteria=_UNKNOWN_SIGNAL_CRITERIA,
        rationale=rationale,
    )
    return (
        fit + contact_points + structure_points,
        breakdown,
    )


def draft_first_message(
    company: ProspectCompany, *, offer: SellerOffer
) -> tuple[str, bool]:
    """Draft the first WhatsApp message from the approved playbook template.

    Three short balloons: who is writing, a verifiable hook, one easy
    question. No price, no link, no PDF, no audio in the first contact —
    the playbook forbids all of them. The hook is built from the company's
    segment and city, which the registry proves, but it is not a recent,
    verified hook (job posting, ad, new branch), so the draft always
    returns ``hook_needs_verification=True``: the operator verifies the
    hook before approving the plan.
    """
    city = company.city or "a região"
    segment = (company.industry or "construção civil").strip().casefold()
    message = (
        f"Oi, tudo bem? Aqui é {offer.sender_name}, do {offer.sender_business}, "
        "de Florianópolis.\n\n"
        f"Vi que a {company.company_name} atende construtoras em {city} e região. "
        "Eu monto lista de construtoras ativas da região, com CNPJ, telefone "
        "e e-mail conferidos.\n\n"
        f"Faz sentido eu te mandar uma amostra com {offer.sample_leads} "
        "construtoras para você ver se os contatos funcionam?"
    )
    _ = segment  # The hook is segment-based today; the verification flag carries the caveat.
    return message, True


def _approval_checklist(offer: SellerOffer) -> tuple[str, ...]:
    return (
        "Verificar o gancho de cada mensagem antes de aprovar: o gancho é "
        "baseado no segmento e na cidade do CNPJ, não numa verificação recente "
        "(vaga, anúncio ou obra nova).",
        "Confirmar que a mensagem não traz preço, link, PDF ou áudio no "
        "primeiro contato.",
        "Confirmar a base legal (legítimo interesse revisado) e a origem dos "
        "contatos (Receita Federal, dados abertos, CC-BY).",
        "O pagamento é fechado pelo usuário com os dados dele: o Jarvis não "
        "envia chave Pix, conta ou meio de pagamento, e a oferta não promete "
        "vendas nem respostas.",
        "Qualquer pedido de parada bloqueia o comprador em todos os canais e "
        "cancela os planos pendentes — 'pediu para parar, parou'.",
        f"Lançamento: {offer.launch_seats} vagas a R$ {offer.launch_price:.2f} "
        "em troca de teste e depoimento; depois o preço cheio passa a valer.",
    )


def _whatsapp_status_label(check: WhatsAppCheck) -> str:
    """Map a validator result to the candidate's ``whatsapp_status``."""
    if check.status == "valid":
        return "confirmed" if check.method != "heuristic" else "likely"
    if check.status == "invalid":
        return "invalid"
    if check.status == "unknown":
        return "unverified"
    return "not_checked"


def run_seller(
    provider,
    campaign: CampaignDefinition,
    *,
    outreach: OutreachService,
    offer: SellerOffer,
    authorization: ContactAuthorization,
    contacts: Mapping[str, BuyerContact] | None = None,
    max_plans: int = _DEFAULT_MAX_PLANS_PER_RUN,
    daily_limit: int = _DEFAULT_DAILY_LIMIT,
    min_readiness: int = _DEFAULT_MIN_READINESS,
    now: Optional[datetime] = None,
    whatsapp_check=None,
    insight_provider=None,
) -> SellerRun:
    """Run one autonomous selling pass over a buyer campaign.

    Discovery and qualification reuse the campaign machinery. For each
    delivered buyer, the seller scores readiness, picks the channel that
    reaches the buyer (WhatsApp, else e-mail), drafts the first message
    from the approved template and creates an outreach plan that stays
    ``pending_approval``. It never dispatches: sending needs an approved
    plan, a configured relay and the operator's explicit approval.

    ``whatsapp_check`` is an optional validator callable taking a phone
    string and returning a ``WhatsAppCheck`` (see
    ``app.application.prospecting.whatsapp_validator``). When provided,
    a WhatsApp number that the validator confirms invalid loses the
    WhatsApp channel (the buyer falls back to e-mail, or to no channel);
    a number the validator cannot confirm stays on WhatsApp but is
    marked ``unverified`` so the operator checks the wa.me link before
    sending. Without a validator, behavior is unchanged: any phone number
    counts as WhatsApp.

    ``insight_provider`` is an optional callable taking the buyer company
    and returning a ``SegmentInsight`` (or ``None``). When it yields a
    usable insight, the draft uses the value-first template stating that
    sourced aggregate; otherwise the approved template is used verbatim.
    The candidate records ``template_id``/``insight_source`` for audit.

    Safety ceilings: at most ``max_plans`` new plans per run, at most
    ``daily_limit`` new plans per campaign per UTC day (counted from the
    outreach store), and only buyers at or above ``min_readiness``. The
    daily budget uses the wall-clock UTC day because the store stamps
    plans with wall-clock time.
    """
    if max_plans < 1:
        raise ValueError("max_plans must be at least 1")
    if daily_limit < 1:
        raise ValueError("daily_limit must be at least 1")
    if not 0 <= min_readiness <= 10:
        raise ValueError("min_readiness must be between 0 and 10")
    if not authorization.evidence_ref.strip() or not authorization.reviewed_by.strip():
        raise ValueError("authorization_evidence_required")

    reference = now or datetime.now(timezone.utc)
    known_contacts = dict(contacts or {})
    campaign_run = run_campaign(provider, campaign, now=reference)

    day_start = datetime.now(timezone.utc).replace(
        hour=0, minute=0, second=0, microsecond=0
    )
    already_today = outreach.store.count_plans_created_since(
        campaign.campaign_id, day_start.isoformat()
    )
    budget = max(0, daily_limit - already_today)

    candidates: list[BuyerCandidate] = []
    plans_created = 0
    skipped = {
        "no_contact": 0,
        "below_threshold": 0,
        "blocked": 0,
        "duplicate": 0,
        "daily_limit": 0,
        "plan_failed": 0,
    }

    # Campaign rows arrive ordered by tier then fit; keep that order and
    # rank by readiness only when it changes the order.
    scored: list[tuple[int, int, BuyerCandidate]] = []
    whatsapp_invalid = 0
    for index, row in enumerate(campaign_run.rows):
        company = row.prospect.company
        key = _company_key(company)
        contact = known_contacts.get(key, BuyerContact())
        whatsapp_status = "not_checked"
        if whatsapp_check is not None and contact.whatsapp:
            check = whatsapp_check(contact.whatsapp)
            whatsapp_status = _whatsapp_status_label(check)
            if check.status == "invalid":
                # API-confirmed: the number has no WhatsApp. Drop the
                # WhatsApp channel so the buyer falls back to e-mail (or
                # to no channel); the contact points follow the fallback.
                whatsapp_invalid += 1
                contact = BuyerContact(whatsapp=None, email=contact.email)
        readiness, breakdown = score_buyer_readiness(
            company, fit_score=row.assessment.fit.fit_score, contact=contact
        )
        if contact.whatsapp:
            channel: Optional[Channel] = Channel.WHATSAPP
            destination: Optional[str] = contact.whatsapp
        elif contact.email:
            channel = Channel.EMAIL
            destination = contact.email
        else:
            channel = None
            destination = None
        message, hook_flag = draft_first_message(company, offer=offer)
        template_id = TEMPLATE_APROVADO_V1
        insight_source: Optional[str] = None
        if insight_provider is not None:
            insight: Optional[SegmentInsight] = insight_provider(company)
            message, template_id = draft_value_first_message(
                company_name=company.company_name,
                sender_name=offer.sender_name,
                sender_business=offer.sender_business,
                sample_leads=offer.sample_leads,
                insight=insight,
                fallback_message=message,
            )
            if insight is not None and template_id != TEMPLATE_APROVADO_V1:
                insight_source = insight.source_ref
        scored.append(
            (
                -readiness,
                index,
                BuyerCandidate(
                    company=company,
                    fit_score=row.assessment.fit.fit_score,
                    tier=row.assessment.tier,
                    readiness_score=readiness,
                    breakdown=breakdown,
                    channel=channel,
                    destination=destination,
                    draft_message=message,
                    hook_needs_verification=hook_flag,
                    whatsapp_status=whatsapp_status,
                    template_id=template_id,
                    insight_source=insight_source,
                ),
            )
        )
    scored.sort(key=lambda item: (item[0], item[1]))

    # Buyers that already have an outreach plan (any campaign) are not new
    # approaches: expanding or renaming the campaign must not draft them a
    # second first-contact message.
    already_planned = outreach.store.company_ids_with_plans(
        _company_key(candidate.company) for _neg, _idx, candidate in scored
    )

    for _negative_readiness, _index, candidate in scored:
        if _company_key(candidate.company) in already_planned:
            skipped["duplicate"] += 1
            candidates.append(candidate.model_copy(update={"skip_reason": "duplicate"}))
            continue
        if candidate.channel is None:
            skipped["no_contact"] += 1
            candidates.append(candidate.model_copy(update={"skip_reason": "no_contact"}))
            continue
        if candidate.readiness_score < min_readiness:
            skipped["below_threshold"] += 1
            candidates.append(
                candidate.model_copy(update={"skip_reason": "below_threshold"})
            )
            continue
        if plans_created >= min(max_plans, budget):
            skipped["daily_limit"] += 1
            candidates.append(
                candidate.model_copy(update={"skip_reason": "daily_limit_reached"})
            )
            continue
        subject = (
            f"{offer.name} — amostra de {offer.sample_leads} construtoras"
            if candidate.channel == Channel.EMAIL
            else None
        )
        try:
            plan = outreach.create_plan(
                company_id=_company_key(candidate.company),
                channel=candidate.channel,
                destination=candidate.destination or "",
                subject=subject,
                body=candidate.draft_message,
                campaign_id=campaign.campaign_id,
                authorization=authorization,
            )
        except PermissionError:
            skipped["blocked"] += 1
            candidates.append(candidate.model_copy(update={"skip_reason": "blocked"}))
            continue
        except ValueError as exc:
            if str(exc) == "duplicate_outreach":
                skipped["duplicate"] += 1
                candidates.append(
                    candidate.model_copy(update={"skip_reason": "duplicate"})
                )
                continue
            skipped["plan_failed"] += 1
            candidates.append(
                candidate.model_copy(update={"skip_reason": f"plan_failed:{exc}"})
            )
            continue
        plans_created += 1
        candidates.append(candidate.model_copy(update={"plan_id": plan.plan_id}))

    return SellerRun(
        run_id=uuid.uuid4().hex,
        campaign_id=campaign.campaign_id,
        generated_at=reference,
        offer=offer,
        candidates=tuple(candidates),
        plans_created=plans_created,
        skipped_no_contact=skipped["no_contact"],
        skipped_below_threshold=skipped["below_threshold"],
        skipped_blocked=skipped["blocked"],
        skipped_duplicate=skipped["duplicate"],
        skipped_daily_limit=skipped["daily_limit"],
        skipped_plan_failed=skipped["plan_failed"],
        whatsapp_invalid=whatsapp_invalid,
        approval_checklist=_approval_checklist(offer),
    )


__all__ = [
    "BuyerCandidate",
    "BuyerContact",
    "ReadinessBreakdown",
    "SellerOffer",
    "SellerRun",
    "draft_first_message",
    "run_seller",
    "score_buyer_readiness",
]
