from datetime import datetime, timedelta, timezone

import pytest

from app.domain.intelligence.source_scope_policy import (
    PublicEvidenceReference,
    ScopeClass,
    ScopeDecisionReason,
    ScopeDecisionStatus,
    ScopeReference,
    SourceScopeDecision,
    SourceScopeDefinition,
    SourceScopePolicy,
    TrustedScopeContext,
    VisibilityClass,
)


NOW = datetime(2026, 12, 6, 16, 0, tzinfo=timezone.utc)
POLICY_ID = "jarvis.source-scope"
POLICY_VERSION = "v1"
GLOBAL_SCOPE_ID = "scope_global_7f3a9d"


def source(
    source_id="public_feed",
    *,
    scope_class=ScopeClass.GLOBAL,
    visibility=VisibilityClass.PUBLIC,
    projection_allowed=True,
    namespaces=(),
    retention_policy_id="retention-90d",
    sensitivity_class="public",
):
    return SourceScopeDefinition(
        source_id=source_id,
        scope_class=scope_class,
        visibility=visibility,
        projection_allowed=projection_allowed,
        shared_identity_namespaces=frozenset(namespaces),
        retention_policy_id=retention_policy_id,
        sensitivity_class=sensitivity_class,
    )


def policy(
    *sources,
    global_scope_id=GLOBAL_SCOPE_ID,
    policy_version=POLICY_VERSION,
    valid_from=NOW - timedelta(hours=1),
    valid_until=NOW + timedelta(hours=1),
):
    return SourceScopePolicy(
        policy_id=POLICY_ID,
        policy_version=policy_version,
        sources=tuple(sources),
        global_scope_id=global_scope_id,
        valid_from=valid_from,
        valid_until=valid_until,
    )


def trusted_context(
    *,
    scope_class=ScopeClass.USER,
    scope_id="user_opaque_01",
    authorized_source_ids=("private_feed",),
    policy_id=POLICY_ID,
    policy_version=POLICY_VERSION,
    issued_at=NOW - timedelta(minutes=5),
    expires_at=NOW + timedelta(minutes=5),
):
    return TrustedScopeContext(
        policy_id=policy_id,
        policy_version=policy_version,
        principal_id="principal_opaque_01",
        authorization_id="authorization_opaque_01",
        scope=ScopeReference(scope_class=scope_class, scope_id=scope_id),
        authorized_source_ids=frozenset(authorized_source_ids),
        issued_at=issued_at,
        expires_at=expires_at,
    )


def test_scope_taxonomy_is_explicit_and_has_no_implicit_hierarchy():
    assert {item.value for item in ScopeClass} == {
        "global",
        "tenant",
        "user",
        "device",
        "site",
        "case",
    }


def test_global_source_requires_explicit_public_policy_and_uses_opaque_global_scope():
    decision = policy(source("public_feed")).classify("public_feed", now=NOW)

    assert decision.status is ScopeDecisionStatus.AUTHORIZED
    assert decision.scope == ScopeReference(scope_class=ScopeClass.GLOBAL, scope_id=GLOBAL_SCOPE_ID)
    assert decision.visibility is VisibilityClass.PUBLIC
    assert decision.projection_allowed is True
    assert decision.public_read_only_reference_allowed is True
    assert decision.shared_identity_namespaces == frozenset()


def test_unknown_source_is_quarantined_instead_of_defaulting_to_global():
    decision = policy(source("known_feed")).classify("unlisted_feed", now=NOW)

    assert decision.status is ScopeDecisionStatus.QUARANTINED
    assert decision.reason is ScopeDecisionReason.UNKNOWN_SOURCE
    assert decision.scope is None
    assert decision.projection_allowed is False


def test_missing_policy_has_an_explicit_quarantine_decision():
    decision = SourceScopeDecision.missing_policy("public_feed")

    assert decision.status is ScopeDecisionStatus.QUARANTINED
    assert decision.reason is ScopeDecisionReason.POLICY_MISSING
    assert decision.policy_id is None
    assert decision.policy_version is None
    assert decision.scope is None


def test_private_source_without_trusted_context_is_quarantined():
    private_source = source(
        "private_feed",
        scope_class=ScopeClass.USER,
        visibility=VisibilityClass.PRIVATE,
        sensitivity_class="personal",
    )

    decision = policy(private_source).classify("private_feed", now=NOW)

    assert decision.status is ScopeDecisionStatus.QUARANTINED
    assert decision.reason is ScopeDecisionReason.TRUSTED_CONTEXT_REQUIRED
    assert decision.scope is None


def test_private_source_uses_only_the_exact_trusted_scope_reference():
    private_source = source(
        "private_feed",
        scope_class=ScopeClass.USER,
        visibility=VisibilityClass.PRIVATE,
        sensitivity_class="personal",
    )

    decision = policy(private_source).classify(
        "private_feed",
        context=trusted_context(scope_class=ScopeClass.USER, scope_id="user_opaque_02"),
        now=NOW,
    )

    assert decision.status is ScopeDecisionStatus.AUTHORIZED
    assert decision.scope == ScopeReference(scope_class=ScopeClass.USER, scope_id="user_opaque_02")
    assert decision.public_read_only_reference_allowed is False


