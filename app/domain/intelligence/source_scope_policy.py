"""Server-authoritative, fail-closed source-to-scope classification.

This is a pure domain contract. Provider payloads never supply scope, owner,
visibility, or grants. Private scope context is created by an authenticated
server boundary and passed as a TrustedScopeContext.
"""
from __future__ import annotations

from datetime import datetime, timezone
from enum import Enum
from types import MappingProxyType
from typing import Any, Mapping

from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    PrivateAttr,
    StrictBool,
    field_validator,
    model_validator,
)


def _required_text(value: object, field_name: str, max_length: int) -> str:
    if not isinstance(value, str):
        raise ValueError(f"{field_name} must be a string")
    value = value.strip()
    if not value or len(value) > max_length:
        raise ValueError(f"{field_name} must be non-blank and <= {max_length} chars")
    return value


def _optional_text(value: object, field_name: str, max_length: int) -> str | None:
    return None if value is None else _required_text(value, field_name, max_length)


def _is_aware(value: object) -> bool:
    return (
        isinstance(value, datetime)
        and value.tzinfo is not None
        and value.utcoffset() is not None
    )


def _utc(value: datetime) -> datetime:
    return value.astimezone(timezone.utc)


class ScopeClass(str, Enum):
    """Explicit, non-hierarchical scope classes accepted by ADR-007."""

    GLOBAL = "global"
    TENANT = "tenant"
    USER = "user"
    DEVICE = "device"
    SITE = "site"
    CASE = "case"


class VisibilityClass(str, Enum):
    """Visibility labels are classifications, not an ordered hierarchy."""

    PUBLIC = "public"
    PRIVATE = "private"
    RESTRICTED = "restricted"
    SENSITIVE = "sensitive"


class ScopeDecisionStatus(str, Enum):
    AUTHORIZED = "authorized"
    QUARANTINED = "quarantined"


class ScopeDecisionReason(str, Enum):
    CLASSIFIED = "classified"
    PROJECTION_DISABLED = "projection_disabled"
    POLICY_MISSING = "policy_missing"
    INVALID_SOURCE_ID = "invalid_source_id"
    INVALID_EVALUATION_TIME = "invalid_evaluation_time"
    POLICY_NOT_YET_VALID = "policy_not_yet_valid"
    POLICY_EXPIRED = "policy_expired"
    UNKNOWN_SOURCE = "unknown_source"
    SOURCE_POLICY_CONFLICT = "source_policy_conflict"
    RETENTION_POLICY_MISSING = "retention_policy_missing"
    SENSITIVITY_CLASS_MISSING = "sensitivity_class_missing"
    GLOBAL_VISIBILITY_MISMATCH = "global_visibility_mismatch"
    GLOBAL_SCOPE_ID_MISSING = "global_scope_id_missing"
    PRIVATE_VISIBILITY_MISMATCH = "private_visibility_mismatch"
    TRUSTED_CONTEXT_REQUIRED = "trusted_context_required"
    TRUSTED_CONTEXT_INVALID = "trusted_context_invalid"
    CONTEXT_POLICY_MISMATCH = "context_policy_mismatch"
    CONTEXT_NOT_YET_VALID = "context_not_yet_valid"
    CONTEXT_EXPIRED = "context_expired"
    SOURCE_NOT_GRANTED = "source_not_granted"
    SCOPE_CLASS_MISMATCH = "scope_class_mismatch"


class ScopeReference(BaseModel):
    """Typed pair (scope class, opaque scope ID); IDs are never parsed."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    scope_class: ScopeClass
    scope_id: str

    @field_validator("scope_id")
    @classmethod
    def validate_scope_id(cls, value: str) -> str:
        return _required_text(value, "scope_id", 200)


class SourceScopeDefinition(BaseModel):
    """One explicit server-side classification for a provider source."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    source_id: str
    scope_class: ScopeClass
    visibility: VisibilityClass
    projection_allowed: StrictBool
    shared_identity_namespaces: frozenset[str] = Field(default_factory=frozenset)
    retention_policy_id: str | None = None
    sensitivity_class: str | None = None

    @field_validator("source_id")
    @classmethod
    def validate_source_id(cls, value: str) -> str:
        return _required_text(value, "source_id", 100)

    @field_validator("shared_identity_namespaces", mode="before")
    @classmethod
    def validate_namespaces(cls, value: Any) -> frozenset[str]:
        if isinstance(value, str):
            raise ValueError("shared_identity_namespaces must be a collection")
        try:
            return frozenset(
                _required_text(item, "identity namespace", 160) for item in value
            )
        except TypeError as exc:
            raise ValueError("shared_identity_namespaces must be a collection") from exc

    @field_validator("retention_policy_id")
    @classmethod
    def validate_retention_policy(cls, value: str | None) -> str | None:
        return _optional_text(value, "retention_policy_id", 120)

    @field_validator("sensitivity_class")
    @classmethod
    def validate_sensitivity(cls, value: str | None) -> str | None:
        return _optional_text(value, "sensitivity_class", 80)


