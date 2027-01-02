# -*- coding: utf-8 -*-
"""Hooks-garantia: convenções permanentes como checagem executável.

Fila C, fatia 2 (27/12/2026), inspirado nos hooks PreToolUse/PostToolUse
do ECC, ferramenta própria leve, sem dependência nova: só stdlib.

O problema que isto fecha: as convenções permanentes do Comandante
(sem segredo em log/commit/ledger, merge só com CI verde e revisão,
nunca fechar rota antes de alternativa provada, regressão após
otimização em aparelho, não interromper vídeo/desenho em uso, ação de
risco confirma sempre) viviam em memória/documento e dependiam de o
agente lembrar. Aqui cada uma vira um hook pré/pós-ação com nome,
gatilho, decisão ``allow``/``block``/``confirm``, motivo estável e
registro auditável de cada bloqueio/confirmação/erro.

O que isto NÃO duplica (gates que já existem e continuam valendo):

- Autorização em camadas e approval ligado à requisição:
  ``ToolDispatcher`` + ``ToolAuthorizationPolicy`` (toolbox).
- Gateway fail-closed de ferramentas: ``app.multiagent.tool_gateway``.
- Aprovação por digest, observação ligada, reconciliação e assessor:
  ``app.domain.orchestration.action_controls``.
- Confirmação de método cristalizado arriscado e pós-condição de
  receita: ``app.domain.action_crystallization``.
- Merge com CI verde no servidor: branch protection do GitHub.

A camada que faltava é a decisão uniforme pré/pós-ação sobre as
convenções, com trilha auditável, aplicável a qualquer ação que o
host roteie pelo registro (tool call, merge, fechar rota, otimização
em aparelho, escrita em ledger/commit/log). O ``ToolDispatcher``
aceita o registro opcionalmente; sem registro, o comportamento atual
não muda.

Regras que não negociam:

- Contexto é fato do host, não afirmação do modelo. ``media_in_use``,
  ``ci_green``, ``alternative_proven`` etc. têm de vir de observação/
  verificação do componente confiável que monta o ``ActionContext``
  (SECURITY_GUARDRAILS §7). Hook nenhum confere o mundo sozinho:
  ele decide sobre o contexto que o host provou. Sensor/integração
  que alimenta cada campo é responsabilidade do chamador e está
  declarada em ``CONVENTION_COVERAGE``.
- Hook que quebra não libera ação arriscada em silêncio: exceção em
  hook ``fail_closed`` (padrão) ou em ação de risco vira ``block``
  com motivo ``hook_error_fail_closed`` e registro auditável. Só hook
  explicitamente ``fail_closed=False`` em ação segura pode degradar
  para ``allow`` — e mesmo assim o erro fica registrado.
- Bloqueio nunca carrega o segredo que o causou: motivo e detalhe
  dizem a classe do achado, nunca o valor encontrado.
- ``confirm`` não é ``allow`` disfarçado: quem chama só executa após
  confirmação real registrada no contexto (``confirmed=True`` vindo
  do host), e os gates existentes (approval/digest) continuam
  exigindo o que já exigiam.
"""

from __future__ import annotations

import re
import threading
import time
from dataclasses import dataclass, field
from enum import Enum
from typing import Any, Callable, Mapping, Optional, Sequence, Tuple

#: Riscos que sempre confirmam e nos quais hook quebrado bloqueia.
#: Une o vocabulário da cristalização (risky/irreversible) ao do
#: toolbox (intervention); active_bounded já exige approval no
#: dispatcher, mas não é "risco" para fins de confirmação extra aqui.
RISKY_LEVELS = frozenset({"risky", "irreversible", "intervention"})

#: Tipos de ação conhecidos. ``kind`` é aberto (str) para o host
#: rotear ações novas sem mudar este módulo; os hooks embutidos
#: disparam nos kinds abaixo.
KIND_TOOL_CALL = "tool_call"
KIND_MERGE = "merge"
KIND_ROUTE_CLOSE = "route_close"
KIND_DEVICE_OPTIMIZATION = "device_optimization"
KIND_DEVICE_ACTION = "device_action"
KIND_LEDGER_WRITE = "ledger_write"
KIND_COMMIT = "commit"
KIND_LOG_WRITE = "log_write"

