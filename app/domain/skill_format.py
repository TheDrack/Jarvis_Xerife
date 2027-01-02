# -*- coding: utf-8 -*-
"""Formato único portátil de skill/método cristalizado (fila C, fatia 3).

Inspirado no frontmatter padronizado (nome/descrição/metadados no
topo, como nas skills do repositório e no ECC), mas ferramenta
própria leve: nenhuma dependência, nenhum catálogo importado. A
unidade que viaja entre projetor, celular e desktop é um documento
JSON canônico versionado (`jarvis.skill`, formato 1) com o mesmo
contrato nas três superfícies; o frontmatter é só a vista humana
gerada dele, nunca uma segunda fonte de verdade.

O que viaja: identidade (nome, descrição, versão, id derivado),
intenção parametrizada (template com `{parametro}` + parâmetros
tipados), escopo/confiança *declarados* na origem, risco e
confirmação derivada, pré/pós-condição, passos com alvo estável,
executor por plataforma e origem. O que NUNCA viaja: segredo, dado
pessoal, histórico, contadores como evidência local e confiança
alta herdada.

Regras que não negociam:
- Validação fail-closed: versão desconhecida, campo extra (em
  qualquer nível), tipo errado, chave duplicada, digest divergente
  ou segredo/dado pessoal embutido recusam o documento inteiro.
  Nada é sanitizado em silêncio nem ignorado "por compatibilidade".
- Importar não herda confiança nem escopo: o método nasce em
  escopo de aparelho, contadores zerados e confiança recalculada
  pela origem declarada — e `user_confirmed` de fora só vale se ele
  confirmar de novo no aparelho de destino. Global se reconquista
  com evidência local (fatia 1), nunca vem no pacote.
- Risco continua pedindo confirmação a cada execução, em qualquer
  plataforma; importar método de risco sem confirmação local o
  deixa inativo, igual à cristalização original.
- Executor é declarado por plataforma e importar para plataforma
  sem executor declarado é recusado: espelhar é o mesmo contrato,
  não fingir que passo de projetor roda no desktop.
"""

from __future__ import annotations

import hashlib
import json
import math
import re
from dataclasses import dataclass, field, replace
from typing import Any, Mapping, Optional, Sequence

from app.domain.action_crystallization import (
    CONFIRMATION_RISKS,
    INITIAL_CONFIDENCE,
    METHOD_SCOPES,
    ORIGIN_KINDS,
    RISK_LEVELS,
    TARGET_KINDS,
    CrystallizedMethod,
    ExecutionResult,
    MethodStep,
    _reject_secrets,
    crystallize,
    execute_method,
    normalize_intent,
)

FORMAT_NAME = "jarvis.skill"
FORMAT_VERSION = 1
MAX_DOCUMENT_BYTES = 64 * 1024
MAX_STEPS = 64
MAX_PARAMETERS = 16

PLATFORMS = ("projector", "phone", "desktop")
# Executor de passos por superfície: quem sabe executar o passo e
# conferir condição naquele aparelho. Conjunto fechado de propósito —
# executor desconhecido no documento é recusado, não tentado.
PLATFORM_EXECUTORS = {
    "projector": frozenset({"launcher", "remote"}),
    "phone": frozenset({"remote", "termux"}),
    "desktop": frozenset({"pilot", "desktop"}),
}
DEFAULT_EXECUTORS = {"projector": "launcher", "phone": "remote", "desktop": "pilot"}

PARAMETER_TYPES = frozenset({"text", "number", "app", "url"})
_PARAM_NAME = re.compile(r"^[a-z][a-z0-9_]{0,31}$")
_PLACEHOLDER = re.compile(r"\{([a-z][a-z0-9_]*)\}")

