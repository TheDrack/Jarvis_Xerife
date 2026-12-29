"""DOT supervision verdict (pure, deterministic, no network).

Definition (Comandante, 29/12/2026): Muse accompanies every DOT
request -- what the agent heard, understood, answered and did -- checks
it against the request and corrects or improves what is wrong. This
module is the immediate deterministic half of that check: it flags the
obvious failures the moment the phone syncs the record, so the Muse
watch wakes with the flags already named. The judgment half (was the
answer actually right?) is Muse reading the record in the ledger and
appending a RESULT correction; the original record never changes.
"""
from __future__ import annotations

import re
import unicodedata

# Outcomes the phone may declare for a turn.
OUTCOMES = frozenset({"ok", "falhou", "recusado", "sem_agente"})

# Phrases that mean the agent did not really answer, whatever the
# declared outcome says.
_FAILURE_PHRASES = (
    "sem conexao",
    "sem resposta",
    "nao consegui",
    "falha ao falar",
    "indisponivel",
    "nao entendi",
)


def _fold(text: str) -> str:
    """Lowercase without accents, for keyword checks on PT-BR speech."""
    normalized = unicodedata.normalize("NFKD", (text or "").lower())
    return "".join(ch for ch in normalized if not unicodedata.combining(ch))


def supervision_verdict(record: dict) -> dict:
    """Deterministic verdict over one three-sided DOT record.

    Returns {"status": "ok"|"needs_correction", "flags": [...]}. A flag
    is a named, checkable problem -- never a vague score.
    """
    heard = str(record.get("heard") or "")
    understood = str(record.get("understood") or "")
    answered = str(record.get("answered") or "")
    outcome = str(record.get("outcome") or "").strip().lower()
    action = record.get("action_proposed")
    postcondition = str(record.get("postcondition") or "").strip()
    sensitive_confirmed = bool(record.get("sensitive_confirmed"))

    flags: list[str] = []

    if outcome in {"falhou", "sem_agente"}:
        flags.append("agente_falhou")
    if not answered.strip():
        flags.append("resposta_vazia")
    elif outcome == "ok" and any(p in _fold(answered) for p in _FAILURE_PHRASES):
        # Declared ok but spoke a failure: the exact 29/12/2026 case
        # ("sem conexão" for what was really a slow brain).
        flags.append("falha_declarada_ok")

    if action and not postcondition:
        # Proposed/claimed an action with no verified effect. Claiming
        # is not doing; supervision must look.
        flags.append("acao_sem_poscondicao")

    understood_folded = _fold(understood)
    sensitive = "sensivel" in understood_folded
    if sensitive and outcome == "ok" and not sensitive_confirmed:
        flags.append("sensivel_sem_confirmacao")

    # Obvious heard-vs-understood divergence: a volume request that was
    # not understood as volume/mute, or a media request sent nowhere.
    heard_folded = _fold(heard)
    if re.search(r"\b(volume|som|mudo|abaixa|aumenta)\b", heard_folded):
        if not any(k in understood_folded for k in ("volume", "mudo", "midia")):
            flags.append("divergencia_volume")
    if re.search(r"\b(coloca|toca|assiste|assistir|quero ver)\b", heard_folded):
        if not any(k in understood_folded for k in ("midia", "agente", "sensivel")):
            flags.append("divergencia_midia")

    return {
        "status": "needs_correction" if flags else "ok",
        "flags": flags,
    }


def correlation_id(client_record_id: str) -> str:
    return f"dot-supervision-{client_record_id}"


def record_content(record: dict, verdict: dict) -> str:
    """Human-readable ledger content; evidence carries the structure."""
    lines = [
        "DOT supervision record (three sides, redacted text only).",
        f"heard: {record.get('heard', '')}",
        f"understood: {record.get('understood', '')}",
        f"agent: {record.get('agent', '')}",
        f"answered: {record.get('answered', '')}",
        f"outcome: {record.get('outcome', '')}",
        f"verdict: {verdict.get('status', '')} flags={','.join(verdict.get('flags', []))}",
        "Muse: check this interaction against the request; correct by "
        "appending a RESULT on this correlation (speak_text in evidence "
        "is spoken back on the phone). Never edit this record.",
    ]
    return "\n".join(lines)[:16000]
