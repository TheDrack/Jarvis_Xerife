"""Follow-up queue D1/D3/D7 and decision-maker prioritization.

The approved seller policy already defines the cadence (D0 first contact,
then D1/D3/D7 follow-ups, 9h-18h on business days, immediate stop on
opt-out), but nothing computed *who is due today* — follow-ups simply did
not happen. This module is that computation, over an operational contact
registry that lives outside the repo (JSON state owned by the seller
routine). It never sends anything: it produces the ordered queue with a
ready draft for the operator, who sends from their own WhatsApp.

Policy accounting, explicit: a follow-up is **not** a new contact. It does
not consume the daily budget of 10 new confirmed-WhatsApp contacts; every
queue item carries ``counts_toward_daily_new_limit=False`` so the routine
cannot confuse the two.

Decision-maker classification uses only recorded signals (automatic menu,
AI attendant, human attendant, correct profile, named person). With no
signal the class is ``desconhecido`` — never invented. The queue orders
``provavel_dono`` first, then ``desconhecido``, then ``menu_atendente``,
because a menu rarely converts and a probable owner is where the sale is.
"""

from __future__ import annotations

import re
import unicodedata
from datetime import date, timedelta
from enum import StrEnum
from typing import Iterable, Optional

from pydantic import BaseModel, ConfigDict, Field

FOLLOWUP_STAGES: tuple[tuple[str, int], ...] = (("D1", 1), ("D3", 3), ("D7", 7))


class DecisorClass(StrEnum):
    PROVAVEL_DONO = "provavel_dono"
    DESCONHECIDO = "desconhecido"
    MENU_ATENDENTE = "menu_atendente"


_MENU_SIGNALS = (
    "menu automatico",
    "menu",
    "atendente ia",
    "ia da meta",
    "resposta automatica",
    "atendente virtual",
    "chatbot",
)
_OWNER_SIGNALS = (
    "perfil correto",
    "perfil com foto",
    "parece contato certo",
    "contato certo",
    "dono",
    "proprietario",
    "socio",
    "conversa com",
)


def _normalize(value: str) -> str:
    decomposed = unicodedata.normalize("NFKD", value or "")
    return "".join(ch for ch in decomposed if not unicodedata.combining(ch)).casefold()


def classify_decisor(signals: Iterable[str]) -> DecisorClass:
    """Classify who likely reads the number, from recorded signals only.

    A menu/AI signal wins over a profile signal: a correct-looking profile
    behind an automatic menu is still a menu. No signal at all means
    ``desconhecido``.
    """
    text = " | ".join(_normalize(s) for s in signals if s)
    if not text.strip():
        return DecisorClass.DESCONHECIDO
    # Word-boundary matching: "abandono" must not read as "dono".
    if any(re.search(rf"\b{re.escape(signal)}\b", text) for signal in _MENU_SIGNALS):
        return DecisorClass.MENU_ATENDENTE
    if any(re.search(rf"\b{re.escape(signal)}\b", text) for signal in _OWNER_SIGNALS):
        return DecisorClass.PROVAVEL_DONO
    return DecisorClass.DESCONHECIDO


class ContactRecord(BaseModel):
    """One contacted buyer in the operational registry (state outside repo).

    ``extra="forbid"`` on purpose: a typo'd field (``optout``) must fail
    loudly instead of silently keeping an opted-out contact in the queue.
    """

    model_config = ConfigDict(frozen=True, extra="forbid", str_strip_whitespace=True)

    company: str = Field(min_length=1, max_length=200)
    destination: str = Field(min_length=1, max_length=40)
    first_contact_date: date
    whatsapp_confirmed: bool = False
    replied: bool = False
    # A reply that already engaged (e.g. received the sample) still gets
    # follow-up: silence after interest is exactly what D1/D3/D7 is for.
    # Only opt-out / negative reply / closed outcome removes the contact.
    opt_out: bool = False
    negative_reply: bool = False
    closed: bool = False
    contact_name: Optional[str] = Field(default=None, max_length=80)
    context: Optional[str] = Field(default=None, max_length=300)
    signals: tuple[str, ...] = ()
    followups_sent: tuple[str, ...] = ()


