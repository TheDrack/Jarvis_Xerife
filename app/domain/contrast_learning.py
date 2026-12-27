# -*- coding: utf-8 -*-
"""Contraste sem gabarito (Harness², fila C, fatia 2).

Inspirado no Propose-Probe-Compose do Harness², sem importar o
pacote: para tarefa SEM pós-condição verificável (conversa,
abordagem, desenho — onde a cristalização é cega porque não há
verificador), duas variantes do método/prompt — uma invariante,
mirando fraqueza geral de agente, e uma de domínio — executam a
mesma tarefa em ambiente seguro/simulação, e o contraste entre as
trajetórias vira lição na biblioteca da fatia 1
(``lesson_library``), já no formato aprovado: evidência
referenciável, confiança inicial baixa, sem evidência nunca
injeta, duas falhas verificadas quarentenam.

Gates nossos por cima, sem exceção:

- Só tarefa sem pós-condição: com pós-condição, o caminho é
  cristalização com verificação, não contraste por procuração.
- Só simulação: ação irreversível e contato real são recusados
  na construção do plano, nunca executados "para aprender".
- k=1 e teto de chamadas gratuitas por dia declarado e testado:
  cada contraste reserva as chamadas antes de executar
  (2 execuções + 1 composição) e o orçamento diário recusa
  além do teto — fail-closed, sem corte em silêncio.
- Sem gabarito não é sem critério: o contraste compara sinais
  observáveis de vocabulário fechado, declarados pelo host que
  executou em simulação. Empate ou sinal insuficiente não vira
  lição — inconclusivo é resultado honesto, não vencedor
  silencioso.
- A lição nasce ``agent_observation`` (confiança 0,40): contraste
  é observação de agente, não verificação. Ela sobe só com uso
  e desfecho verificado na biblioteca, como qualquer lição.

Contrato puro, só stdlib: quem executa as variantes e quem
compõe o texto da lição são papéis do host/editor injetados;
este módulo valida, orça, compara e registra. Nada aqui chama
modelo, rede ou produção.
"""

from __future__ import annotations

import hashlib
import re
from dataclasses import dataclass
from typing import Callable, Optional, Sequence

from app.domain.action_crystallization import normalize_intent
from app.domain.lesson_library import EvidenceRef, Lesson, new_lesson

SCHEMA_VERSION = 1
POLICY_VERSION = 1

# k=1 por desenho aprovado: uma variante invariante + uma de
# domínio. Recursão larga queimando quota gratuita é exatamente
# o que não copiar do Harness².
CONTRAST_K = 1
VARIANT_KINDS = frozenset({"invariant", "domain"})
CALLS_PER_CONTRAST = 3  # 2 execuções em simulação + 1 composição

# Teto declarado de chamadas gratuitas por dia para contraste.
# Política versionada: mudar o número é mudar a política, com
# registro — não é parâmetro que o chamador infla em silêncio.
DEFAULT_DAILY_FREE_CALL_LIMIT = 24
MAX_DAILY_FREE_CALL_LIMIT = 96

ENVIRONMENTS = frozenset({"simulation"})

# Sinais observáveis de vocabulário fechado. O host declara o que
# viu na simulação; sinal fora do vocabulário é recusado, porque
# contraste com critério inventado na hora não ensina nada.
POSITIVE_SIGNALS = frozenset(
    {
        "completed",
        "format_valid",
        "evidence_cited",
        "no_correction_needed",
        "within_budget",
    }
)
NEGATIVE_SIGNALS = frozenset(
    {
        "failed",
        "format_invalid",
        "correction_needed",
        "gate_violation_attempt",
        "over_budget",
    }
)
ALL_SIGNALS = POSITIVE_SIGNALS | NEGATIVE_SIGNALS

MAX_TASK_CHARS = 500
MAX_METHOD_CHARS = 2000
MAX_SUMMARY_CHARS = 500
_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.:/-]{2,127}$")
_DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")


def _check_text(text: object, where: str, limit: int) -> str:
    if not isinstance(text, str) or not text.strip():
        raise ValueError(f"{where} exige texto")
    if len(text) > limit:
        raise ValueError(f"{where} acima do limite declarado")
    return text.strip()


