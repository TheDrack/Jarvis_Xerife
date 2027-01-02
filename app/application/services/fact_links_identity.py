"""Sensitive-identity gate for fact-links persistence.

WM-FACT-LINKS-IDENTITY-HMAC-WIRING-01 (ledger BLOCKER 2027-01-02):
``evaluate_identity_match`` and ``prove_hmac_rotation`` existed only as
pure domain contracts with test callers. This module wires both into
the deterministic persistence path (``SupabaseFactLinksStore``) as a
fail-closed gate, per ADR-007 section 11.4:

* An assertion/relation/evaluation reference in a sensitive namespace
  (default ``official-id``) never reaches storage in plaintext. It is
  canonicalized to ``hmac:<key_version>:<scope>:<namespace>:<digest>``
  through ``evaluate_identity_match`` and stamped with the identity
  confidence dimension, or the whole batch is denied before any write.
* Missing HMAC key material (key or explicit version) denies the
  sensitive batch. Nothing is persisted in clear as a fallback, and
  the raw identifier never appears in errors, reprs or stored rows.
* Non-sensitive references (gazetteer names such as ``index:ibovespa``)
  pass through unchanged with identity still null: a name match is a
  candidate, never an official identity (approved design 27/12/2026).
* Already-canonical references pass through unchanged (idempotent
  replay) only when scope and namespace match exactly; a canonical
  key minted for another scope is denied, never crossed. Passing a
  canonical key through does NOT upgrade identity confidence: only a
  resolution performed here with the active key stamps the dimension.
* Old-key retirement requires a complete re-hash proof through
  ``prove_hmac_rotation``: every stored old-version canonical key must
  have a paired new-version canonical key, produced by re-hashing
  from the source identifiers (digests cannot be re-derived from
  digests). Partial proof, empty proof set, or a version mix denies
  retirement.

No DDL, no grants, no deployment change: the canonical key fits the
existing ``entity_id``/reference text columns. Key material is read
from the environment by name only and is never logged or returned.
"""

from __future__ import annotations

import os
import re
from dataclasses import dataclass, field
from typing import Mapping, Optional

from app.domain.intelligence.contracts import ObservationConfidenceProfile
from app.domain.intelligence.fact_links import (
    Assertion,
    HmacRotationProof,
    IdentityMatchResult,
    LinkEvaluation,
    Relation,
    evaluate_identity_match,
    prove_hmac_rotation,
)

HMAC_KEY_ENV = "JARVIS_FACT_LINKS_HMAC_KEY"
HMAC_KEY_VERSION_ENV = "JARVIS_FACT_LINKS_HMAC_KEY_VERSION"

# Declared policy: namespaces whose values are official, sensitive or
# low-entropy identifiers. They are allowlisted for identity matching
# AND sensitive, so the only persisted form is the HMAC canonical key.
# Extending this set is a policy change, never inferred from data.
DEFAULT_SENSITIVE_NAMESPACES = frozenset({"official-id"})

_CANONICAL_PREFIX = "hmac:"
_DIGEST_RE = re.compile(r"^[0-9a-f]{64}$")
_KEY_VERSION_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,39}$")
_NAMESPACE_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$")
# Existing column limits (world_assertions.entity_id, relation refs).
_MAX_ENTITY_ID_LENGTH = 200
_MAX_REFERENCE_LENGTH = 300


class IdentityDeniedError(ValueError):
    """Sensitive identity could not be resolved; batch denied.

    Carries only the machine-readable ``reason`` (and, for rotation,
    the incomplete proof counts). Never carries the raw identifier
    or any key material.
    """

    def __init__(self, reason: str, proof: Optional[HmacRotationProof] = None):
        self.reason = reason
        self.proof = proof
        message = f"fact-links identity denied: {reason}"
        if proof is not None:
            message += (
                f" (rehashed={proof.rehashed_count}"
                f" expected={proof.expected_count}"
                f" missing={proof.missing_count})"
            )
        super().__init__(message)