class FollowUpDue(BaseModel):
    model_config = ConfigDict(frozen=True, extra="forbid")

    company: str
    destination: str
    stage: str
    due_date: date
    days_overdue: int = Field(ge=0)
    decisor_class: DecisorClass
    draft_message: str = Field(min_length=1)
    # Follow-up is not a new contact: outside the 10-new/day budget.
    counts_toward_daily_new_limit: bool = False


def _add_business_days(day: date, offset: int) -> date:
    """Cadence offsets count business days (the contact window is Mon-Fri).

    A Friday first contact is due its D1 on Monday, not a compressed
    D1+D3 pile-up; D3/D7 then space out over the following week.
    """
    remaining = offset
    current = day
    while remaining:
        current += timedelta(days=1)
        if current.weekday() < 5:
            remaining -= 1
    return current


def draft_followup_message(record: ContactRecord, stage: str) -> str:
    """Short, honest follow-up draft per stage; no pressure, easy exit."""
    greeting = f"Oi, {record.contact_name}, tudo bem?" if record.contact_name else "Oi, tudo bem?"
    context = f" {record.context}" if record.context else ""
    if stage == "D1" and record.context:
        # Interest already shown (e.g. sample received): ask about that,
        # never re-offer what was already sent.
        body = (
            f"{greeting} Passando só para saber se você conseguiu dar uma "
            f"olhada.{context} Se os contatos fizerem sentido, monto a "
            "lista completa do segmento para você."
        )
    elif stage == "D1":
        body = (
            f"{greeting} Passando só para confirmar se você conseguiu ver "
            "minha última mensagem. Se fizer sentido, te mando a amostra "
            "para você avaliar sem compromisso."
        )
    elif stage == "D3":
        body = (
            f"{greeting} Sei que a rotina é corrida, então vou ser direto:"
            f"{context} Quer que eu te mande a amostra para você olhar com "
            "calma, ou prefere que eu não insista?"
        )
    else:  # D7, last touch
        body = (
            f"{greeting} Última vez que te chamo por aqui para não incomodar."
            f"{context} Se um dia precisar de lista de empresas do seu "
            "segmento na região, é só me chamar. Obrigado pela atenção!"
        )
    return body


def due_followups(
    records: Iterable[ContactRecord], *, today: date
) -> tuple[FollowUpDue, ...]:
    """Compute today's follow-up queue, probable owners first.

    A contact is due when: WhatsApp confirmed, no opt-out/negative/closed,
    and the latest unsent stage whose business-day due date has
    arrived exists. If several stages are overdue, only the latest is
    queued — sending a stale D1 text on D8 helps nobody; earlier stages
    are superseded, and recording the sent stage closes the cadence.
    """
    priority = {
        DecisorClass.PROVAVEL_DONO: 0,
        DecisorClass.DESCONHECIDO: 1,
        DecisorClass.MENU_ATENDENTE: 2,
    }
    due: list[FollowUpDue] = []
    for record in records:
        if not record.whatsapp_confirmed:
            continue
        if record.opt_out or record.negative_reply or record.closed:
            continue
        sent = {stage.strip().upper() for stage in record.followups_sent}
        candidates = [
            (stage, _add_business_days(record.first_contact_date, offset))
            for stage, offset in FOLLOWUP_STAGES
            if stage not in sent
        ]
        arrived = [(stage, due_date) for stage, due_date in candidates if due_date <= today]
        if not arrived:
            continue
        stage, due_date = arrived[-1]
        due.append(
            FollowUpDue(
                company=record.company,
                destination=record.destination,
                stage=stage,
                due_date=due_date,
                days_overdue=(today - due_date).days,
                decisor_class=classify_decisor(record.signals),
                draft_message=draft_followup_message(record, stage),
            )
        )
    due.sort(key=lambda item: (priority[item.decisor_class], -item.days_overdue, item.company))
    return tuple(due)


__all__ = [
    "FOLLOWUP_STAGES",
    "ContactRecord",
    "DecisorClass",
    "FollowUpDue",
    "classify_decisor",
    "draft_followup_message",
    "due_followups",
]
