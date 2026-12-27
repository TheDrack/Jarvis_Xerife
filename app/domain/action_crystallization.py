# -*- coding: utf-8 -*-
"""Cristalização de ação: primeira vez raciocina, depois vira método.

Princípio do Comandante (26/12/2026): emancipação da ação. Quando ele
pede algo novo, o agente raciocina e executa observando; mas tem
obrigação de sair dessa execução com um método automatizado gravado.
Na próxima vez que o mesmo pedido chegar, o método executa de forma
determinística, sem rodar raciocínio de IA. O modelo só volta se o
método falhar — aí repara o método, gera nova versão e registra o
porquê.

Este módulo é o contrato puro: método cristalizado, executor
determinístico com pós-condição, cristalizador de trajetória, reparo
versionado e, desde a fila C fatia 1 (27/12/2026), confiança e
promoção de escopo. Não conhece aparelho, rede nem modelo: quem
executa passo e confere condição é injetado pelo chamador (Remote,
Launcher, desktop, Pilot). Persistência é dado (Supabase/aparelho),
nunca commit automático; aqui só o desenho e as regras. Sem DDL:
confiança, escopo, quarentena e histórico são campos do método que a
persistência existente já guarda como dado versionado.

Regras que não negociam:
- Método com risco ou irreversível só ativa com confirmação dele, e
  continua pedindo confirmação a cada execução cristalizada.
  Confiança alta e escopo global NUNCA substituem essa confirmação:
  confiança mede "o método costuma funcionar", não autoriza risco.
- Nunca cristalizar segredo, login ou dado pessoal embutido em passo
  ou parâmetro: a trajetória é recusada, não sanitizada em silêncio.
- Falha de pós-condição não repete chute: escala para reparo.
- Versões antigas ficam auditáveis; rollback de método é voltar a
  versão ativa, sem apagar histórico.
- Promoção aparelho -> global exige evidência contada (sucessos
  verificados por pós-condição), nunca só o número de confiança.
- Método que falha repetido entra em quarentena sem apagar
  histórico; sair dela é reparo (nova versão) ou liberação explícita
  dele, nunca passagem de tempo nem confiança sozinha.
"""

from __future__ import annotations

import hashlib
import re
import unicodedata
from dataclasses import dataclass, field, replace
from typing import Any, Callable, Mapping, Optional, Sequence

SCHEMA_VERSION = 1

# Alvos estáveis primeiro: coordenada crua só com verificação, nunca
# como única identidade do passo.
TARGET_KINDS = frozenset(
    {"app", "package", "intent", "ui_label", "ui_id", "url", "key", "coordinate_verified"}
)
RISK_LEVELS = frozenset({"safe", "reversible", "risky", "irreversible"})
CONFIRMATION_RISKS = frozenset({"risky", "irreversible"})

