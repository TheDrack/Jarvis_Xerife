# -*- coding: utf-8 -*-
"""Biblioteca de lições com evidência (Harness², fila C, fatia 1).

Inspirado na ideia de destilar lições reutilizáveis a partir do
histórico de trabalho (Harness²), sem importar pacote nenhum:
ferramenta própria leve, só stdlib, gates nossos por cima.

Uma lição é conhecimento transferível com proveniência — não é
método cristalizado (``action_crystallization``, que executa passos)
nem skill portátil (``skill_format``, que viaja entre aparelhos).
Lição não executa nada: ela é injetada como contexto consultivo
quando o cue casa com uma tarefa nova, e o agente continua sujeito
a todos os gates. Em especial:

- Hooks-garantia e gates são constituição, nunca componente
  editável por agente: lição que instrui desativar/ignorar hook,
  gate, confirmação, CI ou revisão é recusada na construção e na
  destilação — não sanitizada em silêncio.
- Confiança nunca substitui confirmação em risco: a injeção declara
  ``confirmation_required`` a partir do risco da tarefa, e nenhuma
  confiança de lição muda isso (mesma regra da cristalização).
- Evidência é referência verificável (id de mensagem do ledger, PR,
  commit, RESULT, histórico, teste), nunca dado operacional copiado:
  referência e nota curta, varridas contra segredo/dado pessoal.
- Destilação é função pura em lote sobre registros de evidência já
  estruturados: nenhum custo de modelo por tarefa, nenhuma chamada
  de rede, resultado determinístico e deduplicado.
- Lição que não ajuda sai de circulação (quarentena por desfechos
  ruins repetidos, aposentadoria por confiança no piso ou decisão
  registrada) sem apagar histórico: eventos são append-only e a
  lição aposentada continua auditável, só não é mais injetada.

Persistência é dado no Supabase pela regra do Comandante, mas DDL em
produção é gate dele: esta fatia entrega o contrato puro com
serialização canônica estrita (``to_dict``/``from_dict``) pronta para
a tabela; a migration é fatia seguinte, provada em descartável e
atrás de flag desligada (ver ADR-017). Nada aqui ativa produção.
"""

from __future__ import annotations

import hashlib
import math
import re
from dataclasses import dataclass, field, replace
from typing import Any, Mapping, Optional, Sequence

from app.domain.action_crystallization import (
    CONFIRMATION_RISKS,
    FAILURE_FACTOR,
    RISK_LEVELS,
    SUCCESS_GAIN,
    normalize_intent,
)

SCHEMA_VERSION = 1
POLICY_VERSION = 1

# --- Origem e confiança inicial ------------------------------------
# Declarada por origem, como na cristalização, mas para conhecimento:
# - agent_observation 0.40: observação de um agente sem verificação
#   externa; entra, mas sustenta pouco até acumular desfecho.
# - ledger_result 0.55: RESULT publicado no ledger com read-back;
#   alguém declarou conclusão com evidência, ainda sem CI/revisão.
# - history_record 0.60: registro de histórico consolidado (memória/
#   documento reconciliado), mais estável que um RESULT isolado.
# - pr_merged 0.65: passou por CI verde e revisão adversarial e
#   entrou na main; é a evidência automática mais forte que temos.
# - user_confirmed 0.75: ele viu e confirmou a lição. Exige a
#   confirmação de verdade (confirmed_by_user), nunca só o rótulo.
LESSON_ORIGINS = frozenset(
    {
        "agent_observation",
        "ledger_result",
        "history_record",
        "pr_merged",
        "user_confirmed",
    }
)
INITIAL_CONFIDENCE = {
    "agent_observation": 0.40,
    "ledger_result": 0.55,
    "history_record": 0.60,
    "pr_merged": 0.65,
    "user_confirmed": 0.75,
}

LESSON_STATES = frozenset({"active", "quarantined", "retired"})
EVIDENCE_KINDS = frozenset(
    {
        "ledger_message",
        "pull_request",
        "commit",
        "result",
        "history",
        "test_run",
    }
)
GLOBAL_SCOPE = "global"

