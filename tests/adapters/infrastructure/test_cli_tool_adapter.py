"""Slice-1 tests for the generic CLI adapter (ADR-012).

Proves the containment contract end to end: dispatcher + fail-closed
gateway in front of a fake harness executable. No external harness is
installed; manifests here exist only in tests.
"""

from __future__ import annotations

import os
import stat
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

import pytest

from app.adapters.infrastructure.cli_tool_adapter import (
    CliArgument,
    CliOperationSpec,
    CliToolAdapter,
    build_argv,
    run_cli_operation,
)
from app.multiagent.tool_gateway import ToolGateway, ToolPolicy
from app.runtime.toolbox import (
    ToolAuthorizationDecision,
    ToolDispatcher,
    ToolRegistry,
)

FAKE = Path(__file__).with_name("fake_cli_harness.py")


@pytest.fixture
def workdir(tmp_path: Path) -> Path:
    return tmp_path


@pytest.fixture
def executable(tmp_path: Path) -> str:
    # Wrap the fake harness in an executable script so the adapter sees
    # a real absolute-path executable, like an admitted harness binary.
    wrapper = tmp_path / "cli-anything-fake"
    wrapper.write_text(f'#!/bin/sh\nexec "{sys.executable}" "{FAKE}" "$@"\n')
    wrapper.chmod(wrapper.stat().st_mode | stat.S_IEXEC)
    return str(wrapper)


def make_spec(executable: str, workdir: Path, **overrides) -> CliOperationSpec:
    kwargs = dict(
        executable=executable,
        workdir=str(workdir),
        subcommand=("greet",),
        arguments=(
            CliArgument("name", required=True),
            CliArgument("document", kind="path"),
            CliArgument("verbose", kind="flag_bool"),
        ),
        timeout_seconds=2.0,
        max_output_bytes=100_000,
    )
    kwargs.update(overrides)
    return CliOperationSpec(**kwargs)


# -- argv construction / refusal paths (no subprocess may start) -------


def test_build_argv_allowlisted_fields_only(executable, workdir):
    spec = make_spec(executable, workdir)
    argv = build_argv(spec, {"name": "jarvis", "verbose": True})
    assert argv == [executable, "greet", "--name", "jarvis", "--verbose", "--json"]


def test_unknown_field_refused(executable, workdir):
    spec = make_spec(executable, workdir)
    with pytest.raises(ValueError, match="unknown fields"):
        build_argv(spec, {"name": "x", "shell": "rm -rf /"})


def test_flag_injection_refused(executable, workdir):
    spec = make_spec(executable, workdir)
    with pytest.raises(ValueError, match="looks like a flag"):
        build_argv(spec, {"name": "--output=/etc/passwd"})


def test_path_traversal_refused(executable, workdir):
    spec = make_spec(executable, workdir)
    with pytest.raises(ValueError, match="escapes the workdir"):
        build_argv(spec, {"name": "x", "document": "../../etc/passwd"})
    with pytest.raises(ValueError, match="escapes the workdir"):
        build_argv(spec, {"name": "x", "document": "/etc/passwd"})


def test_path_inside_workdir_allowed(executable, workdir):
    spec = make_spec(executable, workdir)
    argv = build_argv(spec, {"name": "x", "document": "docs/a.txt"})
    assert str(workdir / "docs" / "a.txt") in argv


def test_spec_rejects_relative_executable(workdir):
    with pytest.raises(ValueError, match="absolute"):
        CliOperationSpec(executable="relative-bin", workdir=str(workdir))


# -- execution containment ----------------------------------------------


def test_run_success_parses_json(executable, workdir):
    result = run_cli_operation(make_spec(executable, workdir), {"name": "jarvis"})
    assert result["greeting"] == "hello jarvis"


def test_run_nonzero_exit_is_structured_error(executable, workdir):
    result = run_cli_operation(make_spec(executable, workdir), {"name": "boom"})
    assert result["success"] is False
    assert result["error_code"] == "cli_nonzero_exit"
    assert "must not leak" not in str(result)


def test_run_invalid_json_is_structured_error(executable, workdir):
    result = run_cli_operation(make_spec(executable, workdir), {"name": "notjson"})
    assert result["error_code"] == "cli_invalid_json"


