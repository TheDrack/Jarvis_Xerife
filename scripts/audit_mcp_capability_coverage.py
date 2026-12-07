#!/usr/bin/env python3
"""Build a read-only AST inventory of MCP tools and manifest-backed capabilities.

No application modules, adapters, credentials, or network clients are imported.
"""
from __future__ import annotations

import argparse
import ast
import json
from dataclasses import dataclass
from pathlib import Path
from typing import Any

SERVER_HOSTS = {
    "app/adapters/edge/jarvis_android_mcp.py": "host:android-termux",
    "app/adapters/edge/jarvis_desktop_mcp.py": "host:windows-workstation",
}


@dataclass
class ModuleInfo:
    path: Path
    module_name: str
    tree: ast.Module
    constants: dict[str, str]
    imports: dict[str, tuple[str, str | None]]


def _module_name(root: Path, path: Path) -> str:
    parts = path.relative_to(root).with_suffix("").parts
    if parts and parts[-1] == "__init__":
        parts = parts[:-1]
    return ".".join(parts)


def _is_tool_decorator(node: ast.expr) -> bool:
    target = node.func if isinstance(node, ast.Call) else node
    return isinstance(target, ast.Attribute) and target.attr == "tool"


def _tool_name(node: ast.FunctionDef | ast.AsyncFunctionDef) -> str:
    for decorator in node.decorator_list:
        if not _is_tool_decorator(decorator) or not isinstance(decorator, ast.Call):
            continue
        for keyword in decorator.keywords:
            if keyword.arg == "name" and isinstance(keyword.value, ast.Constant):
                if isinstance(keyword.value.value, str):
                    return keyword.value.value
        if decorator.args and isinstance(decorator.args[0], ast.Constant):
            value = decorator.args[0].value
            if isinstance(value, str):
                return value
    return node.name


def _load_modules(root: Path) -> dict[str, ModuleInfo]:
    modules: dict[str, ModuleInfo] = {}
    for path in sorted((root / "app").rglob("*.py")):
        try:
            source = path.read_text(encoding="utf-8")
            tree = ast.parse(source, filename=str(path))
        except (OSError, SyntaxError, UnicodeError):
            continue
        constants: dict[str, str] = {}
        imports: dict[str, tuple[str, str | None]] = {}
        for node in tree.body:
            if isinstance(node, ast.Assign) and isinstance(node.value, ast.Constant):
                if isinstance(node.value.value, str):
                    for target in node.targets:
                        if isinstance(target, ast.Name):
                            constants[target.id] = node.value.value
            elif isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name):
                if isinstance(node.value, ast.Constant) and isinstance(node.value.value, str):
                    constants[node.target.id] = node.value.value
            elif isinstance(node, ast.ImportFrom) and node.module:
                for alias in node.names:
                    imports[alias.asname or alias.name] = (node.module, alias.name)
            elif isinstance(node, ast.Import):
                for alias in node.names:
                    local = alias.asname or alias.name.split(".")[0]
                    imports[local] = (alias.name, None)
        module_name = _module_name(root, path)
        modules[module_name] = ModuleInfo(path, module_name, tree, constants, imports)
    return modules


def _resolve_imported_constant(
    module_name: str,
    symbol: str,
    modules: dict[str, ModuleInfo],
    seen: set[tuple[str, str]],
) -> str | None:
    marker = (module_name, symbol)
    if marker in seen:
        return None
    seen.add(marker)
    target = modules.get(module_name)
    if target is None:
        return None
    if symbol in target.constants:
        return target.constants[symbol]
    imported = target.imports.get(symbol)
    if imported and imported[1]:
        return _resolve_imported_constant(imported[0], imported[1], modules, seen)
    return None


def _resolve_string(
    expression: ast.expr,
    module: ModuleInfo,
    modules: dict[str, ModuleInfo],
    seen: set[tuple[str, str]] | None = None,
) -> str | None:
    seen = seen or set()
    if isinstance(expression, ast.Constant) and isinstance(expression.value, str):
        return expression.value
    if isinstance(expression, ast.Name):
        if expression.id in module.constants:
            return module.constants[expression.id]
        imported = module.imports.get(expression.id)
        if imported and imported[1]:
            return _resolve_imported_constant(
                imported[0], imported[1], modules, seen
            )
        return None
    if isinstance(expression, ast.Attribute) and isinstance(expression.value, ast.Name):
        imported = module.imports.get(expression.value.id)
        if imported and imported[1] is None:
            target = modules.get(imported[0])
            if target:
                return target.constants.get(expression.attr)
    return None