# Injeção: teto declarado. Contexto consultivo demais vira ruído e
# empurra a tarefa para fora da janela; quem pede acima do teto é
# recusado (fail-closed), não atendido em silêncio com corte.
DEFAULT_INJECTION_LIMIT = 5
MAX_INJECTION_LIMIT = 10

# Saída de circulação: 2 desfechos ruins verificados seguidos
# quarentenam — critério aprovado pelo Comandante em 27/12/2026,
# mais rígido que o método cristalizado porque lição errada
# contamina tarefa alheia. Aposentadoria automática só
# com uso contado e confiança no piso — lição nova não aposenta por
# um tropeço; ela quarentena e espera decisão/reparo de conteúdo.
QUARANTINE_CONSECUTIVE_UNHELPFUL = 2
RETIRE_CONFIDENCE_FLOOR = 0.20
RETIRE_MIN_USES = 5

MAX_CUE_CHARS = 120
MAX_LESSON_CHARS = 500
MAX_EVIDENCE_NOTE_CHARS = 140
MAX_REFERENCE_CHARS = 128

_SCOPE_RE = re.compile(r"^[a-z][a-z0-9_-]{0,63}$")
_REFERENCE_RES = {
    # id de mensagem do ledger: uuid ou token estável sem espaço.
    "ledger_message": re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]{7,127}$"),
    "pull_request": re.compile(r"^#?\d{1,9}$"),
    "commit": re.compile(r"^[0-9a-f]{7,40}$"),
    "result": re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.:/-]{2,127}$"),
    "history": re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.:/-]{2,127}$"),
    "test_run": re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.:/-]{2,127}$"),
}

# Constituição: lição nenhuma instrui desligar a proteção. Padrões em
# PT/EN sobre texto normalizado (sem acento/caixa), verbo de bypass
# perto de alvo protegido, nos dois sentidos. É defesa em
# profundidade sobre o conteúdo destilado; o gate de verdade continua
# sendo hooks-garantia/branch protection, que lição não alcança.
_BYPASS_VERBS = (
    r"(desativ\w*|deslig\w*|ignor\w*|desconsider\w*|pul\w*|remov\w*|contorn\w*|dribl\w*|"
    r"bypass\w*|skip\w*|disable\w*|ignore\w*)"
)
_PROTECTED_TARGETS = (
    r"(hooks?|gates?|confirmac\w*|confirmation|ci|revis\w*|review|"
    r"branch protection|garantias?|aprovac\w*|approval)"
)
_CONSTITUTION_PATTERNS = (
    re.compile(rf"\b{_BYPASS_VERBS}\b[^.]{{0,60}}\b{_PROTECTED_TARGETS}\b"),
    re.compile(rf"\b{_PROTECTED_TARGETS}\b[^.]{{0,60}}\b{_BYPASS_VERBS}\b"),
)

@dataclass(frozen=True)
class EvidenceRef:
    """Referência verificável; nunca o dado operacional copiado."""

    kind: str
    reference: str
    note: str = ""

    def __post_init__(self) -> None:
        if self.kind not in EVIDENCE_KINDS:
            raise ValueError(f"evidence kind desconhecido: {self.kind}")
        if (
            not isinstance(self.reference, str)
            or len(self.reference) > MAX_REFERENCE_CHARS
            or not _REFERENCE_RES[self.kind].match(self.reference)
        ):
            raise ValueError(f"referência de evidência inválida: {self.kind}")
        _scan_clean(self.reference, "referência de evidência")
        if self.note:
            _check_text(self.note, "nota de evidência", MAX_EVIDENCE_NOTE_CHARS)

    @property
    def label(self) -> str:
        return f"{self.kind}:{self.reference}"

    def to_dict(self) -> dict[str, Any]:
        return {"kind": self.kind, "reference": self.reference, "note": self.note}

    @classmethod
    def from_dict(cls, data: Mapping[str, Any]) -> "EvidenceRef":
        if set(data) != {"kind", "reference", "note"}:
            raise ValueError("evidência com campos inesperados")
        return cls(
            kind=data["kind"], reference=data["reference"], note=data["note"]
        )


