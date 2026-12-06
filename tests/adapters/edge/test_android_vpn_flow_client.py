from __future__ import annotations

import json

import pytest
from app.adapters.edge import android_vpn_flow_client as client


def test_vpn_flow_endpoint_is_fixed_to_ipv4_loopback(monkeypatch):
    monkeypatch.setattr(client, "VPN_FLOW_URL", "http://192.168.1.10:18767")
    with pytest.raises(RuntimeError, match="loopback"):
        client.vpn_flow_endpoint()


def test_vpn_flow_request_uses_pairing_token_and_read_only_get(monkeypatch):
    monkeypatch.setattr(client, "accessibility_token", lambda: "a" * 48)
    captured = {}

    class FakeResponse:
        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def read(self, _limit):
            return b'{"capture_owner":"jarvis","flows":[]}'

    def fake_urlopen(request, timeout):
        captured["url"] = request.full_url
        captured["method"] = request.method
        captured["authorization"] = request.get_header("Authorization")
        captured["timeout"] = timeout
        return FakeResponse()

    monkeypatch.setattr(client.urllib.request, "urlopen", fake_urlopen)

    result = client.vpn_flow_request("/v1/network/flows")

    assert result == {"capture_owner": "jarvis", "flows": []}
    assert captured == {
        "url": "http://127.0.0.1:18767/v1/network/flows",
        "method": "GET",
        "authorization": "Bearer " + "a" * 48,
        "timeout": client.VPN_FLOW_TIMEOUT,
    }


def test_vpn_flow_request_rejects_non_metadata_routes():
    with pytest.raises(ValueError, match="route"):
        client.vpn_flow_request("/v1/screenshot")


def test_vpn_flow_request_rejects_invalid_json(monkeypatch):
    monkeypatch.setattr(client, "accessibility_token", lambda: "b" * 48)

    class FakeResponse:
        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

        def read(self, _limit):
            return b"not-json"

    monkeypatch.setattr(client.urllib.request, "urlopen", lambda *_args, **_kwargs: FakeResponse())

    with pytest.raises(RuntimeError, match="invalid response"):
        client.vpn_flow_request("/healthz")