#: Kinds cujo payload vai para registro durável/compartilhado: neles a
#: varredura de segredo é estrita (até a palavra-chave com valor).
_STRICT_SECRET_KINDS = frozenset(
    {KIND_LEDGER_WRITE, KIND_COMMIT, KIND_LOG_WRITE}
)


class HookPhase(Enum):
    PRE = "pre"    # antes de executar: pode impedir o efeito
    POST = "post"  # depois de executar: pode impedir declarar concluído


class HookDecision(Enum):
    ALLOW = "allow"
    BLOCK = "block"
    CONFIRM = "confirm"  # só executa com confirmação real do usuário/host


@dataclass(frozen=True)
class ActionContext:
    """Fatos do host sobre a ação proposta (nunca afirmação do modelo).

    ``arguments``/``payload_text`` são o que seria executado/gravado;
    os campos de evidência (``ci_green``, ``alternative_proven``...)
    são o que o host verificou antes de propor a ação. Ausência de
    evidência é ``False``/vazio e os hooks tratam como não provado.
    """

    action: str
    kind: str = KIND_TOOL_CALL
    risk: str = "safe"
    arguments: Mapping[str, Any] = field(default_factory=dict)
    payload_text: str = ""
    confirmed: bool = False
    # Evidências por convenção (ver CONVENTION_COVERAGE).
    ci_green: bool = False
    review_recorded: bool = False
    alternative_proven: bool = False
    regression_evidence: Tuple[str, ...] = ()
    media_in_use: bool = False
    disruptive: bool = False
    actor: str = ""

    @property
    def is_risky(self) -> bool:
        return self.risk in RISKY_LEVELS


@dataclass(frozen=True)
class HookVerdict:
    """Decisão de um hook: o quê, por quê (motivo estável) e detalhe."""

    hook: str
    phase: HookPhase
    decision: HookDecision
    reason: str
    detail: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "hook": self.hook,
            "phase": self.phase.value,
            "decision": self.decision.value,
            "reason": self.reason,
            "detail": self.detail,
        }


@dataclass(frozen=True)
class HookAuditRecord:
    """Registro auditável de um veredito que não foi allow silencioso.

    Carrega ação/kind/ator e o veredito — nunca argumentos nem
    payload, para a trilha não virar o vazamento que ela registra.
    """

    timestamp: float
    action: str
    kind: str
    actor: str
    verdict: HookVerdict

    def to_dict(self) -> dict[str, Any]:
        return {
            "timestamp": self.timestamp,
            "action": self.action,
            "kind": self.kind,
            "actor": self.actor,
            "verdict": self.verdict.to_dict(),
        }


@dataclass(frozen=True)
class HookEvaluation:
    """Resultado agregado de uma fase: block > confirm > allow."""

    phase: HookPhase
    verdicts: Tuple[HookVerdict, ...] = ()

    @property
    def decision(self) -> HookDecision:
        decisions = {v.decision for v in self.verdicts}
        if HookDecision.BLOCK in decisions:
            return HookDecision.BLOCK
        if HookDecision.CONFIRM in decisions:
            return HookDecision.CONFIRM
        return HookDecision.ALLOW

    @property
    def allowed(self) -> bool:
        return self.decision is HookDecision.ALLOW

    @property
    def blocking(self) -> Tuple[HookVerdict, ...]:
        return tuple(
            v for v in self.verdicts if v.decision is not HookDecision.ALLOW
        )

    def summary(self) -> str:
        """Resumo curto e sem segredo para erro/log do chamador."""
        parts = [
            f"{v.hook}:{v.decision.value}:{v.reason}" for v in self.blocking
        ]
        return "; ".join(parts) if parts else "allow"


# Um hook é função pura sobre o contexto (pós-ação também recebe o
# desfecho declarado pelo host, ex.: {"success": True}).
HookCheck = Callable[[ActionContext, Mapping[str, Any]], HookVerdict]
HookTrigger = Callable[[ActionContext], bool]


