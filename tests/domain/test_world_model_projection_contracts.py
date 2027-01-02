from datetime import datetime, timedelta, timezone

import pytest

from app.domain.intelligence.contracts import (
    IntelligenceEvidence,
    IntelligenceObservation,
)
from app.domain.intelligence.world_model import (
    CanonicalIdentityClaim,
    WorldModelProjector,
)


NOW = datetime(2026, 12, 1, 12, 0, tzinfo=timezone.utc)
SNAPSHOT_HASH = "a" * 64


def observation(
    source_id: str,
    entity_id: str,
    *,
    callsign: str = "SHARED-CALLSIGN",
    entity_type: str = "aircraft",
    observed_at: datetime = NOW,
) -> IntelligenceObservation:
    return IntelligenceObservation(
        observation_id=f"{source_id}:{entity_id}:{observed_at.isoformat()}",
        source_id=source_id,
        entity_type=entity_type,
        entity_id=entity_id,
        observed_at=observed_at,
        attributes={"callsign": callsign},
        evidence=(
            IntelligenceEvidence(
                source_id=source_id,
                source_name=source_id,
                url="https://example.org/source",
                collected_at=NOW,
                license_or_terms="Test fixture",
            ),
        ),
    )


def projector(*, version: str = "1", namespaces=()):
    return WorldModelProjector(
        projector_id="jarvis.world-model",
        projector_version=version,
        shared_identity_namespaces=frozenset(namespaces),
    )


def test_replaying_the_same_snapshot_with_the_same_projector_is_identical():
    current = projector()
    item = observation("provider-a", "asset-1")

    first = current.project(
        item,
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
    )
    replay = current.project(
        item,
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
    )

    assert replay == first
    assert replay.idempotency_key == first.idempotency_key


def test_provider_specific_ids_are_not_merged_across_sources():
    current = projector()
    first = current.project(
        observation("provider-a", "same-id"),
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
    )
    second = current.project(
        observation("provider-b", "same-id"),
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
    )

    assert first.entity_id != second.entity_id
    assert first.identity_kind == "provider"
    assert second.identity_kind == "provider"


def test_provider_namespace_encoding_prevents_delimiter_collisions():
    current = projector()
    first = current.project(
        observation("provider:feed", "same-id"),
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
    )
    second = current.project(
        observation("provider", "same-id", entity_type="feed:aircraft"),
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
    )

    assert first.identity_namespace != second.identity_namespace
    assert first.entity_id != second.entity_id


def test_idempotency_key_normalizes_equivalent_instants_to_utc():
    current = projector()
    utc_observation = observation("provider-a", "asset-1", observed_at=NOW)
    offset_observation = observation(
        "provider-a",
        "asset-1",
        observed_at=NOW.astimezone(timezone(timedelta(hours=2))),
    )

    utc_projection = current.project(
        utc_observation,
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
    )
    offset_projection = current.project(
        offset_observation,
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
    )

    assert utc_projection.idempotency_key == offset_projection.idempotency_key


def test_explicit_allowlisted_identity_can_link_two_sources_to_one_entity():
    namespace = "urn:jarvis:aircraft:icao24"
    current = projector(namespaces=(namespace,))
    claim = CanonicalIdentityClaim(
        namespace=namespace,
        key_digest="b" * 64,
        method="trusted-provider-identifier",
        version="1",
    )

    first = current.project(
        observation("provider-a", "local-a"),
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
        identity_claim=claim,
    )
    second = current.project(
        observation("provider-b", "local-b"),
        scope_id="scope:user:1",
        snapshot_content_hash="c" * 64,
        identity_claim=claim,
    )

    assert first.entity_id == second.entity_id
    assert first.identity_kind == "shared"
    assert second.identity_kind == "shared"


def test_unapproved_shared_namespace_is_rejected():
    current = projector(namespaces=("urn:jarvis:approved",))
    claim = CanonicalIdentityClaim(
        namespace="urn:jarvis:not-approved",
        key_digest="b" * 64,
        method="external-claim",
        version="1",
    )

    with pytest.raises(ValueError, match="namespace is not allowlisted"):
        current.project(
            observation("provider-a", "local-a"),
            scope_id="scope:user:1",
            snapshot_content_hash=SNAPSHOT_HASH,
            identity_claim=claim,
        )


def test_same_identity_in_different_scopes_never_shares_entity():
    current = projector()
    item = observation("provider-a", "same-id")

    first = current.project(
        item,
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
    )
    second = current.project(
        item,
        scope_id="scope:user:2",
        snapshot_content_hash=SNAPSHOT_HASH,
    )

    assert first.entity_id != second.entity_id


def test_reusable_alias_attributes_do_not_drive_identity_resolution():
    current = projector()
    first = current.project(
        observation("provider-a", "asset-1", callsign="REUSED"),
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
    )
    second = current.project(
        observation("provider-a", "asset-2", callsign="REUSED"),
        scope_id="scope:user:1",
        snapshot_content_hash="c" * 64,
    )

    assert first.entity_id != second.entity_id