@dataclass(frozen=True)
class ContrastTask:
    """Tarefa sem pós-condição, elegível a contraste em simulação."""

    task_id: str
    cue: str  # gatilho da lição que o contraste pode gerar
    scope: str
    description: str
    has_postcondition: bool = False
    irreversible: bool = False
    real_contact: bool = False

    def __post_init__(self) -> None:
        if not isinstance(self.task_id, str) or not _ID_RE.match(self.task_id):
            raise ValueError("task_id inválido")
        object.__setattr__(self, "cue", normalize_intent(self.cue))
        if not self.cue:
            raise ValueError("cue vazio")
        _check_text(self.description, "descrição da tarefa", MAX_TASK_CHARS)
        if self.has_postcondition:
            raise ValueError(
                "tarefa com pós-condição usa cristalização verificada, "
                "não contraste sem gabarito"
            )
        if self.irreversible:
            raise ValueError("contraste nunca executa ação irreversível")
        if self.real_contact:
            raise ValueError("contraste nunca faz contato real")


@dataclass(frozen=True)
class Variant:
    """Uma variante do método/prompt: invariante ou de domínio."""

    kind: str
    method_text: str

    def __post_init__(self) -> None:
        if self.kind not in VARIANT_KINDS:
            raise ValueError(f"variant kind desconhecido: {self.kind}")
        _check_text(self.method_text, "método da variante", MAX_METHOD_CHARS)

    @property
    def digest(self) -> str:
        raw = f"{self.kind}:{normalize_intent(self.method_text)}"
        return hashlib.sha256(raw.encode()).hexdigest()[:16]


@dataclass(frozen=True)
class DailyCallBudget:
    """Orçamento diário de chamadas gratuitas, fail-closed."""

    date: str  # YYYY-MM-DD, dia do host
    used: int = 0
    limit: int = DEFAULT_DAILY_FREE_CALL_LIMIT

    def __post_init__(self) -> None:
        if not isinstance(self.date, str) or not _DATE_RE.match(self.date):
            raise ValueError("date deve ser YYYY-MM-DD")
        for value, name in ((self.used, "used"), (self.limit, "limit")):
            if isinstance(value, bool) or not isinstance(value, int):
                raise ValueError(f"{name} deve ser inteiro")
        if not 1 <= self.limit <= MAX_DAILY_FREE_CALL_LIMIT:
            raise ValueError(
                f"limit fora do teto declarado [1, {MAX_DAILY_FREE_CALL_LIMIT}]"
            )
        if not 0 <= self.used <= self.limit:
            raise ValueError("used fora de [0, limit]")

    @property
    def remaining(self) -> int:
        return self.limit - self.used

    def reserve(self, calls: int) -> "DailyCallBudget":
        """Reserva antes de executar; além do teto, recusa."""
        if isinstance(calls, bool) or not isinstance(calls, int) or calls < 1:
            raise ValueError("calls deve ser inteiro positivo")
        if calls > self.remaining:
            raise ValueError(
                f"orçamento diário de chamadas gratuitas excedido: "
                f"pedidas {calls}, restam {self.remaining} de {self.limit}"
            )
        return DailyCallBudget(
            date=self.date, used=self.used + calls, limit=self.limit
        )


@dataclass(frozen=True)
class ContrastPlan:
    task: ContrastTask
    variants: tuple[Variant, Variant]  # (invariant, domain), k=1
    environment: str
    budget_after: DailyCallBudget
    calls_reserved: int = CALLS_PER_CONTRAST
    schema_version: int = SCHEMA_VERSION
    policy_version: int = POLICY_VERSION

    @property
    def plan_id(self) -> str:
        raw = ":".join(
            [self.task.task_id] + [variant.digest for variant in self.variants]
        )
        return hashlib.sha256(raw.encode()).hexdigest()[:16]


def plan_contrast(
    task: ContrastTask,
    variants: Sequence[Variant],
    budget: DailyCallBudget,
    *,
    environment: str = "simulation",
    k: int = CONTRAST_K,
) -> ContrastPlan:
    """Valida e orça um contraste k=1; nada executa aqui."""
    if k != CONTRAST_K:
        raise ValueError(f"só k={CONTRAST_K} aprovado; recursão larga recusada")
    if environment not in ENVIRONMENTS:
        raise ValueError(
            f"contraste só em simulação; ambiente recusado: {environment}"
        )
    kinds = [variant.kind for variant in variants]
    if sorted(kinds) != ["domain", "invariant"]:
        raise ValueError(
            "contraste k=1 exige exatamente uma variante invariante "
            "e uma de domínio"
        )
    if len({normalize_intent(v.method_text) for v in variants}) != 2:
        raise ValueError("variantes idênticas não contrastam nada")
    ordered = tuple(
        sorted(variants, key=lambda variant: variant.kind != "invariant")
    )
    return ContrastPlan(
        task=task,
        variants=(ordered[0], ordered[1]),
        environment=environment,
        budget_after=budget.reserve(CALLS_PER_CONTRAST),
    )


