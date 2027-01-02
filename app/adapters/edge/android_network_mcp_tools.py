"""Read-only access to the authenticated Android VPN flow snapshot."""
from __future__ import annotations

import re
from datetime import datetime, timezone
from typing import Any

from app.adapters.edge.android_vpn_flow_client import vpn_flow_request

_PACKAGE_NAME = re.compile(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+\Z")


def read_android_network_flows_snapshot(package_filter: str = "") -> dict[str, Any]:
    """Read current in-memory VPN flow metadata from the paired Android app."""
    package_filter = package_filter.strip()
    if package_filter and not _PACKAGE_NAME.fullmatch(package_filter):
        raise ValueError("Invalid Android package name filter")
    result = vpn_flow_request("/v1/network/flows")
    flows = result.get("flows")
    if not isinstance(flows, list):
        raise RuntimeError("Android network snapshot returned an invalid flows collection")
    if package_filter:
        filtered_flows = [
            flow for flow in flows
            if isinstance(flow, dict)
            and isinstance(flow.get("package_names"), list)
            and package_filter in flow["package_names"]
        ]
        result = {**result, "flows": filtered_flows, "flow_count": len(filtered_flows)}
    return result


_CHATGPT_PACKAGE = "com.openai.chatgpt"


def read_android_chatgpt_app_activity() -> dict[str, Any]:
    """Report ChatGPT app network activity from consented, UID-attributed VPN metadata.

    This intentionally exposes no remote endpoints, payload-derived hostnames,
    packet contents, prompts, responses, or UI state. A shared or unresolved UID
    is never attributed to ChatGPT.
    """
    snapshot = read_android_network_flows_snapshot(_CHATGPT_PACKAGE)
    capture_owner = snapshot.get("capture_owner")
    capture_reason = snapshot.get("capture_reason") or "capture_state_unknown"
    flow_metadata_opt_in = snapshot.get("flow_metadata_opt_in") is True

    if capture_owner != "jarvis" or not flow_metadata_opt_in:
        return {
            "app_id": "chatgpt",
            "package_name": _CHATGPT_PACKAGE,
            "status": "unavailable",
            "connection_detected": False,
            "capture_owner": capture_owner or "unknown",
            "capture_reason": capture_reason,
            "flow_metadata_opt_in": flow_metadata_opt_in,
            "recent_flow_count": 0,
            "active_connection_count": 0,
            "last_seen_at": None,
            "tx_bytes": 0,
            "rx_bytes": 0,
            "capture_mode": "network_metadata_only",
            "conversation_content_available": False,
        }

    flows = snapshot.get("flows")
    if not isinstance(flows, list):
        raise RuntimeError("Android network snapshot returned an invalid flows collection")

    attributed = [
        flow
        for flow in flows
        if isinstance(flow, dict)
        and flow.get("attribution_status") == "resolved"
        and flow.get("package_names") == [_CHATGPT_PACKAGE]
    ]

    def byte_count(flow: dict[str, Any], key: str) -> int:
        value = flow.get(key, 0)
        if isinstance(value, int) and not isinstance(value, bool) and value >= 0:
            return value
        return 0

    def timestamp_instant(value: Any) -> datetime | None:
        if not isinstance(value, str) or not value:
            return None
        normalized = value[:-1] + "+00:00" if value.endswith("Z") else value
        try:
            parsed = datetime.fromisoformat(normalized)
        except ValueError:
            return None
        if parsed.tzinfo is None:
            parsed = parsed.replace(tzinfo=timezone.utc)
        return parsed.astimezone(timezone.utc)

    timestamp_candidates = []
    for flow in attributed:
        value = flow.get("last_seen_at")
        instant = timestamp_instant(value)
        if instant is not None:
            timestamp_candidates.append((instant, value))
    latest_timestamp = (
        max(timestamp_candidates, key=lambda candidate: candidate[0])[1]
        if timestamp_candidates
        else None
    )
    return {
        "app_id": "chatgpt",
        "package_name": _CHATGPT_PACKAGE,
        "status": "traffic_observed" if attributed else "not_observed",
        "connection_detected": bool(attributed),
        "capture_owner": "jarvis",
        "capture_reason": capture_reason,
        "flow_metadata_opt_in": True,
        "recent_flow_count": len(attributed),
        "active_connection_count": sum(
            flow.get("closed") is False for flow in attributed
        ),
        "last_seen_at": latest_timestamp,
        "tx_bytes": sum(byte_count(flow, "tx_bytes") for flow in attributed),
        "rx_bytes": sum(byte_count(flow, "rx_bytes") for flow in attributed),
        "capture_mode": "network_metadata_only",
        "conversation_content_available": False,
    }

def register_android_network_tools(mcp: Any) -> None:
    @mcp.tool()
    def android_network_flows_snapshot(package_filter: str = "") -> dict[str, Any]:
        """Read bounded VPN flows and protocol metadata from the paired Android app.

        Requires Jarvis to own Android's active VPN and flow metadata consent.
        Payload-derived hostnames additionally require the separate protocol metadata consent.
        This tool never returns raw packet bytes or encrypted application content.
        """
        return read_android_network_flows_snapshot(package_filter)

    @mcp.tool()
    def android_chatgpt_app_activity() -> dict[str, Any]:
        """Detect ChatGPT app network activity without UI or conversation-content access.

        Requires Jarvis to own Android's active VPN and the existing flow-metadata
        consent. Reports only uniquely attributed connection counters and timestamps.
        """
        return read_android_chatgpt_app_activity()