# --- Confiança e promoção (fila C, fatia 1) -------------------------
# Política versionada: mudar um número aqui é mudar a política, e o
# método carrega a versão sob a qual sua confiança foi calculada.
# Justificativa dos valores (v1):
# - brain_trajectory 0.50: uma trajetória observada com sucesso prova
#   que funcionou uma vez naquele aparelho/tela; generalização ainda
#   é hipótese, então nasce no meio da escala, sem crédito extra.
# - manual 0.60: método desenhado de propósito (passos escolhidos,
#   não improvisados) merece um pouco mais que trajetória bruta, mas
#   nunca executou de verdade: sem evidência, fica abaixo de quem já
#   foi confirmado por ele.
# - user_confirmed 0.75: ele viu e confirmou o método; é a origem
#   mais forte, mas confirmação de desenho não é evidência de
#   repetição, então nasce abaixo do limiar de promoção (0.80).
# - Sucesso verificado fecha 25% da distância até 1: sobe rápido no
#   começo, desacelera e nunca chega a 1.0 (certeza não existe).
# - Falha multiplica por 0.70: queda mais rápida que a subida porque
#   uma falha observada refuta mais do que um sucesso confirma —
#   a tela mudou, o alvo sumiu, a premissa quebrou.
# - Promoção a global: confiança >= 0.80 E >= 5 sucessos verificados
#   E zero falhas consecutivas. O piso de sucessos existe para um
#   método nascido confirmado (0.75 -> 0.81 num sucesso) não virar
#   global com uma única repetição: escopo global espalha o método
#   para aparelhos onde ele nunca rodou.
# - Rebaixamento global -> aparelho: confiança < 0.65 após falha.
#   Histerese deliberada (promove a 0.80, rebaixa a 0.65) para o
#   escopo não oscilar a cada execução na fronteira.
# - Quarentena: 3 falhas consecutivas. Uma falha pode ser ruído
#   (rede, tela ocupada); três seguidas é método quebrado, e
#   continuar executando é repetir chute contra o aparelho dele.
CONFIDENCE_POLICY_VERSION = 1
ORIGIN_KINDS = frozenset({"brain_trajectory", "user_confirmed", "manual"})
INITIAL_CONFIDENCE = {
    "brain_trajectory": 0.50,
    "manual": 0.60,
    "user_confirmed": 0.75,
}
METHOD_SCOPES = frozenset({"device", "global"})
SUCCESS_GAIN = 0.25
FAILURE_FACTOR = 0.70
PROMOTION_CONFIDENCE = 0.80
PROMOTION_MIN_SUCCESSES = 5
DEMOTION_CONFIDENCE = 0.65
QUARANTINE_CONSECUTIVE_FAILURES = 3

_SECRET_PATTERNS = (
    re.compile(r"(?i)\b(senha|password|token|api[_-]?key|secret|otp|codigo de verificacao)\b"),
    re.compile(r"\b\d{3}\.?\d{3}\.?\d{3}-?\d{2}\b"),  # CPF formatado ou não
    re.compile(r"(?i)\b(login|entrar com|sign in)\b.*\b(conta|account)\b"),
)


def normalize_intent(text: str) -> str:
    """Normalização de casamento: caixa, acento e pontuação de borda."""
    if not isinstance(text, str):
        raise ValueError("intent must be a string")
    decomposed = unicodedata.normalize("NFKD", text)
    plain = "".join(c for c in decomposed if not unicodedata.combining(c))
    plain = re.sub(r"[^a-z0-9 ]+", " ", plain.lower())
    return re.sub(r"\s+", " ", plain).strip()


def _reject_secrets(value: Any, where: str) -> None:
    if isinstance(value, str):
        for pattern in _SECRET_PATTERNS:
            if pattern.search(value):
                raise ValueError(f"segredo/login/dado pessoal não cristaliza: {where}")
    elif isinstance(value, Mapping):
        for key, item in value.items():
            _reject_secrets(key, where)
            _reject_secrets(item, where)
    elif isinstance(value, (list, tuple)):
        for item in value:
            _reject_secrets(item, where)


@dataclass(frozen=True)
class MethodStep:
    """Passo determinístico com alvo estável e verificação própria."""

    action: str
    target_kind: str
    target: str
    params: Mapping[str, Any] = field(default_factory=dict)
    verify: str = ""  # pós-condição do passo, em linguagem de condição

    def __post_init__(self) -> None:
        if not self.action.strip() or not self.target.strip():
            raise ValueError("passo exige ação e alvo")
        if self.target_kind not in TARGET_KINDS:
            raise ValueError(f"target_kind desconhecido: {self.target_kind}")
        if self.target_kind == "coordinate_verified" and not self.verify.strip():
            raise ValueError("coordenada só cristaliza com verificação")
        _reject_secrets(self.params, "params do passo")
        _reject_secrets(self.target, "alvo do passo")


