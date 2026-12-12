"""Deterministic, scope-isolated identity contracts for the World Model.

This module is deliberately pure: it does not read providers, call an LLM, or
persist data. Persistence adapters must consume the projection and retain the
source snapshot as the evidence of record.
"""

from __future__ import annotations

import json
import re
from datetime import datetime, timezone
from hashlib import sha256
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

from app.domain.intelligence.contracts import IntelligenceObservation


_SHA256_PATTERN = r"^[0-9a-f]{64}$"


def _digest(value: str) -> str:
    return sha256(value.encode("utf-8")).hexdigest()


def _canonical_parts(*parts: str) -> str:
    """Encode string components without delimiter ambiguity."""
    return json.dumps(parts, ensure_ascii=False, separators=(",", ":"))


def _stable_id(prefix: str, *parts: str) -> str:
    return f"{prefix}:{_digest(_canonical_parts(*parts))}"


class CanonicalIdentityClaim(BaseModel):
    """Explicit, pre-normalized identity evidence approved by source policy.

    The raw identifier is intentionally not accepted here. Callers provide a
    digest produced by the identity-policy boundary, preventing this contract
    from becoming a place where sensitive identifiers are copied or logged.
    """

    model_config = ConfigDict(frozen=True, extra="forbid")

    namespace: str = Field(min_length=1, max_length=160)
    key_digest: str = Field(pattern=_SHA256_PATTERN)
    method: str = Field(min_length=1, max_length=120)
    version: str = Field(min_length=1, max_length=80)

    @field_validator("namespace", "method", "version")
    @classmethod
    def validate_non_blank(cls, value: str) -> str:
        normalized = value.strip()
        if not normalized:
            raise ValueError("value must not be blank")
        return normalized


