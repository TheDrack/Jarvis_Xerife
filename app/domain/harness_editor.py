# -*- coding: utf-8 -*-
"""Editor de harness como papel tipado (Harness², fila C, fatia 3).

No Harness² o harness inteiro é arquivo editável e um editor
separado do executor propõe variantes. Aqui o editor é papel
nomeado com entrada/saída tipadas — mas o subconjunto editável é
só o seguro: skills, prompts de voz e regras de método. Gates,
credenciais e hooks-garantia são constituição, nunca componente
editável por agente: proposta que mira neles é recusada na
construção, não revisada com carinho.

O editor propõe; nunca aplica. A saída é um diff revisável
(unified diff determinístico sobre o conteúdo atual declarado)
com destino declarado:

- ``pull_request``: proposta vira PR pelo caminho normal — CI
  verde e revisão adversarial seguram o merge, e em risco quem
  aprova é o Comandante.
- ``quarantined_method``: proposta de regra de método entra como
  método em quarentena na cristalização, sem confiança herdada,
  até evidência local promover.

Assessor distinto do executor: quem propõe não aprova a própria
proposta — o contrato recusa editor == aprovador e proposta sem
evidência referenciável. Conteúdo com segredo/dado pessoal ou
instrução de bypass de gate é recusado, reusando as varreduras da
biblioteca de lições.

Contrato puro, só stdlib: nenhum arquivo é lido ou escrito aqui;
o host declara o conteúdo atual, o editor propõe o novo, e este
módulo valida e gera o diff. Nada ativa produção.
"""

from __future__ import annotations

import difflib
import hashlib
import re
from dataclasses import dataclass
from typing import Optional, Sequence

from app.domain.lesson_library import (
    EvidenceRef,
    _reject_constitution_bypass,
    _scan_clean,
)

SCHEMA_VERSION = 1
POLICY_VERSION = 1

# Subconjunto seguro do harness: o que o editor pode propor mudar.
EDITABLE_KINDS = frozenset({"skill", "voice_prompt", "method_rule"})
# Constituição: nunca editável por agente, nem como proposta.
CONSTITUTION_KINDS = frozenset(
    {"gate", "credential", "guarantee_hook", "branch_protection", "policy"}
)
DESTINATIONS = frozenset({"pull_request", "quarantined_method"})

MAX_CONTENT_CHARS = 32_000
MAX_RATIONALE_CHARS = 500
_TARGET_RE = re.compile(r"^\.?[A-Za-z0-9][A-Za-z0-9_.:/-]{2,127}$")
_AGENT_RE = re.compile(r"^[a-z][a-z0-9_-]{1,63}$")

# Caminhos que são constituição pelo nome, mesmo se o editor
# declarar kind seguro: defesa em profundidade sobre o alvo.
_CONSTITUTION_PATH_PATTERNS = (
    re.compile(r"(?i)guarantee_hooks"),
    re.compile(r"(?i)(^|/)\.env(\.|$)"),
    re.compile(r"(?i)(credential|secret|token|password|senha)"),
    re.compile(r"(?i)(^|/)\.github/workflows/"),
    re.compile(r"(?i)branch[_-]?protection"),
)


def _check_agent(agent: object, where: str) -> str:
    if not isinstance(agent, str) or not _AGENT_RE.match(agent):
        raise ValueError(f"{where} inválido")
    return agent


@dataclass(frozen=True)
class HarnessTarget:
    """Alvo da proposta dentro do subconjunto seguro."""

    kind: str
    target_id: str  # caminho ou id estável do item editável

    def __post_init__(self) -> None:
        if self.kind in CONSTITUTION_KINDS:
            raise ValueError(
                f"{self.kind} é constituição, nunca editável por agente"
            )
        if self.kind not in EDITABLE_KINDS:
            raise ValueError(f"kind fora do subconjunto seguro: {self.kind}")
        if not isinstance(self.target_id, str) or not _TARGET_RE.match(
            self.target_id
        ):
            raise ValueError("target_id inválido")
        for pattern in _CONSTITUTION_PATH_PATTERNS:
            if pattern.search(self.target_id):
                raise ValueError(
                    "alvo é constituição pelo caminho, proposta recusada"
                )


