# -*- coding: utf-8 -*-
"""Guards for the Render blueprint that runs the supervised mini-agent.

The live service is configured in the Render dashboard, so ``render.yaml`` is the
only declarative record of that configuration. These tests keep the record
honest: the worker must stay explicitly enabled, credentials must never be
written as literal values, and the wake word must match the application default
instead of drifting from what the API actually reports.
"""
from pathlib import Path

import yaml

from app.core.config import Settings

BLUEPRINT_PATH = Path(__file__).resolve().parents[1] / "render.yaml"

# Name tokens that make a variable a credential. Such a variable may be declared,
# but its value has to come from the dashboard (``sync: false``) or be generated
# by Render (``generateValue: true``) — never committed as a literal.
SECRET_NAME_TOKENS = {"TOKEN", "SECRET", "PASSWORD", "KEY", "PAT", "PWD", "CREDENTIAL"}


def _service() -> dict:
    blueprint = yaml.safe_load(BLUEPRINT_PATH.read_text(encoding="utf-8"))
    services = blueprint.get("services") or []
    assert services, "render.yaml must declare at least one service"
    return services[0]


def _env_vars() -> dict[str, dict]:
    return {entry["key"]: entry for entry in _service()["envVars"]}


def _is_literal(entry: dict) -> bool:
    return "value" in entry and entry["value"] not in (None, "")


def _is_secret_name(key: str) -> bool:
    return bool(SECRET_NAME_TOKENS.intersection(key.upper().split("_")))


def test_mini_agent_runtime_is_explicitly_enabled():
    entry = _env_vars().get("JARVIS_MINI_AGENT_ENABLED")

    assert entry is not None, "render.yaml must declare JARVIS_MINI_AGENT_ENABLED"
    assert _is_literal(entry), (
        "JARVIS_MINI_AGENT_ENABLED must be a literal value; "
        "a dashboard-only secret would silently skip the worker"
    )
    assert str(entry["value"]).strip().lower() in {"1", "true", "yes", "on"}, (
        "the mini-agent runtime only starts for an explicit opt-in value"
    )


def test_no_secret_is_committed_with_a_literal_value():
    offenders = [
        entry["key"]
        for entry in _env_vars().values()
        if _is_secret_name(entry["key"]) and _is_literal(entry)
    ]

    assert not offenders, (
        "credential variables must use 'sync: false' or 'generateValue: true' "
        f"instead of a literal value: {sorted(offenders)}"
    )


def test_wake_word_matches_the_application_default():
    entry = _env_vars().get("WAKE_WORD")
    expected = Settings.model_fields["wake_word"].default

    assert entry is not None, "render.yaml must declare WAKE_WORD"
    assert entry.get("value") == expected, (
        f"WAKE_WORD in render.yaml must match the application default ({expected!r})"
    )


def test_build_command_has_no_unpinned_python_installs():
    """Python deps come only from the versioned requirements file.

    Regression guard: the build used to ``pip install uv`` and
    ``uv pip install google-generativeai groq tiktoken`` with no version
    constraints, so two deploys of the same commit could resolve different
    packages. Every pip install line must reference a requirements file.
    """
    build = _service()["buildCommand"]
    offenders = [
        line.strip()
        for line in build.splitlines()
        if "pip install" in line and "-r requirements/" not in line
    ]
    assert not offenders, f"unpinned pip installs in buildCommand: {offenders}"
    assert "requirements/prod-cloud.txt" in build


def test_prod_cloud_declares_llm_deps_with_version_bounds():
    prod_cloud = (
        BLUEPRINT_PATH.parent / "requirements" / "prod-cloud.txt"
    ).read_text(encoding="utf-8")
    declared = {
        line.split(">=")[0].split("==")[0].strip().lower(): line.strip()
        for line in prod_cloud.splitlines()
        if line.strip() and not line.strip().startswith(("#", "-"))
    }
    for package in ("google-generativeai", "groq", "tiktoken"):
        assert package in declared, f"{package} must be declared in prod-cloud.txt"
        assert ">=" in declared[package] and "<" in declared[package], (
            f"{package} needs lower and upper version bounds: {declared[package]}"
        )


def _declared_requirements(path: Path, _seen: set[Path] | None = None) -> dict[str, str]:
    """Package -> requirement line, resolving ``-r`` includes."""
    seen = _seen if _seen is not None else set()
    path = path.resolve()
    if path in seen:
        return {}
    seen.add(path)
    declared: dict[str, str] = {}
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("-r "):
            declared.update(
                _declared_requirements(path.parent / line[3:].strip(), seen)
            )
            continue
        name = line
        for separator in (">=", "<=", "==", "~=", "!=", ">", "<", "["):
            name = name.split(separator)[0]
        declared[name.strip().lower()] = line
    return declared


def test_cloud_requirement_sets_declare_mcp_for_ledger_gateway():
    """Regression: PR #982 gateway never mounted in production.

    ``jarvis_ledger_mcp`` imports ``mcp.server.fastmcp`` at module import
    and ``api_server`` skips the mount on any import error, so a cloud
    set without ``mcp`` turns the flag on and still answers 404. The
    live Render build installs the root ``requirements.txt``; the
    blueprint in ``render.yaml`` installs ``requirements/prod-cloud.txt``
    and the headless API set is ``requirements/api.txt``. Every set that
    can run ``api_server`` must declare ``mcp`` with version bounds.
    """
    repo = BLUEPRINT_PATH.parent
    for relative in (
        "requirements.txt",
        "requirements/prod-cloud.txt",
        "requirements/api.txt",
    ):
        declared = _declared_requirements(repo / relative)
        assert "mcp" in declared, (
            f"{relative} must declare mcp or the ledger gateway "
            "silently fails to mount"
        )
        assert ">=1.30" in declared["mcp"] and "<2" in declared["mcp"], (
            f"mcp needs the tested bounds in {relative}: {declared['mcp']}"
        )


def test_ledger_gateway_mounts_and_refuses_unauthenticated():
    """The gateway must mount with the declared cloud dependencies.

    No ``importorskip`` here on purpose: the full-suite CI job installs
    only the root cloud set, and skipping is exactly how the missing
    dependency shipped. Mounted and unauthenticated means 401, not the
    404 production answered while ``mcp`` was undeclared.
    """
    from contextlib import asynccontextmanager

    from fastapi import FastAPI
    from fastapi.testclient import TestClient

    from app.adapters.edge.jarvis_ledger_mcp import (
        create_ledger_gateway,
        ledger_gateway_enabled,
    )

    assert ledger_gateway_enabled(
        {"JARVIS_LEDGER_MCP_GATEWAY_ENABLED": "true"}
    ) is True
    gateway = create_ledger_gateway()

    @asynccontextmanager
    async def lifespan(_app):
        async with gateway.lifespan():
            yield

    app = FastAPI(lifespan=lifespan)
    app.mount("/mcp/ledger", gateway.app)
    with TestClient(app, raise_server_exceptions=False) as client:
        response = client.post(
            "/mcp/ledger/",
            headers={"Accept": "application/json, text/event-stream"},
            json={"jsonrpc": "2.0", "id": 1, "method": "tools/list", "params": {}},
        )
    assert response.status_code == 401
