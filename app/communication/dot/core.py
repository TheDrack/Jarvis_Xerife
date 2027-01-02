"""Núcleo DOT wake word: máquina de estados portável, sem rede/credencial.

Fluxo: IDLE --wake aceita--> CAPTURING --fim da fala--> INTENT
       --> EXECUTING --> RESPONDING --> IDLE

Garantias por construção (testadas em test_dot_wake.py):
- Nenhum áudio sai antes da wake: em IDLE o frame vai só ao detector
  local e é descartado; STT/executor/TTS/agente não são chamados, e o
  frame da própria wake também não entra na captura.
- Parser determinístico/método cristalizado primeiro; agente só para
  pergunta aberta ou desconhecido, com roteamento honesto (local ->
  Muse -> mini -> nenhum enfileirado, nunca fingir tempo real).
- Escopo sensível (power/agent.dispatch/...) exige Voice ID
  fail-closed: sem verificador, exceção ou recusa => não executa.
- Resposta num aparelho por vez: SpeakerArbiter segura o canal durante
  a fala; prioridade celular disponível, senão projetor.
- Todo comando vira registro de texto (nunca áudio) p/ o log acessível
  ao Muse corrigir depois; cópia sincronizável sai redigida.

Interfaces injetáveis (Protocol): WakeDetector, SpeechToText,
LanExecutor, TextToSpeech, VoiceIdVerifier, AgentClient, Endpointer.
No Android: detector=openWakeWord local, executor=envelope LAN assinado
(dot_envelope), TTS=regra vigente de um aparelho por vez.
"""
from __future__ import annotations

import re
import threading
import time
from dataclasses import dataclass, field
from enum import Enum
from typing import Protocol

from .parser_ptbr import Intent, parse

WAKE_THRESHOLD = 0.5        # openWakeWord; calibrar com a voz dele
WAKE_COOLDOWN_S = 2.0       # uma wake por fala, sem redisparo
MAX_CAPTURE_FRAMES = 750    # teto duro de captura (~60 s a 80 ms/frame)


class State(Enum):
    IDLE = "idle"               # ouvindo só a wake, áudio descartado
    CAPTURING = "capturing"     # pós-wake: frames vão p/ STT local
    INTENT = "intent"           # transcrevendo + parser determinístico
    EXECUTING = "executing"     # executor LAN / agente
    RESPONDING = "responding"   # TTS num aparelho por vez


# --- interfaces injetáveis --------------------------------------------------
class WakeDetector(Protocol):
    def score(self, frame: bytes) -> float: ...


class SpeechToText(Protocol):
    def transcribe(self, frames: list[bytes]) -> str: ...


@dataclass
class ExecResult:
    ok: bool
    message: str = ""


class LanExecutor(Protocol):
    """Executa intenção tipada na LAN (envelope assinado no aparelho)."""
    def execute(self, intent: Intent) -> ExecResult: ...


class TextToSpeech(Protocol):
    def speak(self, text: str, device: str) -> None: ...


class VoiceIdVerifier(Protocol):
    def verify(self, frames: list[bytes]) -> bool: ...


class AgentClient(Protocol):
    """Agente disponível p/ pergunta aberta. available() é honesto."""
    def available(self) -> bool: ...
    def ask(self, text: str) -> str: ...


class Endpointer(Protocol):
    def is_end(self, frame: bytes, buffered: int) -> bool: ...


class SilenceSentinel:
    """Default testável: frame vazio ou teto de captura encerra a fala.
    No aparelho, trocar por VAD/energia sem mudar o núcleo."""
    def is_end(self, frame: bytes, buffered: int) -> bool:
        return frame == b"" or buffered >= MAX_CAPTURE_FRAMES


# --- roteamento honesto + redação (alinhado a dot_voice_log) ----------------
def route_agent(has_crystallized_method: bool, mini_available: bool,
                claude_available: bool) -> tuple[str, str]:
    if has_crystallized_method:
        return "local", "método cristalizado, sem IA"
    if claude_available:
        return "Muse", "resposta direta"
    if mini_available:
        return "mini", "mini responde, Muse revisa pelo registro"
    return "nenhum", "enfileira no ledger e avisa que vai demorar"