@dataclass(frozen=True)
class ConfidenceEvent:
    """Um fato do ciclo de confiança; histórico é append-only.

    Nada aqui é apagado por promoção, rebaixamento, quarentena,
    liberação ou reparo: o evento novo entra no fim da tupla e os
    anteriores continuam auditáveis na persistência do método.
    """

    kind: str  # born | success | failure | promoted | demoted |
    #            quarantined | released | repaired
    confidence_before: float
    confidence_after: float
    successes: int
    failures: int
    scope: str
    detail: str = ""
    policy_version: int = CONFIDENCE_POLICY_VERSION


@dataclass(frozen=True)
class CrystallizedMethod:
    """Método automático aprendido de uma trajetória bem-sucedida."""

    name: str
    intent_pattern: str  # intenção normalizada que casa o pedido
    platform: str  # projector | phone | desktop | any
    steps: tuple[MethodStep, ...]
    postcondition: str
    risk: str = "reversible"
    version: int = 1
    active: bool = True
    origin: str = ""  # trajetória que o gerou, sem dado pessoal
    successes: int = 0
    failures: int = 0
    last_repair_reason: str = ""
    schema_version: int = SCHEMA_VERSION
    # Confiança/promoção (aditivo; registros antigos sem estes campos
    # nascem de novo pela origem declarada, nunca com confiança alta
    # presumida).
    origin_kind: str = "brain_trajectory"
    confidence: Optional[float] = None  # None = inicial da origem
    scope: str = "device"  # device | global
    consecutive_failures: int = 0
    quarantined: bool = False
    quarantine_reason: str = ""
    confidence_policy_version: int = CONFIDENCE_POLICY_VERSION
    history: tuple[ConfidenceEvent, ...] = ()

    def __post_init__(self) -> None:
        if not self.name.strip() or not self.intent_pattern.strip():
            raise ValueError("método exige nome e intenção")
        if self.intent_pattern != normalize_intent(self.intent_pattern):
            raise ValueError("intent_pattern deve vir normalizado")
        if not self.steps:
            raise ValueError("método sem passos não cristaliza")
        if not self.postcondition.strip():
            raise ValueError("método exige pós-condição")
        if self.risk not in RISK_LEVELS:
            raise ValueError(f"risk desconhecido: {self.risk}")
        if self.version < 1 or self.successes < 0 or self.failures < 0:
            raise ValueError("versão/contadores inválidos")
        if self.origin_kind not in ORIGIN_KINDS:
            raise ValueError(f"origin_kind desconhecido: {self.origin_kind}")
        if self.scope not in METHOD_SCOPES:
            raise ValueError(f"scope desconhecido: {self.scope}")
        if self.consecutive_failures < 0:
            raise ValueError("consecutive_failures inválido")
        if self.confidence is None:
            object.__setattr__(
                self, "confidence", INITIAL_CONFIDENCE[self.origin_kind]
            )
        elif not 0.0 <= self.confidence < 1.0:
            # 1.0 é certeza, e certeza não existe neste contrato:
            # sucesso verificado aproxima de 1 sem nunca chegar.
            raise ValueError("confiança fora de [0, 1)")
        if self.scope == "global" and self.successes < PROMOTION_MIN_SUCCESSES:
            # Global sem evidência contada não existe, nem por
            # construção direta/reidratação forjada: promoção é o
            # único caminho e ela exige os sucessos.
            raise ValueError("escopo global exige sucessos verificados mínimos")
        _reject_secrets(self.origin, "origem do método")
        _reject_secrets(self.quarantine_reason, "motivo de quarentena")
        _reject_secrets(self.last_repair_reason, "motivo de reparo")
        for event in self.history:
            _reject_secrets(event.detail, "detalhe do histórico")

    @property
    def requires_confirmation(self) -> bool:
        # Confiança e escopo não entram nesta conta, de propósito:
        # método de risco confirma sempre, mesmo global a 0.99.
        return self.risk in CONFIRMATION_RISKS

    @property
    def method_id(self) -> str:
        raw = f"{self.platform}:{self.intent_pattern}:v{self.version}"
        return hashlib.sha256(raw.encode()).hexdigest()[:16]

    def applies_to_platform(self, platform: str) -> bool:
        # Global vale para qualquer aparelho; a plataforma de origem
        # continua registrada em `platform` para auditoria.
        if self.scope == "global":
            return True
        return self.platform in ("any", platform)

    def matches(self, request_text: str, platform: str) -> bool:
        if not self.active or self.quarantined:
            return False
        if not self.applies_to_platform(platform):
            return False
        return normalize_intent(request_text) == self.intent_pattern