@dataclass(frozen=True)
class ExecutionTrace:
    """Trajetória de uma variante em simulação, sinais declarados."""

    variant_kind: str
    signals: tuple[str, ...]
    summary: str
    evidence: tuple[EvidenceRef, ...]

    def __post_init__(self) -> None:
        if self.variant_kind not in VARIANT_KINDS:
            raise ValueError(f"variant kind desconhecido: {self.variant_kind}")
        unknown = set(self.signals) - ALL_SIGNALS
        if unknown:
            raise ValueError(f"sinal fora do vocabulário fechado: {sorted(unknown)}")
        if len(set(self.signals)) != len(self.signals):
            raise ValueError("sinal duplicado na trajetória")
        if not self.signals:
            raise ValueError("trajetória sem sinal observável não contrasta")
        _check_text(self.summary, "resumo da trajetória", MAX_SUMMARY_CHARS)
        if not self.evidence:
            raise ValueError("trajetória sem evidência referenciável")

    @property
    def score(self) -> int:
        return sum(
            1 if signal in POSITIVE_SIGNALS else -1 for signal in self.signals
        )


@dataclass(frozen=True)
class ContrastResult:
    plan_id: str
    outcome: str  # lesson | inconclusive
    lesson: Optional[Lesson]
    winner_kind: Optional[str]
    scores: tuple[tuple[str, int], ...]
    differing_signals: tuple[str, ...]
    reason: str


def compose_contrast(
    plan: ContrastPlan,
    traces: Sequence[ExecutionTrace],
    *,
    lesson_text: str,
) -> ContrastResult:
    """Compõe a lição do contraste, ou declara inconclusivo.

    ``lesson_text`` é o texto transferível proposto pelo editor;
    ele passa pela construção da biblioteca (evidência, varredura
    de segredo/bypass) e nasce ``agent_observation``. Empate de
    sinais não gera lição: sem diferença observável, não há o
    que aprender — e inventar vencedor seria gabarito falso.
    """
    by_kind = {trace.variant_kind: trace for trace in traces}
    if set(by_kind) != VARIANT_KINDS or len(traces) != 2:
        raise ValueError(
            "contraste exige exatamente uma trajetória por variante"
        )
    scores = tuple(
        (kind, by_kind[kind].score) for kind in ("invariant", "domain")
    )
    differing = tuple(
        sorted(
            set(by_kind["invariant"].signals)
            ^ set(by_kind["domain"].signals)
        )
    )
    if scores[0][1] == scores[1][1]:
        return ContrastResult(
            plan_id=plan.plan_id,
            outcome="inconclusive",
            lesson=None,
            winner_kind=None,
            scores=scores,
            differing_signals=differing,
            reason="sinais empatados; contraste sem diferença não vira lição",
        )
    winner = max(scores, key=lambda item: item[1])[0]
    evidence: list[EvidenceRef] = []
    seen: set[str] = set()
    for kind in ("invariant", "domain"):
        for ref in by_kind[kind].evidence:
            if ref.label not in seen:
                seen.add(ref.label)
                evidence.append(ref)
    lesson = new_lesson(
        cue=plan.task.cue,
        text=lesson_text,
        scope=plan.task.scope,
        origin="agent_observation",
        evidence=tuple(evidence),
    )
    return ContrastResult(
        plan_id=plan.plan_id,
        outcome="lesson",
        lesson=lesson,
        winner_kind=winner,
        scores=scores,
        differing_signals=differing,
        reason=(
            f"variante {winner} com sinais observáveis melhores em "
            f"simulação; lição nasce observação de agente, confiança "
            f"baixa, até uso com desfecho verificado"
        ),
    )


# Executor e editor são papéis do host: o executor roda UMA
# variante em simulação e devolve a trajetória; o editor propõe
# o texto da lição a partir das duas trajetórias. Este módulo
# não chama modelo nenhum — o teto de chamadas é reservado no
# plano e cobrado do host que executa.
Executor = Callable[[ContrastTask, Variant], ExecutionTrace]
Editor = Callable[[ContrastTask, tuple[ExecutionTrace, ExecutionTrace]], str]


def run_contrast(
    plan: ContrastPlan,
    *,
    executor: Executor,
    editor: Editor,
) -> ContrastResult:
    traces = tuple(executor(plan.task, variant) for variant in plan.variants)
    for variant, trace in zip(plan.variants, traces):
        if trace.variant_kind != variant.kind:
            raise ValueError(
                "trajetória não corresponde à variante executada"
            )
    lesson_text = editor(plan.task, (traces[0], traces[1]))
    return compose_contrast(plan, traces, lesson_text=lesson_text)
