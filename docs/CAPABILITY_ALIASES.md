# Capability aliases and semantic action names

## Purpose

JARVIS can use compact internal aliases for UI controls, tools, actions, and higher-level intents without coupling plans to visible button labels. Aliases are a naming and normalization layer only: they do not hide the canonical capability from authorization, confirmation, execution, or audit.

## Model

- **Alias**: stable internal handle such as `cnpj.search`.
- **Intent**: semantic purpose, such as `company_search`.
- **Canonical capability ID**: stable operation identity, such as `prospecting.cnpj.read`.
- **Permission**: requirement evaluated against the canonical capability and the selected `ToolManifest`.
- **Implementation**: resolved by the existing `ToolRegistry` and dispatcher; it is not stored in the alias registry.
- **Audit event**: records alias, intent, canonical capability, tool, and outcome.

An alias never grants permission. A denied operation remains denied regardless of its alias. A canonical capability must still be declared by the selected tool manifest, and the alias permission must match the manifest permission.

## Example

```python
from app.domain.models.capability_alias_registry import (
    Capability,
    CapabilityAliasRegistry,
)

registry = CapabilityAliasRegistry()
registry.register_capability(
    Capability(
        capability_id="prospecting.cnpj.read",
        description="Read public company and CNPJ records",
    )
)
registry.register_alias(
    "cnpj.search", "prospecting.cnpj.read", "company_search"
)

binding, capability = registry.resolve("cnpj.search")
assert binding.alias == "cnpj.search"
assert capability.capability_id == "prospecting.cnpj.read"

# The host-owned dispatcher performs authorization and adapter resolution.
# It records capability_alias, capability_intent and capability_id in its audit event.
```

## Execution contract

1. Resolve the intent alias to registered canonical capability metadata.
2. Require the canonical capability to be declared by the selected `ToolManifest`.
3. Require the selected manifest to declare the canonical capability.
4. Authorize the canonical capability with the host-owned policy; aliases never grant permission or confirmation.
5. Resolve and execute the implementation through the existing dispatcher/registry.
6. Audit alias, intent, canonical capability ID and outcome without arguments, secrets or outputs.
7. Verify the workflow postcondition independently; handler completion alone does not prove the requested state was achieved.

The alias registry has no handler, permission policy, approval logic, or host implementation. `ToolManifest` and `ToolDispatcher` remain the only execution and authorization boundary for manifest-backed tools.