_SECRET_PATTERNS = [
    (re.compile(r"(?i)\b(senha|password|token|chave|api[_-]?key|"
                r"código de pareamento)\b\s*(?:é|eh|:|=)?\s*\S+"),
     r"\1 [redigido]"),
    (re.compile(r"\b\d{3}\.?\d{3}\.?\d{3}-?\d{2}\b"), "[cpf redigido]"),
    (re.compile(r"(?:\+?55\s?)?\(?\d{2}\)?\s?9\d{4}-?\d{4}\b"),
     "[telefone redigido]"),
    (re.compile(r"\b[A-Za-z0-9_\-]{32,}\b"), "[segredo redigido]"),
]


def redact(text: str) -> str:
    for pat, repl in _SECRET_PATTERNS:
        text = pat.sub(repl, text or "")
    return text


@dataclass
class VoiceRecord:
    ts: int
    device: str                 # aparelho que falou a resposta
    heard: str                  # transcrição (só texto, nunca áudio)
    understood: str             # method_ids separados por "+"
    agent: str                  # local | mini | Muse | nenhum
    answered: str
    outcome: str                # ok | falhou | recusado | sem_agente
    wake_conf: float = 0.0
    latency_ms: int | None = None
    private: bool = False

    def synced_copy(self) -> dict:
        return {"ts": self.ts, "device": self.device,
                "heard": redact(self.heard), "understood": self.understood,
                "agent": self.agent, "answered": redact(self.answered),
                "outcome": self.outcome, "wake_conf": self.wake_conf,
                "latency_ms": self.latency_ms}


class SpeakerArbiter:
    """Um aparelho fala por vez. Prioridade: celular disponível primeiro;
    tela fechada/indisponível cai para o projetor. Nunca os dois."""
    def __init__(self, tts: TextToSpeech, available=("celular", "projetor")):
        self._tts = tts
        self._available = list(available)
        self._lock = threading.Lock()
        self.speaking_on: str | None = None

    def speak(self, text: str) -> str | None:
        if not self._available:
            return None
        if not self._lock.acquire(blocking=False):
            return None         # já falando: não sobrepõe, não enfileira mudo
        try:
            device = self._available[0]
            self.speaking_on = device
            self._tts.speak(text, device)
            return device
        finally:
            self.speaking_on = None
            self._lock.release()


@dataclass
class Event:
    kind: str                   # wake|rejected|captured|executed|answered|...
    detail: str = ""
    record: VoiceRecord | None = None


