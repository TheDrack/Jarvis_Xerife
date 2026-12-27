# -*- coding: utf-8 -*-
"""Cristalização de ação: primeira vez raciocina, depois vira método.

Princípio do Comandante (26/12/2026): emancipação da ação. Quando ele
pede algo novo, o agente raciocina e executa observando; mas tem
obrigação de sair dessa execução com um método automatizado gravado.
Na próxima vez que o mesmo pedido chegar, o método executa de forma
determinística, sem rodar raciocínio de IA. O modelo só volta se o
método falhar — aí repara o método, gera nova versão e registra o
porquê.

Este módulo é o contrato puro (fatia 1): método cristalizado,
executor determinístico com pós-condição, cristalizador de trajetória
e reparo versionado. Não conhece aparelho, rede nem modelo: quem
executa passo e confere condição é injetado pelo chamador (Remote,
Launcher, desktop, Pilot). Persistência é dado (Supabase/aparelho),
nunca commit automático; aqui só o desenho e as regras.

Regras que não negociam:
- Método com risco ou irreversível só ativa com confirmação dele, e
  continua pedindo confirmação a cada execução cristalizada.
- Nunca cristalizar segredo, login ou dado pessoal embutido em passo
  ou parâmetro: a trajetória é recusada, não sanitizada em silêncio.
- Falha de pós-condição não repete chute: escala para reparo.
- Versões antigas ficam auditáveis; rollback de método é voltar a
  versão ativa, sem apagar histórico.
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
        _reject_secrets(self.origin, "origem do método")

    @property
    def requires_confirmation(self) -> bool:
        return self.risk in CONFIRMATION_RISKS

    @property
    def method_id(self) -> str:
        raw = f"{self.platform}:{self.intent_pattern}:v{self.version}"
        return hashlib.sha256(raw.encode()).hexdigest()[:16]

    def matches(self, request_text: str, platform: str) -> bool:
        if not self.active:
            return False
        if self.platform not in ("any", platform):
            return False
        return normalize_intent(request_text) == self.intent_pattern


@dataclass(frozen=True)
class ExecutionResult:
    status: str  # executed | needs_confirmation | postcondition_failed | step_failed | no_method
    method: Optional[CrystallizedMethod] = None
    detail: str = ""
    model_called: bool = False  # executor determinístico nunca chama modelo


StepRunner = Callable[[MethodStep], bool]
ConditionChecker = Callable[[str], bool]


def execute_method(
    method: CrystallizedMethod,
    *,
    run_step: StepRunner,
    check_condition: ConditionChecker,
    confirmed: bool = False,
) -> ExecutionResult:
    """Executa sem modelo; pós-condição decide sucesso ou reparo."""
    if method.requires_confirmation and not confirmed:
        return ExecutionResult("needs_confirmation", method, "risco exige confirmação dele")
    for index, step in enumerate(method.steps):
        if not run_step(step):
            return ExecutionResult(
                "step_failed",
                replace(method, failures=method.failures + 1),
                f"passo {index + 1} ({step.action}) falhou; escalar para reparo",
            )
        if step.verify and not check_condition(step.verify):
            return ExecutionResult(
                "postcondition_failed",
                replace(method, failures=method.failures + 1),
                f"verificação do passo {index + 1} não confirmou; escalar para reparo",
            )
    if not check_condition(method.postcondition):
        return ExecutionResult(
            "postcondition_failed",
            replace(method, failures=method.failures + 1),
            "pós-condição final não confirmou; não repetir chute, reparar",
        )
    return ExecutionResult(
        "executed",
        replace(method, successes=method.successes + 1),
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
) -> CrystallizedMethod:
    """Trajetória bem-sucedida vira método; risco só ativa confirmado."""
    method = CrystallizedMethod(
        name=name,
        intent_pattern=normalize_intent(request_text),
        platform=platform,
        steps=tuple(steps),
        postcondition=postcondition,
        risk=risk,
        origin=origin,
        active=(risk not in CONFIRMATION_RISKS) or confirmed_by_user,
    )
    return method


def repair(
    method: CrystallizedMethod,
    *,
    new_steps: Sequence[MethodStep],
    reason: str,
    new_postcondition: Optional[str] = None,
) -> CrystallizedMethod:
    """Reparo gera nova versão auditável; a antiga não é apagada."""
    if not reason.strip():
        raise ValueError("reparo exige o porquê registrado")
    return replace(
        method,
        steps=tuple(new_steps),
        postcondition=new_postcondition or method.postcondition,
        version=method.version + 1,
        successes=0,
        failures=0,
        last_repair_reason=reason.strip(),
    )


class MethodRegistry:
    """Registro em memória do contrato; persistência é fatia seguinte.

    Guarda todas as versões; a ativa é a maior versão ativa por
    (platform, intent). Rollback reativa versão anterior sem apagar.
    """

    def __init__(self) -> None:
        self._versions: list[CrystallizedMethod] = []

    def add(self, method: CrystallizedMethod) -> None:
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
            if m.intent_pattern == intent_pattern and m.platform in ("any", platform)
        )

    def rollback(self, intent_pattern: str, platform: str, to_version: int) -> CrystallizedMethod:
        target = None
        updated: list[CrystallizedMethod] = []
        for method in self._versions:
            if method.intent_pattern == intent_pattern and method.platform in ("any", platform):
                method = replace(method, active=(method.version == to_version))
                if method.version == to_version:
                    target = method
            updated.append(method)
        if target is None:
            raise ValueError(f"versão {to_version} não existe para rollback")
        self._versions = updated
        return target