# Além dos padrões da cristalização (senha/token/CPF/login), o pacote
# que cruza aparelho não carrega contato nem credencial disfarçada.
_EXTRA_SECRET_PATTERNS = (
    re.compile(r"[\w.+-]+@[\w-]+\.[\w.]+"),  # e-mail
    re.compile(r"(?<!\d)(?:\+?55[\s-]?)?\(?\d{2}\)?[\s-]?9\d{4}[\s-]?\d{4}(?!\d)"),  # celular BR
    re.compile(r"(?i)\bbearer\s+\S+"),
    re.compile(r"(?i)://[^/\s:@]+:[^/\s:@]+@"),  # URL com credencial
    re.compile(r"(?i)[?&](token|api[_-]?key|secret|password|senha)="),
    re.compile(r"\b[A-Za-z0-9_-]{40,}\b"),  # token opaco longo
)


def _scan_clean(value: Any, where: str) -> None:
    _reject_secrets(value, where)
    if isinstance(value, str):
        for pattern in _EXTRA_SECRET_PATTERNS:
            if pattern.search(value):
                raise ValueError(f"segredo/dado pessoal não viaja no pacote: {where}")
    elif isinstance(value, Mapping):
        for key, item in value.items():
            _scan_clean(key, where)
            _scan_clean(item, where)
    elif isinstance(value, (list, tuple)):
        for item in value:
            _scan_clean(item, where)


@dataclass(frozen=True)
class IntentParameter:
    """Parâmetro tipado da intenção; valor entra na execução, não no pacote."""

    name: str
    type: str = "text"
    required: bool = True
    description: str = ""

    def __post_init__(self) -> None:
        if not _PARAM_NAME.match(self.name):
            raise ValueError(f"nome de parâmetro inválido: {self.name}")
        if self.type not in PARAMETER_TYPES:
            raise ValueError(f"tipo de parâmetro desconhecido: {self.type}")
        _scan_clean(self.description, "descrição do parâmetro")