def test_scope_classes_do_not_inherit_authority_from_each_other():
    private_source = source(
        "user_feed",
        scope_class=ScopeClass.USER,
        visibility=VisibilityClass.PRIVATE,
        sensitivity_class="personal",
    )

    decision = policy(private_source).classify(
        "user_feed",
        context=trusted_context(scope_class=ScopeClass.TENANT),
        now=NOW,
    )

    assert decision.status is ScopeDecisionStatus.QUARANTINED
    assert decision.reason is ScopeDecisionReason.SCOPE_CLASS_MISMATCH


def test_principal_must_have_an_explicit_grant_for_the_source():
    private_source = source(
        "private_feed",
        scope_class=ScopeClass.USER,
        visibility=VisibilityClass.PRIVATE,
        sensitivity_class="personal",
    )

    decision = policy(private_source).classify(
        "private_feed",
        context=trusted_context(authorized_source_ids=("other_feed",)),
        now=NOW,
    )

    assert decision.status is ScopeDecisionStatus.QUARANTINED
    assert decision.reason is ScopeDecisionReason.SOURCE_NOT_GRANTED


@pytest.mark.parametrize(
    ("context", "reason"),
    [
        (
            trusted_context(policy_version="v0"),
            ScopeDecisionReason.CONTEXT_POLICY_MISMATCH,
        ),
        (
            trusted_context(policy_id="other-policy"),
            ScopeDecisionReason.CONTEXT_POLICY_MISMATCH,
        ),
        (
            trusted_context(expires_at=NOW),
            ScopeDecisionReason.CONTEXT_EXPIRED,
        ),
        (
            trusted_context(issued_at=NOW + timedelta(seconds=1)),
            ScopeDecisionReason.CONTEXT_NOT_YET_VALID,
        ),
    ],
)
def test_stale_or_mismatched_trusted_context_is_quarantined(context, reason):
    private_source = source(
        "private_feed",
        scope_class=ScopeClass.USER,
        visibility=VisibilityClass.PRIVATE,
        sensitivity_class="personal",
    )

    decision = policy(private_source).classify(
        "private_feed",
        context=context,
        now=NOW,
    )

    assert decision.status is ScopeDecisionStatus.QUARANTINED
    assert decision.reason is reason


def test_expired_policy_is_quarantined():
    current = policy(
        source("public_feed"),
        valid_until=NOW,
    )

    decision = current.classify("public_feed", now=NOW)

    assert decision.status is ScopeDecisionStatus.QUARANTINED
    assert decision.reason is ScopeDecisionReason.POLICY_EXPIRED


def test_policy_not_yet_valid_is_quarantined():
    current = policy(
        source("public_feed"),
        valid_from=NOW + timedelta(seconds=1),
    )

    decision = current.classify("public_feed", now=NOW)

    assert decision.status is ScopeDecisionStatus.QUARANTINED
    assert decision.reason is ScopeDecisionReason.POLICY_NOT_YET_VALID


def test_conflicting_duplicate_source_definitions_are_quarantined():
    current = policy(
        source("same_feed"),
        source(
            "same_feed",
            scope_class=ScopeClass.USER,
            visibility=VisibilityClass.PRIVATE,
            sensitivity_class="personal",
        ),
    )

    decision = current.classify("same_feed", now=NOW)

    assert decision.status is ScopeDecisionStatus.QUARANTINED
    assert decision.reason is ScopeDecisionReason.SOURCE_POLICY_CONFLICT


@pytest.mark.parametrize(
    ("definition", "reason"),
    [
        (
            source("missing_retention", retention_policy_id=None),
            ScopeDecisionReason.RETENTION_POLICY_MISSING,
        ),
        (
            source("missing_sensitivity", sensitivity_class=None),
            ScopeDecisionReason.SENSITIVITY_CLASS_MISSING,
        ),
    ],
)
def test_missing_retention_or_sensitivity_policy_quarantines_source(definition, reason):
    decision = policy(definition).classify(definition.source_id, now=NOW)

    assert decision.status is ScopeDecisionStatus.QUARANTINED
    assert decision.reason is reason
    assert decision.scope is None


def test_global_scope_without_opaque_global_id_is_quarantined():
    current = policy(source("public_feed"), global_scope_id=None)

    decision = current.classify("public_feed", now=NOW)

    assert decision.status is ScopeDecisionStatus.QUARANTINED
    assert decision.reason is ScopeDecisionReason.GLOBAL_SCOPE_ID_MISSING


