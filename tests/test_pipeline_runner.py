# -*- coding: utf-8 -*-
"""Tests for pipeline_runner – Cloud-Mock detection and false-positive prevention."""

import logging
import os
import textwrap
from unittest.mock import MagicMock, patch

import pytest

from app.core.nexus import CloudMock
from app.runtime.pipeline_runner import run_pipeline


def _make_pipeline_config(strict_mode: bool = False) -> str:
    """Return a minimal pipeline YAML string."""
    strict_str = "true" if strict_mode else "false"
    return textwrap.dedent(f"""\
        components:
          my_step:
            id: "my_component"
            config:
              strict_mode: {strict_str}
        """)


def _make_hint_path_config(hint_path: str) -> str:
    """Return a pipeline YAML string with a hint_path on the component."""
    return textwrap.dedent(f"""\
        components:
          my_step:
            id: "my_component"
            hint_path: "{hint_path}"
        """)


@pytest.fixture
def pipeline_dir(tmp_path):
    """Write pipeline YAML files into a tmp_path-based config tree."""
    cfg_dir = tmp_path / "config" / "pipelines"
    cfg_dir.mkdir(parents=True)
    (cfg_dir / "test_pipeline.yml").write_text(_make_pipeline_config())
    (cfg_dir / "test_strict.yml").write_text(
        _make_pipeline_config(strict_mode=True)
    )
    (cfg_dir / "test_hint_path.yml").write_text(
        _make_hint_path_config("app/adapters/infrastructure/my_component.py")
    )
    return tmp_path


class TestCloudMockDetection:
    """pipeline_runner must treat CloudMock as a real failure, not a silent success."""

    def test_cloudmock_skips_execute_and_logs_error(
        self, pipeline_dir, caplog
    ):
        """When Nexus returns a CloudMock, execute() must NOT be called and an error logged."""
        mock_instance = CloudMock("my_component")
        mock_instance.execute = MagicMock()  # spy to ensure it's not called

        with patch("app.runtime.pipeline_runner.nexus") as mock_nexus:
            mock_nexus.resolve.return_value = mock_instance

            orig_dir = os.getcwd()
            try:
                os.chdir(pipeline_dir)
                with caplog.at_level(logging.ERROR, logger="root"):
                    run_pipeline("test_pipeline")
            finally:
                os.chdir(orig_dir)

        mock_instance.execute.assert_not_called()
        assert any(
            "indisponível" in r.message and "Circuit Breaker" in r.message
            for r in caplog.records
        )

    def test_cloudmock_strict_mode_raises(self, pipeline_dir):
        """In strict mode, a CloudMock return must cause a RuntimeError."""
        mock_instance = CloudMock("my_component")

        with patch("app.runtime.pipeline_runner.nexus") as mock_nexus:
            mock_nexus.resolve.return_value = mock_instance

            orig_dir = os.getcwd()
            try:
                os.chdir(pipeline_dir)
                with pytest.raises(RuntimeError, match="CloudMock"):
                    run_pipeline("test_strict")
            finally:
                os.chdir(orig_dir)

    def test_real_component_executes_normally(self, pipeline_dir):
        """A normal (non-mock) component must be executed and its context returned."""
        real_component = MagicMock()
        real_component.__is_cloud_mock__ = False
        expected_context = {
            "artifacts": {"my_step": "done"},
            "metadata": {"pipeline": "test_pipeline"},
            "env": {},
            "result": {"ok": True},
        }
        real_component.execute.return_value = expected_context

        with patch("app.runtime.pipeline_runner.nexus") as mock_nexus:
            mock_nexus.resolve.return_value = real_component

            orig_dir = os.getcwd()
            try:
                os.chdir(pipeline_dir)
                run_pipeline("test_pipeline")
            finally:
                os.chdir(orig_dir)

        real_component.execute.assert_called_once()


class TestHintPathForwarding:
    """pipeline_runner must forward hint_path from the YAML config to nexus.resolve()."""

    def test_hint_path_is_forwarded_to_resolve(self, pipeline_dir):
        """When a component YAML entry has hint_path, it must be passed to nexus.resolve()."""
        real_component = MagicMock()
        real_component.__is_cloud_mock__ = False
        real_component.execute.return_value = {
            "artifacts": {},
            "metadata": {"pipeline": "test_hint_path"},
            "env": {},
            "result": {},
        }

        with patch("app.runtime.pipeline_runner.nexus") as mock_nexus:
            mock_nexus.resolve.return_value = real_component

            orig_dir = os.getcwd()
            try:
                os.chdir(pipeline_dir)
                run_pipeline("test_hint_path")
            finally:
                os.chdir(orig_dir)

        mock_nexus.resolve.assert_called_once_with(
            target_id="my_component",
            hint_path="app/adapters/infrastructure/my_component.py",
        )

    def test_none_hint_path_forwarded_when_absent(self, pipeline_dir):
        """When hint_path is absent from YAML, nexus.resolve() is called with hint_path=None."""
        real_component = MagicMock()
        real_component.__is_cloud_mock__ = False
        real_component.execute.return_value = {
            "artifacts": {},
            "metadata": {"pipeline": "test_pipeline"},
            "env": {},
            "result": {},
        }

        with patch("app.runtime.pipeline_runner.nexus") as mock_nexus:
            mock_nexus.resolve.return_value = real_component

            orig_dir = os.getcwd()
            try:
                os.chdir(pipeline_dir)
                run_pipeline("test_pipeline")
            finally:
                os.chdir(orig_dir)

        mock_nexus.resolve.assert_called_once_with(
            target_id="my_component",
            hint_path=None,
        )