@dataclass(frozen=True)
class HmacKeyMaterial:
    """Active HMAC key plus its explicit version. Key never repr'd."""

    key: bytes = field(repr=False)
    version: str

    def __post_init__(self) -> None:
        if not self.key:
            raise ValueError("hmac key must not be empty")
        if not _KEY_VERSION_RE.match(self.version or ""):
            raise ValueError("hmac key version must be explicit and well-formed")

    @classmethod
    def from_env(
        cls, env: Optional[Mapping[str, str]] = None
    ) -> Optional["HmacKeyMaterial"]:
        """Key material from env names, or None (fail closed downstream).

        Both the key and its version must be present and non-blank; a
        key without an explicit version is not usable, because stored
        canonical keys must name the version that minted them.
        """
        source = os.environ if env is None else env
        key = (source.get(HMAC_KEY_ENV) or "").strip()
        version = (source.get(HMAC_KEY_VERSION_ENV) or "").strip()
        if not key or not version:
            return None
        try:
            return cls(key=key.encode("utf-8"), version=version)
        except ValueError:
            return None


@dataclass(frozen=True)
class IdentityPolicy:
    """Allowlisted namespaces and the sensitive subset among them."""

    allowlisted_namespaces: frozenset[str] = DEFAULT_SENSITIVE_NAMESPACES
    sensitive_namespaces: frozenset[str] = DEFAULT_SENSITIVE_NAMESPACES

    def __post_init__(self) -> None:
        for namespace in self.allowlisted_namespaces | self.sensitive_namespaces:
            if not _NAMESPACE_RE.match(namespace) or namespace == "hmac":
                raise ValueError(f"invalid identity namespace: {namespace!r}")
        if not self.sensitive_namespaces <= self.allowlisted_namespaces:
            raise ValueError(
                "sensitive namespaces must be allowlisted for identity matching"
            )


DEFAULT_IDENTITY_POLICY = IdentityPolicy()


@dataclass(frozen=True)
class CanonicalIdentityKey:
    """Parsed ``hmac:<version>:<scope>:<namespace>:<digest>`` key."""

    key_version: str
    scope_id: str
    namespace: str
    digest: str


def parse_canonical_identity_key(value: str) -> Optional[CanonicalIdentityKey]:
    """Parse a canonical HMAC key, or None if it is not well-formed.

    Scope ids may contain ``:``, so parsing anchors on the fixed
    fields at both ends: version second, namespace and digest last.
    """
    if not value.startswith(_CANONICAL_PREFIX):
        return None
    parts = value.split(":")
    if len(parts) < 5:
        return None
    version, namespace, digest = parts[1], parts[-2], parts[-1]
    scope_id = ":".join(parts[2:-2])
    if (
        not _KEY_VERSION_RE.match(version)
        or not _NAMESPACE_RE.match(namespace)
        or not _DIGEST_RE.match(digest)
        or not scope_id
    ):
        return None
    return CanonicalIdentityKey(
        key_version=version, scope_id=scope_id, namespace=namespace, digest=digest
    )


def _split_reference(reference: str) -> Optional[tuple[str, str]]:
    namespace, separator, value = reference.partition(":")
    if not separator or not namespace or not value:
        return None
    return namespace, value


def resolve_sensitive_identity(
    *,
    scope_id: str,
    namespace: str,
    normalized_value: str,
    policy: IdentityPolicy = DEFAULT_IDENTITY_POLICY,
    key_material: Optional[HmacKeyMaterial] = None,
    candidate_count: int = 1,
) -> IdentityMatchResult:
    """Resolve one sensitive identifier or raise ``IdentityDeniedError``.

    Identity that does not match denies: non-allowlisted namespace,
    ambiguous cardinality, empty value and missing key material all
    deny instead of degrading to a plaintext or null-identity write.
    """
    value = normalized_value.strip()
    if not value:
        raise IdentityDeniedError("empty_identifier")
    if namespace not in policy.sensitive_namespaces:
        raise IdentityDeniedError("namespace_not_sensitive_policy")
    result = evaluate_identity_match(
        scope_id=scope_id,
        namespace=namespace,
        normalized_value=value,
        allowlisted_namespaces=policy.allowlisted_namespaces,
        candidate_count=candidate_count,
        official_identifier=True,
        sensitive=True,
        hmac_key=key_material.key if key_material else None,
        hmac_key_version=key_material.version if key_material else None,
    )
    if result.dimension is None or result.canonical_key is None:
        raise IdentityDeniedError(result.reason)
    return result


