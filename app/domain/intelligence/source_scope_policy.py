"""Server-authoritative, fail-closed source-to-scope classification.

This module is a pure domain contract. It never trusts scope, owner, visibility,
or grant fields from provider payloads. Private scope context must be created by
an authenticated server boundary and passed as a TrustedScopeContext.
"""
from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime, timezone
from enum import Enum
from types import MappingProxyType
from typing import Mapping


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


def _non_blank(value: object, *, field_name: str, max_length: int) -> str:
    if not isinstance(value, str):
        raise ValueError(f"{field_name} must be a string")
    normalized = value.strip()
    if not normalized:
        raise ValueError(f"{field_name} must not be blank")
    if len(normalized) > max_length:
        raise ValueError(f"{field_name} must be <= {max_length} characters")
    return normalized


def _is_aware(value: object) -> bool:
    return (
        isinstance(value, datetime)
        and value.tzinfo is not None
        and value.utcoffset() is not None
    )


def _utc(value: datetime) -> datetime:
    return value.astimezone(timezone.utc)


@dataclass(frozen=True)
class ScopeReference:
    """Typed pair (scope class, opaque scope ID); IDs are never parsed."""

    scope_class: ScopeClass
    scope_id: str

    def __post_init__(self) -> None:
        if not isinstance(self.scope_class, ScopeClass):
            raise ValueError("scope_class must be a ScopeClass")
        object.__setattr__(
            self,
            "scope_id",
            _non_blank(self.scope_id, field_name="scope_id", max_length=200),
        )


@dataclass(frozen=True)
class SourceScopeDefinition:
    """One explicit server-side classification for a provider source."""

    source_id: str
    scope_class: ScopeClass
    visibility: VisibilityClass
    projection_allowed: bool
    shared_identity_namespaces: frozenset[str] = frozenset()
    retention_policy_id: str | None = None
    sensitivity_class: str | None = None

    def __post_init__(self) -> None:
        object.__setattr__(
            self,
            "source_id",
            _non_blank(self.source_id, field_name="source_id", max_length=100),
        )
        if not isinstance(self.scope_class, ScopeClass):
            raise ValueError("scope_class must be a ScopeClass")
        if not isinstance(self.visibility, VisibilityClass):
            raise ValueError("visibility must be a VisibilityClass")
        if not isinstance(self.projection_allowed, bool):
            raise ValueError("projection_allowed must be a bool")

        if isinstance(self.shared_identity_namespaces, str):
            raise ValueError("shared_identity_namespaces must be a collection")
        try:
            namespaces = frozenset(
                _non_blank(item, field_name="identity namespace", max_length=160)
                for item in self.shared_identity_namespaces
            )
        except TypeError as exc:
            raise ValueError("shared_identity_namespaces must be a collection") from exc
        object.__setattr__(self, "shared_identity_namespaces", namespaces)

        for field_name in ("retention_policy_id", "sensitivity_class"):
            value = getattr(self, field_name)
            if value is None:
                continue
            normalized = _non_blank(
                value,
                field_name=field_name,
                max_length=120 if field_name == "retention_policy_id" else 80,
            )
            object.__setattr__(self, field_name, normalized)