def test_global_source_with_non_public_visibility_is_quarantined():
    definition = source("bad_global", visibility=VisibilityClass.PRIVATE)

    decision = policy(definition).classify("bad_global", now=NOW)

    assert decision.status is ScopeDecisionStatus.QUARANTINED
    assert decision.reason is ScopeDecisionReason.GLOBAL_VISIBILITY_MISMATCH


def test_private_source_cannot_be_declared_public():
    definition = source(
        "bad_private",
        scope_class=ScopeClass.CASE,
        visibility=VisibilityClass.PUBLIC,
        sensitivity_class="personal",
    )

    decision = policy(definition).classify(
        "bad_private",
        context=trusted_context(
            scope_class=ScopeClass.CASE,
            scope_id="case_opaque_01",
            authorized_source_ids=("bad_private",),
        ),
        now=NOW,
    )

    assert decision.status is ScopeDecisionStatus.QUARANTINED
    assert decision.reason is ScopeDecisionReason.PRIVATE_VISIBILITY_MISMATCH


def test_shared_identity_namespaces_are_returned_only_from_source_allowlist():
    definition = source(
        "public_feed",
        namespaces=("urn:jarvis:public:aircraft",),
    )

    decision = policy(definition).classify("public_feed", now=NOW)

    assert decision.shared_identity_namespaces == frozenset(
        {"urn:jarvis:public:aircraft"}
    )


def test_projection_disabled_source_cannot_emit_shared_identity_namespaces():
    definition = source(
        "read_only_feed",
        projection_allowed=False,
        namespaces=("urn:jarvis:public:aircraft",),
    )

    decision = policy(definition).classify("read_only_feed", now=NOW)

    assert decision.status is ScopeDecisionStatus.AUTHORIZED
    assert decision.projection_allowed is False
    assert decision.shared_identity_namespaces == frozenset()
    assert decision.public_read_only_reference_allowed is True


def test_global_public_evidence_can_be_referenced_read_only_from_private_scope():
    current = policy(source("public_feed"))
    source_decision = current.classify("public_feed", now=NOW)
    target = trusted_context(
        scope_class=ScopeClass.CASE,
        scope_id="case_opaque_09",
        authorized_source_ids=(),
    )

    reference = current.authorize_public_reference(
        source_decision,
        target_context=target,
        now=NOW,
    )

    assert isinstance(reference, PublicEvidenceReference)
    assert reference.source_scope == ScopeReference(scope_class=ScopeClass.GLOBAL, scope_id=GLOBAL_SCOPE_ID)
    assert reference.target_scope == target.scope
    assert reference.read_only is True
    assert reference.identity_merge_allowed is False


def test_private_source_decision_cannot_be_used_as_public_evidence():
    private_source = source(
        "private_feed",
        scope_class=ScopeClass.USER,
        visibility=VisibilityClass.PRIVATE,
        sensitivity_class="personal",
    )
    current = policy(private_source)
    source_decision = current.classify(
        "private_feed",
        context=trusted_context(),
        now=NOW,
    )

    reference = current.authorize_public_reference(
        source_decision,
        target_context=trusted_context(scope_id="user_opaque_02"),
        now=NOW,
    )

    assert reference is None


def test_public_evidence_reference_requires_a_private_target_scope():
    current = policy(source("public_feed"))
    source_decision = current.classify("public_feed", now=NOW)

    reference = current.authorize_public_reference(
        source_decision,
        target_context=trusted_context(
            scope_class=ScopeClass.GLOBAL,
            scope_id=GLOBAL_SCOPE_ID,
            authorized_source_ids=(),
        ),
        now=NOW,
    )

    assert reference is None


def test_public_evidence_reference_rejects_expired_target_context():
    current = policy(source("public_feed"))
    source_decision = current.classify("public_feed", now=NOW)
    target = trusted_context(expires_at=NOW)

    reference = current.authorize_public_reference(
        source_decision,
        target_context=target,
        now=NOW,
    )

    assert reference is None


def test_invalid_evaluation_time_fails_closed():
    decision = policy(source("public_feed")).classify(
        "public_feed",
        now=datetime(2026, 12, 6, 16, 0),
    )

    assert decision.status is ScopeDecisionStatus.QUARANTINED
    assert decision.reason is ScopeDecisionReason.INVALID_EVALUATION_TIME



def test_classification_never_accepts_a_provider_supplied_scope_id():
    import inspect

    parameters = inspect.signature(SourceScopePolicy.classify).parameters

    assert "scope_id" not in parameters
    assert "owner_id" not in parameters


def test_public_evidence_reference_rejects_target_context_from_another_policy():
    current = policy(source("public_feed"))
    source_decision = current.classify("public_feed", now=NOW)
    target = trusted_context(
        scope_class=ScopeClass.TENANT,
        scope_id="tenant_opaque_02",
        authorized_source_ids=(),
        policy_id="other-policy",
    )

    reference = current.authorize_public_reference(
        source_decision,
        target_context=target,
        now=NOW,
    )

    assert reference is None