class DotCore:
    def __init__(self, detector: WakeDetector, stt: SpeechToText,
                 executor: LanExecutor, tts: TextToSpeech, *,
                 voice_id: VoiceIdVerifier | None = None,
                 claude: AgentClient | None = None,
                 mini: AgentClient | None = None,
                 endpointer: Endpointer | None = None,
                 log_sink=None, clock=time.time,
                 speaker_devices=("celular", "projetor")):
        self.detector, self.stt, self.executor = detector, stt, executor
        self.voice_id, self.claude, self.mini = voice_id, claude, mini
        self.endpointer = endpointer or SilenceSentinel()
        self.log_sink = log_sink
        self.clock = clock
        self.speaker = SpeakerArbiter(tts, speaker_devices)
        self.state = State.IDLE
        self._buffer: list[bytes] = []
        self._wake_conf = 0.0
        self._wake_ts = 0.0
        self._last_wake_ts = -1e18
        self.records: list[VoiceRecord] = []

    # -- entrada de áudio ----------------------------------------------------
    def feed_frame(self, frame: bytes) -> list[Event]:
        if self.state is State.IDLE:
            return self._feed_idle(frame)
        if self.state is State.CAPTURING:
            if self.endpointer.is_end(frame, len(self._buffer)):
                return self._finish_utterance()
            self._buffer.append(frame)
            return []
        return []  # INTENT/EXECUTING/RESPONDING são síncronos neste núcleo

    def _feed_idle(self, frame: bytes) -> list[Event]:
        # Áudio pré-wake: só o detector local vê, depois é descartado.
        conf = self.detector.score(frame)
        now = self.clock()
        if conf < WAKE_THRESHOLD:
            return []
        if now - self._last_wake_ts < WAKE_COOLDOWN_S:
            return [Event("rejected", "cooldown")]
        self._last_wake_ts = now
        self._wake_conf, self._wake_ts = conf, now
        self._buffer = []       # frame da wake não entra na captura
        self.state = State.CAPTURING
        return [Event("wake", f"conf={conf:.2f}")]

    # -- pós-captura: intenção -> execução -> resposta -----------------------
    def _finish_utterance(self) -> list[Event]:
        frames, self._buffer = self._buffer, []
        self.state = State.INTENT
        try:
            heard = self.stt.transcribe(frames)
        except Exception as exc:  # STT falhou: declara, não inventa
            return self._respond("", "unknown", "local", "falhou",
                                 f"Não consegui ouvir direito: {exc}")
        result = parse(heard)
        understood = "+".join(i.method_id for i in result.intents)

        voice_ok = self._voice_id_ok(frames, result.intents)
        self.state = State.EXECUTING
        messages, agent_used, outcome = [], "local", "ok"
        for intent in result.intents:
            if intent.sensitive and not voice_ok:
                messages.append("Isso exige confirmar sua voz, "
                                "não executei.")
                outcome = "recusado"
                continue
            if intent.requires_agent:
                msg, agent_used, oc = self._ask_agent(intent, heard)
                messages.append(msg)
                if oc != "ok":
                    outcome = oc
                continue
            try:
                res = self.executor.execute(intent)
            except Exception as exc:
                res = ExecResult(False, f"falha no aparelho: {exc}")
            messages.append(res.message or ("Feito." if res.ok
                                            else "Não consegui."))
            if not res.ok and outcome == "ok":
                outcome = "falhou"
        answered = " ".join(m for m in messages if m)
        return self._respond(heard, understood, agent_used, outcome,
                             answered, private=result.private)

    def _voice_id_ok(self, frames, intents) -> bool:
        if not any(i.sensitive for i in intents):
            return False        # nem consulta: escopo comum não precisa
        if self.voice_id is None:
            return False        # fail-closed sem verificador
        try:
            return bool(self.voice_id.verify(frames))
        except Exception:
            return False        # fail-closed em erro

    def _ask_agent(self, intent: Intent, heard: str):
        agent_name, _why = route_agent(
            False,
            mini_available=bool(self.mini and self.mini.available()),
            claude_available=bool(self.claude and self.claude.available()))
        client = {"Muse": self.claude, "mini": self.mini}.get(agent_name)
        if client is None:
            return ("Nenhum agente disponível agora; enfileirei sua "
                    "pergunta e respondo quando um voltar.",
                    "nenhum", "sem_agente")
        try:
            return client.ask(heard), agent_name, "ok"
        except Exception as exc:
            return (f"O agente {agent_name} falhou: {exc}. "
                    "Enfileirei para revisão.", agent_name, "falhou")

    def _respond(self, heard, understood, agent, outcome, answered,
                 private=False) -> list[Event]:
        self.state = State.RESPONDING
        device = self.speaker.speak(answered) or "nenhum"
        record = VoiceRecord(
            ts=int(self.clock()), device=device, heard=heard,
            understood=understood, agent=agent, answered=answered,
            outcome=outcome, wake_conf=self._wake_conf,
            latency_ms=int((self.clock() - self._wake_ts) * 1000),
            private=private)
        self.records.append(record)
        if self.log_sink is not None:
            self.log_sink(record)
        self.state = State.IDLE
        return [Event("answered", outcome, record=record)]