@dataclass(frozen=True)
class TrustedScopeContext:
    """Server-issued principal and scope binding from an authenticated boundary.

    Never construct this object from provider payload fields or an arbitrary
    caller-supplied scope_id. The application adapter must bind it to the
    authenticated principal and the active source policy version.
    """

    policy_id: str
    policy_version: str
    principal_id: str
    authorization_id: str
    scope: ScopeReference
    authorized_source_ids: frozenset[str]
    issued_at: datetime
    expires_at: datetime

    def __post_init__(self) -> None:
        for field_name, max_length in (
            ("policy_id", 120),
            ("policy_version", 80),
            ("principal_id", 200),
            ("authorization_id", 200),
        ):
            object.__setattr__(
                self,
                field_name,
                _non_blank(
                    getattr(self, field_name),
                    field_name=field_name,
                    max_length=max_length,
                ),
            )
        if not isinstance(self.scope, ScopeReference):
            raise ValueError("scope must be a ScopeReference")
        if isinstance(self.authorized_source_ids, str):
            raise ValueError("authorized_source_ids must be a collection")
        try:
            source_ids = frozenset(
                _non_blank(item, field_name="authorized source_id", max_length=100)
                for item in self.authorized_source_ids
            )
        except TypeError as exc:
            raise ValueError("authorized_source_ids must be a collection") from exc
        object.__setattr__(self, "authorized_source_ids", source_ids)
        if not _is_aware(self.issued_at) or not _is_aware(self.expires_at):
            raise ValueError("trusted context timestamps must be timezone-aware")
        if _utc(self.expires_at) <= _utc(self.issued_at):
            raise ValueError("trusted context expires_at must follow issued_at")


@dataclass(frozen=True)
class SourceScopeDecision:
    """Immutable classification result; quarantined results carry no scope."""

    status: ScopeDecisionStatus
    reason: ScopeDecisionReason
    source_id: str
    scope: ScopeReference | None
    visibility: VisibilityClass | None
    projection_allowed: bool
    shared_identity_namespaces: frozenset[str]
    retention_policy_id: str | None
    sensitivity_class: str | None
    policy_id: str | None
    policy_version: str | None
    public_read_only_reference_allowed: bool

    def __post_init__(self) -> None:
        object.__setattr__(
            self,
            "source_id",
            _non_blank(self.source_id, field_name="source_id", max_length=100),
        )
        if not isinstance(self.status, ScopeDecisionStatus):
            raise ValueError("status must be a ScopeDecisionStatus")
        if not isinstance(self.reason, ScopeDecisionReason):
            raise ValueError("reason must be a ScopeDecisionReason")
        if not isinstance(self.projection_allowed, bool):
            raise ValueError("projection_allowed must be a bool")
        if not isinstance(self.public_read_only_reference_allowed, bool):
            raise ValueError("public_read_only_reference_allowed must be a bool")
        if self.scope is not None and not isinstance(self.scope, ScopeReference):
            raise ValueError("scope must be a ScopeReference")
        if self.visibility is not None and not isinstance(self.visibility, VisibilityClass):
            raise ValueError("visibility must be a VisibilityClass")
        if isinstance(self.shared_identity_namespaces, str):
            raise ValueError("shared_identity_namespaces must be a collection")
        namespaces = frozenset(
            _non_blank(item, field_name="identity namespace", max_length=160)
            for item in self.shared_identity_namespaces
        )
        object.__setattr__(self, "shared_identity_namespaces", namespaces)
        if (self.policy_id is None) != (self.policy_version is None):
            raise ValueError("policy_id and policy_version must be present together")
        if self.policy_id is not None:
            object.__setattr__(
                self, "policy_id",
                _non_blank(self.policy_id, field_name="policy_id", max_length=120),
            )
            object.__setattr__(
                self, "policy_version",
                _non_blank(self.policy_version, field_name="policy_version", max_length=80),
            )
        for field_name, max_length in (
            ("retention_policy_id", 120),
            ("sensitivity_class", 80),
        ):
            value = getattr(self, field_name)
            if value is not None:
                object.__setattr__(
                    self,
                    field_name,
                    _non_blank(value, field_name=field_name, max_length=max_length),
                )
        if self.status is ScopeDecisionStatus.QUARANTINED:
            if (
                self.scope is not None
                or self.projection_allowed
                or self.shared_identity_namespaces
                or self.public_read_only_reference_allowed
            ):
                raise ValueError("quarantined decisions cannot expose scope or grants")
            return
        if self.scope is None or self.visibility is None:
            raise ValueError("authorized decisions require scope and visibility")
        if not self.policy_id or not self.policy_version:
            raise ValueError("authorized decisions require a versioned policy")
        if not self.retention_policy_id or not self.sensitivity_class:
            raise ValueError("authorized decisions require retention and sensitivity")
        if not self.projection_allowed and self.shared_identity_namespaces:
            raise ValueError("disabled projection cannot expose identity namespaces")
        if self.public_read_only_reference_allowed and not (
            self.scope.scope_class is ScopeClass.GLOBAL
            and self.visibility is VisibilityClass.PUBLIC
        ):
            raise ValueError("only global public decisions allow read-only references")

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


