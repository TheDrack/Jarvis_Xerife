# -*- coding: utf-8 -*-
"""Controles determinísticos fora do modelo (inspirado no NVIDIA NOCA).

Funções puras, sem I/O: o modelo propõe, este código decide. Implementa de
forma leve três dos cinco controles do NOCA que faltavam como primitiva
reutilizável no Jarvis:

1. Ação ligada à observação (anti-TOCTOU): uma ação planejada sobre uma
   observação só é válida se a observação atual for a mesma (id + hash).
2. Aprovação ligada à chamada exata: aprovação vale para o hash canônico
   de (ferramenta, argumentos); qualquer mudança invalida.
3. Reconciliação em vez de re-execução: resultado desconhecido (timeout
   após possível efeito) nunca autoriza retry cego; exige reconciliar.
4. Conclusão por evidência: tarefa só fecha com evidência verificável
   registrada, não com a palavra do modelo.
"""

from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass
from enum import Enum
from typing import Any, Mapping, Optional, Sequence


def canonical_hash(payload: Mapping[str, Any]) -> str:
    """SHA-256 do JSON canônico (chaves ordenadas, sem espaços)."""
    raw = json.dumps(payload, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


@dataclass(frozen=True)
class ObservationRef:
    """Identidade de uma observação (frame, status, snapshot)."""

    observation_id: str
    content_hash: str

    @classmethod
    def of(cls, observation_id: str, content: Mapping[str, Any]) -> "ObservationRef":
        return cls(observation_id=observation_id, content_hash=canonical_hash(content))


def observation_still_valid(planned: ObservationRef, current: ObservationRef) -> bool:
    """Anti-TOCTOU: a ação só vale sobre a observação exata que a gerou."""
    return planned.observation_id == current.observation_id and (
        planned.content_hash == current.content_hash
    )


@dataclass(frozen=True)
class CallApproval:
    """Aprovação humana ligada à chamada exata (ferramenta + argumentos)."""

    tool: str
    call_hash: str
    approved_by: str

    @classmethod
    def for_call(cls, tool: str, arguments: Mapping[str, Any], approved_by: str) -> "CallApproval":
        return cls(
            tool=tool,
            call_hash=canonical_hash({"tool": tool, "arguments": dict(arguments)}),
            approved_by=approved_by,
        )

    def covers(self, tool: str, arguments: Mapping[str, Any]) -> bool:
        return self.tool == tool and self.call_hash == canonical_hash(
            {"tool": tool, "arguments": dict(arguments)}
        )


class Outcome(Enum):
    SUCCEEDED = "succeeded"
    FAILED_NO_EFFECT = "failed_no_effect"  # falha provada antes de qualquer efeito
    UNKNOWN = "unknown"  # timeout/queda após possível efeito


class NextStep(Enum):
    DONE = "done"
    RETRY = "retry"
    RECONCILE = "reconcile"  # consultar estado/idempotency antes de qualquer retry


def decide_next_step(outcome: Outcome, *, idempotency_key: Optional[str]) -> NextStep:
    """Reconciliação em vez de re-execução.

    - Sucesso: terminou.
    - Falha sem efeito provada: retry é seguro.
    - Desconhecido: nunca retry cego. Com chave de idempotência, reconcilia
      consultando a chave; sem chave, reconcilia consultando o estado alvo.
    """
    if outcome is Outcome.SUCCEEDED:
        return NextStep.DONE
    if outcome is Outcome.FAILED_NO_EFFECT:
        return NextStep.RETRY
    return NextStep.RECONCILE


@dataclass(frozen=True)
class CompletionClaim:
    """Conclusão só com evidência: referências verificáveis obrigatórias."""

    summary: str
    evidence_refs: Sequence[str]

    def is_proven(self) -> bool:
        refs = [r for r in self.evidence_refs if isinstance(r, str) and r.strip()]
        return bool(self.summary.strip()) and len(refs) >= 1