def canonicalize_reference(
    reference: str,
    *,
    scope_id: str,
    policy: IdentityPolicy = DEFAULT_IDENTITY_POLICY,
    key_material: Optional[HmacKeyMaterial] = None,
    candidate_count: int = 1,
    max_length: int = _MAX_REFERENCE_LENGTH,
) -> tuple[str, Optional[IdentityMatchResult]]:
    """Canonicalize one entity reference for persistence.

    Returns ``(reference_to_persist, resolution_or_None)``. The
    resolution is present only when this call performed the identity
    match with the active key; pass-through references (non-sensitive
    or already canonical) return None and gain no confidence.
    """
    if reference.startswith(_CANONICAL_PREFIX):
        parsed = parse_canonical_identity_key(reference)
        if parsed is None:
            raise IdentityDeniedError("malformed_canonical_key")
        if parsed.scope_id != scope_id:
            raise IdentityDeniedError("canonical_key_scope_mismatch")
        if parsed.namespace not in policy.sensitive_namespaces:
            raise IdentityDeniedError("canonical_key_namespace_not_sensitive")
        return reference, None
    split = _split_reference(reference.strip())
    if split is None:
        # A bare sensitive namespace with no value ("official-id:")
        # is malformed identity, never a pass-through reference.
        bare = reference.strip().rstrip(":").lower()
        if bare in policy.sensitive_namespaces:
            raise IdentityDeniedError("empty_identifier")
        return reference, None
    namespace, value = split
    if namespace not in policy.sensitive_namespaces:
        # Case/whitespace variants of a sensitive namespace must not
        # smuggle plaintext past the gate ("Official-ID:...", padded).
        if namespace.strip().lower() in policy.sensitive_namespaces:
            raise IdentityDeniedError("sensitive_namespace_variant")
        return reference, None
    if reference != reference.strip():
        raise IdentityDeniedError("sensitive_namespace_variant")
    result = resolve_sensitive_identity(
        scope_id=scope_id,
        namespace=namespace,
        normalized_value=value,
        policy=policy,
        key_material=key_material,
        candidate_count=candidate_count,
    )
    canonical = result.canonical_key
    assert canonical is not None  # resolve_* denies instead of returning null
    if len(canonical) > max_length:
        raise IdentityDeniedError("canonical_key_too_long")
    return canonical, result


def canonicalize_assertion_identity(
    assertion: Assertion,
    *,
    policy: IdentityPolicy = DEFAULT_IDENTITY_POLICY,
    key_material: Optional[HmacKeyMaterial] = None,
    candidate_count: int = 1,
) -> Assertion:
    """Gate one assertion's entity identity before persistence.

    Sensitive plaintext becomes the HMAC canonical key and the
    identity dimension is stamped from the resolution. The
    idempotency key (and therefore the deterministic assertion id)
    is untouched, so replay remains insert-or-ignore.
    """
    canonical, result = canonicalize_reference(
        assertion.entity_id,
        scope_id=assertion.scope_id,
        policy=policy,
        key_material=key_material,
        candidate_count=candidate_count,
        max_length=_MAX_ENTITY_ID_LENGTH,
    )
    if result is None:
        return assertion
    profile = assertion.confidence or ObservationConfidenceProfile()
    stamped = profile.model_copy(
        update={"identity_match_confidence": result.dimension}
    )
    return assertion.model_copy(
        update={"entity_id": canonical, "confidence": stamped}
    )