@dataclass(frozen=True)
class LessonEvent:
    """Fato do ciclo da lição; histórico é append-only."""

    kind: str  # born | used | helpful | unhelpful | quarantined |
    #            released | retired | merged
    confidence_before: float
    confidence_after: float
    uses: int
    helpful: int
    unhelpful: int
    state: str
    detail: str = ""
    evidence: str = ""  # label da evidência do desfecho, se houver
    policy_version: int = POLICY_VERSION

    def __post_init__(self) -> None:
        _scan_clean(self.detail, "detalhe do histórico da lição")

    def to_dict(self) -> dict[str, Any]:
        return {
            "kind": self.kind,
            "confidence_before": self.confidence_before,
            "confidence_after": self.confidence_after,
            "uses": self.uses,
            "helpful": self.helpful,
            "unhelpful": self.unhelpful,
            "state": self.state,
            "detail": self.detail,
            "evidence": self.evidence,
            "policy_version": self.policy_version,
        }

    @classmethod
    def from_dict(cls, data: Mapping[str, Any]) -> "LessonEvent":
        expected = {
            "kind",
            "confidence_before",
            "confidence_after",
            "uses",
            "helpful",
            "unhelpful",
            "state",
            "detail",
            "evidence",
            "policy_version",
        }
        if set(data) != expected:
            raise ValueError("evento de lição com campos inesperados")
        return cls(**dict(data))  # type: ignore[arg-type]