@dataclass(frozen=True)
class PortableSkill:
    """Unidade portátil validada; construir direto passa pelas mesmas regras."""

    name: str
    description: str
    version: int
    intent_template: str  # normalizado, com {parametro} onde varia
    parameters: tuple[IntentParameter, ...]
    steps: tuple[MethodStep, ...]
    postcondition: str
    precondition: str = ""
    risk: str = "reversible"
    declared_scope: str = "device"
    declared_confidence: float = 0.0
    declared_successes: int = 0
    declared_failures: int = 0
    executors: Mapping[str, str] = field(default_factory=dict)
    origin_kind: str = "brain_trajectory"
    source_platform: str = "projector"
    origin_detail: str = ""

    def __post_init__(self) -> None:
        for label, text, limit in (
            ("nome", self.name, 80),
            ("descrição", self.description, 280),
            ("pré-condição", self.precondition, 280),
            ("pós-condição", self.postcondition, 280),
            ("origem", self.origin_detail, 280),
        ):
            if not isinstance(text, str) or len(text) > limit or "\n" in text:
                raise ValueError(f"{label} inválido no pacote")
            _scan_clean(text, label)
        if not self.name.strip() or not self.description.strip():
            raise ValueError("pacote exige nome e descrição (frontmatter)")
        if not self.postcondition.strip():
            raise ValueError("pacote exige pós-condição")
        if isinstance(self.version, bool) or not isinstance(self.version, int) or self.version < 1:
            raise ValueError("versão do método inválida")
        if self.risk not in RISK_LEVELS:
            raise ValueError(f"risk desconhecido: {self.risk}")
        if self.declared_scope not in METHOD_SCOPES:
            raise ValueError(f"declared_scope desconhecido: {self.declared_scope}")
        if (
            isinstance(self.declared_confidence, bool)
            or not isinstance(self.declared_confidence, (int, float))
            or not math.isfinite(float(self.declared_confidence))
            or not 0.0 <= float(self.declared_confidence) < 1.0
        ):
            raise ValueError("confiança declarada fora de [0, 1)")
        for counter in (self.declared_successes, self.declared_failures):
            if isinstance(counter, bool) or not isinstance(counter, int) or counter < 0:
                raise ValueError("contador declarado inválido")
        if self.origin_kind not in ORIGIN_KINDS:
            raise ValueError(f"origin_kind desconhecido: {self.origin_kind}")
        if self.source_platform not in PLATFORMS:
            raise ValueError(f"source_platform desconhecida: {self.source_platform}")
        if not self.steps or len(self.steps) > MAX_STEPS:
            raise ValueError("pacote exige de 1 a 64 passos")
        if len(self.parameters) > MAX_PARAMETERS:
            raise ValueError("parâmetros demais no pacote")
        if not isinstance(self.intent_template, str):
            raise ValueError("intent_template deve ser texto")
        if any(not isinstance(p, IntentParameter) for p in self.parameters):
            raise ValueError("parameters devem ser IntentParameter")
        if any(not isinstance(step, MethodStep) for step in self.steps):
            raise ValueError("steps devem ser MethodStep")
        names = [p.name for p in self.parameters]
        if len(set(names)) != len(names):
            raise ValueError("parâmetro duplicado no pacote")
        # Template normalizado: tirar os placeholders e normalizar tem
        # que devolver o próprio template sem chaves.
        placeholders = _PLACEHOLDER.findall(self.intent_template)
        bare = _PLACEHOLDER.sub(lambda m: m.group(1), self.intent_template)
        if normalize_intent(bare) != bare or "{" in bare or "}" in bare:
            raise ValueError("intent_template deve vir normalizado")
        undeclared = set(placeholders) - set(names)
        if undeclared:
            raise ValueError(f"placeholder sem parâmetro declarado: {sorted(undeclared)}")
        # Placeholder em passo/condição também só usa parâmetro declarado:
        # valor não declarado não entra na execução por porta lateral.
        used = set(placeholders)
        for step in self.steps:
            _scan_clean(step.action, "ação do passo")
            _scan_clean(step.target, "alvo do passo")
            _scan_clean(step.params, "params do passo")
            _scan_clean(step.verify, "verificação do passo")
            used.update(_PLACEHOLDER.findall(step.target))
            used.update(_PLACEHOLDER.findall(step.verify))
            for value in step.params.values():
                if isinstance(value, str):
                    used.update(_PLACEHOLDER.findall(value))
                elif not isinstance(value, (int, float, bool)) or (
                    isinstance(value, float) and not math.isfinite(value)
                ):
                    raise ValueError("param de passo só aceita escalar JSON")
        used.update(_PLACEHOLDER.findall(self.precondition))
        used.update(_PLACEHOLDER.findall(self.postcondition))
        if used - set(names):
            raise ValueError(
                f"placeholder sem parâmetro declarado: {sorted(used - set(names))}"
            )
        if not self.executors:
            raise ValueError("pacote exige executor de ao menos uma plataforma")
        for platform, executor in self.executors.items():
            if not isinstance(platform, str) or not isinstance(executor, str):
                raise ValueError("executors devem mapear texto para texto")
            if platform not in PLATFORM_EXECUTORS:
                raise ValueError(f"plataforma desconhecida: {platform}")
            if executor not in PLATFORM_EXECUTORS[platform]:
                raise ValueError(f"executor {executor} não existe em {platform}")

    @property
    def requires_confirmation(self) -> bool:
        return self.risk in CONFIRMATION_RISKS

    @property
    def skill_id(self) -> str:
        steps = json.dumps(
            [
                [s.action, s.target_kind, s.target, dict(s.params), s.verify]
                for s in self.steps
            ],
            sort_keys=True, ensure_ascii=False,
        )
        raw = f"{self.name}:{self.intent_template}:v{self.version}:{steps}"
        return hashlib.sha256(raw.encode()).hexdigest()[:16]

    @property
    def intent_pattern(self) -> str:
        """Padrão normalizado da linhagem (placeholder vira o nome)."""
        return _PLACEHOLDER.sub(lambda m: m.group(1), self.intent_template)


# --- Serialização canônica -------------------------------------------