@dataclass(frozen=True)
class GuaranteeHook:
    """Hook nomeado: gatilho, checagem e política de falha.

    ``trigger`` decide se o hook se aplica à ação; ``check`` devolve o
    veredito. ``fail_closed=True`` (padrão) faz exceção na checagem
    virar block; ``False`` só degrada para allow em ação não arriscada
    e com registro do erro.
    """

    name: str
    phase: HookPhase
    convention: str
    check: HookCheck
    trigger: Optional[HookTrigger] = None
    fail_closed: bool = True

    def applies_to(self, context: ActionContext) -> bool:
        return self.trigger is None or bool(self.trigger(context))


class HookRegistry:
    """Registro de hooks pré/pós-ação com trilha auditável.

    Thread-safe. ``audit_sink`` opcional recebe cada
    ``HookAuditRecord`` (bloqueio, confirmação pedida e erro de hook);
    falha do sink não libera a ação nem apaga o registro em memória.
    """

    def __init__(
        self,
        hooks: Sequence[GuaranteeHook] = (),
        *,
        audit_sink: Optional[Callable[[HookAuditRecord], None]] = None,
        clock: Callable[[], float] = time.time,
    ) -> None:
        self._lock = threading.RLock()
        self._hooks: dict[Tuple[HookPhase, str], GuaranteeHook] = {}
        self._records: list[HookAuditRecord] = []
        self._audit_sink = audit_sink
        self._clock = clock
        for hook in hooks:
            self.register(hook)

    def register(self, hook: GuaranteeHook) -> GuaranteeHook:
        if not hook.name or not hook.name.strip():
            raise ValueError("hook name must be non-empty")
        key = (hook.phase, hook.name)
        with self._lock:
            if key in self._hooks:
                raise ValueError(
                    f"hook already registered: {hook.phase.value}/{hook.name}"
                )
            self._hooks[key] = hook
        return hook

    def hooks(self, phase: Optional[HookPhase] = None) -> Tuple[GuaranteeHook, ...]:
        with self._lock:
            selected = [
                hook
                for (hook_phase, _), hook in self._hooks.items()
                if phase is None or hook_phase is phase
            ]
        return tuple(sorted(selected, key=lambda h: (h.phase.value, h.name)))

    def audit_records(self) -> Tuple[HookAuditRecord, ...]:
        with self._lock:
            return tuple(self._records)

    def evaluate_pre(self, context: ActionContext) -> HookEvaluation:
        return self._evaluate(HookPhase.PRE, context, {})

    def evaluate_post(
        self,
        context: ActionContext,
        outcome: Optional[Mapping[str, Any]] = None,
    ) -> HookEvaluation:
        return self._evaluate(HookPhase.POST, context, outcome or {})

    def _evaluate(
        self,
        phase: HookPhase,
        context: ActionContext,
        outcome: Mapping[str, Any],
    ) -> HookEvaluation:
        verdicts: list[HookVerdict] = []
        for hook in self.hooks(phase):
            try:
                applies = hook.applies_to(context)
            except Exception as exc:  # noqa: BLE001 - gatilho quebrado
                verdict = self._error_verdict(hook, context, exc, "trigger")
                verdicts.append(verdict)
                self._record(context, verdict)
                continue
            if not applies:
                continue
            try:
                verdict = hook.check(context, outcome)
                if not isinstance(verdict, HookVerdict):
                    raise TypeError("hook check must return HookVerdict")
                # O veredito é do hook registrado, não do que a função
                # alegar: nome/fase vêm do registro.
                verdict = HookVerdict(
                    hook=hook.name,
                    phase=hook.phase,
                    decision=verdict.decision,
                    reason=verdict.reason,
                    detail=verdict.detail,
                )
            except Exception as exc:  # noqa: BLE001 - fail closed
                verdict = self._error_verdict(hook, context, exc, "check")
            verdicts.append(verdict)
            if verdict.decision is not HookDecision.ALLOW:
                self._record(context, verdict)
        return HookEvaluation(phase=phase, verdicts=tuple(verdicts))

    def _error_verdict(
        self,
        hook: GuaranteeHook,
        context: ActionContext,
        exc: Exception,
        where: str,
    ) -> HookVerdict:
        # Hook que quebra não libera ação arriscada em silêncio; em
        # ação segura só degrada se o hook optou explicitamente.
        if hook.fail_closed or context.is_risky:
            return HookVerdict(
                hook=hook.name,
                phase=hook.phase,
                decision=HookDecision.BLOCK,
                reason="hook_error_fail_closed",
                detail=f"{where} raised {type(exc).__name__}",
            )
        return HookVerdict(
            hook=hook.name,
            phase=hook.phase,
            decision=HookDecision.ALLOW,
            reason="hook_error_fail_open_recorded",
            detail=f"{where} raised {type(exc).__name__}",
        )

    def _record(self, context: ActionContext, verdict: HookVerdict) -> None:
        record = HookAuditRecord(
            timestamp=self._clock(),
            action=context.action,
            kind=context.kind,
            actor=context.actor,
            verdict=verdict,
        )
        with self._lock:
            self._records.append(record)
        if self._audit_sink is not None:
            try:
                self._audit_sink(record)
            except Exception:  # noqa: BLE001 - sink não libera nem apaga
                pass