@dataclass(frozen=True)
class ExecutionResult:
    # executed | needs_confirmation | postcondition_failed |
    # step_failed | no_method | quarantined
    status: str
    method: Optional[CrystallizedMethod] = None
    detail: str = ""
    model_called: bool = False  # executor determinístico nunca chama modelo


StepRunner = Callable[[MethodStep], bool]
ConditionChecker = Callable[[str], bool]


def _with_event(
    method: CrystallizedMethod,
    kind: str,
    before: float,
    detail: str = "",
    **changes: Any,
) -> CrystallizedMethod:
    """Aplica a mudança e anexa o evento; histórico nunca encolhe."""
    updated = replace(method, **changes)
    event = ConfidenceEvent(
        kind=kind,
        confidence_before=before,
        confidence_after=float(updated.confidence),
        successes=updated.successes,
        failures=updated.failures,
        scope=updated.scope,
        detail=detail,
        policy_version=updated.confidence_policy_version,
    )
    return replace(updated, history=updated.history + (event,))


def promotion_eligible(method: CrystallizedMethod) -> bool:
    """Evidência mínima completa; confiança sozinha não promove."""
    return (
        method.scope == "device"
        and not method.quarantined
        and float(method.confidence) >= PROMOTION_CONFIDENCE
        and method.successes >= PROMOTION_MIN_SUCCESSES
        and method.consecutive_failures == 0
    )


def record_success(method: CrystallizedMethod) -> CrystallizedMethod:
    """Sucesso verificado por pós-condição: confiança sobe, pode promover.

    Só deve ser chamado com pós-condição conferida — é o que
    `execute_method` faz. Sucesso sem verificação não é evidência.
    Método em quarentena não acumula evidência: ele não executou.
    """
    if method.quarantined:
        raise ValueError("método em quarentena não registra sucesso")
    before = float(method.confidence)
    after = before + (1.0 - before) * SUCCESS_GAIN
    updated = _with_event(
        method,
        "success",
        before,
        detail="pós-condição verificada",
        confidence=after,
        successes=method.successes + 1,
        consecutive_failures=0,
    )
    if promotion_eligible(updated):
        updated = _with_event(
            updated,
            "promoted",
            float(updated.confidence),
            detail=(
                f"escopo aparelho -> global: confiança "
                f"{float(updated.confidence):.3f} >= {PROMOTION_CONFIDENCE} "
                f"com {updated.successes} sucessos verificados"
            ),
            scope="global",
        )
    return updated


def record_failure(
    method: CrystallizedMethod, detail: str = ""
) -> CrystallizedMethod:
    """Falha: confiança cai, global rebaixa e repetição quarentena."""
    if method.quarantined:
        raise ValueError("método em quarentena não registra falha nova")
    before = float(method.confidence)
    after = before * FAILURE_FACTOR
    consecutive = method.consecutive_failures + 1
    updated = _with_event(
        method,
        "failure",
        before,
        detail=detail or "falha de execução/pós-condição",
        confidence=after,
        failures=method.failures + 1,
        consecutive_failures=consecutive,
    )
    if updated.scope == "global" and float(updated.confidence) < DEMOTION_CONFIDENCE:
        updated = _with_event(
            updated,
            "demoted",
            float(updated.confidence),
            detail=(
                f"escopo global -> aparelho: confiança "
                f"{float(updated.confidence):.3f} < {DEMOTION_CONFIDENCE} "
                f"após falha"
            ),
            scope="device",
        )
    if consecutive >= QUARANTINE_CONSECUTIVE_FAILURES and not updated.quarantined:
        reason = (
            f"{consecutive} falhas consecutivas; método em quarentena "
            f"até reparo ou liberação dele"
        )
        updated = _with_event(
            updated,
            "quarantined",
            float(updated.confidence),
            detail=reason,
            quarantined=True,
            quarantine_reason=reason,
        )
    return updated