class TrustedScopeContext(BaseModel):
    """Server-issued principal and scope binding from an authenticated boundary.

    Never construct this value from provider payload fields or an arbitrary
    caller-supplied scope_id. The application adapter binds it to the
    authenticated principal and active source-policy version.
    """

    model_config = ConfigDict(frozen=True, extra="forbid")

    policy_id: str
    policy_version: str
    principal_id: str
    authorization_id: str
    scope: ScopeReference
    authorized_source_ids: frozenset[str]
    issued_at: datetime
    expires_at: datetime

    @field_validator("policy_id", "principal_id", "authorization_id")
    @classmethod
    def validate_required_ids(cls, value: str, info: Any) -> str:
        limits = {"policy_id": 120, "principal_id": 200, "authorization_id": 200}
        return _required_text(value, info.field_name, limits[info.field_name])

    @field_validator("policy_version")
    @classmethod
    def validate_policy_version(cls, value: str) -> str:
        return _required_text(value, "policy_version", 80)

    @field_validator("authorized_source_ids", mode="before")
    @classmethod
    def validate_source_grants(cls, value: Any) -> frozenset[str]:
        if isinstance(value, str):
            raise ValueError("authorized_source_ids must be a collection")
        try:
            return frozenset(
                _required_text(item, "authorized source_id", 100) for item in value
            )
        except TypeError as exc:
            raise ValueError("authorized_source_ids must be a collection") from exc

    @field_validator("issued_at", "expires_at")
    @classmethod
    def validate_aware_timestamps(cls, value: datetime) -> datetime:
        if not _is_aware(value):
            raise ValueError("trusted context timestamps must be timezone-aware")
        return value

    @model_validator(mode="after")
    def validate_window(self) -> "TrustedScopeContext":
        if _utc(self.expires_at) <= _utc(self.issued_at):
            raise ValueError("trusted context expires_at must follow issued_at")
        return self