def _payload(skill: PortableSkill) -> dict[str, Any]:
    return {
        "format": FORMAT_NAME,
        "format_version": FORMAT_VERSION,
        "identity": {
            "name": skill.name,
            "description": skill.description,
            "version": skill.version,
            "skill_id": skill.skill_id,
        },
        "intent": {
            "template": skill.intent_template,
            "parameters": [
                {
                    "name": p.name,
                    "type": p.type,
                    "required": p.required,
                    "description": p.description,
                }
                for p in skill.parameters
            ],
        },
        "trust": {
            "declared_scope": skill.declared_scope,
            "declared_confidence": float(skill.declared_confidence),
            "declared_successes": skill.declared_successes,
            "declared_failures": skill.declared_failures,
        },
        "risk": {"level": skill.risk, "requires_confirmation": skill.requires_confirmation},
        "conditions": {
            "precondition": skill.precondition,
            "postcondition": skill.postcondition,
        },
        "steps": [
            {
                "action": s.action,
                "target_kind": s.target_kind,
                "target": s.target,
                "params": dict(s.params),
                "verify": s.verify,
            }
            for s in skill.steps
        ],
        "executors": dict(sorted(skill.executors.items())),
        "origin": {
            "origin_kind": skill.origin_kind,
            "source_platform": skill.source_platform,
            "detail": skill.origin_detail,
        },
    }


def _canonical(payload: Mapping[str, Any]) -> str:
    return json.dumps(
        payload, sort_keys=True, separators=(",", ":"), ensure_ascii=False,
        allow_nan=False,
    )


def _digest(payload: Mapping[str, Any]) -> str:
    return hashlib.sha256(_canonical(payload).encode()).hexdigest()


def dumps(skill: PortableSkill) -> str:
    """Documento canônico com digest de integridade sobre o payload."""
    payload = _payload(skill)
    document = dict(payload)
    document["integrity"] = {"algorithm": "sha256", "digest": _digest(payload)}
    text = _canonical(document)
    if len(text.encode()) > MAX_DOCUMENT_BYTES:
        raise ValueError("pacote grande demais para viajar")
    return text


def _exact_keys(value: Any, expected: set[str], where: str) -> Mapping[str, Any]:
    if not isinstance(value, Mapping):
        raise ValueError(f"{where} deve ser objeto")
    keys = set(value.keys())
    if keys != expected:
        extra = sorted(keys - expected)
        missing = sorted(expected - keys)
        raise ValueError(f"{where}: campo extra {extra} / faltando {missing}")
    return value


def _no_duplicates(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"chave duplicada no documento: {key}")
        result[key] = value
    return result