def release_from_quarantine(
    method: CrystallizedMethod,
    *,
    confirmed_by_user: bool,
    reason: str,
) -> CrystallizedMethod:
    """Saída manual de quarentena: só ele, com motivo, sem apagar nada.

    A confiança NÃO é restaurada e o contador consecutivo fica a uma
    falha de re-quarentenar: liberar é dar uma chance vigiada, não
    fingir que o método voltou a ser confiável. A outra saída é
    `repair`, que gera versão nova em escopo de aparelho.
    """
    if not method.quarantined:
        raise ValueError("método não está em quarentena")
    if not confirmed_by_user:
        raise ValueError("liberar quarentena exige confirmação dele")
    if not reason.strip():
        raise ValueError("liberação exige o porquê registrado")
    return _with_event(
        method,
        "released",
        float(method.confidence),
        detail=reason.strip(),
        quarantined=False,
        quarantine_reason="",
        consecutive_failures=QUARANTINE_CONSECUTIVE_FAILURES - 1,
    )


def execute_method(
    method: CrystallizedMethod,
    *,
    run_step: StepRunner,
    check_condition: ConditionChecker,
    confirmed: bool = False,
) -> ExecutionResult:
    """Executa sem modelo; pós-condição decide sucesso ou reparo."""
    if method.quarantined:
        # Nem pede confirmação: método em quarentena não executa,
        # escala para reparo/liberação. Contadores não mudam — não
        # houve execução, não há evidência nova.
        return ExecutionResult(
            "quarantined",
            method,
            "método em quarentena por falhas repetidas; reparar ou liberar",
        )
    if method.requires_confirmation and not confirmed:
        # Confiança/escopo não dispensam: risco confirma sempre.
        # Sem execução, sem mudança de confiança.
        return ExecutionResult("needs_confirmation", method, "risco exige confirmação dele")
    for index, step in enumerate(method.steps):
        if not run_step(step):
            detail = f"passo {index + 1} ({step.action}) falhou; escalar para reparo"
            return ExecutionResult(
                "step_failed", record_failure(method, detail), detail
            )
        if step.verify and not check_condition(step.verify):
            detail = (
                f"verificação do passo {index + 1} não confirmou; "
                f"escalar para reparo"
            )
            return ExecutionResult(
                "postcondition_failed", record_failure(method, detail), detail
            )
    if not check_condition(method.postcondition):
        detail = "pós-condição final não confirmou; não repetir chute, reparar"
        return ExecutionResult(
            "postcondition_failed", record_failure(method, detail), detail
        )
    return ExecutionResult(
        "executed",
        record_success(method),
        "método automático, sem chamada de modelo",
    )


def crystallize(
    *,
    name: str,
    request_text: str,
    platform: str,
    steps: Sequence[MethodStep],
    postcondition: str,
    risk: str = "reversible",
    origin: str = "",
    confirmed_by_user: bool = False,
    origin_kind: Optional[str] = None,
) -> CrystallizedMethod:
    """Trajetória bem-sucedida vira método; risco só ativa confirmado.

    Nascimento: escopo sempre de aparelho (global se conquista com
    evidência, nunca nasce), confiança inicial pela origem declarada.
    `origin_kind="user_confirmed"` exige a confirmação de verdade —
    declarar a origem forte sem ele ter confirmado é recusado.
    """
    if origin_kind is None:
        origin_kind = "user_confirmed" if confirmed_by_user else "brain_trajectory"
    if origin_kind == "user_confirmed" and not confirmed_by_user:
        raise ValueError("origem user_confirmed exige confirmação dele")
    method = CrystallizedMethod(
        name=name,
        intent_pattern=normalize_intent(request_text),
        platform=platform,
        steps=tuple(steps),
        postcondition=postcondition,
        risk=risk,
        origin=origin,
        active=(risk not in CONFIRMATION_RISKS) or confirmed_by_user,
        origin_kind=origin_kind,
        scope="device",
    )
    return _with_event(
        method,
        "born",
        float(method.confidence),
        detail=f"origem {origin_kind}; escopo de aparelho",
    )