def test_projector_version_changes_projection_key_not_entity_identity():
    item = observation("provider-a", "asset-1")
    first = projector(version="1").project(
        item,
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
    )
    second = projector(version="2").project(
        item,
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
    )

    assert first.entity_id == second.entity_id
    assert first.idempotency_key != second.idempotency_key


def test_identity_resolution_version_is_part_of_projection_idempotency():
    namespace = "urn:jarvis:aircraft:icao24"
    item = observation("provider-a", "local-a")
    current = projector(namespaces=(namespace,))
    first = CanonicalIdentityClaim(
        namespace=namespace,
        key_digest="b" * 64,
        method="trusted-provider-identifier",
        version="1",
    )
    revised = CanonicalIdentityClaim(
        namespace=namespace,
        key_digest="b" * 64,
        method="independently-verified-provider-identifier",
        version="2",
    )

    original_projection = current.project(
        item,
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
        identity_claim=first,
    )
    revised_projection = current.project(
        item,
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
        identity_claim=revised,
    )

    assert original_projection.entity_id == revised_projection.entity_id
    assert (
        original_projection.idempotency_key
        != revised_projection.idempotency_key
    )


@pytest.mark.parametrize(
    ("scope_id", "message"),
    [
        ("", "scope_id must not be blank"),
        ("   ", "scope_id must not be blank"),
        ("s" * 201, "scope_id must be <= 200 characters"),
    ],
)
def test_projector_rejects_invalid_scope_ids(scope_id, message):
    with pytest.raises(ValueError, match=message):
        projector().project(
            observation("provider-a", "asset-1"),
            scope_id=scope_id,
            snapshot_content_hash=SNAPSHOT_HASH,
        )


@pytest.mark.parametrize(
    "snapshot_hash",
    ["", "A" * 64, "a" * 63, "g" * 64],
)
def test_projector_rejects_noncanonical_snapshot_hashes(snapshot_hash):
    with pytest.raises(ValueError, match="lowercase SHA-256 digest"):
        projector().project(
            observation("provider-a", "asset-1"),
            scope_id="scope:user:1",
            snapshot_content_hash=snapshot_hash,
        )


def test_projector_rejects_naive_observation_timestamps():
    item = observation(
        "provider-a",
        "asset-1",
        observed_at=datetime(2026, 12, 1, 12, 0),
    )

    with pytest.raises(ValueError, match="timezone-aware"):
        projector().project(
            item,
            scope_id="scope:user:1",
            snapshot_content_hash=SNAPSHOT_HASH,
        )


@pytest.mark.parametrize(
    ("projector_id", "projector_version", "message"),
    [
        ("", "1", "projector_id must not be blank"),
        ("   ", "1", "projector_id must not be blank"),
        ("jarvis.world-model", "", "projector_version must not be blank"),
        ("jarvis.world-model", "   ", "projector_version must not be blank"),
    ],
)
def test_projector_rejects_blank_identity_metadata(
    projector_id, projector_version, message
):
    with pytest.raises(ValueError, match=message):
        WorldModelProjector(
            projector_id=projector_id,
            projector_version=projector_version,
        )


def test_canonical_identity_claim_rejects_malformed_digest():
    from pydantic import ValidationError

    with pytest.raises(ValidationError):
        CanonicalIdentityClaim(
            namespace="urn:jarvis:aircraft:icao24",
            key_digest="not-a-sha256-digest",
            method="trusted-provider-identifier",
            version="1",
        )


def test_projection_contract_is_immutable_and_forbids_extra_fields():
    from pydantic import ValidationError

    from app.domain.intelligence.world_model import WorldModelProjection

    projection = projector().project(
        observation("provider-a", "asset-1"),
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
    )

    with pytest.raises(ValidationError):
        projection.scope_id = "scope:user:2"

    with pytest.raises(ValidationError):
        WorldModelProjection.model_validate(
            {**projection.model_dump(), "unreviewed_field": "must be rejected"}
        )


@pytest.mark.parametrize(
    "field",
    ["entity_id", "identity_id", "idempotency_key", "identity_key_digest"],
)
def test_projection_rejects_forged_derived_identifiers(field):
    from pydantic import ValidationError

    from app.domain.intelligence.world_model import WorldModelProjection

    projection = projector().project(
        observation("provider-a", "asset-1"),
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
    )
    forged = projection.model_dump()
    if field in ("entity_id", "identity_id"):
        prefix = field.split("_")[0]
        forged[field] = f"{prefix}:{'b' * 64}"
    else:
        forged[field] = "b" * 64

    with pytest.raises(ValidationError):
        WorldModelProjection.model_validate(forged)


def test_projection_round_trip_through_model_dump_still_validates():
    from app.domain.intelligence.world_model import WorldModelProjection

    projection = projector().project(
        observation("provider-a", "asset-1"),
        scope_id="scope:user:1",
        snapshot_content_hash=SNAPSHOT_HASH,
    )
    assert (
        WorldModelProjection.model_validate(projection.model_dump())
        == projection
    )