@dataclass(frozen=True)
class PublicEvidenceReference:
    """Explicit cross-scope evidence link; never an identity merge or projection."""

    source_id: str
    source_scope: ScopeReference
    target_scope: ScopeReference
    policy_id: str
    policy_version: str

    def __post_init__(self) -> None:
        object.__setattr__(
            self,
            "source_id",
            _non_blank(self.source_id, field_name="source_id", max_length=100),
        )
        if not isinstance(self.source_scope, ScopeReference):
            raise ValueError("source_scope must be a ScopeReference")
        if not isinstance(self.target_scope, ScopeReference):
            raise ValueError("target_scope must be a ScopeReference")
        if self.source_scope.scope_class is not ScopeClass.GLOBAL:
            raise ValueError("public evidence must originate in the global scope")
        if self.target_scope.scope_class is ScopeClass.GLOBAL:
            raise ValueError("public evidence target must be a private scope")
        object.__setattr__(
            self, "policy_id",
            _non_blank(self.policy_id, field_name="policy_id", max_length=120),
        )
        object.__setattr__(
            self, "policy_version",
            _non_blank(self.policy_version, field_name="policy_version", max_length=80),
        )

    @property
    def read_only(self) -> bool:
        return True

    @property
    def identity_merge_allowed(self) -> bool:
        return False