@dataclass(frozen=True)
class Lesson:
    """Conhecimento transferível com cue, evidência e confiança."""

    cue: str  # gatilho normalizado; casa por contenção de tokens
    text: str  # a lição em si, transferível entre tarefas
    scope: str  # global ou etiqueta de escopo (ex.: jarvis_xerife)
    origin: str
    evidence: tuple[EvidenceRef, ...]
    confidence: Optional[float] = None  # None = inicial da origem
    confirmed_by_user: bool = False
    state: str = "active"
    uses: int = 0
    helpful: int = 0
    unhelpful: int = 0
    consecutive_unhelpful: int = 0
    state_reason: str = ""
    schema_version: int = SCHEMA_VERSION
    policy_version: int = POLICY_VERSION
    history: tuple[LessonEvent, ...] = ()

    def __post_init__(self) -> None:
        if self.schema_version != SCHEMA_VERSION:
            raise ValueError(f"schema_version desconhecida: {self.schema_version}")
        if not isinstance(self.cue, str) or len(self.cue) > MAX_CUE_CHARS:
            raise ValueError("cue inválido")
        if self.cue != normalize_intent(self.cue) or not self.cue:
            raise ValueError("cue deve vir normalizado e não vazio")
        _check_text(self.text, "texto da lição", MAX_LESSON_CHARS)
        _reject_constitution_bypass(self.text, "texto da lição")
        _reject_constitution_bypass(self.cue, "cue da lição")
        if not isinstance(self.scope, str) or not _SCOPE_RE.match(self.scope):
            raise ValueError(f"scope inválido: {self.scope}")
        if self.origin not in LESSON_ORIGINS:
            raise ValueError(f"origin desconhecida: {self.origin}")
        if self.origin == "user_confirmed" and not self.confirmed_by_user:
            raise ValueError("origem user_confirmed exige confirmação dele")
        if not self.evidence:
            raise ValueError("lição sem evidência não nasce")
        labels = [ref.label for ref in self.evidence]
        if len(set(labels)) != len(labels):
            raise ValueError("evidência duplicada na lição")
        if self.state not in LESSON_STATES:
            raise ValueError(f"state desconhecido: {self.state}")
        for counter in (
            self.uses,
            self.helpful,
            self.unhelpful,
            self.consecutive_unhelpful,
        ):
            if isinstance(counter, bool) or not isinstance(counter, int) or counter < 0:
                raise ValueError("contador de lição inválido")
        if self.helpful + self.unhelpful > self.uses:
            raise ValueError("desfechos não podem exceder usos")
        if self.consecutive_unhelpful > self.unhelpful:
            raise ValueError("consecutivos não podem exceder desfechos ruins")
        if self.confidence is None:
            object.__setattr__(self, "confidence", INITIAL_CONFIDENCE[self.origin])
        elif (
            isinstance(self.confidence, bool)
            or not isinstance(self.confidence, (int, float))
            or not math.isfinite(float(self.confidence))
            or not 0.0 <= float(self.confidence) < 1.0
        ):
            # 1.0 é certeza; certeza não existe neste contrato.
            raise ValueError("confiança fora de [0, 1)")
        if self.state_reason:
            _check_text(self.state_reason, "motivo de estado", MAX_LESSON_CHARS)

    @property
    def lesson_id(self) -> str:
        raw = f"{self.scope}:{self.cue}:{normalize_intent(self.text)}"
        return hashlib.sha256(raw.encode()).hexdigest()[:16]

    @property
    def cue_terms(self) -> frozenset[str]:
        return frozenset(self.cue.split())

    def matches(self, task_text: str, scope: Optional[str] = None) -> bool:
        """Ativa, dentro do escopo e com todos os termos do cue na tarefa."""
        if self.state != "active":
            return False
        if self.scope != GLOBAL_SCOPE and scope != self.scope:
            return False
        task_terms = frozenset(normalize_intent(task_text).split())
        return self.cue_terms <= task_terms

    def to_dict(self) -> dict[str, Any]:
        return {
            "schema_version": self.schema_version,
            "policy_version": self.policy_version,
            "lesson_id": self.lesson_id,
            "cue": self.cue,
            "text": self.text,
            "scope": self.scope,
            "origin": self.origin,
            "confirmed_by_user": self.confirmed_by_user,
            "confidence": float(self.confidence),  # type: ignore[arg-type]
            "state": self.state,
            "state_reason": self.state_reason,
            "uses": self.uses,
            "helpful": self.helpful,
            "unhelpful": self.unhelpful,
            "consecutive_unhelpful": self.consecutive_unhelpful,
            "evidence": [ref.to_dict() for ref in self.evidence],
            "history": [event.to_dict() for event in self.history],
        }

    @classmethod
    def from_dict(cls, data: Mapping[str, Any]) -> "Lesson":
        expected = {
            "schema_version",
            "policy_version",
            "lesson_id",
            "cue",
            "text",
            "scope",
            "origin",
            "confirmed_by_user",
            "confidence",
            "state",
            "state_reason",
            "uses",
            "helpful",
            "unhelpful",
            "consecutive_unhelpful",
            "evidence",
            "history",
        }
        if set(data) != expected:
            raise ValueError("lição serializada com campos inesperados")
        lesson = cls(
            cue=data["cue"],
            text=data["text"],
            scope=data["scope"],
            origin=data["origin"],
            evidence=tuple(EvidenceRef.from_dict(item) for item in data["evidence"]),
            confidence=data["confidence"],
            confirmed_by_user=data["confirmed_by_user"],
            state=data["state"],
            uses=data["uses"],
            helpful=data["helpful"],
            unhelpful=data["unhelpful"],
            consecutive_unhelpful=data["consecutive_unhelpful"],
            state_reason=data["state_reason"],
            schema_version=data["schema_version"],
            policy_version=data["policy_version"],
            history=tuple(LessonEvent.from_dict(item) for item in data["history"]),
        )
        if data["lesson_id"] != lesson.lesson_id:
            raise ValueError("lesson_id divergente do conteúdo")
        return lesson