def loads(text: str) -> PortableSkill:
    """Deserializa fail-closed: qualquer desvio recusa o pacote inteiro."""
    if not isinstance(text, str) or len(text.encode()) > MAX_DOCUMENT_BYTES:
        raise ValueError("documento inválido ou grande demais")
    try:
        document = json.loads(
            text,
            object_pairs_hook=_no_duplicates,
            parse_constant=lambda c: (_ for _ in ()).throw(
                ValueError(f"constante não JSON: {c}")
            ),
        )
    except (json.JSONDecodeError, ValueError) as exc:
        raise ValueError(f"documento recusado: {exc}") from exc
    _exact_keys(
        document,
        {"format", "format_version", "identity", "intent", "trust", "risk",
         "conditions", "steps", "executors", "origin", "integrity"},
        "documento",
    )
    if document["format"] != FORMAT_NAME:
        raise ValueError(f"formato desconhecido: {document['format']!r}")
    version = document["format_version"]
    if isinstance(version, bool) or version != FORMAT_VERSION:
        # Versão desconhecida não se interpreta "no melhor esforço":
        # campo novo pode mudar o significado de risco/confiança.
        raise ValueError(f"format_version desconhecida: {version!r}")
    integrity = _exact_keys(document["integrity"], {"algorithm", "digest"}, "integrity")
    identity = _exact_keys(
        document["identity"], {"name", "description", "version", "skill_id"}, "identity"
    )
    intent = _exact_keys(document["intent"], {"template", "parameters"}, "intent")
    trust = _exact_keys(
        document["trust"],
        {"declared_scope", "declared_confidence", "declared_successes",
         "declared_failures"},
        "trust",
    )
    risk = _exact_keys(document["risk"], {"level", "requires_confirmation"}, "risk")
    conditions = _exact_keys(
        document["conditions"], {"precondition", "postcondition"}, "conditions"
    )
    origin = _exact_keys(
        document["origin"], {"origin_kind", "source_platform", "detail"}, "origin"
    )
    if not isinstance(intent["parameters"], list) or not isinstance(document["steps"], list):
        raise ValueError("parameters/steps devem ser listas")
    if not isinstance(document["executors"], Mapping):
        raise ValueError("executors deve ser objeto")
    for raw in intent["parameters"]:
        _exact_keys(raw, {"name", "type", "required", "description"}, "parameter")
    for raw in document["steps"]:
        _exact_keys(
            raw, {"action", "target_kind", "target", "params", "verify"}, "step"
        )
    # Estrutura primeiro, digest depois: campo extra é recusado pelo
    # que ele é, mesmo num pacote cujo digest nem foi refeito.
    payload = {k: v for k, v in document.items() if k != "integrity"}
    if integrity["algorithm"] != "sha256" or integrity["digest"] != _digest(payload):
        raise ValueError("digest divergente: pacote adulterado ou corrompido")

    parameters = []
    for raw in intent["parameters"]:
        item = _exact_keys(
            raw, {"name", "type", "required", "description"}, "parameter"
        )
        if not isinstance(item["required"], bool):
            raise ValueError("required deve ser booleano")
        parameters.append(
            IntentParameter(
                name=item["name"], type=item["type"],
                required=item["required"], description=item["description"],
            )
        )
    steps = []
    for raw in document["steps"]:
        item = _exact_keys(
            raw, {"action", "target_kind", "target", "params", "verify"}, "step"
        )
        if item["target_kind"] not in TARGET_KINDS:
            raise ValueError(f"target_kind desconhecido: {item['target_kind']}")
        if not isinstance(item["params"], Mapping):
            raise ValueError("params do passo deve ser objeto")
        steps.append(
            MethodStep(
                action=item["action"], target_kind=item["target_kind"],
                target=item["target"], params=dict(item["params"]),
                verify=item["verify"],
            )
        )
    skill = PortableSkill(
        name=identity["name"],
        description=identity["description"],
        version=identity["version"],
        intent_template=intent["template"],
        parameters=tuple(parameters),
        steps=tuple(steps),
        precondition=conditions["precondition"],
        postcondition=conditions["postcondition"],
        risk=risk["level"],
        declared_scope=trust["declared_scope"],
        declared_confidence=trust["declared_confidence"],
        declared_successes=trust["declared_successes"],
        declared_failures=trust["declared_failures"],
        executors=dict(document["executors"]),
        origin_kind=origin["origin_kind"],
        source_platform=origin["source_platform"],
        origin_detail=origin["detail"],
    )
    if identity["skill_id"] != skill.skill_id:
        raise ValueError("skill_id não corresponde à identidade declarada")
    if risk["requires_confirmation"] is not skill.requires_confirmation:
        # Confirmação é derivada do risco; documento que declara o
        # contrário está tentando desligar o gate dele.
        raise ValueError("requires_confirmation divergente do risco")
    return skill


def render_frontmatter(skill: PortableSkill) -> str:
    """Vista humana estilo frontmatter, gerada do pacote validado.

    Serve para catálogo/leitura nas três superfícies; quem executa
    lê o documento canônico, nunca este texto.
    """
    lines = [
        "---",
        f"name: {json.dumps(skill.name, ensure_ascii=False)}",
        f"description: {json.dumps(skill.description, ensure_ascii=False)}",
        f"format: {FORMAT_NAME} v{FORMAT_VERSION}",
        f"skill_id: {skill.skill_id}",
        f"version: {skill.version}",
        f"intent: {json.dumps(skill.intent_template, ensure_ascii=False)}",
        f"platforms: {', '.join(sorted(skill.executors))}",
        f"risk: {skill.risk}",
        f"requires_confirmation: {str(skill.requires_confirmation).lower()}",
        "---",
    ]
    return "\n".join(lines) + "\n"