@dataclass(frozen=True)
class SourceScopePolicy:
    """Versioned, server-side source classifier with quarantine as the default."""

    policy_id: str
    policy_version: str
    sources: tuple[SourceScopeDefinition, ...]
    global_scope_id: str | None
    valid_from: datetime
    valid_until: datetime | None = None
    _sources_by_id: Mapping[str, tuple[SourceScopeDefinition, ...]] = field(
        init=False, repr=False, compare=False
    )

    def __post_init__(self) -> None:
        object.__setattr__(
            self,
            "policy_id",
            _non_blank(self.policy_id, field_name="policy_id", max_length=120),
        )
        object.__setattr__(
            self,
            "policy_version",
            _non_blank(self.policy_version, field_name="policy_version", max_length=80),
        )
        if not _is_aware(self.valid_from):
            raise ValueError("policy valid_from must be timezone-aware")
        if self.valid_until is not None:
            if not _is_aware(self.valid_until):
                raise ValueError("policy valid_until must be timezone-aware")
            if _utc(self.valid_until) <= _utc(self.valid_from):
                raise ValueError("policy valid_until must follow valid_from")
        if self.global_scope_id is not None:
            object.__setattr__(
                self,
                "global_scope_id",
                _non_blank(
                    self.global_scope_id,
                    field_name="global_scope_id",
                    max_length=200,
                ),
            )
        definitions = tuple(self.sources)
        grouped: dict[str, list[SourceScopeDefinition]] = {}
        for definition in definitions:
            if not isinstance(definition, SourceScopeDefinition):
                raise ValueError("sources must contain SourceScopeDefinition values")
            grouped.setdefault(definition.source_id, []).append(definition)
        object.__setattr__(self, "sources", definitions)
        object.__setattr__(
            self,
            "_sources_by_id",
            MappingProxyType(
                {source_id: tuple(items) for source_id, items in grouped.items()}
            ),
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
            normalized_source_id = _non_blank(
                source_id, field_name="source_id", max_length=100
            )
        except ValueError:
            return SourceScopeDecision.quarantined(
                "invalid_source",
                ScopeDecisionReason.INVALID_SOURCE_ID,
                policy_id=self.policy_id,
                policy_version=self.policy_version,
            )
        if not _is_aware(now):
            return self._quarantine(
                normalized_source_id, ScopeDecisionReason.INVALID_EVALUATION_TIME
            )
        instant = _utc(now)
        if instant < _utc(self.valid_from):
            return self._quarantine(
                normalized_source_id, ScopeDecisionReason.POLICY_NOT_YET_VALID
            )
        if self.valid_until is not None and instant >= _utc(self.valid_until):
            return self._quarantine(
                normalized_source_id, ScopeDecisionReason.POLICY_EXPIRED
            )

        definitions = self._sources_by_id.get(normalized_source_id, ())
        if not definitions:
            return self._quarantine(
                normalized_source_id, ScopeDecisionReason.UNKNOWN_SOURCE
            )
        if len(definitions) != 1:
            return self._quarantine(
                normalized_source_id, ScopeDecisionReason.SOURCE_POLICY_CONFLICT
            )
        definition = definitions[0]
        if not definition.retention_policy_id:
            return self._quarantine(
                normalized_source_id,
                ScopeDecisionReason.RETENTION_POLICY_MISSING,
                definition=definition,
            )
        if not definition.sensitivity_class:
            return self._quarantine(
                normalized_source_id,
                ScopeDecisionReason.SENSITIVITY_CLASS_MISSING,
                definition=definition,
            )

        if definition.scope_class is ScopeClass.GLOBAL:
            if definition.visibility is not VisibilityClass.PUBLIC:
                return self._quarantine(
                    normalized_source_id,
                    ScopeDecisionReason.GLOBAL_VISIBILITY_MISMATCH,
                    definition=definition,
                )
            if not self.global_scope_id:
                return self._quarantine(
                    normalized_source_id,
                    ScopeDecisionReason.GLOBAL_SCOPE_ID_MISSING,
                    definition=definition,
                )
            scope = ScopeReference(ScopeClass.GLOBAL, self.global_scope_id)
            return self._authorized(
                definition,
                scope,
                public_read_only_reference_allowed=True,
            )

        if definition.visibility is VisibilityClass.PUBLIC:
            return self._quarantine(
                normalized_source_id,
                ScopeDecisionReason.PRIVATE_VISIBILITY_MISMATCH,
                definition=definition,
            )
        context_reason = self._context_reason(context, instant)
        if context_reason is not None:
            return self._quarantine(
                normalized_source_id, context_reason, definition=definition
            )
        assert context is not None
        if context.scope.scope_class is not definition.scope_class:
            return self._quarantine(
                normalized_source_id,
                ScopeDecisionReason.SCOPE_CLASS_MISMATCH,
                definition=definition,
            )
        if normalized_source_id not in context.authorized_source_ids:
            return self._quarantine(
                normalized_source_id,
                ScopeDecisionReason.SOURCE_NOT_GRANTED,
                definition=definition,
            )
        return self._authorized(
            definition,
            context.scope,
            public_read_only_reference_allowed=False,
        )

    def authorize_public_reference(
        self,
        source_decision: SourceScopeDecision,
        *,
        target_context: TrustedScopeContext,
        now: datetime,
    ) -> PublicEvidenceReference | None:
        """Allow only a read-only global-public evidence link into a private scope."""
        if not isinstance(source_decision, SourceScopeDecision):
            return None
        if (
            source_decision.status is not ScopeDecisionStatus.AUTHORIZED
            or source_decision.policy_id != self.policy_id
            or source_decision.policy_version != self.policy_version
            or not source_decision.public_read_only_reference_allowed
            or source_decision.scope is None
            or source_decision.scope.scope_class is not ScopeClass.GLOBAL
            or source_decision.scope.scope_id != self.global_scope_id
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
        if not _is_aware(now):
            return None
        instant = _utc(now)
        if instant < _utc(self.valid_from):
            return None
        if self.valid_until is not None and instant >= _utc(self.valid_until):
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
        if (
            context.policy_id != self.policy_id
            or context.policy_version != self.policy_version
        ):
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
                definition.shared_identity_namespaces
                if projection_allowed
                else frozenset()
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
        *,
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