def _dict_tool_id(
    expression: ast.expr,
    module: ModuleInfo,
    modules: dict[str, ModuleInfo],
) -> str | None:
    if not isinstance(expression, ast.Dict):
        return None
    for key, value in zip(expression.keys, expression.values, strict=True):
        if isinstance(key, ast.Constant) and key.value == "tool_id":
            return _resolve_string(value, module, modules)
    return None


def _manifest_tool_ids(
    function: ast.FunctionDef | ast.AsyncFunctionDef,
    module: ModuleInfo,
    modules: dict[str, ModuleInfo],
    manifest_ids: set[str],
) -> list[str]:
    found: set[str] = set()
    for node in ast.walk(function):
        if not isinstance(node, ast.Call):
            continue
        call_name = node.func.id if isinstance(node.func, ast.Name) else (
            node.func.attr if isinstance(node.func, ast.Attribute) else ""
        )
        for keyword in node.keywords:
            if keyword.arg == "tool_id":
                value = _resolve_string(keyword.value, module, modules)
                if value in manifest_ids:
                    found.add(value)
        if call_name in {"dispatch", "dispatch_async", "ToolRequest"}:
            for argument in node.args:
                value = _dict_tool_id(argument, module, modules)
                if value in manifest_ids:
                    found.add(value)
    return sorted(found)


def _tool_functions(module: ModuleInfo):
    def visit(node: ast.AST, registration_function: str | None = None):
        for child in ast.iter_child_nodes(node):
            if isinstance(child, (ast.FunctionDef, ast.AsyncFunctionDef)):
                if any(_is_tool_decorator(item) for item in child.decorator_list):
                    yield child, registration_function
                parent = registration_function or child.name
                yield from visit(child, parent)
            else:
                yield from visit(child, registration_function)

    yield from visit(module.tree)


def _called_names(tree: ast.Module) -> set[str]:
    names: set[str] = set()
    for node in ast.walk(tree):
        if not isinstance(node, ast.Call):
            continue
        if isinstance(node.func, ast.Name):
            names.add(node.func.id)
        elif isinstance(node.func, ast.Attribute):
            names.add(node.func.attr)
    return names


def _server_roots(root: Path, modules: dict[str, ModuleInfo]):
    roots = []
    for module in modules.values():
        if any(
            isinstance(node, ast.Call)
            and isinstance(node.func, ast.Name)
            and node.func.id == "FastMCP"
            for node in ast.walk(module.tree)
        ):
            relative = module.path.relative_to(root).as_posix()
            roots.append(
                {
                    "module": module.module_name,
                    "path": relative,
                    "host_ref": SERVER_HOSTS.get(relative),
                    "calls": _called_names(module.tree),
                    "imports": module.imports,
                }
            )
    return sorted(roots, key=lambda item: item["path"])


def _host_refs_for(
    module: ModuleInfo,
    registration_function: str | None,
    roots: list[dict[str, Any]],
) -> list[str]:
    hosts: set[str] = set()
    for server in roots:
        if server["module"] == module.module_name:
            if server["host_ref"]:
                hosts.add(server["host_ref"])
            continue
        if not registration_function or registration_function not in server["calls"]:
            continue
        matching_import = any(
            local_name in server["calls"]
            and imported == (module.module_name, registration_function)
            for local_name, imported in server["imports"].items()
        )
        if not matching_import:
            matching_import = any(
                local_name in server["calls"]
                and imported == (module.module_name, None)
                and registration_function in server["calls"]
                for local_name, imported in server["imports"].items()
            )
        if matching_import and server["host_ref"]:
            hosts.add(server["host_ref"])
    return sorted(hosts)