# ---------------------------------------------------------------------------
# Convenções embutidas (menor primeiro, só onde há enforcement real)
# ---------------------------------------------------------------------------

# Padrões de alta confiança: formato de credencial conhecido. Valem
# para qualquer kind, inclusive tool_call.
_SECRET_FORMAT_PATTERNS: Tuple[Tuple[str, "re.Pattern[str]"], ...] = (
    ("private_key_block", re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----")),
    ("github_token", re.compile(r"\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}\b")),
    ("github_fine_grained_token", re.compile(r"\bgithub_pat_[A-Za-z0-9_]{20,}\b")),
    ("openai_style_key", re.compile(r"\bsk-[A-Za-z0-9_-]{20,}\b")),
    ("aws_access_key", re.compile(r"\bAKIA[0-9A-Z]{16}\b")),
    ("bearer_credential", re.compile(r"(?i)\bbearer\s+[A-Za-z0-9._~+/=-]{16,}")),
    ("jwt", re.compile(r"\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b")),
)

# Padrões estritos: atribuição de segredo com valor e CPF. Valem onde
# o payload vira registro (log/commit/ledger) — em tool_call um campo
# chamado "token" pode ser referência legítima e o manifest já exige
# credential_refs em vez de valor (contracts.py).
_SECRET_STRICT_PATTERNS: Tuple[Tuple[str, "re.Pattern[str]"], ...] = (
    (
        "secret_assignment",
        re.compile(
            r"(?i)\b(senha|password|passwd|token|api[_-]?key|secret|"
            r"chave[_-]?de[_-]?api)\b\s*[:=]\s*\S{4,}"
        ),
    ),
    ("cpf", re.compile(r"\b\d{3}\.?\d{3}\.?\d{3}-?\d{2}\b")),
)


def _iter_strings(value: Any) -> Sequence[str]:
    found: list[str] = []
    if isinstance(value, str):
        found.append(value)
    elif isinstance(value, Mapping):
        for key, item in value.items():
            if isinstance(key, str):
                found.append(key)
            found.extend(_iter_strings(item))
    elif isinstance(value, (list, tuple, set, frozenset)):
        for item in value:
            found.extend(_iter_strings(item))
    return found


def find_secret_class(context: ActionContext) -> Optional[str]:
    """Classe do primeiro segredo achado no payload, nunca o valor."""
    texts = list(_iter_strings(context.arguments))
    if context.payload_text:
        texts.append(context.payload_text)
    patterns = list(_SECRET_FORMAT_PATTERNS)
    if context.kind in _STRICT_SECRET_KINDS:
        patterns.extend(_SECRET_STRICT_PATTERNS)
    for text in texts:
        for label, pattern in patterns:
            if pattern.search(text):
                return label
    return None


def _allow(hook: str, phase: HookPhase, reason: str = "ok") -> HookVerdict:
    return HookVerdict(hook, phase, HookDecision.ALLOW, reason)


def _block(
    hook: str, phase: HookPhase, reason: str, detail: str = ""
) -> HookVerdict:
    return HookVerdict(hook, phase, HookDecision.BLOCK, reason, detail)


def _no_secret_in_payload(
    context: ActionContext, _outcome: Mapping[str, Any]
) -> HookVerdict:
    found = find_secret_class(context)
    if found is not None:
        return _block(
            "no_secret_in_payload",
            HookPhase.PRE,
            "secret_in_payload",
            f"payload destinado a {context.kind} contém {found}; "
            "valor omitido do registro",
        )
    return _allow("no_secret_in_payload", HookPhase.PRE)


def _merge_requires_green_ci_and_review(
    context: ActionContext, _outcome: Mapping[str, Any]
) -> HookVerdict:
    missing = []
    if not context.ci_green:
        missing.append("ci_green")
    if not context.review_recorded:
        missing.append("review_recorded")
    if missing:
        return _block(
            "merge_requires_green_ci_and_review",
            HookPhase.PRE,
            "merge_evidence_missing",
            "merge exige CI verde e revisão registrada; faltando: "
            + ", ".join(missing),
        )
    return _allow("merge_requires_green_ci_and_review", HookPhase.PRE)


def _route_close_requires_proven_alternative(
    context: ActionContext, _outcome: Mapping[str, Any]
) -> HookVerdict:
    if not context.alternative_proven:
        return _block(
            "route_close_requires_proven_alternative",
            HookPhase.PRE,
            "alternative_not_proven",
            "nunca fechar rota antes de alternativa provada funcionando",
        )
    return _allow("route_close_requires_proven_alternative", HookPhase.PRE)


def _do_not_interrupt_media_in_use(
    context: ActionContext, _outcome: Mapping[str, Any]
) -> HookVerdict:
    if context.media_in_use and context.disruptive and not context.confirmed:
        return _block(
            "do_not_interrupt_media_in_use",
            HookPhase.PRE,
            "media_in_use",
            "vídeo/desenho em uso: ação disruptiva só com ordem "
            "explícita dele (confirmed)",
        )
    return _allow("do_not_interrupt_media_in_use", HookPhase.PRE)


def _risky_action_always_confirms(
    context: ActionContext, _outcome: Mapping[str, Any]
) -> HookVerdict:
    if context.is_risky and not context.confirmed:
        return HookVerdict(
            hook="risky_action_always_confirms",
            phase=HookPhase.PRE,
            decision=HookDecision.CONFIRM,
            reason="risky_action_confirmation_required",
            detail=f"risco {context.risk} confirma sempre, "
            "confiança/escopo não substituem confirmação",
        )
    return _allow("risky_action_always_confirms", HookPhase.PRE)


def _device_optimization_requires_regression(
    context: ActionContext, outcome: Mapping[str, Any]
) -> HookVerdict:
    evidence = [
        ref
        for ref in context.regression_evidence
        if isinstance(ref, str) and ref.strip()
    ]
    outcome_evidence = outcome.get("regression_evidence") or ()
    if isinstance(outcome_evidence, (list, tuple)):
        evidence.extend(
            ref
            for ref in outcome_evidence
            if isinstance(ref, str) and ref.strip()
        )
    if not evidence:
        return _block(
            "device_optimization_requires_regression",
            HookPhase.POST,
            "regression_evidence_missing",
            "otimização em aparelho só conclui com regressão executada "
            "e evidência registrada",
        )
    return _allow("device_optimization_requires_regression", HookPhase.POST)


def default_guarantee_hooks(
    *,
    audit_sink: Optional[Callable[[HookAuditRecord], None]] = None,
) -> HookRegistry:
    """Registro com as convenções permanentes embutidas.

    Quem chama decide o roteamento: o dispatcher usa ``tool_call``;
    merge/fechar-rota/aparelho/ledger são ações que o host propõe ao
    registro antes de executar pelos seus próprios caminhos.
    """
    return HookRegistry(
        [
            GuaranteeHook(
                name="no_secret_in_payload",
                phase=HookPhase.PRE,
                convention="sem segredo em log/commit/ledger",
                check=_no_secret_in_payload,
            ),
            GuaranteeHook(
                name="merge_requires_green_ci_and_review",
                phase=HookPhase.PRE,
                convention="merge só com CI verde e revisão registrada",
                check=_merge_requires_green_ci_and_review,
                trigger=lambda ctx: ctx.kind == KIND_MERGE,
            ),
            GuaranteeHook(
                name="route_close_requires_proven_alternative",
                phase=HookPhase.PRE,
                convention="nunca fechar rota antes de alternativa provada",
                check=_route_close_requires_proven_alternative,
                trigger=lambda ctx: ctx.kind == KIND_ROUTE_CLOSE,
            ),
            GuaranteeHook(
                name="do_not_interrupt_media_in_use",
                phase=HookPhase.PRE,
                convention="sem interromper vídeo/desenho em uso",
                check=_do_not_interrupt_media_in_use,
                trigger=lambda ctx: ctx.disruptive,
            ),
            GuaranteeHook(
                name="risky_action_always_confirms",
                phase=HookPhase.PRE,
                convention="ação de risco confirma sempre",
                check=_risky_action_always_confirms,
                trigger=lambda ctx: ctx.is_risky,
            ),
            GuaranteeHook(
                name="device_optimization_requires_regression",
                phase=HookPhase.POST,
                convention="regressão obrigatória após otimização em aparelho",
                check=_device_optimization_requires_regression,
                trigger=lambda ctx: ctx.kind == KIND_DEVICE_OPTIMIZATION,
            ),
        ],
        audit_sink=audit_sink,
    )


@dataclass(frozen=True)
class ConventionCoverage:
    """Cobertura honesta de cada convenção nesta fatia."""

    convention: str
    hook: str
    status: str  # "enforced" | "registered_without_enforcement"
    enforcement_point: str
    caveat: str = ""


#: O que está de fato imposto, onde, e o que depende do chamador.
#: Nenhuma convenção desta fatia ficou só registrada: todas têm ponto
#: de enforcement no registro. O limite honesto é a alimentação do
#: contexto: o hook decide sobre fatos que o host provou; sensor que
#: prova ``media_in_use``/``ci_green``/etc. é integração do chamador
#: (dispatcher já alimenta tool_call; aparelho/merge alimentam nos
#: seus fluxos), não algo que este módulo finge observar sozinho.
CONVENTION_COVERAGE: Tuple[ConventionCoverage, ...] = (
    ConventionCoverage(
        convention="sem segredo em log/commit/ledger",
        hook="no_secret_in_payload",
        status="enforced",
        enforcement_point="pre-ação sobre arguments+payload_text; "
        "ToolDispatcher quando o registro é anexado",
        caveat="varredura por padrão de formato/atribuição; segredo "
        "ofuscado fora dos padrões não é detectado — defesa em "
        "profundidade, não substitui credential_refs nem revisão",
    ),
    ConventionCoverage(
        convention="merge só com CI verde e revisão registrada",
        hook="merge_requires_green_ci_and_review",
        status="enforced",
        enforcement_point="pre-ação kind=merge no registro; gate duro "
        "continua sendo a branch protection do GitHub",
        caveat="o hook impede o agente de propor merge sem evidência; "
        "quem impõe no servidor é a proteção da main",
    ),
    ConventionCoverage(
        convention="nunca fechar rota antes de alternativa provada",
        hook="route_close_requires_proven_alternative",
        status="enforced",
        enforcement_point="pre-ação kind=route_close no registro",
        caveat="alternative_proven é fato que o host prova com teste "
        "da alternativa; o hook recusa a ausência da prova",
    ),
    ConventionCoverage(
        convention="regressão obrigatória após otimização em aparelho",
        hook="device_optimization_requires_regression",
        status="enforced",
        enforcement_point="pós-ação kind=device_optimization: sem "
        "evidência de regressão, conclusão é bloqueada",
        caveat="bloqueia declarar concluído, não desfaz a otimização; "
        "rollback continua sendo do fluxo do aparelho",
    ),
    ConventionCoverage(
        convention="sem interromper vídeo/desenho em uso",
        hook="do_not_interrupt_media_in_use",
        status="enforced",
        enforcement_point="pre-ação disruptiva com media_in_use no "
        "registro; só ordem explícita (confirmed) passa",
        caveat="media_in_use/disruptive são observação do host "
        "(launcher/projetor); sem essa alimentação o hook não dispara",
    ),
    ConventionCoverage(
        convention="ação de risco confirma sempre",
        hook="risky_action_always_confirms",
        status="enforced",
        enforcement_point="pre-ação de risco no registro (confirm); "
        "approval/digest existentes continuam exigidos depois",
        caveat="confirm é decisão para o chamador pedir confirmação "
        "real; não substitui VerifiedToolApproval/DigestApproval",
    ),
)
