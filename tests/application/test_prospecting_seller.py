"""Autonomous seller: from a buyer campaign to outreach plans awaiting approval.

The seller prepares the whole sale and leaves only the "sim" for the operator.
It never sends, never dispatches, never promises a sale or a reply, and never
touches payment: the operator closes the sale with their own data.
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from pathlib import Path
from uuid import uuid4

import pytest
from pydantic import ValidationError

from app.application.prospecting import (
    CampaignDefinition,
    run_campaign,
)
from app.application.prospecting.outreach import (
    Channel,
    ContactAuthorization,
    OutreachService,
    SQLiteOutreachStore,
)
from app.application.prospecting.seller import (
    BuyerCandidate,
    BuyerContact,
    SellerOffer,
    SellerRun,
    draft_first_message,
    run_seller,
    score_buyer_readiness,
)
from app.domain.prospecting.contracts import ProspectCompany, ProspectEvidence
from app.domain.prospecting.discovery import DiscoveryQuery, DiscoveryResult
from app.domain.prospecting.icp import IcpProfile, IcpWeights

NOW = datetime(2026, 11, 17, tzinfo=timezone.utc)
TENANT = uuid4()
REPO_ROOT = Path(__file__).resolve().parents[2]


def company(
    name: str,
    *,
    city: str = "Florianópolis",
    state: str = "SC",
    cnpj: str | None = None,
    industry: str = "COMERCIO ATACADISTA DE MATERIAL DE CONSTRUCAO",
    company_size: str | None = "05",
    has_phone: bool | None = None,
    has_email: bool | None = None,
) -> ProspectCompany:
    evidence = ProspectEvidence(
        source_id="receita_federal_cnpj_open_data",
        source_name="Receita Federal - Dados Abertos do CNPJ",
        source_type="public_registry",
        url="https://www.gov.br/receitafederal/pt-br/acesso-a-informacao/dados-abertos/cadastros/cnpj",
        license_or_terms="Creative Commons Atribuicao (CC-BY)",
        supports_fields=("company_name", "cnpj", "city", "state"),
        collected_at=NOW - timedelta(days=2),
    )
    return ProspectCompany(
        company_name=name,
        cnpj=cnpj,
        industry=industry,
        city=city,
        state=state,
        country="BR",
        company_size=company_size,
        has_phone=has_phone,
        has_email=has_email,
        evidence=(evidence,),
    )


class StubProvider:
    source_id = "stub_dataset"

    def __init__(self, companies: tuple[ProspectCompany, ...]) -> None:
        self._companies = companies

    def discover(self, query: DiscoveryQuery, *, collected_at=None) -> DiscoveryResult:
        return DiscoveryResult(
            source_id=self.source_id,
            companies=self._companies,
            scanned_rows=len(self._companies),
            matched_rows=len(self._companies),
            collected_at=collected_at or NOW,
            notes=("stub source",),
        )


def campaign_definition() -> CampaignDefinition:
    return CampaignDefinition(
        campaign_id="venda-autonoma-teste",
        name="Compradores do Prospecto - teste",
        tenant_id=TENANT,
        icp=IcpProfile(
            profile_id="icp-compradores-teste",
            name="Empresas B2B para construcao na Grande Florianopolis",
            tenant_id=TENANT,
            offer="Lista Profissional de construtoras",
            target_industries=("COMERCIO ATACADISTA",),
            target_cities=("Florianópolis", "São José", "Palhoça", "Biguaçu"),
            target_states=("SC",),
            weights=IcpWeights(industry=0.7, territory=0.3),
            fit_threshold=70,
        ),
        query=DiscoveryQuery(
            uf="SC",
            municipalities=("Florianópolis", "São José", "Palhoça", "Biguaçu"),
            cnae_prefixes=("46",),
            limit=500,
        ),
    )


def offer() -> SellerOffer:
    return SellerOffer(
        offer_id="lista-profissional-construcao",
        name="Lista Profissional — construtoras da Grande Florianópolis",
        tier="profissional",
        price_per_lead=1.50,
        launch_price=99.00,
        launch_seats=3,
        sample_leads=10,
        list_leads=116,
        list_price=174.00,
    )


def authorization() -> ContactAuthorization:
    return ContactAuthorization(
        basis="legitimate_interest_reviewed",
        evidence_ref="receita_federal_cnpj_open_data:2026-11",
        reviewed_by="operator-standing-review",
    )


def outreach_service(tmp_path) -> tuple[OutreachService, SQLiteOutreachStore]:
    store = SQLiteOutreachStore(tmp_path / "outreach.sqlite3")
    return OutreachService(store), store


def contacts_for(*entries: tuple[str, BuyerContact]) -> dict[str, BuyerContact]:
    return dict(entries)


def test_seller_scores_ranks_and_creates_pending_plans_only(tmp_path):
    outreach, store = outreach_service(tmp_path)
    buyers = (
        company("Distribuidora Alfa", cnpj="11111111000190", has_phone=True, has_email=True),
        company("Distribuidora Beta", cnpj="22222222000190", has_phone=True),
        company("Distribuidora Gama", cnpj="33333333000190"),
    )
    contacts = contacts_for(
        ("11111111000190", BuyerContact(whatsapp="+5548999990001", email="vendas@alfa.com.br")),
        ("22222222000190", BuyerContact(email="contato@beta.com.br")),
    )

    run = run_seller(
        StubProvider(buyers),
        campaign_definition(),
        outreach=outreach,
        offer=offer(),
        authorization=authorization(),
        contacts=contacts,
        now=NOW,
    )

    assert isinstance(run, SellerRun)
    assert run.campaign_id == "venda-autonoma-teste"
    assert run.plans_created == 2
    # Ranked: Alfa (whatsapp + size) first, then Beta (email only).
    assert [c.company.company_name for c in run.candidates[:2]] == [
        "Distribuidora Alfa",
        "Distribuidora Beta",
    ]
    assert run.candidates[0].readiness_score >= run.candidates[1].readiness_score
    # The buyer with no contact is listed, skipped, and gets no plan.
    gama = next(c for c in run.candidates if c.company.company_name == "Distribuidora Gama")
    assert gama.plan_id is None
    assert gama.skip_reason == "no_contact"
    # Plans exist, are pending approval, and nothing was sent.
    for candidate in run.candidates[:2]:
        assert candidate.plan_id is not None
        plan = outreach.get_plan(candidate.plan_id)
        assert plan.status.value == "pending_approval"
    assert store.count_plans_created_since("venda-autonoma-teste", "2000-01-01T00:00:00+00:00") == 2


def test_seller_never_dispatches_and_needs_no_transport(tmp_path):
    outreach, _store = outreach_service(tmp_path)
    buyers = (company("Distribuidora Alfa", cnpj="11111111000190"),)
    contacts = contacts_for(
        ("11111111000190", BuyerContact(whatsapp="+5548999990001")),
    )

    run = run_seller(
        StubProvider(buyers),
        campaign_definition(),
        outreach=outreach,
        offer=offer(),
        authorization=authorization(),
        contacts=contacts,
        now=NOW,
    )

    assert run.plans_created == 1
    plan = outreach.get_plan(run.candidates[0].plan_id)
    assert plan.status.value == "pending_approval"
    # No dispatch rows exist: dispatch was never attempted.
    import sqlite3

    with sqlite3.connect(_store.database) as connection:
        assert connection.execute("SELECT COUNT(*) FROM outreach_dispatches").fetchone()[0] == 0


def test_seller_prefers_whatsapp_over_email(tmp_path):
    outreach, _store = outreach_service(tmp_path)
    buyers = (company("Distribuidora Alfa", cnpj="11111111000190"),)
    contacts = contacts_for(
        ("11111111000190", BuyerContact(whatsapp="+5548999990001", email="vendas@alfa.com.br")),
    )

    run = run_seller(
        StubProvider(buyers),
        campaign_definition(),
        outreach=outreach,
        offer=offer(),
        authorization=authorization(),
        contacts=contacts,
        now=NOW,
    )

    assert run.candidates[0].channel == Channel.WHATSAPP
    plan = outreach.get_plan(run.candidates[0].plan_id)
    assert plan.channel == Channel.WHATSAPP
    assert plan.destination == "+5548999990001"


def test_seller_skips_buyers_below_the_readiness_floor(tmp_path):
    outreach, _store = outreach_service(tmp_path)
    # Industry matches (0.7) but territory does not (Joinville): fit 70, the
    # lowest delivered score. Email only + no size -> 2 + 1 + 0 = 3 < 6.
    weak = company(
        "Distribuidora Fraca",
        city="Joinville",
        cnpj="44444444000190",
        company_size=None,
        has_email=True,
    )
    contacts = contacts_for(
        ("44444444000190", BuyerContact(email="contato@fraca.com.br")),
    )

    run = run_seller(
        StubProvider((weak,)),
        campaign_definition(),
        outreach=outreach,
        offer=offer(),
        authorization=authorization(),
        contacts=contacts,
        now=NOW,
    )

    assert run.plans_created == 0
    assert run.candidates[0].readiness_score == 3
    assert run.candidates[0].skip_reason == "below_threshold"
    assert run.candidates[0].plan_id is None


def test_seller_caps_plans_per_run_and_per_day(tmp_path):
    outreach, _store = outreach_service(tmp_path)
    buyers = tuple(
        company(f"Distribuidora {name}", cnpj=f"{index:08d}000190")
        for index, name in enumerate(("A", "B", "C"), start=1)
    )
    contacts = contacts_for(
        *(
            (f"{index:08d}000190", BuyerContact(whatsapp=f"+554899999000{index}"))
            for index in (1, 2, 3)
        )
    )

    first = run_seller(
        StubProvider(buyers),
        campaign_definition(),
        outreach=outreach,
        offer=offer(),
        authorization=authorization(),
        contacts=contacts,
        max_plans=1,
        daily_limit=1,
        now=NOW,
    )
    assert first.plans_created == 1

    second = run_seller(
        StubProvider(buyers),
        campaign_definition(),
        outreach=outreach,
        offer=offer(),
        authorization=authorization(),
        contacts=contacts,
        max_plans=10,
        daily_limit=1,
        now=NOW,
    )
    assert second.plans_created == 0
    # The buyer planned in the first run is a duplicate; the others hit the
    # exhausted daily budget. Either way the cap holds: no new plans today.
    reasons = {
        c.skip_reason
        for c in second.candidates
        if c.plan_id is None and c.channel is not None
    }
    assert reasons == {"duplicate", "daily_limit_reached"}


def test_seller_skips_blocked_buyers_without_error(tmp_path):
    outreach, _store = outreach_service(tmp_path)
    buyers = (company("Distribuidora Alfa", cnpj="11111111000190"),)
    contacts = contacts_for(
        ("11111111000190", BuyerContact(whatsapp="+5548999990001")),
    )
    outreach.block_contact(
        company_id="11111111000190",
        channel=None,
        destination=None,
        reason="pediu para nao ser contactado",
        recorded_by="operator",
    )

    run = run_seller(
        StubProvider(buyers),
        campaign_definition(),
        outreach=outreach,
        offer=offer(),
        authorization=authorization(),
        contacts=contacts,
        now=NOW,
    )

    assert run.plans_created == 0
    assert run.candidates[0].skip_reason == "blocked"
    assert run.candidates[0].plan_id is None


def test_seller_message_uses_the_approved_template_without_price_or_link():
    buyer = company("Distribuidora Alfa", cnpj="11111111000190")
    message, hook_needs_verification = draft_first_message(buyer, offer=offer())

    assert "Distribuidora Alfa" in message
    assert "Florianópolis" in message
    assert "99" not in message
    assert "R$" not in message
    assert "http" not in message
    assert message.count("\n\n") == 2  # three short balloons, no long text
    assert hook_needs_verification is True


def test_seller_scores_only_what_the_registry_can_prove():
    buyer = company("Distribuidora Alfa", cnpj="11111111000190")
    contact = BuyerContact(whatsapp="+5548999990001")

    score, breakdown = score_buyer_readiness(buyer, fit_score=100, contact=contact)

    assert score == 8  # 4 fit + 2 contact + 2 structure; signal is always 0 in v1
    assert breakdown.fit_points == 4
    assert breakdown.contact_points == 2
    assert breakdown.structure_points == 2
    assert breakdown.signal_points == 0
    assert "prospects_manually_or_bought_list" in breakdown.unknown_criteria
    assert "declared_pain_or_visible_signal" in breakdown.unknown_criteria


def test_seller_duplicate_plan_is_skipped_not_an_error(tmp_path):
    outreach, _store = outreach_service(tmp_path)
    buyers = (company("Distribuidora Alfa", cnpj="11111111000190"),)
    contacts = contacts_for(
        ("11111111000190", BuyerContact(whatsapp="+5548999990001")),
    )

    first = run_seller(
        StubProvider(buyers),
        campaign_definition(),
        outreach=outreach,
        offer=offer(),
        authorization=authorization(),
        contacts=contacts,
        now=NOW,
    )
    second = run_seller(
        StubProvider(buyers),
        campaign_definition(),
        outreach=outreach,
        offer=offer(),
        authorization=authorization(),
        contacts=contacts,
        now=NOW,
    )

    assert first.plans_created == 1
    assert second.plans_created == 0
    assert second.candidates[0].skip_reason == "duplicate"
    assert second.candidates[0].plan_id is None


def test_seller_skips_buyer_already_planned_under_another_campaign(tmp_path):
    # Regression (2026-12-12): expanding the campaign renamed it, and the
    # plan table uniqueness includes campaign_id, so batch 2 redrafted
    # first-contact plans for buyers batch 1 had already selected.
    outreach, _store = outreach_service(tmp_path)
    buyers = (
        company("Distribuidora Alfa", cnpj="11111111000190"),
        company("Distribuidora Beta", cnpj="22222222000190"),
    )
    contacts = contacts_for(
        ("11111111000190", BuyerContact(whatsapp="+5548999990001")),
        ("22222222000190", BuyerContact(whatsapp="+5548999990002")),
    )
    first = run_seller(
        StubProvider(buyers[:1]),
        campaign_definition(),
        outreach=outreach,
        offer=offer(),
        authorization=authorization(),
        contacts=contacts,
        now=NOW,
    )
    expanded = campaign_definition().model_copy(
        update={"campaign_id": "venda-autonoma-teste-expandida"}
    )
    second = run_seller(
        StubProvider(buyers),
        expanded,
        outreach=outreach,
        offer=offer(),
        authorization=authorization(),
        contacts=contacts,
        max_plans=1,
        now=NOW,
    )

    assert first.plans_created == 1
    # Alfa is skipped as duplicate without consuming the single plan slot;
    # Beta, never planned, still gets the plan.
    assert second.plans_created == 1
    by_name = {c.company.company_name: c for c in second.candidates}
    assert by_name["Distribuidora Alfa"].skip_reason == "duplicate"
    assert by_name["Distribuidora Alfa"].plan_id is None
    assert by_name["Distribuidora Beta"].plan_id is not None


def test_seller_run_carries_the_approval_checklist(tmp_path):
    outreach, _store = outreach_service(tmp_path)
    buyers = (company("Distribuidora Alfa", cnpj="11111111000190"),)
    contacts = contacts_for(
        ("11111111000190", BuyerContact(whatsapp="+5548999990001")),
    )

    run = run_seller(
        StubProvider(buyers),
        campaign_definition(),
        outreach=outreach,
        offer=offer(),
        authorization=authorization(),
        contacts=contacts,
        now=NOW,
    )

    checklist = "\n".join(run.approval_checklist)
    assert "gancho" in checklist
    assert "pagamento" in checklist
    assert "legítimo interesse" in checklist
    assert "não" in checklist and "parar" in checklist


def test_seller_offer_rejects_invalid_pricing():
    with pytest.raises(ValidationError):
        SellerOffer(
            offer_id="x",
            name="X",
            tier="profissional",
            price_per_lead=-1.0,
            launch_price=99.0,
            launch_seats=3,
            sample_leads=10,
            list_leads=116,
            list_price=174.0,
        )
    with pytest.raises(ValidationError):
        SellerOffer.model_validate({**offer().model_dump(), "launch_seats": 0})


def test_store_counts_plans_created_since(tmp_path):
    _outreach, store = outreach_service(tmp_path)
    plan = store.create_plan(
        company_id="11111111000190",
        channel=Channel.WHATSAPP,
        destination="+5548999990001",
        subject=None,
        body="oi",
        campaign_id="venda-autonoma-teste",
        authorization=authorization(),
    )
    assert plan.plan_id
    assert store.count_plans_created_since("venda-autonoma-teste", "2000-01-01T00:00:00+00:00") == 1
    assert store.count_plans_created_since("venda-autonoma-teste", "2999-01-01T00:00:00+00:00") == 0
    assert store.count_plans_created_since("outra-campanha", "2000-01-01T00:00:00+00:00") == 0


def test_seller_requires_an_authorization_record(tmp_path):
    outreach, _store = outreach_service(tmp_path)
    buyers = (company("Distribuidora Alfa", cnpj="11111111000190"),)
    contacts = contacts_for(
        ("11111111000190", BuyerContact(whatsapp="+5548999990001")),
    )
    bad_authorization = ContactAuthorization(
        basis="legitimate_interest_reviewed",
        evidence_ref="",
        reviewed_by="operator-standing-review",
    )

    with pytest.raises(ValueError):
        run_seller(
            StubProvider(buyers),
            campaign_definition(),
            outreach=outreach,
            offer=offer(),
            authorization=bad_authorization,
            contacts=contacts,
            now=NOW,
        )


def _run_with_checker(tmp_path, checker, whatsapp="+551124124422", email="vendas@alfa.com.br"):
    outreach, _store = outreach_service(tmp_path)
    buyers = (company("Distribuidora Alfa", cnpj="11111111000190", has_phone=True, has_email=True),)
    contacts = contacts_for(
        ("11111111000190", BuyerContact(whatsapp=whatsapp, email=email)),
    )
    return run_seller(
        StubProvider(buyers),
        campaign_definition(),
        outreach=outreach,
        offer=offer(),
        authorization=authorization(),
        contacts=contacts,
        now=NOW,
        whatsapp_check=checker,
    )


def test_seller_without_validator_leaves_whatsapp_unchecked(tmp_path):
    result = _run_with_checker(tmp_path, None)
    assert result.candidates[0].whatsapp_status == "not_checked"
    assert result.candidates[0].channel == Channel.WHATSAPP
    assert result.whatsapp_invalid == 0


def test_seller_drops_api_confirmed_invalid_whatsapp_and_falls_back_to_email(tmp_path):
    from app.application.prospecting.whatsapp_validator import WhatsAppCheck

    def checker(_number):
        return WhatsAppCheck(
            status="invalid",
            confidence=0.99,
            method="wavalidator",
            line_type="landline",
            normalized_number="551124124422",
            wa_me_url="https://wa.me/551124124422",
            reason="WA Validator: number not registered on WhatsApp",
        )

    result = _run_with_checker(tmp_path, checker)
    candidate = result.candidates[0]
    assert candidate.whatsapp_status == "invalid"
    assert candidate.channel == Channel.EMAIL
    assert candidate.destination == "vendas@alfa.com.br"
    assert result.whatsapp_invalid == 1
    assert result.plans_created == 1


def test_seller_marks_unverified_landline_but_keeps_whatsapp(tmp_path):
    from app.application.prospecting.whatsapp_validator import check_heuristic

    # A landline the heuristic cannot confirm stays on WhatsApp, flagged
    # so the operator checks the wa.me link before sending.
    result = _run_with_checker(tmp_path, check_heuristic)
    candidate = result.candidates[0]
    assert candidate.whatsapp_status == "unverified"
    assert candidate.channel == Channel.WHATSAPP
    assert candidate.destination == "+551124124422"
    assert result.whatsapp_invalid == 0


def test_seller_marks_heuristic_mobile_as_likely(tmp_path):
    from app.application.prospecting.whatsapp_validator import check_heuristic

    result = _run_with_checker(tmp_path, check_heuristic, whatsapp="+5548991644519")
    candidate = result.candidates[0]
    assert candidate.whatsapp_status == "likely"
    assert candidate.channel == Channel.WHATSAPP


def test_seller_invalid_whatsapp_without_email_has_no_channel(tmp_path):
    from app.application.prospecting.whatsapp_validator import WhatsAppCheck

    def checker(_number):
        return WhatsAppCheck(
            status="invalid",
            confidence=0.99,
            method="wavalidator",
            line_type="landline",
            normalized_number="551124124422",
            wa_me_url="https://wa.me/551124124422",
            reason="WA Validator: number not registered on WhatsApp",
        )

    result = _run_with_checker(tmp_path, checker, email=None)
    candidate = result.candidates[0]
    assert candidate.whatsapp_status == "invalid"
    assert candidate.channel is None
    assert candidate.skip_reason == "no_contact"
    assert result.skipped_no_contact == 1
    assert result.whatsapp_invalid == 1