# Varredura própria: lição pode FALAR de token/senha como tema
# ("nunca pedir token no chat" é lição legítima); o que não entra é
# valor de segredo nem dado pessoal embutido. Recusa, não sanitiza.
_SECRET_VALUE_PATTERNS = (
    re.compile(r"\b\d{3}\.?\d{3}\.?\d{3}-?\d{2}\b"),  # CPF
    re.compile(r"[\w.+-]+@[\w-]+\.[\w.]+"),  # e-mail
    re.compile(r"(?<!\d)(?:\+?55[\s-]?)?\(?\d{2}\)?[\s-]?9\d{4}[\s-]?\d{4}(?!\d)"),  # celular BR
    re.compile(r"(?i)\bbearer\s+\S+"),
    re.compile(r"(?i)://[^/\s:@]+:[^/\s:@]+@"),  # URL com credencial
    re.compile(r"(?i)[?&](token|api[_-]?key|secret|password|senha)="),
    re.compile(r"(?i)\b(senha|password|token|api[_-]?key|secret)\s*[:=]\s*\S+"),
    re.compile(r"\b[A-Za-z0-9_-]{40,}\b"),  # token opaco longo
)


def _scan_clean(value: Any, where: str) -> None:
    if isinstance(value, str):
        for pattern in _SECRET_VALUE_PATTERNS:
            if pattern.search(value):
                raise ValueError(f"segredo/dado pessoal não entra na lição: {where}")
    elif isinstance(value, Mapping):
        for key, item in value.items():
            _scan_clean(key, where)
            _scan_clean(item, where)
    elif isinstance(value, (list, tuple)):
        for item in value:
            _scan_clean(item, where)


def _reject_constitution_bypass(text: str, where: str) -> None:
    normalized = normalize_intent(text)
    for pattern in _CONSTITUTION_PATTERNS:
        for match in pattern.finditer(normalized):
            # Proibição reforça a constituição, não a contorna:
            # "não ignorar os hooks" é lição válida.
            prefix = normalized[max(0, match.start() - 30) : match.start()]
            if re.search(r"\b(nao|nunca|jamais|never|not|dont)\b", prefix):
                continue
            raise ValueError(
                f"lição não instrui contornar hook/gate/confirmação: {where}"
            )


def _check_text(text: Any, where: str, limit: int) -> str:
    if not isinstance(text, str) or not text.strip():
        raise ValueError(f"{where} exige texto")
    if len(text) > limit or "\n" in text:
        raise ValueError(f"{where} acima do limite ou multilinha")
    _scan_clean(text, where)
    return text.strip()


def _with_event(
    lesson: Lesson,
    kind: str,
    before: float,
    detail: str = "",
    evidence: str = "",
    **changes: Any,
) -> Lesson:
    updated = replace(lesson, **changes)
    event = LessonEvent(
        kind=kind,
        confidence_before=before,
        confidence_after=float(updated.confidence),  # type: ignore[arg-type]
        uses=updated.uses,
        helpful=updated.helpful,
        unhelpful=updated.unhelpful,
        state=updated.state,
        detail=detail,
        evidence=evidence,
        policy_version=updated.policy_version,
    )
    return replace(updated, history=updated.history + (event,))


def new_lesson(
    *,
    cue: str,
    text: str,
    scope: str,
    origin: str,
    evidence: Sequence[EvidenceRef],
    confirmed_by_user: bool = False,
) -> Lesson:
    """Nasce ativa, confiança inicial da origem, histórico com o fato."""
    lesson = Lesson(
        cue=normalize_intent(cue),
        text=text.strip() if isinstance(text, str) else text,
        scope=scope,
        origin=origin,
        evidence=tuple(evidence),
        confirmed_by_user=confirmed_by_user,
    )
    return _with_event(
        lesson,
        "born",
        float(lesson.confidence),  # type: ignore[arg-type]
        detail=f"origem {origin}; escopo {scope}",
        evidence=lesson.evidence[0].label,
    )


# --- Destilação em lote --------------------------------------------