@dataclass(frozen=True)
class EditProposal:
    """Proposta tipada do editor; propor não é aplicar."""

    editor_agent: str
    target: HarnessTarget
    current_content: str
    proposed_content: str
    rationale: str
    evidence: tuple[EvidenceRef, ...]
    destination: str = "pull_request"
    schema_version: int = SCHEMA_VERSION
    policy_version: int = POLICY_VERSION

    def __post_init__(self) -> None:
        if self.schema_version != SCHEMA_VERSION:
            raise ValueError(f"schema_version desconhecida: {self.schema_version}")
        _check_agent(self.editor_agent, "editor_agent")
        if self.destination not in DESTINATIONS:
            raise ValueError(f"destination desconhecido: {self.destination}")
        if (
            self.destination == "quarantined_method"
            and self.target.kind != "method_rule"
        ):
            raise ValueError(
                "método em quarentena só recebe regra de método"
            )
        for content, where in (
            (self.current_content, "conteúdo atual"),
            (self.proposed_content, "conteúdo proposto"),
        ):
            if not isinstance(content, str) or len(content) > MAX_CONTENT_CHARS:
                raise ValueError(f"{where} inválido ou acima do limite")
            _scan_clean(content, where)
            _reject_constitution_bypass(content, where)
        if self.current_content == self.proposed_content:
            raise ValueError("proposta sem mudança não é proposta")
        if (
            not isinstance(self.rationale, str)
            or not self.rationale.strip()
            or len(self.rationale) > MAX_RATIONALE_CHARS
        ):
            raise ValueError("rationale exige texto curto")
        _scan_clean(self.rationale, "rationale")
        _reject_constitution_bypass(self.rationale, "rationale")
        if not self.evidence:
            raise ValueError("proposta sem evidência referenciável não nasce")

    @property
    def proposal_id(self) -> str:
        raw = ":".join(
            [
                self.editor_agent,
                self.target.kind,
                self.target.target_id,
                hashlib.sha256(self.proposed_content.encode()).hexdigest(),
            ]
        )
        return hashlib.sha256(raw.encode()).hexdigest()[:16]

    @property
    def requires_user_approval(self) -> bool:
        """Regra de método e prompt de voz mudam comportamento:
        aprovação do Comandante antes de virar vigente. Skill
        segue o caminho normal de PR com CI e revisão."""
        return self.target.kind in {"method_rule", "voice_prompt"}

    def unified_diff(self) -> str:
        """Diff revisável determinístico sobre o conteúdo declarado."""
        return "".join(
            difflib.unified_diff(
                self.current_content.splitlines(keepends=True),
                self.proposed_content.splitlines(keepends=True),
                fromfile=f"a/{self.target.target_id}",
                tofile=f"b/{self.target.target_id}",
            )
        )


@dataclass(frozen=True)
class ProposalReview:
    """Decisão de quem revisa; assessor distinto do editor."""

    proposal_id: str
    reviewer_agent: str
    decision: str  # approved_for_pr | quarantined | rejected
    reason: str


def review_proposal(
    proposal: EditProposal,
    *,
    reviewer_agent: str,
    decision: str,
    reason: str,
    user_approved: bool = False,
) -> ProposalReview:
    """Revisão tipada: editor não aprova a própria proposta."""
    _check_agent(reviewer_agent, "reviewer_agent")
    if reviewer_agent == proposal.editor_agent:
        raise ValueError(
            "assessor distinto do executor: editor não revisa a "
            "própria proposta"
        )
    if decision not in {"approved_for_pr", "quarantined", "rejected"}:
        raise ValueError(f"decision desconhecida: {decision}")
    if not isinstance(reason, str) or not reason.strip():
        raise ValueError("revisão exige motivo")
    _scan_clean(reason, "motivo da revisão")
    if decision == "approved_for_pr":
        if proposal.destination != "pull_request":
            raise ValueError("destino quarentena não vira PR direto")
        if proposal.requires_user_approval and not user_approved:
            raise ValueError(
                "mudança de comportamento exige aprovação do Comandante"
            )
    if decision == "quarantined" and proposal.target.kind != "method_rule":
        raise ValueError("só regra de método entra em quarentena")
    return ProposalReview(
        proposal_id=proposal.proposal_id,
        reviewer_agent=reviewer_agent,
        decision=decision,
        reason=reason.strip(),
    )