class SourceScopeDecision(BaseModel):
    """Immutable classification result; quarantined results carry no scope."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    status: ScopeDecisionStatus
    reason: ScopeDecisionReason
    source_id: str
    scope: ScopeReference | None
    visibility: VisibilityClass | None
    projection_allowed: StrictBool
    shared_identity_namespaces: frozenset[str] = Field(default_factory=frozenset)
    retention_policy_id: str | None = None
    sensitivity_class: str | None = None
    policy_id: str | None = None
    policy_version: str | None = None
    public_read_only_reference_allowed: StrictBool = False

    @field_validator("source_id")
    @classmethod
    def validate_source_id(cls, value: str) -> str:
        return _required_text(value, "source_id", 100)

    @field_validator("shared_identity_namespaces", mode="before")
    @classmethod
    def validate_namespaces(cls, value: Any) -> frozenset[str]:
        if isinstance(value, str):
            raise ValueError("shared_identity_namespaces must be a collection")
        try:
            return frozenset(
                _required_text(item, "identity namespace", 160) for item in value
            )
        except TypeError as exc:
            raise ValueError("shared_identity_namespaces must be a collection") from exc

    @field_validator("policy_id")
    @classmethod
    def validate_policy_id(cls, value: str | None) -> str | None:
        return _optional_text(value, "policy_id", 120)

    @field_validator("policy_version")
    @classmethod
    def validate_policy_version(cls, value: str | None) -> str | None:
        return _optional_text(value, "policy_version", 80)

    @field_validator("retention_policy_id")
    @classmethod
    def validate_retention_policy(cls, value: str | None) -> str | None:
        return _optional_text(value, "retention_policy_id", 120)

    @field_validator("sensitivity_class")
    @classmethod
    def validate_sensitivity(cls, value: str | None) -> str | None:
        return _optional_text(value, "sensitivity_class", 80)

    @model_validator(mode="after")
    def validate_decision(self) -> "SourceScopeDecision":
        if (self.policy_id is None) != (self.policy_version is None):
            raise ValueError("policy_id and policy_version must be present together")
        if self.status is ScopeDecisionStatus.QUARANTINED:
            if (
                self.scope is not None
                or self.projection_allowed
                or self.shared_identity_namespaces
                or self.public_read_only_reference_allowed
            ):
                raise ValueError("quarantined decisions cannot expose scope or grants")
            return self
        if (
            self.scope is None
            or self.visibility is None
            or not self.policy_id
            or not self.policy_version
            or not self.retention_policy_id
            or not self.sensitivity_class
        ):
            raise ValueError("authorized decisions require scope, policy and classifications")
        if not self.projection_allowed and self.shared_identity_namespaces:
            raise ValueError("disabled projection cannot expose identity namespaces")
        if self.public_read_only_reference_allowed and not (
            self.scope.scope_class is ScopeClass.GLOBAL
            and self.visibility is VisibilityClass.PUBLIC
        ):
            raise ValueError("only global public decisions allow read-only references")
        return self

    @classmethod
    def quarantined(
        cls,
        source_id: str,
        reason: ScopeDecisionReason,
        *,
        policy_id: str | None = None,
        policy_version: str | None = None,
        visibility: VisibilityClass | None = None,
        retention_policy_id: str | None = None,
        sensitivity_class: str | None = None,
    ) -> "SourceScopeDecision":
        return cls(
            status=ScopeDecisionStatus.QUARANTINED,
            reason=reason,
            source_id=source_id,
            scope=None,
            visibility=visibility,
            projection_allowed=False,
            shared_identity_namespaces=frozenset(),
            retention_policy_id=retention_policy_id,
            sensitivity_class=sensitivity_class,
            policy_id=policy_id,
            policy_version=policy_version,
            public_read_only_reference_allowed=False,
        )

    @classmethod
    def missing_policy(cls, source_id: str) -> "SourceScopeDecision":
        return cls.quarantined(source_id, ScopeDecisionReason.POLICY_MISSING)


class PublicEvidenceReference(BaseModel):
    """Cross-scope evidence link; never an identity merge or projection."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    source_id: str
    source_scope: ScopeReference
    target_scope: ScopeReference
    policy_id: str
    policy_version: str

    @field_validator("source_id")
    @classmethod
    def validate_source_id(cls, value: str) -> str:
        return _required_text(value, "source_id", 100)

    @field_validator("policy_id")
    @classmethod
    def validate_policy_id(cls, value: str) -> str:
        return _required_text(value, "policy_id", 120)

    @field_validator("policy_version")
    @classmethod
    def validate_policy_version(cls, value: str) -> str:
        return _required_text(value, "policy_version", 80)

    @model_validator(mode="after")
    def validate_scopes(self) -> "PublicEvidenceReference":
        if self.source_scope.scope_class is not ScopeClass.GLOBAL:
            raise ValueError("public evidence must originate in the global scope")
        if self.target_scope.scope_class is ScopeClass.GLOBAL:
            raise ValueError("public evidence target must be a private scope")
        return self

    @property
    def read_only(self) -> bool:
        return True

    @property
    def identity_merge_allowed(self) -> bool:
        return False