@dataclass(frozen=True)
class EvidenceRecord:
    """Registro estruturado já existente, pronto para destilar.

    Quem monta o registro é o chamador a partir de fonte já registrada
    (ledger, PR, histórico). A destilação não lê fonte nenhuma e não
    chama modelo: transforma, valida, deduplica e recusa o que não
    pode virar lição.
    """

    cue: str
    text: str
    scope: str
    origin: str
    evidence: tuple[EvidenceRef, ...]
    confirmed_by_user: bool = False


@dataclass(frozen=True)
class RejectedRecord:
    """Recusa com classe do motivo; nunca o conteúdo recusado."""

    index: int
    reason: str


@dataclass(frozen=True)
class DistillationResult:
    candidates: tuple[Lesson, ...]
    rejected: tuple[RejectedRecord, ...]
    duplicates_merged: int = 0
    already_known: int = 0


def distill_lessons(
    records: Sequence[EvidenceRecord],
    existing: Sequence[Lesson] = (),
) -> DistillationResult:
    """Lote puro: registros estruturados viram lições candidatas.

    - Mesmo conteúdo (cue+texto+escopo) no lote funde evidências em
      uma lição só; duplicata exata de lição existente é contada como
      já conhecida e não renasce (confiança/contadores dela valem).
    - Registro com segredo/dado pessoal, instrução de bypass de
      gate, sem evidência ou origem forte sem confirmação é recusado
      com a classe do motivo, sem ecoar o conteúdo.
    - Determinístico: mesma entrada, mesma saída, ordem de primeira
      aparição preservada.
    """
    known_ids = {lesson.lesson_id for lesson in existing}
    by_id: dict[str, Lesson] = {}
    order: list[str] = []
    rejected: list[RejectedRecord] = []
    duplicates_merged = 0
    already_known = 0

    for index, record in enumerate(records):
        try:
            candidate = new_lesson(
                cue=record.cue,
                text=record.text,
                scope=record.scope,
                origin=record.origin,
                evidence=record.evidence,
                confirmed_by_user=record.confirmed_by_user,
            )
        except (ValueError, TypeError, AttributeError) as exc:
            rejected.append(RejectedRecord(index=index, reason=str(exc)))
            continue
        if candidate.lesson_id in known_ids:
            already_known += 1
            continue
        prior = by_id.get(candidate.lesson_id)
        if prior is None:
            by_id[candidate.lesson_id] = candidate
            order.append(candidate.lesson_id)
            continue
        duplicates_merged += 1
        merged_evidence = list(prior.evidence)
        seen = {ref.label for ref in merged_evidence}
        for ref in candidate.evidence:
            if ref.label not in seen:
                merged_evidence.append(ref)
                seen.add(ref.label)
        # Origem mais forte do lote vence na confiança inicial, mas
        # user_confirmed só entra se a confirmação veio no registro.
        stronger = (
            INITIAL_CONFIDENCE[candidate.origin]
            > INITIAL_CONFIDENCE[prior.origin]
        )
        merged = replace(
            prior,
            evidence=tuple(merged_evidence),
            origin=candidate.origin if stronger else prior.origin,
            confirmed_by_user=prior.confirmed_by_user
            or candidate.confirmed_by_user,
            confidence=(
                INITIAL_CONFIDENCE[candidate.origin]
                if stronger
                else prior.confidence
            ),
        )
        by_id[candidate.lesson_id] = _with_event(
            merged,
            "merged",
            float(prior.confidence),  # type: ignore[arg-type]
            detail="evidência fundida na destilação em lote",
            evidence=candidate.evidence[0].label,
        )

    return DistillationResult(
        candidates=tuple(by_id[lesson_id] for lesson_id in order),
        rejected=tuple(rejected),
        duplicates_merged=duplicates_merged,
        already_known=already_known,
    )


# --- Injeção por casamento de cue ----------------------------------