def test_run_output_cap(executable, workdir):
    result = run_cli_operation(make_spec(executable, workdir), {"name": "flood"})
    assert result["error_code"] == "cli_output_too_large"


def test_run_timeout_kills_child(executable, workdir):
    spec = make_spec(executable, workdir, timeout_seconds=0.3)
    result = run_cli_operation(spec, {"name": "sleep"})
    assert result["error_code"] == "cli_timeout"


def test_child_env_has_no_inherited_secret(executable, workdir, monkeypatch):
    monkeypatch.setenv("FAKE_CLI_SECRET", "should-not-pass")
    result = run_cli_operation(make_spec(executable, workdir), {"name": "envprobe"})
    assert result == {"secret_present": False, "analytics_off": True}


def test_missing_executable_is_clean_error(workdir):
    spec = make_spec(str(workdir / "nope"), workdir)
    result = run_cli_operation(spec, {"name": "x"})
    assert result["error_code"] == "cli_executable_missing"


# -- dispatcher + gateway end to end -------------------------------------


class _Authorizer:
    """Test authorizer: grants exactly the manifest it is asked about."""

    def authorize_tool(self, request, manifest):
        return ToolAuthorizationDecision(
            granted=True,
            principal_id="test-principal",
            session_id="test-session",
            tool_id=manifest.tool_id,
            tool_version=manifest.version,
            capability=request.capability or manifest.capabilities[0],
            scope=request.scope,
            operation=manifest.operation,
            approval_id=request.approval_id,
            correlation_id=request.correlation_id,
            expires_at=datetime.now(timezone.utc) + timedelta(minutes=1),
        )


def _registry() -> ToolRegistry:
    return ToolRegistry(
        [
            {
                "tool_id": "fake_harness.greet",
                "version": "1.0.0",
                "description": "Fake harness greeting (test only)",
                "adapter_id": "cli_fake_harness",
                "operation": "greet",
                "provider": "cli-anything-community",
                "origin": "third_party",
                "capabilities": ["fake.greet"],
                "trust_level": "community",
                "execution_mode": "read_only",
                "license": "Apache-2.0",
                "input_schema": {
                    "type": "object",
                    "properties": {
                        "name": {"type": "string"},
                        "document": {"type": "string"},
                        "verbose": {"type": "boolean"},
                    },
                    "required": ["name"],
                    "additionalProperties": False,
                },
                "output_schema": {
                    "type": "object",
                    "properties": {"greeting": {"type": "string"}},
                    "required": ["greeting"],
                    "additionalProperties": True,
                },
            }
        ]
    )


def _dispatcher(executable, workdir, gateway, events):
    adapter = CliToolAdapter({"greet": make_spec(executable, workdir)})
    return ToolDispatcher(
        _registry(),
        resolver=lambda adapter_id: adapter if adapter_id == "cli_fake_harness" else None,
        authorizer=_Authorizer(),
        event_sink=events.append,
        gateway=gateway,
    )


def test_dispatch_without_grant_denied_and_audited(executable, workdir):
    events: list = []
    gateway = ToolGateway(ToolPolicy.from_granted_tools([]))
    result = _dispatcher(executable, workdir, gateway, events).dispatch(
        {"tool_id": "fake_harness.greet", "arguments": {"name": "jarvis"}}
    )
    assert result.success is False
    assert result.error_code == "gateway_denied"
    assert events and events[-1].status != "succeeded"


def test_dispatch_with_grant_executes_and_audits(executable, workdir):
    events: list = []
    gateway = ToolGateway(
        ToolPolicy.from_granted_tools(["fake_harness.greet"])
    )
    result = _dispatcher(executable, workdir, gateway, events).dispatch(
        {"tool_id": "fake_harness.greet", "arguments": {"name": "jarvis"}}
    )
    assert result.success is True
    assert result.output["greeting"] == "hello jarvis"
    assert events and events[-1].status == "succeeded"


def test_dispatch_flag_injection_rejected_before_subprocess(executable, workdir):
    events: list = []
    gateway = ToolGateway(
        ToolPolicy.from_granted_tools(["fake_harness.greet"])
    )
    result = _dispatcher(executable, workdir, gateway, events).dispatch(
        {
            "tool_id": "fake_harness.greet",
            "arguments": {"name": "--output=/etc/passwd"},
        }
    )
    assert result.success is False
    assert result.error_code == "authorization_denied"
