"""Semantic aliases for canonical capabilities.

This registry owns names only. ToolManifest, the host authorization policy and
ToolDispatcher remain the sources of execution policy and implementation.
"""
from __future__ import annotations

from dataclasses import dataclass


class AliasRegistryError(ValueError):
    """Base error for invalid capability alias registry operations."""


class DuplicateAliasError(AliasRegistryError):
    """Raised when an alias or canonical capability is registered twice."""


class UnknownAliasError(AliasRegistryError):
    """Raised when an alias cannot be resolved."""


@dataclass(frozen=True)
class Capability:
    """Canonical capability metadata, independent of host implementation."""

    capability_id: str
    description: str


@dataclass(frozen=True)
class AliasBinding:
    """Stable semantic alias mapped to one canonical capability."""

    alias: str
    capability_id: str
    intent: str


class CapabilityAliasRegistry:
    """Resolve intent aliases without owning policy or execution."""

    def __init__(self) -> None:
        self._capabilities: dict[str, Capability] = {}
        self._aliases: dict[str, AliasBinding] = {}

    @staticmethod
    def _validate_name(value: str, label: str) -> str:
        if not isinstance(value, str) or not value.strip():
            raise AliasRegistryError(f"{label} must be a non-empty string")
        normalized = value.strip()
        if len(normalized) > 128:
            raise AliasRegistryError(f"{label} must be at most 128 characters")
        return normalized

    def register_capability(self, capability: Capability) -> None:
        capability_id = self._validate_name(capability.capability_id, "capability_id")
        if not isinstance(capability.description, str) or not capability.description.strip():
            raise AliasRegistryError("description must be a non-empty string")
        description = capability.description.strip()
        if len(description) > 512:
            raise AliasRegistryError("description must be at most 512 characters")
        if capability_id in self._capabilities:
            raise DuplicateAliasError(f"Capability already registered: {capability_id}")
        self._capabilities[capability_id] = Capability(capability_id, description)

    def register_alias(self, alias: str, capability_id: str, intent: str) -> AliasBinding:
        alias = self._validate_name(alias, "alias")
        capability_id = self._validate_name(capability_id, "capability_id")
        intent = self._validate_name(intent, "intent")
        if alias in self._aliases:
            raise DuplicateAliasError(f"Alias already registered: {alias}")
        if capability_id not in self._capabilities:
            raise UnknownAliasError(f"Unknown capability: {capability_id}")
        binding = AliasBinding(alias, capability_id, intent)
        self._aliases[alias] = binding
        return binding

    def resolve(self, alias: str) -> tuple[AliasBinding, Capability]:
        alias = self._validate_name(alias, "alias")
        binding = self._aliases.get(alias)
        if binding is None:
            raise UnknownAliasError(f"Unknown capability alias: {alias}")
        return binding, self._capabilities[binding.capability_id]

    def describe(self) -> list[dict[str, str]]:
        return [
            {
                "alias": binding.alias,
                "intent": binding.intent,
                "capability_id": binding.capability_id,
                "description": self._capabilities[binding.capability_id].description,
            }
            for binding in sorted(self._aliases.values(), key=lambda item: item.alias)
        ]