def build_report(root: Path) -> dict[str, Any]:
    root = root.resolve()
    config_path = root / "config" / "tool_registry.json"
    config = json.loads(config_path.read_text(encoding="utf-8"))
    manifests = {
        item["tool_id"]: item
        for item in config.get("tools", [])
        if isinstance(item, dict) and isinstance(item.get("tool_id"), str)
    }
    modules = _load_modules(root)
    servers = _server_roots(root, modules)
    host_refs = sorted(
        {item["host_ref"] for item in servers if item["host_ref"]}
    )

    tools: list[dict[str, Any]] = []
    for module in modules.values():
        for function, registration_function in _tool_functions(module):
            tool_name = _tool_name(function)
            tool_ids = _manifest_tool_ids(
                function, module, modules, set(manifests)
            )
            hosts = _host_refs_for(module, registration_function, servers)
            capabilities = sorted(
                {
                    capability
                    for tool_id in tool_ids
                    for capability in manifests[tool_id].get("capabilities", [])
                    if isinstance(capability, str)
                }
            )
            tools.append(
                {
                    "tool_name": tool_name,
                    "source": module.path.relative_to(root).as_posix(),
                    "line": function.lineno,
                    "registration_function": registration_function,
                    "host_refs": hosts,
                    "manifest_tool_ids": tool_ids,
                    "capability_ids": capabilities,
                    "mapping_status": "manifest_backed" if capabilities else "unmapped",
                    "host_status": "registered" if hosts else "host_unresolved",
                }
            )
    tools.sort(key=lambda item: (item["source"], item["line"], item["tool_name"]))

    coverage = []
    all_capabilities = sorted(
        {
            capability
            for manifest in manifests.values()
            for capability in manifest.get("capabilities", [])
            if isinstance(capability, str)
        }
    )
    for capability_id in all_capabilities:
        implementations = []
        for tool in tools:
            if capability_id not in tool["capability_ids"]:
                continue
            for tool_id in tool["manifest_tool_ids"]:
                manifest = manifests[tool_id]
                if capability_id not in manifest.get("capabilities", []):
                    continue
                for host_ref in tool["host_refs"]:
                    implementations.append(
                        {
                            "host_ref": host_ref,
                            "adapter_id": manifest.get("adapter_id"),
                            "tool_id": tool_id,
                            "mcp_tool": tool["tool_name"],
                        }
                    )
        by_host = {}
        for host_ref in host_refs:
            adapters = sorted(
                {
                    item["adapter_id"]
                    for item in implementations
                    if item["host_ref"] == host_ref and item["adapter_id"]
                }
            )
            count = len(adapters)
            by_host[host_ref] = {
                "implementation_count": count,
                "coverage": "none" if count == 0 else "single" if count == 1 else "multiple",
                "adapter_ids": adapters,
            }
        coverage.append(
            {
                "capability_id": capability_id,
                "namespace_status": "canonical_prefix" if capability_id.startswith("capability:") else "legacy_unprefixed",
                "implementations_by_host": by_host,
                "implementations": sorted(
                    implementations,
                    key=lambda item: (item["host_ref"], item["adapter_id"] or "", item["tool_id"]),
                ),
            }
        )

    unmapped = [item for item in tools if not item["capability_ids"]]
    host_unresolved = [item for item in tools if not item["host_refs"]]
    public_servers = [
        {"module": item["module"], "path": item["path"], "host_ref": item["host_ref"]}
        for item in servers
    ]
    return {
        "schema_version": "1.0",
        "analysis_mode": "static_ast_read_only",
        "source_of_capabilities": "config/tool_registry.json",
        "server_roots": public_servers,
        "known_hosts": host_refs,
        "tool_count": len(tools),
        "manifest_backed_tool_count": len(tools) - len(unmapped),
        "unmapped_tool_count": len(unmapped),
        "host_unresolved_tool_count": len(host_unresolved),
        "capability_coverage": coverage,
        "tools": tools,
        "tools_without_capability": unmapped,
        "tools_without_host": host_unresolved,
    }


