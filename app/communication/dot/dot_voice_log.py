"""DOT voice command log contract (reference model, no audio, no network).

Definition (Comandante, 29/12/2026): DOT is talking to the agent --
Muse or whoever is available -- without opening a screen, via wake
word. Every command asked and answered is registered in an environment
Muse can access, to correct and help when needed.

Privacy by construction: text only, never raw audio, never credential.
Local log keeps the existing rule (7 days / 500, on the phone). The
synced copy exists only with his explicit consent toggle ON, is
redacted before leaving the phone, and corrections are appended --
the original record is never edited.
"""
from __future__ import annotations
import re
from dataclasses import dataclass, field

LOCAL_RETENTION_DAYS, LOCAL_MAX = 7, 500
SYNC_RETENTION_DAYS = 30
WAKE_THRESHOLD = 0.5          # openWakeWord score; tune with his voice
WAKE_COOLDOWN_S = 2.0         # one wake per utterance, no retrigger
SENSITIVE_SCOPES = {"power", "agent.dispatch", "credential", "payment"}

_SECRET_PATTERNS = [
    (re.compile(r"(?i)\b(senha|password|token|chave|api[_-]?key|código de pareamento)\b\s*(?:é|eh|:|=)?\s*\S+"),
     r"\1 [redigido]"),
    (re.compile(r"\b\d{3}\.?\d{3}\.?\d{3}-?\d{2}\b"), "[cpf redigido]"),
    (re.compile(r"(?:\+?55\s?)?\(?\d{2}\)?\s?9\d{4}-?\d{4}\b"), "[telefone redigido]"),
    (re.compile(r"\b[A-Za-z0-9_\-]{32,}\b"), "[segredo redigido]"),
]

def redact(text: str) -> str:
    for pat, repl in _SECRET_PATTERNS:
        text = pat.sub(repl, text or "")
    return text

@dataclass
class VoiceRecord:
    ts: int
    device: str                 # celular | projetor (one speaks at a time)
    heard: str                  # transcript (text only)
    understood: str             # intent / crystallized method id
    agent: str                  # local | mini | Muse | chatgpt | nenhum
    answered: str
    outcome: str                # ok | falhou | recusado | sem_agente
    wake_conf: float = 0.0
    latency_ms: int | None = None
    private: bool = False       # he said "isso não sobe"
    corrections: list = field(default_factory=list)

    def synced_copy(self) -> dict:
        return {"ts": self.ts, "device": self.device,
                "heard": redact(self.heard), "understood": self.understood,
                "agent": self.agent, "answered": redact(self.answered),
                "outcome": self.outcome, "wake_conf": self.wake_conf,
                "latency_ms": self.latency_ms,
                "corrections": [redact(c) for c in self.corrections]}

def may_sync(rec: VoiceRecord, consent_on: bool) -> tuple[bool, str]:
    if not consent_on: return False, "consentimento desligado"
    if rec.private: return False, "marcado privado por ele"
    return True, "ok"

def prune_local(records: list, now_ts: int) -> list:
    cutoff = now_ts - LOCAL_RETENTION_DAYS * 86400
    kept = [r for r in records if r.ts >= cutoff]
    return kept[-LOCAL_MAX:]

def append_correction(rec: VoiceRecord, note: str, by: str) -> VoiceRecord:
    """Muse corrects by appending; original heard/answered never change."""
    rec.corrections.append(f"{by}: {note}")
    return rec

def wake_accepted(conf: float, since_last_s: float,
                  scope: str = "media", voice_id_ok: bool = False) -> tuple[bool, str]:
    if conf < WAKE_THRESHOLD: return False, "abaixo do limiar"
    if since_last_s < WAKE_COOLDOWN_S: return False, "cooldown"
    if scope in SENSITIVE_SCOPES and not voice_id_ok:
        return False, "escopo sensível exige Voice ID (fail-closed)"
    return True, "ok"

def route_agent(has_crystallized_method: bool, mini_available: bool,
                claude_available: bool) -> tuple[str, str]:
    """Whoever is available, declared honestly -- never fake realtime."""
    if has_crystallized_method:
        return "local", "método cristalizado, sem IA"
    if claude_available:
        return "Muse", "resposta direta"
    if mini_available:
        return "mini", "mini responde, Muse revisa pelo registro"
    return "nenhum", "enfileira no ledger e avisa que vai demorar"
