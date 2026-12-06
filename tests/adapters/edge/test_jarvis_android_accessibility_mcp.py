from __future__ import annotations

import json

import pytest
from app.adapters.edge import android_accessibility_client as android_mcp


@pytest.mark.parametrize(
    "payload",
    [
        {"action": "back"},
        {"action": "home"},
        {"action": "recents"},
        {"action": "tap", "x": 10, "y": 20},
        {"action": "swipe", "x1": 1, "y1": 2, "x2": 3, "y2": 4, "duration_ms": 350},
        {"action": "click_text", "text": "Continuar"},
        {"action": "click_view_id", "view_id": "com.example:id/continue"},
        {"action": "set_text", "view_id": "com.example:id/input", "text": "Jarvis"},
    ],
)
def test_accessibility_action_accepts_supported_contract(payload):
    assert android_mcp.validate_accessibility_action(payload) == payload


@pytest.mark.parametrize(
    "payload",
    [
        {"action": "launch_app"},
        {"action": "tap", "x": -1, "y": 2},
        {"action": "tap", "x": True, "y": 2},
        {"action": "swipe", "x1": 0, "y1": 0, "x2": 1, "y2": 1, "duration_ms": 10},
        {"action": "click_text", "text": ""},
        {"action": "set_text", "view_id": "x", "text": "x", "password": True},
        {"action": "back", "arbitrary": "field"},
    ],
)
def test_accessibility_action_rejects_invalid_or_unbounded_payloads(payload):
    with pytest.raises(ValueError):
        android_mcp.validate_accessibility_action(payload)


def test_accessibility_token_must_be_configured(monkeypatch, tmp_path):
    monkeypatch.delenv("JARVIS_ANDROID_ACCESSIBILITY_TOKEN", raising=False)
    monkeypatch.setattr(android_mcp, "ACCESSIBILITY_TOKEN_FILE", tmp_path / "missing")
    with pytest.raises(RuntimeError, match="pairing token"):
        android_mcp.accessibility_token()


def test_accessibility_request_uses_loopback_and_bearer_token(monkeypatch, tmp_path):
    token_file = tmp_path / "token"
    token_file.write_text("a" * 48, encoding="utf-8")
    monkeypatch.delenv("JARVIS_ANDROID_ACCESSIBILITY_TOKEN", raising=False)
    monkeypatch.setattr(android_mcp, "ACCESSIBILITY_TOKEN_FILE", token_file)

    captured = {}

    class FakeResponse:
        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def read(self, _limit):
            return b'{"status":"ready"}'

    def fake_urlopen(request, timeout):
        captured["url"] = request.full_url
        captured["authorization"] = request.get_header("Authorization")
        captured["timeout"] = timeout
        return FakeResponse()

    monkeypatch.setattr(android_mcp.urllib.request, "urlopen", fake_urlopen)
    assert android_mcp.accessibility_request("/healthz") == {"status": "ready"}
    assert captured == {
        "url": "http://127.0.0.1:18766/healthz",
        "authorization": "Bearer " + "a" * 48,
        "timeout": android_mcp.ACCESSIBILITY_TIMEOUT,
    }


def test_accessibility_action_sends_only_validated_json(monkeypatch, tmp_path):
    token_file = tmp_path / "token"
    token_file.write_text("b" * 48, encoding="utf-8")
    monkeypatch.delenv("JARVIS_ANDROID_ACCESSIBILITY_TOKEN", raising=False)
    monkeypatch.setattr(android_mcp, "ACCESSIBILITY_TOKEN_FILE", token_file)
    captured = {}

    class FakeResponse:
        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def read(self, _limit):
            return b'{"success":true,"action":"back"}'

    def fake_urlopen(request, timeout):
        captured["method"] = request.method
        captured["body"] = json.loads(request.data.decode("utf-8"))
        return FakeResponse()

    monkeypatch.setattr(android_mcp.urllib.request, "urlopen", fake_urlopen)
    payload = android_mcp.validate_accessibility_action({"action": "back"})
    assert android_mcp.accessibility_request("/v1/action", payload)["success"] is True
    assert captured == {"method": "POST", "body": {"action": "back"}}


def test_accessibility_endpoint_rejects_non_loopback_hosts(monkeypatch):
    monkeypatch.setattr(android_mcp, "ACCESSIBILITY_URL", "http://192.168.1.10:18766")
    with pytest.raises(RuntimeError, match="loopback"):
        android_mcp.accessibility_endpoint()


def test_accessibility_endpoint_rejects_unexpected_ports(monkeypatch):
    monkeypatch.setattr(android_mcp, "ACCESSIBILITY_URL", "http://127.0.0.1:9999")
    with pytest.raises(RuntimeError, match="port 18766"):
        android_mcp.accessibility_endpoint()


def test_parameters_cannot_override_the_selected_action():
    with pytest.raises(ValueError, match="cannot override"):
        android_mcp.build_accessibility_action("back", {"action": "home"})


def test_action_builder_validates_parameters_before_transport():
    assert android_mcp.build_accessibility_action("tap", {"x": 10, "y": 20}) == {
        "action": "tap", "x": 10, "y": 20
    }