# --- Exportar / importar entre superfícies ----------------------------

def export_method(
    method: CrystallizedMethod,
    *,
    description: str,
    precondition: str = "",
    parameters: Sequence[IntentParameter] = (),
    intent_template: Optional[str] = None,
    executors: Optional[Mapping[str, str]] = None,
) -> PortableSkill:
    """Método local vira pacote; quarentena/inativo não viaja."""
    if method.quarantined:
        raise ValueError("método em quarentena não exporta; reparar ou liberar antes")
    if not method.active:
        raise ValueError("método inativo não exporta")
    source = method.platform if method.platform in PLATFORMS else None
    if source is None:
        raise ValueError("método sem plataforma de origem concreta não exporta")
    template = intent_template or method.intent_pattern
    skill = PortableSkill(
        name=method.name,
        description=description,
        version=method.version,
        intent_template=template,
        parameters=tuple(parameters),
        steps=method.steps,
        precondition=precondition,
        postcondition=method.postcondition,
        risk=method.risk,
        declared_scope=method.scope,
        declared_confidence=float(method.confidence),
        declared_successes=method.successes,
        declared_failures=method.failures,
        executors=dict(executors) if executors else dict(DEFAULT_EXECUTORS),
        origin_kind=method.origin_kind,
        source_platform=source,
        origin_detail=method.origin,
    )
    if skill.intent_pattern != method.intent_pattern:
        raise ValueError("intent_template não corresponde ao padrão do método")
    return skill


@dataclass(frozen=True)
class ImportedSkill:
    """Resultado da importação: pacote, método local recém-nascido e executor."""

    skill: PortableSkill
    method: CrystallizedMethod
    platform: str
    executor: str


def import_skill(
    document: str | PortableSkill,
    *,
    target_platform: str,
    confirmed_by_user: bool = False,
) -> ImportedSkill:
    """Pacote vira método local sem herdar escopo nem confiança de fora.

    Confiança recalculada pela origem declarada; `user_confirmed`
    vindo de outro aparelho é só uma alegação — só vale com
    confirmação nova dele aqui, senão nasce como trajetória comum.
    Contadores e histórico não viajam: evidência é local.
    """
    skill = loads(document) if isinstance(document, str) else document
    if target_platform not in PLATFORM_EXECUTORS:
        raise ValueError(f"plataforma desconhecida: {target_platform}")
    executor = skill.executors.get(target_platform)
    if executor is None:
        raise ValueError(f"pacote sem executor declarado para {target_platform}")
    if skill.origin_kind == "user_confirmed" and not confirmed_by_user:
        effective_origin = "brain_trajectory"
    elif confirmed_by_user and skill.origin_kind == "user_confirmed":
        effective_origin = "user_confirmed"
    else:
        effective_origin = skill.origin_kind
    method = crystallize(
        name=skill.name,
        request_text=skill.intent_pattern,
        platform=target_platform,
        steps=skill.steps,
        postcondition=skill.postcondition,
        risk=skill.risk,
        origin=(
            f"importado de {skill.source_platform}; "
            f"origem declarada {skill.origin_kind}"
        ),
        confirmed_by_user=confirmed_by_user,
        origin_kind=effective_origin,
    )
    method = replace(method, version=skill.version)
    # crystallize já nasce device/contadores zerados/confiança inicial
    # da origem efetiva; nada do declarado (global, 0.99, sucessos)
    # atravessa. A asserção abaixo é o contrato, não enfeite.
    assert method.scope == "device" and method.successes == 0
    assert float(method.confidence) == INITIAL_CONFIDENCE[effective_origin]
    return ImportedSkill(
        skill=skill, method=method, platform=target_platform, executor=executor
    )


# --- Casamento parametrizado e execução importada ---------------------

