import pytest
from app.domain.models.capability_alias_registry import (
    AliasRegistryError,
    Capability,
    CapabilityAliasRegistry,
    DuplicateAliasError,
    UnknownAliasError,
)


def make_registry():
    registry = CapabilityAliasRegistry()
    registry.register_capability(
        Capability(
            capability_id="desktop.inspect",
            description="Inspect current desktop state",
        )
    )
    registry.register_alias("SCOPE-01", "desktop.inspect", "inspect_desktop")
    return registry


def test_alias_resolves_to_canonical_capability_and_intent():
    registry = make_registry()
    binding, capability = registry.resolve("SCOPE-01")
    assert binding.alias == "SCOPE-01"
    assert binding.intent == "inspect_desktop"
    assert binding.capability_id == "desktop.inspect"
    assert capability.capability_id == "desktop.inspect"


def test_unknown_alias_and_duplicate_alias_fail_closed():
    registry = make_registry()
    with pytest.raises(UnknownAliasError):
        registry.resolve("unknown")
    with pytest.raises(DuplicateAliasError):
        registry.register_alias("SCOPE-01", "desktop.inspect", "another_intent")


def test_alias_cannot_reference_an_unregistered_capability():
    registry = CapabilityAliasRegistry()
    with pytest.raises(UnknownAliasError):
        registry.register_alias("SCOPE-01", "desktop.inspect", "inspect_desktop")


def test_registry_rejects_unbounded_aliases_and_intents():
    registry = make_registry()
    with pytest.raises(AliasRegistryError, match="128 characters"):
        registry.resolve("x" * 129)
    with pytest.raises(AliasRegistryError, match="128 characters"):
        registry.register_alias("x" * 129, "desktop.inspect", "inspect_desktop")


def test_describe_returns_deterministic_canonical_mapping():
    registry = make_registry()
    registry.register_alias("desktop.check", "desktop.inspect", "check_desktop")
    items = registry.describe()
    assert [item["alias"] for item in items] == ["SCOPE-01", "desktop.check"]
    assert items[0] == {
        "alias": "SCOPE-01",
        "intent": "inspect_desktop",
        "capability_id": "desktop.inspect",
        "description": "Inspect current desktop state",
    }


def test_registry_normalizes_capability_metadata():
    registry = CapabilityAliasRegistry()
    registry.register_capability(
        Capability(
            capability_id=" desktop.inspect ",
            description=" Inspect current desktop state ",
        )
    )
    registry.register_alias(" inspect ", "desktop.inspect", " inspect_desktop ")

    binding, capability = registry.resolve("inspect")
    assert binding.alias == "inspect"
    assert binding.intent == "inspect_desktop"
    assert capability.capability_id == "desktop.inspect"
    assert capability.description == "Inspect current desktop state"