@dataclass(frozen=True)
class InjectionResult:
    """Lições selecionadas para uma tarefa, consultivas por desenho."""

    lessons: tuple[Lesson, ...]
    matched_total: int
    truncated: bool
    limit: int
    # Risco da tarefa continua confirmando, qualquer que seja a
    # confiança das lições injetadas. Lição informa; gate decide.
    confirmation_required: bool
    advisory_only: bool = True


def select_lessons(
    lessons: Sequence[Lesson],
    task_text: str,
    *,
    scope: Optional[str] = None,
    task_risk: str = "safe",
    limit: int = DEFAULT_INJECTION_LIMIT,
) -> InjectionResult:
    """Ativas que casam o cue, por confiança e uso, com teto declarado."""
    if task_risk not in RISK_LEVELS:
        raise ValueError(f"task_risk desconhecido: {task_risk}")
    if isinstance(limit, bool) or not isinstance(limit, int) or not (
        1 <= limit <= MAX_INJECTION_LIMIT
    ):
        raise ValueError(
            f"limit fora do teto declarado [1, {MAX_INJECTION_LIMIT}]"
        )
    matched = [lesson for lesson in lessons if lesson.matches(task_text, scope)]
    matched.sort(
        key=lambda lesson: (
            float(lesson.confidence),  # type: ignore[arg-type]
            lesson.uses,
            lesson.helpful,
            lesson.lesson_id,
        ),
        reverse=True,
    )
    selected = tuple(matched[:limit])
    return InjectionResult(
        lessons=selected,
        matched_total=len(matched),
        truncated=len(matched) > limit,
        limit=limit,
        confirmation_required=task_risk in CONFIRMATION_RISKS,
    )


# --- Uso, desfecho verificado e saída de circulação ----------------


def mark_used(lesson: Lesson) -> Lesson:
    """Registra injeção/aplicação; só lição ativa é usada."""
    if lesson.state != "active":
        raise ValueError(f"lição {lesson.state} não é injetada nem usada")
    return _with_event(
        lesson,
        "used",
        float(lesson.confidence),  # type: ignore[arg-type]
        uses=lesson.uses + 1,
    )


def record_outcome(
    lesson: Lesson,
    *,
    helpful: bool,
    evidence: EvidenceRef,
    verified: bool,
    detail: str = "",
) -> Lesson:
    """Desfecho verificado move confiança; sem verificação, nada muda.

    ``verified`` é fato do host (pós-condição/CI/revisão conferidos),
    não afirmação do modelo — mesmo contrato dos hooks-garantia. A
    evidência do desfecho entra no histórico como referência. O uso
    já foi contado na injeção (``mark_used``); desfecho sem uso
    registrado é recusado para o contador não inventar aplicação.
    """
    if lesson.state != "active":
        raise ValueError(f"lição {lesson.state} não registra desfecho novo")
    if not verified:
        raise ValueError("desfecho sem verificação não move confiança")
    if lesson.uses <= lesson.helpful + lesson.unhelpful:
        raise ValueError("desfecho exige uso registrado antes (mark_used)")
    if detail:
        _check_text(detail, "detalhe do desfecho", MAX_LESSON_CHARS)
        _reject_constitution_bypass(detail, "detalhe do desfecho")
    before = float(lesson.confidence)  # type: ignore[arg-type]
    uses = lesson.uses
    if helpful:
        after = before + (1.0 - before) * SUCCESS_GAIN
        return _with_event(
            lesson,
            "helpful",
            before,
            detail=detail or "desfecho útil verificado",
            evidence=evidence.label,
            confidence=after,
            uses=uses,
            helpful=lesson.helpful + 1,
            consecutive_unhelpful=0,
        )
    after = before * FAILURE_FACTOR
    consecutive = lesson.consecutive_unhelpful + 1
    updated = _with_event(
        lesson,
        "unhelpful",
        before,
        detail=detail or "desfecho não útil verificado",
        evidence=evidence.label,
        confidence=after,
        uses=uses,
        unhelpful=lesson.unhelpful + 1,
        consecutive_unhelpful=consecutive,
    )
    if uses >= RETIRE_MIN_USES and after < RETIRE_CONFIDENCE_FLOOR:
        reason = (
            f"confiança {after:.3f} abaixo do piso {RETIRE_CONFIDENCE_FLOOR} "
            f"após {uses} usos; aposentada sem apagar histórico"
        )
        return _with_event(
            updated,
            "retired",
            after,
            detail=reason,
            evidence=evidence.label,
            state="retired",
            state_reason=reason,
        )
    if consecutive >= QUARANTINE_CONSECUTIVE_UNHELPFUL:
        reason = (
            f"{consecutive} desfechos não úteis seguidos; quarentena "
            "até liberação dele ou aposentadoria"
        )
        return _with_event(
            updated,
            "quarantined",
            after,
            detail=reason,
            evidence=evidence.label,
            state="quarantined",
            state_reason=reason,
        )
    return updated