def match_intent(
    skill: PortableSkill, request_text: str
) -> Optional[dict[str, str]]:
    """Casa pedido com o template e extrai parâmetros, ou None."""
    normalized = normalize_intent(request_text)
    pattern_parts: list[str] = []
    names: list[str] = []
    position = 0
    for match in _PLACEHOLDER.finditer(skill.intent_template):
        pattern_parts.append(re.escape(skill.intent_template[position:match.start()]))
        names.append(match.group(1))
        pattern_parts.append(r"(.+?)")
        position = match.end()
    pattern_parts.append(re.escape(skill.intent_template[position:]))
    found = re.fullmatch("".join(pattern_parts), normalized)
    if not found:
        return None
    values = dict(zip(names, (g.strip() for g in found.groups())))
    if any(not value for value in values.values()):
        return None
    return values


def _validate_value(parameter: IntentParameter, value: Any) -> str:
    if parameter.type == "number":
        if isinstance(value, bool) or not isinstance(value, (int, float)):
            # Texto numérico vindo do casamento também vale.
            try:
                value = float(str(value).replace(",", "."))
            except (TypeError, ValueError):
                raise ValueError(f"parâmetro {parameter.name} exige número") from None
        if not math.isfinite(float(value)):
            raise ValueError(f"parâmetro {parameter.name} exige número finito")
        return str(value)
    text = str(value).strip()
    if not text or len(text) > 280:
        raise ValueError(f"parâmetro {parameter.name} inválido")
    _scan_clean(text, f"valor do parâmetro {parameter.name}")
    if parameter.type == "url" and not re.match(r"https?://[^\s]+$", text):
        raise ValueError(f"parâmetro {parameter.name} exige URL http(s)")
    if parameter.type == "app" and not re.match(r"^[A-Za-z0-9_. -]+$", text):
        raise ValueError(f"parâmetro {parameter.name} exige nome/pacote de app")
    return text


def _substitute(text: str, values: Mapping[str, str]) -> str:
    return _PLACEHOLDER.sub(lambda m: values[m.group(1)], text)


def execute_imported(
    imported: ImportedSkill,
    *,
    values: Mapping[str, Any],
    run_step: Any,
    check_condition: Any,
    confirmed: bool = False,
) -> ExecutionResult:
    """Executa o método importado com parâmetros validados e pré-condição.

    Pré-condição falsa não é falha do método (o ambiente não está
    pronto): não executa, não mexe em confiança nem contador.
    """
    skill = imported.skill
    if not imported.method.active:
        # Método de risco importado sem confirmação local nasce
        # inativo; confirmar uma execução não o ativa por tabela —
        # ativar é reimportar/ativar com a confirmação dele.
        return ExecutionResult(
            "needs_confirmation",
            imported.method,
            "método importado inativo; ativação exige confirmação dele",
        )
    declared = {p.name: p for p in skill.parameters}
    extra = set(values) - set(declared)
    if extra:
        raise ValueError(f"valor para parâmetro não declarado: {sorted(extra)}")
    resolved: dict[str, str] = {}
    for parameter in skill.parameters:
        if parameter.name in values:
            resolved[parameter.name] = _validate_value(
                parameter, values[parameter.name]
            )
        elif parameter.required:
            raise ValueError(f"parâmetro obrigatório ausente: {parameter.name}")
        else:
            resolved[parameter.name] = ""
    if skill.precondition and not check_condition(
        _substitute(skill.precondition, resolved)
    ):
        return ExecutionResult(
            "precondition_failed",
            imported.method,
            "pré-condição não atendida; método não executou",
        )
    steps = tuple(
        replace(
            step,
            target=_substitute(step.target, resolved),
            verify=_substitute(step.verify, resolved),
            params={
                key: (_substitute(value, resolved) if isinstance(value, str) else value)
                for key, value in step.params.items()
            },
        )
        for step in imported.method.steps
    )
    method = replace(
        imported.method,
        steps=steps,
        postcondition=_substitute(skill.postcondition, resolved),
    )
    return execute_method(
        method,
        run_step=run_step,
        check_condition=check_condition,
        confirmed=confirmed,
    )
