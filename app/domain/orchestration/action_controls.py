# -*- coding: utf-8 -*-
"""Controles determinísticos fora do modelo (inspirado no NVIDIA NOCA).

Funções puras, sem I/O: o modelo propõe, este código decide. Implementa de
forma leve controles do NOCA que faltavam como primitiva
reutilizável no Jarvis:

1. Ação ligada à observação (anti-TOCTOU): uma ação planejada sobre uma
   observação só é válida se a observação atual for a mesma (id + hash).
2. Aprovação ligada ao digest: aprovação de ação sensível vale só para o
   digest exato de (ação + argumentos) aprovados, com expiração. Mudou
   qualquer argumento, é outra ação e exige nova aprovação. É a mesma
   regra que o toolbox já aplica via ``VerifiedToolApproval`` +
   ``tool_request_digest`` (app/runtime/toolbox/host_authorization.py),
   estendida como primitiva pura para os gates de produção e para o
   pareamento do projetor (mobile/projector, ``DigestApproval.java``,
   mesmo JSON canônico).
3. Reconciliação em vez de re-execução: resultado desconhecido (timeout
   após possível efeito) nunca autoriza retry cego; exige reconciliar.
4. Conclusão por evidência: tarefa só fecha com evidência verificável
   registrada, não com a palavra do modelo.
5. Assessor explícito: quem executa não declara o próprio sucesso.
   Conclusão só é verificada com assessor distinto do executor ou com
   evidência de outro caminho (CI, health, read-back, recibo de outro
   agente); sem isso fica registrada como não verificada.
"""

from __future__ import annotations

import hashlib
import hmac
import json
import re
import time
from dataclasses import dataclass
from enum import Enum
from typing import Any, Mapping, Optional, Sequence, Tuple

_DIGEST_RE = re.compile(r"^[0-9a-f]{64}$")

#: Janela máxima de uma aprovação por digest (mesmo teto do
#: ToolApprovalStore durável do toolbox: 24 h).
MAX_APPROVAL_TTL_SECONDS = 24 * 60 * 60

#: Tolerância para relógio do aprovador levemente à frente do executor.
APPROVAL_CLOCK_SKEW_SECONDS = 60.0


def canonical_hash(payload: Mapping[str, Any]) -> str:
    """SHA-256 do JSON canônico (chaves ordenadas, sem espaços)."""
    raw = json.dumps(
        payload, sort_keys=True, separators=(",", ":"),
        ensure_ascii=False, allow_nan=False,
    )
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def arguments_digest(action: str, arguments: Mapping[str, Any]) -> str:
    """Digest que liga uma aprovação à ação e aos argumentos exatos.

    A ação entra no payload para uma aprovação de ``standby`` nunca valer
    para ``wake`` com os mesmos argumentos, e vice-versa.
    """
    return canonical_hash({"action": action, "arguments": dict(arguments)})


@dataclass(frozen=True)
class DigestApproval:
    """Aprovação de uma ação sensível, ligada ao digest dos argumentos.

    ``approved_at``/``expires_at`` são epoch em segundos (UTC). Quem emite
    é o aprovador (humano/host confiável); quem executa só verifica. O
    registro não carrega os argumentos nem segredo algum — só o digest.
    """

    action: str
    arguments_digest: str
    approved_at: float
    expires_at: float
    approver: str = ""

    @classmethod
    def issue(
        cls,
        action: str,
        arguments: Mapping[str, Any],
        *,
        ttl_seconds: float,
        approver: str = "",
        now: Optional[float] = None,
    ) -> "DigestApproval":
        """Emite aprovação para exatamente estes argumentos."""
        if not action or not action.strip():
            raise ValueError("action must be non-empty")
        if ttl_seconds <= 0 or ttl_seconds > MAX_APPROVAL_TTL_SECONDS:
            raise ValueError(
                f"ttl_seconds must be in (0, {MAX_APPROVAL_TTL_SECONDS}]"
            )
        issued = time.time() if now is None else float(now)
        return cls(
            action=action,
            arguments_digest=arguments_digest(action, arguments),
            approved_at=issued,
            expires_at=issued + float(ttl_seconds),
            approver=approver,
        )

    @classmethod
    def from_mapping(cls, value: Any) -> Optional["DigestApproval"]:
        """Reconstrói de um dict (ex.: contexto da ação); None se malformado."""
        if isinstance(value, cls):
            return value
        if not isinstance(value, Mapping):
            return None
        try:
            action = value["action"]
            digest = value["arguments_digest"]
            approved_at = float(value["approved_at"])
            expires_at = float(value["expires_at"])
        except (KeyError, TypeError, ValueError):
            return None
        if not isinstance(action, str) or not action.strip():
            return None
        if not isinstance(digest, str) or not _DIGEST_RE.match(digest):
            return None
        approver = value.get("approver", "")
        return cls(
            action=action,
            arguments_digest=digest,
            approved_at=approved_at,
            expires_at=expires_at,
            approver=approver if isinstance(approver, str) else "",
        )

    def to_dict(self) -> dict:
        return {
            "action": self.action,
            "arguments_digest": self.arguments_digest,
            "approved_at": self.approved_at,
            "expires_at": self.expires_at,
            "approver": self.approver,
        }