def render_markdown(report: dict[str, Any]) -> str:
    lines = [
        "# MCP Capability Coverage",
        "",
        "> Generated by `scripts/audit_mcp_capability_coverage.py`. Static AST analysis only: application modules and adapters are not imported or executed; no network, credentials, or runtime state are accessed.",
        "",
        "## Summary",
        "",
        f"- MCP tools discovered: **{report['tool_count']}**",
        f"- Manifest-backed tools: **{report['manifest_backed_tool_count']}**",
        f"- Tools without a canonical capability: **{report['unmapped_tool_count']}**",
        f"- Tools without a resolved host: **{report['host_unresolved_tool_count']}**",
        "- Capability source: `config/tool_registry.json`",
        "",
        "## MCP server roots",
        "",
        "| Server module | Host reference |",
        "|---|---|",
    ]
    for server in report["server_roots"]:
        lines.append(f"| `{server['path']}` | `{server['host_ref'] or 'unresolved'}` |")
    lines.extend(["", "## Capability coverage by host", "", "| Capability ID | Namespace | Host | Implementations | Coverage | Adapter IDs |", "|---|---|---|---:|---|---|"])
    for capability in report["capability_coverage"]:
        for host_ref, item in capability["implementations_by_host"].items():
            adapters = ", ".join(f"`{value}`" for value in item["adapter_ids"]) or "—"
            lines.append(
                f"| `{capability['capability_id']}` | {capability['namespace_status']} | `{host_ref}` | "
                f"{item['implementation_count']} | {item['coverage']} | {adapters} |"
            )
    lines.extend(["", "## Manifest-backed MCP tools", "", "| MCP tool | Host | Tool manifest | Canonical capability |", "|---|---|---|---|"])
    for tool in report["tools"]:
        if not tool["capability_ids"]:
            continue
        hosts = ", ".join(f"`{value}`" for value in tool["host_refs"]) or "unresolved"
        tool_ids = ", ".join(f"`{value}`" for value in tool["manifest_tool_ids"])
        capabilities = ", ".join(f"`{value}`" for value in tool["capability_ids"])
        lines.append(f"| `{tool['tool_name']}` | {hosts} | {tool_ids} | {capabilities} |")
    lines.extend(["", "## Tools without a canonical capability", "", "These MCP tools do not contain a statically resolvable `ToolDispatcher`/`ToolRequest` reference to a tool ID in the Universal Tool Registry. They remain explicit catalog and policy debt; names are not guessed into capabilities.", "", "| MCP tool | Source | Host |", "|---|---|---|"])
    for tool in report["tools_without_capability"]:
        hosts = ", ".join(f"`{value}`" for value in tool["host_refs"]) or "unresolved"
        lines.append(f"| `{tool['tool_name']}` | `{tool['source']}:{tool['line']}` | {hosts} |")
    if report["tools_without_host"]:
        lines.extend(["", "## Tools without a resolved host", "", "| MCP tool | Source | Registration function |", "|---|---|---|"])
        for tool in report["tools_without_host"]:
            lines.append(
                f"| `{tool['tool_name']}` | `{tool['source']}:{tool['line']}` | "
                f"`{tool['registration_function'] or 'module-level'}` |"
            )
    lines.extend([
        "",
        "## Interpretation",
        "",
        "- `0` means no MCP tool was statically linked to a manifest-backed implementation on that host.",
        "- `1` means one distinct `adapter_id` implements the capability on that host.",
        "- `multiple` means two or more distinct adapter IDs implement the capability on that host.",
        "- `legacy_unprefixed` identifies manifest capability IDs that still lack the `capability:` namespace required by ADR-006.",
        "- Counts are based on distinct `adapter_id` values, not the number of MCP wrapper functions.",
        "- Only literal or statically imported manifest tool IDs are linked. Dynamic dispatch and unregistered tools remain unmapped rather than being inferred from names.",
        "- This report does not declare a tool authorized, available, tested, or safe to execute. It is a source-only coverage inventory, not a runtime probe.",
        "",
    ])
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument("--format", choices=("markdown", "json"), default="markdown")
    parser.add_argument("--output", type=Path)
    parser.add_argument("--check", action="store_true", help="fail if --output differs from generated content")
    args = parser.parse_args(argv)
    if args.check and args.output is None:
        parser.error("--check requires --output")
    report = build_report(args.root)
    content = (
        render_markdown(report)
        if args.format == "markdown"
        else json.dumps(report, ensure_ascii=False, indent=2, sort_keys=True) + "\n"
    )
    if args.output is None:
        print(content, end="")
        return 0
    if args.check:
        existing = args.output.read_text(encoding="utf-8") if args.output.exists() else ""
        if existing != content:
            print(f"Coverage report is stale: {args.output}")
            return 1
        print(f"Coverage report is current: {args.output}")
        return 0
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(content, encoding="utf-8")
    print(f"Wrote {args.output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