def test_accessibility_endpoint_requires_explicit_port(monkeypatch):
    monkeypatch.setattr(android_mcp, "ACCESSIBILITY_URL", "http://127.0.0.1")
    with pytest.raises(RuntimeError, match="port 18766"):
        android_mcp.accessibility_endpoint()


@pytest.mark.parametrize("url", ["http://localhost:18766", "http://[::1]:18766"])
def test_accessibility_endpoint_matches_ipv4_listener_only(monkeypatch, url):
    monkeypatch.setattr(android_mcp, "ACCESSIBILITY_URL", url)
    with pytest.raises(RuntimeError, match="loopback"):
        android_mcp.accessibility_endpoint()


def test_android_network_flows_snapshot_uses_authenticated_loopback_route(monkeypatch):
    from app.adapters.edge import android_network_mcp_tools as module

    captured = {}

    def fake_request(path):
        captured["path"] = path
        return {
            "capture_owner": "jarvis",
            "flows": [
                {"package_names": ["com.example.chat"], "remote_port": 443},
                {"package_names": ["com.example.mail"], "remote_port": 443},
            ],
        }

    monkeypatch.setattr(module, "vpn_flow_request", fake_request, raising=False)
    result = module.read_android_network_flows_snapshot("com.example.chat")

    assert captured["path"] == "/v1/network/flows"
    assert len(result["flows"]) == 1
    assert result["flows"][0]["package_names"] == ["com.example.chat"]


def test_android_network_flows_snapshot_rejects_invalid_package_filter():
    from app.adapters.edge import android_network_mcp_tools as module

    with pytest.raises(ValueError, match="package"):
        module.read_android_network_flows_snapshot("../com.example.chat")


def test_android_network_tool_is_registered_with_read_only_name():
    from app.adapters.edge.android_network_mcp_tools import (
        register_android_network_tools,
    )

    class FakeMcp:
        def __init__(self):
            self.tools = {}

        def tool(self):
            def decorate(function):
                self.tools[function.__name__] = function
                return function
            return decorate

    server = FakeMcp()
    register_android_network_tools(server)

    assert "android_network_flows_snapshot" in server.tools


def test_android_mcp_registers_network_snapshot_and_protocol_registry_tools():
    from pathlib import Path

    source = (
        Path(__file__).resolve().parents[3]
        / "app" / "adapters" / "edge" / "jarvis_android_mcp.py"
    ).read_text(encoding="utf-8")
    assert "register_android_network_tools(mcp)" in source
    assert "register_protocol_pattern_tools(mcp, include_live_android=True)" in source


def test_android_network_snapshot_filter_requires_package_names_array(monkeypatch):
    from app.adapters.edge import android_network_mcp_tools as module

    monkeypatch.setattr(
        module,
        "vpn_flow_request",
        lambda _path: {
            "flows": [
                {"package_names": "com.example.chat"},
                {"package_names": ["com.example.chat"]},
            ]
        },
    )

    result = module.read_android_network_flows_snapshot("com.example.chat")

    assert result["flow_count"] == 1
    assert result["flows"] == [{"package_names": ["com.example.chat"]}]


@pytest.mark.parametrize(
    "payload",
    [
        {"action": "click_index", "index": 4},
        {"action": "set_text_index", "index": 3, "text": "Prompt completo"},
    ],
)
def test_accessibility_index_actions_accept_bounded_node_references(payload):
    assert android_mcp.validate_accessibility_action(payload) == payload


@pytest.mark.parametrize(
    "payload",
    [
        {"action": "click_index", "index": -1},
        {"action": "click_index", "index": True},
        {"action": "set_text_index", "index": 0, "text": "x" * 12001},
        {"action": "set_text_index", "index": 0, "text": "x", "extra": True},
    ],
)
def test_accessibility_index_actions_reject_invalid_node_references(payload):
    with pytest.raises(ValueError):
        android_mcp.validate_accessibility_action(payload)


def test_accessibility_app_launch_only_accepts_installed_llm_allowlist():
    assert android_mcp.build_accessibility_app_launch("claude") == {
        "package_name": "com.anthropic.claude"
    }
    with pytest.raises(ValueError, match="allowlist"):
        android_mcp.build_accessibility_app_launch("settings")


def test_android_mcp_registers_allowlisted_llm_app_launcher():
    from pathlib import Path

    source = (
        Path(__file__).resolve().parents[3]
        / "app" / "adapters" / "edge" / "jarvis_android_mcp.py"
    ).read_text(encoding="utf-8")
    assert "def android_accessibility_launch_llm_app" in source
    assert "build_accessibility_app_launch(app_id)" in source



