"""Authenticated loopback client for Jarvis VPN flow metadata.

This transport is independent of Android AccessibilityService and exposes only
the VPN service's bounded, consent-gated network metadata endpoint.
"""
from __future__ import annotations

import json
import os
import urllib.error
import urllib.parse
import urllib.request
from typing import Any

from app.adapters.edge.android_accessibility_client import (
    ACCESSIBILITY_MAX_RESPONSE,
    ACCESSIBILITY_TIMEOUT,
    accessibility_token,
)

VPN_FLOW_URL = os.environ.get(
    "JARVIS_ANDROID_VPN_FLOW_URL", "http://127.0.0.1:18767"
).rstrip("/")
VPN_FLOW_TIMEOUT = ACCESSIBILITY_TIMEOUT
VPN_FLOW_MAX_RESPONSE = ACCESSIBILITY_MAX_RESPONSE
_ALLOWED_ROUTES = frozenset({"/healthz", "/v1/network/flows"})


def vpn_flow_endpoint() -> str:
    parsed = urllib.parse.urlsplit(VPN_FLOW_URL)
    if (
        parsed.scheme != "http"
        or parsed.hostname != "127.0.0.1"
        or parsed.port != 18767
        or parsed.username
        or parsed.password
        or parsed.path
        or parsed.query
        or parsed.fragment
    ):
        raise RuntimeError(
            "Jarvis VPN metadata endpoint must use HTTP loopback on port 18767."
        )
    return VPN_FLOW_URL


def vpn_flow_request(path: str) -> dict[str, Any]:
    if path not in _ALLOWED_ROUTES:
        raise ValueError("Invalid Jarvis VPN metadata route.")
    request = urllib.request.Request(
        vpn_flow_endpoint() + path,
        headers={
            "Authorization": "Bearer " + accessibility_token(),
            "Accept": "application/json",
        },
        method="GET",
    )
    try:
        with urllib.request.urlopen(request, timeout=VPN_FLOW_TIMEOUT) as response:
            raw = response.read(VPN_FLOW_MAX_RESPONSE + 1)
        if len(raw) > VPN_FLOW_MAX_RESPONSE:
            raise RuntimeError(
                "Jarvis VPN metadata response exceeded the configured size limit."
            )
        result = json.loads(raw.decode("utf-8"))
    except urllib.error.HTTPError as error:
        if error.code == 401:
            raise RuntimeError(
                "Jarvis VPN metadata bridge rejected the local pairing token."
            ) from None
        if error.code == 404:
            raise RuntimeError(
                "Jarvis VPN metadata bridge is not running."
            ) from None
        raise RuntimeError(
            f"Jarvis VPN metadata bridge returned HTTP {error.code}."
        ) from None
    except (urllib.error.URLError, TimeoutError, OSError):
        raise RuntimeError(
            "Cannot reach the Jarvis VPN metadata bridge on loopback."
        ) from None
    except (UnicodeDecodeError, json.JSONDecodeError):
        raise RuntimeError(
            "Jarvis VPN metadata bridge returned an invalid response."
        ) from None
    if not isinstance(result, dict):
        raise RuntimeError(
            "Jarvis VPN metadata bridge returned an invalid response shape."
        )
    return result