class WorldModelProjection(BaseModel):
    """Pure projection result; no database side effects are performed."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    scope_id: str = Field(min_length=1, max_length=200)
    entity_id: str = Field(pattern=r"^entity:[0-9a-f]{64}$")
    identity_id: str = Field(pattern=r"^identity:[0-9a-f]{64}$")
    identity_namespace: str = Field(min_length=1, max_length=200)
    identity_key_digest: str = Field(pattern=_SHA256_PATTERN)
    identity_kind: Literal["provider", "shared"]
    identity_method: str = Field(min_length=1, max_length=120)
    identity_version: str = Field(min_length=1, max_length=80)
    source_id: str = Field(min_length=1, max_length=100)
    entity_type: str = Field(min_length=1, max_length=80)
    provider_entity_id: str = Field(min_length=1, max_length=160)
    observed_at: datetime
    snapshot_content_hash: str = Field(pattern=_SHA256_PATTERN)
    projector_id: str = Field(min_length=1, max_length=120)
    projector_version: str = Field(min_length=1, max_length=80)
    idempotency_key: str = Field(pattern=_SHA256_PATTERN)

    @model_validator(mode="after")
    def validate_derivation(self) -> "WorldModelProjection":
        """Reject forged derived identifiers.

        entity_id, identity_id and idempotency_key are deterministic
        functions of the other fields (see WorldModelProjector.project);
        a projection whose derived ids do not recompute is not a
        projection this system produced. Records read back from storage
        pass through the same model, so stored rows are held to the
        exact derivation the projector used.
        """
        if (
            self.observed_at.tzinfo is None
            or self.observed_at.utcoffset() is None
        ):
            raise ValueError("observed_at must be timezone-aware")
        if self.identity_kind == "provider":
            expected_namespace = "provider:" + _digest(
                _canonical_parts(self.source_id, self.entity_type)
            )
            if (
                self.identity_namespace != expected_namespace
                or self.identity_key_digest != _digest(self.provider_entity_id)
                or self.identity_method != "provider-entity-id"
                or self.identity_version != "1"
            ):
                raise ValueError(
                    "provider identity fields do not match their derivation"
                )
        if self.entity_id != _stable_id(
            "entity", self.scope_id, self.identity_namespace,
            self.identity_key_digest,
        ):
            raise ValueError("entity_id does not match its derivation")
        if self.identity_id != _stable_id(
            "identity", self.scope_id, self.identity_namespace,
            self.identity_key_digest,
        ):
            raise ValueError("identity_id does not match its derivation")
        expected_key = _digest(
            _canonical_parts(
                self.scope_id,
                self.source_id,
                self.entity_type,
                self.provider_entity_id,
                self.observed_at.astimezone(timezone.utc).isoformat(),
                self.snapshot_content_hash,
                self.entity_id,
                self.identity_method,
                self.identity_version,
                self.projector_id,
                self.projector_version,
            )
        )
        if self.idempotency_key != expected_key:
            raise ValueError("idempotency_key does not match its derivation")
        return self


class WorldModelProjector:
    """Resolve only provider identities or explicitly allowlisted shared keys."""

    def __init__(
        self,
        *,
        projector_id: str,
        projector_version: str,
        shared_identity_namespaces: frozenset[str] = frozenset(),
    ) -> None:
        self.projector_id = projector_id.strip()
        self.projector_version = projector_version.strip()
        if not self.projector_id:
            raise ValueError("projector_id must not be blank")
        if not self.projector_version:
            raise ValueError("projector_version must not be blank")
        namespaces = frozenset(item.strip() for item in shared_identity_namespaces)
        if any(not item for item in namespaces):
            raise ValueError("shared identity namespaces must not be blank")
        self.shared_identity_namespaces = namespaces

    def project(
        self,
        observation: IntelligenceObservation,
        *,
        scope_id: str,
        snapshot_content_hash: str,
        identity_claim: CanonicalIdentityClaim | None = None,
    ) -> WorldModelProjection:
        """Build a deterministic projection reference for one source snapshot.

        scope_id is mandatory and is never inferred from source, worker, device,
        host, or provider names. Shared identity is possible only when the
        caller supplies an explicit claim in an allowlisted namespace.
        """
        if not isinstance(observation, IntelligenceObservation):
            raise TypeError("observation must be an IntelligenceObservation")

        normalized_scope = scope_id.strip()
        if not normalized_scope:
            raise ValueError("scope_id must not be blank")
        if len(normalized_scope) > 200:
            raise ValueError("scope_id must be <= 200 characters")
        if not snapshot_content_hash or not re.fullmatch(
            _SHA256_PATTERN, snapshot_content_hash
        ):
            raise ValueError("snapshot_content_hash must be a lowercase SHA-256 digest")
        if (
            observation.observed_at.tzinfo is None
            or observation.observed_at.utcoffset() is None
        ):
            raise ValueError("observation observed_at must be timezone-aware")

        if identity_claim is None:
            # Hash the structured pair rather than joining user/provider values
            # with a delimiter: source IDs and entity types may contain colons.
            provider_namespace_digest = _digest(
                _canonical_parts(observation.source_id, observation.entity_type)
            )
            identity_namespace = f"provider:{provider_namespace_digest}"
            identity_key_digest = _digest(observation.entity_id)
            identity_kind: Literal["provider", "shared"] = "provider"
            identity_method = "provider-entity-id"
            identity_version = "1"
        else:
            if not isinstance(identity_claim, CanonicalIdentityClaim):
                raise TypeError("identity_claim must be a CanonicalIdentityClaim")
            if identity_claim.namespace not in self.shared_identity_namespaces:
                raise ValueError(
                    f"shared identity namespace is not allowlisted: {identity_claim.namespace}"
                )
            identity_namespace = identity_claim.namespace
            identity_key_digest = identity_claim.key_digest
            identity_kind = "shared"
            identity_method = identity_claim.method
            identity_version = identity_claim.version

        entity_id = _stable_id(
            "entity",
            normalized_scope,
            identity_namespace,
            identity_key_digest,
        )
        identity_id = _stable_id(
            "identity",
            normalized_scope,
            identity_namespace,
            identity_key_digest,
        )

        # Timestamps represent instants, not their original textual offsets.
        # Canonical UTC serialization makes retries idempotent across offsets.
        observed_at = observation.observed_at.astimezone(timezone.utc)
        idempotency_key = _digest(
            _canonical_parts(
                normalized_scope,
                observation.source_id,
                observation.entity_type,
                observation.entity_id,
                observed_at.isoformat(),
                snapshot_content_hash,
                entity_id,
                identity_method,
                identity_version,
                self.projector_id,
                self.projector_version,
            )
        )

        return WorldModelProjection(
            scope_id=normalized_scope,
            entity_id=entity_id,
            identity_id=identity_id,
            identity_namespace=identity_namespace,
            identity_key_digest=identity_key_digest,
            identity_kind=identity_kind,
            identity_method=identity_method,
            identity_version=identity_version,
            source_id=observation.source_id,
            entity_type=observation.entity_type,
            provider_entity_id=observation.entity_id,
            observed_at=observed_at,
            snapshot_content_hash=snapshot_content_hash,
            projector_id=self.projector_id,
            projector_version=self.projector_version,
            idempotency_key=idempotency_key,
        )