def test_chatgpt_app_activity_reports_only_uniquely_attributed_network_metadata(monkeypatch):
    from app.adapters.edge import android_network_mcp_tools as module

    monkeypatch.setattr(
        module,
        "read_android_network_flows_snapshot",
        lambda _package: {
            "capture_owner": "jarvis",
            "capture_reason": "capturing",
            "flow_metadata_opt_in": True,
            "flows": [
                {
                    "package_names": ["com.openai.chatgpt"],
                    "attribution_status": "resolved",
                    "closed": False,
                    "last_seen_at": "2026-12-06T15:30:00Z",
                    "tx_bytes": 1200,
                    "rx_bytes": 3400,
                },
                {
                    "package_names": ["com.openai.chatgpt", "com.example.shared"],
                    "attribution_status": "shared_uid",
                    "closed": False,
                    "last_seen_at": "2026-12-06T15:30:01Z",
                    "tx_bytes": 9000,
                    "rx_bytes": 9000,
                },
            ],
        },
    )

    result = module.read_android_chatgpt_app_activity()

    assert result["status"] == "traffic_observed"
    assert result["connection_detected"] is True
    assert result["recent_flow_count"] == 1
    assert result["active_connection_count"] == 1
    assert result["last_seen_at"] == "2026-12-06T15:30:00Z"
    assert result["tx_bytes"] == 1200
    assert result["rx_bytes"] == 3400
    assert result["conversation_content_available"] is False
    assert "content" not in result


def test_chatgpt_app_activity_fails_closed_for_shared_uid_and_unresolved_attribution(monkeypatch):
    from app.adapters.edge import android_network_mcp_tools as module

    monkeypatch.setattr(
        module,
        "read_android_network_flows_snapshot",
        lambda _package: {
            "capture_owner": "jarvis",
            "capture_reason": "capturing",
            "flow_metadata_opt_in": True,
            "flows": [
                {
                    "package_names": ["com.openai.chatgpt", "com.example.companion"],
                    "attribution_status": "shared_uid",
                    "closed": False,
                    "tx_bytes": 500,
                    "rx_bytes": 700,
                },
                {
                    "package_names": ["com.openai.chatgpt"],
                    "attribution_status": "unresolved",
                    "closed": False,
                    "tx_bytes": 100,
                    "rx_bytes": 100,
                },
            ],
        },
    )

    result = module.read_android_chatgpt_app_activity()

    assert result["status"] == "not_observed"
    assert result["connection_detected"] is False
    assert result["recent_flow_count"] == 0
    assert result["tx_bytes"] == 0
    assert result["rx_bytes"] == 0


def test_chatgpt_app_activity_is_unavailable_without_jarvis_vpn_and_flow_consent(monkeypatch):
    from app.adapters.edge import android_network_mcp_tools as module

    monkeypatch.setattr(
        module,
        "read_android_network_flows_snapshot",
        lambda _package: {
            "capture_owner": "external",
            "capture_reason": "external_vpn_not_owned",
            "flow_metadata_opt_in": True,
            "flows": [],
        },
    )

    result = module.read_android_chatgpt_app_activity()

    assert result["status"] == "unavailable"
    assert result["connection_detected"] is False
    assert result["capture_reason"] == "external_vpn_not_owned"
    assert result["conversation_content_available"] is False


def test_chatgpt_app_activity_tool_is_registered_as_read_only():
    from app.adapters.edge.android_network_mcp_tools import register_android_network_tools

    class FakeMcp:
        def __init__(self):
            self.tools = {}

        def tool(self):
            def decorate(function):
                self.tools[function.__name__] = function
                return function
            return decorate

    server = FakeMcp()
    register_android_network_tools(server)

    assert "android_chatgpt_app_activity" in server.tools



def test_chatgpt_app_activity_ignores_malformed_byte_counters(monkeypatch):
    from app.adapters.edge import android_network_mcp_tools as module

    monkeypatch.setattr(
        module,
        "read_android_network_flows_snapshot",
        lambda _package: {
            "capture_owner": "jarvis",
            "capture_reason": "capturing",
            "flow_metadata_opt_in": True,
            "flows": [
                {
                    "package_names": ["com.openai.chatgpt"],
                    "attribution_status": "resolved",
                    "closed": False,
                    "tx_bytes": -10,
                    "rx_bytes": True,
                }
            ],
        },
    )

    result = module.read_android_chatgpt_app_activity()

    assert result["connection_detected"] is True
    assert result["tx_bytes"] == 0
    assert result["rx_bytes"] == 0



def test_chatgpt_app_activity_orders_mixed_precision_timestamps_by_instant(monkeypatch):
    from app.adapters.edge import android_network_mcp_tools as module

    monkeypatch.setattr(
        module,
        "read_android_network_flows_snapshot",
        lambda _package: {
            "capture_owner": "jarvis",
            "capture_reason": "capturing",
            "flow_metadata_opt_in": True,
            "flows": [
                {
                    "package_names": ["com.openai.chatgpt"],
                    "attribution_status": "resolved",
                    "closed": True,
                    "last_seen_at": "2026-12-06T15:30:00Z",
                    "tx_bytes": 10,
                    "rx_bytes": 20,
                },
                {
                    "package_names": ["com.openai.chatgpt"],
                    "attribution_status": "resolved",
                    "closed": True,
                    "last_seen_at": "2026-12-06T15:30:00.500Z",
                    "tx_bytes": 30,
                    "rx_bytes": 40,
                },
            ],
        },
    )

    result = module.read_android_chatgpt_app_activity()

    assert result["last_seen_at"] == "2026-12-06T15:30:00.500Z"