def test_tool_step_uses_dispatcher_and_trusted_approval(pipeline_dir):
    from app.runtime.toolbox import ToolResult

    cfg = pipeline_dir / "config" / "pipelines" / "test_tool.yml"
    cfg.write_text(
        textwrap.dedent("""\
        strict: true
        components:
          telegram_notice:
            tool_id: "telegram.send_message"
            tool_version: "1.0.0"
            capability: "messaging.send"
            arguments:
              text: "Backup concluído"
    """),
        encoding="utf-8",
    )

    captured = {}

    class FakeDispatcher:
        def dispatch(self, request):
            captured["request"] = request
            return ToolResult(
                tool_id=request.tool_id,
                request_id=request.request_id,
                success=True,
                status="succeeded",
                output={"ok": True},
            )

    with patch(
        "app.runtime.pipeline_runner._get_tool_dispatcher",
        return_value=FakeDispatcher(),
    ):
        original_dir = os.getcwd()
        try:
            os.chdir(pipeline_dir)
            result = run_pipeline(
                "test_tool",
                tool_approvals={
                    "telegram.send_message": {
                        "scope": "telegram:configured-chat",
                        "approval_id": "approval-from-trusted-runtime",
                        "idempotency_key": "backup-2026-11-02",
                    }
                },
            )
        finally:
            os.chdir(original_dir)

    request = captured["request"]
    assert request.tool_id == "telegram.send_message"
    assert request.arguments == {"text": "Backup concluído"}
    assert request.caller == "pipeline_runner"
    assert request.tool_version == "1.0.0"
    assert request.capability == "messaging.send"
    assert request.approval_id == "approval-from-trusted-runtime"
    assert request.idempotency_key == "backup-2026-11-02"
    assert result["status"] == "success"
    assert result["tool_results"]["telegram_notice"]["status"] == "succeeded"


def test_tool_step_does_not_read_approval_from_yaml(pipeline_dir):
    from app.runtime.toolbox import ToolResult

    cfg = pipeline_dir / "config" / "pipelines" / "test_tool_unapproved.yml"
    cfg.write_text(
        textwrap.dedent("""\
        strict: false
        components:
          telegram_notice:
            tool_id: "telegram.send_message"
            human_confirmed: true
            idempotency_key: "yaml-must-not-authorize"
            arguments:
              text: "Mensagem"
    """),
        encoding="utf-8",
    )

    captured = {}

    class FakeDispatcher:
        def dispatch(self, request):
            captured["request"] = request
            return ToolResult(
                tool_id=request.tool_id,
                request_id=request.request_id,
                success=False,
                status="rejected",
                error_code="approval_reference_required",
            )

    with patch(
        "app.runtime.pipeline_runner._get_tool_dispatcher",
        return_value=FakeDispatcher(),
    ):
        original_dir = os.getcwd()
        try:
            os.chdir(pipeline_dir)
            result = run_pipeline("test_tool_unapproved")
        finally:
            os.chdir(original_dir)

    assert captured["request"].approval_id is None
    assert captured["request"].idempotency_key is None
    assert result["status"] == "partial"


def test_pipeline_passes_runtime_inputs_and_component_config(pipeline_dir):
    cfg = pipeline_dir / "config" / "pipelines" / "test_inputs.yml"
    cfg.write_text(
        textwrap.dedent(
            """\
            strict: true
            components:
              osint_discovery:
                id: "osint_discovery_component"
                hint_path: "app/application/services/osint_discovery"
                config:
                  layers: ["L1", "L2", "L3"]
                  min_confidence: 0.3
            """
        ),
        encoding="utf-8",
    )
    component = MagicMock()
    component.__is_cloud_mock__ = False
    component.execute.return_value = {"findings": [], "source_health": {}}

    with patch("app.runtime.pipeline_runner.nexus") as mock_nexus:
        mock_nexus.resolve.return_value = component
        original_dir = os.getcwd()
        try:
            os.chdir(pipeline_dir)
            result = run_pipeline(
                "test_inputs",
                inputs={
                    "osint": {
                        "coord": {
                            "lat": -27.1,
                            "lon": -48.9,
                            "accuracy_m": 10,
                            "source": "gps",
                        },
                        "seed_ip": "203.0.113.8",
                        "radius_km": 5,
                    }
                },
            )
        finally:
            os.chdir(original_dir)

    execution_context = component.execute.call_args.args[0]
    assert execution_context["osint"]["seed_ip"] == "203.0.113.8"
    assert execution_context["component_config"]["layers"] == ["L1", "L2", "L3"]
    assert result["findings"] == []


def test_pipeline_success_is_marked_unverified_without_assessor(pipeline_dir):
    """Executor != assessor: status segue success, veredito é unverified."""
    component = MagicMock()
    component.__is_cloud_mock__ = False
    # Componente tentando forjar o próprio veredito é sobrescrito.
    component.execute.return_value = {
        "assessment": {"status": "verified", "basis": "distinct_assessor"}
    }
    with patch("app.runtime.pipeline_runner.nexus") as mock_nexus:
        mock_nexus.resolve.return_value = component
        original_dir = os.getcwd()
        try:
            os.chdir(pipeline_dir)
            result = run_pipeline("test_pipeline")
        finally:
            os.chdir(original_dir)
    assert result["status"] == "success"
    assert result["assessment"]["status"] == "unverified"
    assert result["assessment"]["basis"] == "self_declaration"