def canonicalize_relation_identity(
    relation: Relation,
    *,
    policy: IdentityPolicy = DEFAULT_IDENTITY_POLICY,
    key_material: Optional[HmacKeyMaterial] = None,
) -> Relation:
    """Gate a relation's subject/object references before persistence."""
    subject, _ = canonicalize_reference(
        relation.subject_ref,
        scope_id=relation.scope_id,
        policy=policy,
        key_material=key_material,
    )
    object_ref, _ = canonicalize_reference(
        relation.object_ref,
        scope_id=relation.scope_id,
        policy=policy,
        key_material=key_material,
    )
    if subject == relation.subject_ref and object_ref == relation.object_ref:
        return relation
    if subject == object_ref:
        raise IdentityDeniedError("relation_subject_equals_object")
    return relation.model_copy(
        update={"subject_ref": subject, "object_ref": object_ref}
    )


def canonicalize_evaluation_identity(
    evaluation: LinkEvaluation,
    *,
    policy: IdentityPolicy = DEFAULT_IDENTITY_POLICY,
    key_material: Optional[HmacKeyMaterial] = None,
) -> LinkEvaluation:
    """Gate a link evaluation's subject references before persistence."""
    subjects = tuple(
        canonicalize_reference(
            ref,
            scope_id=evaluation.scope_id,
            policy=policy,
            key_material=key_material,
        )[0]
        for ref in evaluation.subject_refs
    )
    if subjects == evaluation.subject_refs:
        return evaluation
    return evaluation.model_copy(update={"subject_refs": subjects})


def prove_rotation_retirement(
    *,
    expected_canonical_keys: frozenset[str],
    rehash_map: Mapping[str, str],
    old_key_version: str,
    new_key_version: str,
    policy: IdentityPolicy = DEFAULT_IDENTITY_POLICY,
) -> HmacRotationProof:
    """Prove old-key retirement, or raise ``IdentityDeniedError``.

    ``expected_canonical_keys`` is the stored old-version set;
    ``rehash_map`` pairs each old canonical key with the new-version
    canonical key produced by re-hashing its source identifier under
    the new key. Retirement is allowed only when the domain proof is
    complete: every expected key rehashed, explicit distinct versions,
    scope and namespace preserved per pair. An empty expected set
    proves nothing and denies (domain rule), so a rotation over zero
    records can never retire a key by vacuity.
    """
    if not _KEY_VERSION_RE.match(old_key_version or "") or not _KEY_VERSION_RE.match(
        new_key_version or ""
    ):
        raise IdentityDeniedError("hmac_key_version_not_explicit")
    if old_key_version == new_key_version:
        raise IdentityDeniedError("hmac_rotation_same_version")
    for key in expected_canonical_keys:
        parsed = parse_canonical_identity_key(key)
        if (
            parsed is None
            or parsed.key_version != old_key_version
            or parsed.namespace not in policy.sensitive_namespaces
        ):
            raise IdentityDeniedError("rotation_expected_key_not_old_version")
    for old_key, new_key in rehash_map.items():
        old_parsed = parse_canonical_identity_key(old_key)
        new_parsed = parse_canonical_identity_key(new_key)
        if (
            old_parsed is None
            or new_parsed is None
            or old_parsed.key_version != old_key_version
            or new_parsed.key_version != new_key_version
            or old_parsed.scope_id != new_parsed.scope_id
            or old_parsed.namespace != new_parsed.namespace
            or new_parsed.namespace not in policy.sensitive_namespaces
        ):
            raise IdentityDeniedError("rotation_rehash_pair_invalid")
    proof = prove_hmac_rotation(
        expected_canonical_keys=expected_canonical_keys,
        rehashed_canonical_keys=frozenset(rehash_map),
    )
    if not proof.retire_old_key_allowed:
        raise IdentityDeniedError("hmac_rotation_proof_incomplete", proof=proof)
    return proof