class SourceScopePolicy(BaseModel):
    """Versioned, server-side source classifier with quarantine as the default."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    policy_id: str
    policy_version: str
    sources: tuple[SourceScopeDefinition, ...]
    global_scope_id: str | None
    valid_from: datetime
    valid_until: datetime | None = None
    _sources_by_id: Mapping[str, tuple[SourceScopeDefinition, ...]] = PrivateAttr(
        default_factory=dict
    )

    @field_validator("policy_id")
    @classmethod
    def validate_policy_id(cls, value: str) -> str:
        return _required_text(value, "policy_id", 120)

    @field_validator("policy_version")
    @classmethod
    def validate_policy_version(cls, value: str) -> str:
        return _required_text(value, "policy_version", 80)

    @field_validator("global_scope_id")
    @classmethod
    def validate_global_scope_id(cls, value: str | None) -> str | None:
        return _optional_text(value, "global_scope_id", 200)

    @field_validator("valid_from", "valid_until")
    @classmethod
    def validate_policy_timestamps(cls, value: datetime | None) -> datetime | None:
        if value is not None and not _is_aware(value):
            raise ValueError("policy timestamps must be timezone-aware")
        return value

    @model_validator(mode="after")
    def validate_policy_window(self) -> "SourceScopePolicy":
        if self.valid_until is not None and _utc(self.valid_until) <= _utc(self.valid_from):
            raise ValueError("policy valid_until must follow valid_from")
        return self

    def model_post_init(self, __context: Any) -> None:
        grouped: dict[str, list[SourceScopeDefinition]] = {}
        for definition in self.sources:
            grouped.setdefault(definition.source_id, []).append(definition)
        self._sources_by_id = MappingProxyType(
            {source_id: tuple(items) for source_id, items in grouped.items()}
        )

    def classify(
        self,
        source_id: str,
        *,
        now: datetime,
        context: TrustedScopeContext | None = None,
    ) -> SourceScopeDecision:
        """Classify a source without accepting scope or owner data from its payload."""
        try:
            source_id = _required_text(source_id, "source_id", 100)
        except ValueError:
            return self._quarantine("invalid_source", ScopeDecisionReason.INVALID_SOURCE_ID)
        if not _is_aware(now):
            return self._quarantine(source_id, ScopeDecisionReason.INVALID_EVALUATION_TIME)
        instant = _utc(now)
        if instant < _utc(self.valid_from):
            return self._quarantine(source_id, ScopeDecisionReason.POLICY_NOT_YET_VALID)
        if self.valid_until is not None and instant >= _utc(self.valid_until):
            return self._quarantine(source_id, ScopeDecisionReason.POLICY_EXPIRED)

        definitions = self._sources_by_id.get(source_id, ())
        if not definitions:
            return self._quarantine(source_id, ScopeDecisionReason.UNKNOWN_SOURCE)
        if len(definitions) != 1:
            return self._quarantine(source_id, ScopeDecisionReason.SOURCE_POLICY_CONFLICT)
        definition = definitions[0]
        if not definition.retention_policy_id:
            return self._quarantine(
                source_id, ScopeDecisionReason.RETENTION_POLICY_MISSING, definition
            )
        if not definition.sensitivity_class:
            return self._quarantine(
                source_id, ScopeDecisionReason.SENSITIVITY_CLASS_MISSING, definition
            )

        if definition.scope_class is ScopeClass.GLOBAL:
            if definition.visibility is not VisibilityClass.PUBLIC:
                return self._quarantine(
                    source_id, ScopeDecisionReason.GLOBAL_VISIBILITY_MISMATCH, definition
                )
            if not self.global_scope_id:
                return self._quarantine(
                    source_id, ScopeDecisionReason.GLOBAL_SCOPE_ID_MISSING, definition
                )
            return self._authorized(
                definition,
                ScopeReference(scope_class=ScopeClass.GLOBAL, scope_id=self.global_scope_id),
                public_read_only_reference_allowed=True,
            )

        if definition.visibility is VisibilityClass.PUBLIC:
            return self._quarantine(
                source_id, ScopeDecisionReason.PRIVATE_VISIBILITY_MISMATCH, definition
            )
        context_reason = self._context_reason(context, instant)
        if context_reason is not None:
            return self._quarantine(source_id, context_reason, definition)
        assert context is not None
        if context.scope.scope_class is not definition.scope_class:
            return self._quarantine(
                source_id, ScopeDecisionReason.SCOPE_CLASS_MISMATCH, definition
            )
        if source_id not in context.authorized_source_ids:
            return self._quarantine(
                source_id, ScopeDecisionReason.SOURCE_NOT_GRANTED, definition
            )
        return self._authorized(
            definition, context.scope, public_read_only_reference_allowed=False
        )

    def authorize_public_reference(
        self,
        source_decision: SourceScopeDecision,
        *,
        target_context: TrustedScopeContext,
        now: datetime,
    ) -> PublicEvidenceReference | None:
        """Allow only a read-only global-public evidence link into a private scope."""
        if (
            not isinstance(source_decision, SourceScopeDecision)
            or source_decision.status is not ScopeDecisionStatus.AUTHORIZED
            or source_decision.policy_id != self.policy_id
            or source_decision.policy_version != self.policy_version
            or not source_decision.public_read_only_reference_allowed
            or source_decision.scope is None
            or source_decision.scope.scope_class is not ScopeClass.GLOBAL
            or source_decision.scope.scope_id != self.global_scope_id
            or not _is_aware(now)
        ):
            return None
        definitions = self._sources_by_id.get(source_decision.source_id, ())
        if len(definitions) != 1:
            return None
        definition = definitions[0]
        if (
            definition.scope_class is not ScopeClass.GLOBAL
            or definition.visibility is not VisibilityClass.PUBLIC
            or not definition.retention_policy_id
            or not definition.sensitivity_class
        ):
            return None
        instant = _utc(now)
        if instant < _utc(self.valid_from) or (
            self.valid_until is not None and instant >= _utc(self.valid_until)
        ):
            return None
        if self._context_reason(target_context, instant) is not None:
            return None
        assert target_context is not None
        if target_context.scope.scope_class is ScopeClass.GLOBAL:
            return None
        return PublicEvidenceReference(
            source_id=source_decision.source_id,
            source_scope=source_decision.scope,
            target_scope=target_context.scope,
            policy_id=self.policy_id,
            policy_version=self.policy_version,
        )

    def _context_reason(
        self,
        context: TrustedScopeContext | None,
        now: datetime,
    ) -> ScopeDecisionReason | None:
        if context is None:
            return ScopeDecisionReason.TRUSTED_CONTEXT_REQUIRED
        if not isinstance(context, TrustedScopeContext):
            return ScopeDecisionReason.TRUSTED_CONTEXT_INVALID
        if context.policy_id != self.policy_id or context.policy_version != self.policy_version:
            return ScopeDecisionReason.CONTEXT_POLICY_MISMATCH
        if now < _utc(context.issued_at):
            return ScopeDecisionReason.CONTEXT_NOT_YET_VALID
        if now >= _utc(context.expires_at):
            return ScopeDecisionReason.CONTEXT_EXPIRED
        return None

    def _authorized(
        self,
        definition: SourceScopeDefinition,
        scope: ScopeReference,
        *,
        public_read_only_reference_allowed: bool,
    ) -> SourceScopeDecision:
        projection_allowed = definition.projection_allowed
        return SourceScopeDecision(
            status=ScopeDecisionStatus.AUTHORIZED,
            reason=(
                ScopeDecisionReason.CLASSIFIED
                if projection_allowed
                else ScopeDecisionReason.PROJECTION_DISABLED
            ),
            source_id=definition.source_id,
            scope=scope,
            visibility=definition.visibility,
            projection_allowed=projection_allowed,
            shared_identity_namespaces=(
                definition.shared_identity_namespaces if projection_allowed else frozenset()
            ),
            retention_policy_id=definition.retention_policy_id,
            sensitivity_class=definition.sensitivity_class,
            policy_id=self.policy_id,
            policy_version=self.policy_version,
            public_read_only_reference_allowed=public_read_only_reference_allowed,
        )

    def _quarantine(
        self,
        source_id: str,
        reason: ScopeDecisionReason,
        definition: SourceScopeDefinition | None = None,
    ) -> SourceScopeDecision:
        return SourceScopeDecision.quarantined(
            source_id,
            reason,
            policy_id=self.policy_id,
            policy_version=self.policy_version,
            visibility=definition.visibility if definition else None,
            retention_policy_id=definition.retention_policy_id if definition else None,
            sensitivity_class=definition.sensitivity_class if definition else None,
        )


__all__ = [
    "PublicEvidenceReference",
    "ScopeClass",
    "ScopeDecisionReason",
    "ScopeDecisionStatus",
    "ScopeReference",
    "SourceScopeDecision",
    "SourceScopeDefinition",
    "SourceScopePolicy",
    "TrustedScopeContext",
    "VisibilityClass",
]