def repair(
    method: CrystallizedMethod,
    *,
    new_steps: Sequence[MethodStep],
    reason: str,
    new_postcondition: Optional[str] = None,
) -> CrystallizedMethod:
    """Reparo gera nova versão auditável; a antiga não é apagada.

    A versão reparada NÃO herda a confiança nem o escopo da antiga:
    passos novos são hipótese nova, então nasce na confiança inicial
    da origem, em escopo de aparelho e fora de quarentena — mas o
    histórico inteiro (incluindo a quarentena) vai junto. Contadores
    zeram porque contam a versão, não a linhagem; a linhagem está no
    histórico.
    """
    if not reason.strip():
        raise ValueError("reparo exige o porquê registrado")
    repaired = replace(
        method,
        steps=tuple(new_steps),
        postcondition=new_postcondition or method.postcondition,
        version=method.version + 1,
        successes=0,
        failures=0,
        consecutive_failures=0,
        confidence=INITIAL_CONFIDENCE[method.origin_kind],
        scope="device",
        quarantined=False,
        quarantine_reason="",
        last_repair_reason=reason.strip(),
    )
    return _with_event(
        repaired,
        "repaired",
        float(method.confidence),
        detail=reason.strip(),
    )


class MethodRegistry:
    """Registro em memória do contrato; persistência é fatia seguinte.

    Guarda todas as versões; a ativa é a maior versão ativa por
    (platform, intent). Rollback reativa versão anterior sem apagar.
    Método em quarentena não casa pedido, mas continua listado nas
    versões com histórico — quarentena esconde da execução, não da
    auditoria.
    """

    def __init__(self) -> None:
        self._versions: list[CrystallizedMethod] = []

    def add(self, method: CrystallizedMethod) -> None:
        self._versions.append(method)

    def record(self, method: CrystallizedMethod) -> None:
        """Grava o estado pós-execução da mesma versão, sem duplicar.

        Identidade é (intent, platform de origem, version): promoção
        muda escopo, não identidade. Versão desconhecida entra como
        nova; histórico viaja dentro do próprio método.
        """
        for index, existing in enumerate(self._versions):
            if (
                existing.intent_pattern == method.intent_pattern
                and existing.platform == method.platform
                and existing.version == method.version
            ):
                self._versions[index] = method
                return
        self._versions.append(method)

    def find(self, request_text: str, platform: str) -> Optional[CrystallizedMethod]:
        candidates = [m for m in self._versions if m.matches(request_text, platform)]
        if not candidates:
            return None
        return max(candidates, key=lambda m: m.version)

    def versions(self, intent_pattern: str, platform: str) -> tuple[CrystallizedMethod, ...]:
        return tuple(
            m
            for m in self._versions
            if m.intent_pattern == intent_pattern and m.applies_to_platform(platform)
        )

    def rollback(self, intent_pattern: str, platform: str, to_version: int) -> CrystallizedMethod:
        target = None
        updated: list[CrystallizedMethod] = []
        for method in self._versions:
            if method.intent_pattern == intent_pattern and method.applies_to_platform(platform):
                # Rollback não libera quarentena nem restaura
                # confiança: voltar versão é escolha de qual método
                # vale, não perdão das falhas dele.
                method = replace(method, active=(method.version == to_version))
                if method.version == to_version:
                    target = method
            updated.append(method)
        if target is None:
            raise ValueError(f"versão {to_version} não existe para rollback")
        self._versions = updated
        return target