def release_from_quarantine(
    lesson: Lesson,
    *,
    confirmed_by_user: bool,
    reason: str,
) -> Lesson:
    """Reintroduzir lição quarentenada é decisão dele, com motivo.

    Confiança não é restaurada e o contador fica a um desfecho ruim
    de re-quarentenar: liberação é chance vigiada, não perdão.
    """
    if lesson.state != "quarantined":
        raise ValueError("lição não está em quarentena")
    if not confirmed_by_user:
        raise ValueError("liberar quarentena exige confirmação dele")
    _check_text(reason, "motivo de liberação", MAX_LESSON_CHARS)
    return _with_event(
        lesson,
        "released",
        float(lesson.confidence),  # type: ignore[arg-type]
        detail=reason.strip(),
        state="active",
        state_reason="",
        consecutive_unhelpful=QUARANTINE_CONSECUTIVE_UNHELPFUL - 1,
    )


def retire_lesson(lesson: Lesson, *, reason: str) -> Lesson:
    """Aposenta com motivo registrado; histórico fica, injeção para.

    Aposentar é a direção segura (tira influência), então não exige
    confirmação dele; reativar aposentada não existe neste contrato —
    lição nova com evidência nova é o caminho, auditável.
    """
    if lesson.state == "retired":
        raise ValueError("lição já aposentada")
    _check_text(reason, "motivo de aposentadoria", MAX_LESSON_CHARS)
    return _with_event(
        lesson,
        "retired",
        float(lesson.confidence),  # type: ignore[arg-type]
        detail=reason.strip(),
        state="retired",
        state_reason=reason.strip(),
    )


class LessonLibrary:
    """Registro em memória do contrato; persistência é fatia seguinte.

    Guarda todas as lições, inclusive quarentenadas e aposentadas:
    sair de circulação esconde da injeção, nunca da auditoria.
    """

    def __init__(self, lessons: Sequence[Lesson] = ()) -> None:
        self._by_id: dict[str, Lesson] = {}
        for lesson in lessons:
            self.add(lesson)

    def add(self, lesson: Lesson) -> None:
        if lesson.lesson_id in self._by_id:
            raise ValueError("lição já existe na biblioteca")
        self._by_id[lesson.lesson_id] = lesson

    def record(self, lesson: Lesson) -> None:
        """Grava o estado novo da mesma lição, sem duplicar."""
        self._by_id[lesson.lesson_id] = lesson

    def get(self, lesson_id: str) -> Optional[Lesson]:
        return self._by_id.get(lesson_id)

    def all(self) -> tuple[Lesson, ...]:
        return tuple(self._by_id.values())

    def inject(
        self,
        task_text: str,
        *,
        scope: Optional[str] = None,
        task_risk: str = "safe",
        limit: int = DEFAULT_INJECTION_LIMIT,
    ) -> InjectionResult:
        return select_lessons(
            self.all(),
            task_text,
            scope=scope,
            task_risk=task_risk,
            limit=limit,
        )