def verify_digest_approval(
    approval: Any,
    action: str,
    arguments: Mapping[str, Any],
    *,
    now: Optional[float] = None,
) -> Tuple[bool, str]:
    """Verifica aprovação contra a ação+argumentos que serão executados.

    Retorna ``(True, "ok")`` só se ação, digest e janela de validade
    conferem. Qualquer divergência recusa (fail-closed) com motivo
    estável: ``approval_missing``, ``approval_malformed``,
    ``approval_action_mismatch``, ``approval_digest_mismatch``,
    ``approval_not_yet_valid``, ``approval_expired`` ou
    ``approval_window_too_long``.
    """
    if approval is None:
        return False, "approval_missing"
    record = DigestApproval.from_mapping(approval)
    if record is None:
        return False, "approval_malformed"
    if record.action != action:
        return False, "approval_action_mismatch"
    if record.expires_at - record.approved_at > MAX_APPROVAL_TTL_SECONDS:
        return False, "approval_window_too_long"
    current = time.time() if now is None else float(now)
    if record.approved_at > current + APPROVAL_CLOCK_SKEW_SECONDS:
        return False, "approval_not_yet_valid"
    if record.expires_at <= current:
        return False, "approval_expired"
    try:
        expected = arguments_digest(action, arguments)
    except (TypeError, ValueError):
        # Argumento não serializável em JSON canônico nunca foi
        # aprovável; recusa em vez de derrubar o gate.
        return False, "approval_arguments_not_canonical"
    if not hmac.compare_digest(record.arguments_digest, expected):
        return False, "approval_digest_mismatch"
    return True, "ok"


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


# ---------------------------------------------------------------------------
# 5. Assessor explícito: quem executa não declara o próprio sucesso.
# ---------------------------------------------------------------------------

#: Prefixos de evidência de outro caminho: referências que um terceiro
#: consegue conferir fora da palavra do executor (CI, health, read-back,
#: recibo de outro agente, PR/commit/test-run públicos no repo).
#: A classificação é determinística; conferir se a referência existe e
#: diz o que o executor afirma continua sendo trabalho do assessor ou
#: do consumidor — esta primitiva não faz I/O.
INDEPENDENT_EVIDENCE_PREFIXES = (
    "ci:",
    "health:",
    "read-back:",
    "receipt:",
    "pr:",
    "commit:",
    "test-run:",
)


def _normalize_identity(value: Optional[str]) -> str:
    return value.strip().casefold() if isinstance(value, str) else ""


def _is_independent_ref(ref: str, executor_id: str) -> bool:
    normalized = ref.strip().casefold()
    if not normalized.startswith(INDEPENDENT_EVIDENCE_PREFIXES):
        return False
    # Um recibo só é evidência de outro caminho se for de outro agente:
    # "receipt:<agente>:<id>" assinado pelo próprio executor é
    # auto-declaração com outro nome.
    if normalized.startswith("receipt:"):
        parts = normalized.split(":", 2)
        return len(parts) == 3 and bool(parts[1]) and parts[1] != executor_id
    # Prefixo sem conteúdo ("ci:") não referencia nada verificável.
    return bool(normalized.split(":", 1)[1].strip())


class AssessmentStatus(Enum):
    VERIFIED = "verified"  # assessor distinto ou evidência de outro caminho
    UNVERIFIED = "unverified"  # registrado, mas só a palavra do executor
    REJECTED = "rejected"  # sem evidência: conclusão não se sustenta


@dataclass(frozen=True)
class Assessment:
    """Veredito do assessor sobre uma CompletionClaim.

    ``basis`` diz em que o veredito se apoia: ``distinct_assessor``,
    ``independent_evidence``, ``self_declaration`` ou ``no_evidence``.
    """

    status: AssessmentStatus
    executor_id: str
    assessor_id: Optional[str]
    basis: str
    reasons: Sequence[str] = ()

    @property
    def is_verified(self) -> bool:
        return self.status is AssessmentStatus.VERIFIED

    def to_dict(self) -> dict[str, Any]:
        return {
            "status": self.status.value,
            "executor": self.executor_id,
            "assessor": self.assessor_id,
            "basis": self.basis,
            "reasons": list(self.reasons),
        }


def assess_completion(
    executor_id: str,
    claim: CompletionClaim,
    *,
    assessor_id: Optional[str] = None,
) -> Assessment:
    """Quem executa não assina o próprio sucesso.

    - Sem evidência (claim não provada): ``REJECTED``, mesmo com
      assessor — assessor não abençoa conclusão vazia.
    - Assessor distinto do executor: ``VERIFIED``.
    - Sem assessor (ou assessor == executor): só ``VERIFIED`` com
      evidência de outro caminho (CI/health/read-back/recibo de outro
      agente/PR/commit/test-run); caso contrário ``UNVERIFIED`` —
      registrado como não verificado, sem travar o fluxo.
    """
    executor = _normalize_identity(executor_id)
    assessor = _normalize_identity(assessor_id) or None
    if not executor:
        return Assessment(
            AssessmentStatus.REJECTED, executor, assessor,
            "no_evidence", ("executor_id vazio",),
        )
    if not claim.is_proven():
        return Assessment(
            AssessmentStatus.REJECTED, executor, assessor,
            "no_evidence", ("conclusão sem evidência verificável",),
        )
    if assessor is not None and assessor != executor:
        return Assessment(
            AssessmentStatus.VERIFIED, executor, assessor,
            "distinct_assessor", (),
        )
    refs = [r for r in claim.evidence_refs if isinstance(r, str) and r.strip()]
    if any(_is_independent_ref(r, executor) for r in refs):
        return Assessment(
            AssessmentStatus.VERIFIED, executor, assessor,
            "independent_evidence", (),
        )
    reason = (
        "assessor é o próprio executor e a evidência não é de outro caminho"
        if assessor is not None
        else "sem assessor e sem evidência de outro caminho"
    )
    return Assessment(
        AssessmentStatus.UNVERIFIED, executor, assessor,
        "self_declaration", (reason,),
    )
