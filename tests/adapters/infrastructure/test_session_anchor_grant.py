"""Anchor-signed session grants: shell cannot mint or extend a session."""

import base64
import json
from pathlib import Path
from datetime import datetime, timedelta, timezone

import pytest
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

from app.adapters.infrastructure.session_authorization import (
    SessionAuthorizationError,
    SessionAuthorizationGateway,
    anchor_public_key_fingerprint,
    canonical_anchor_grant,
)


def _b64url(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


class _Anchor:
    """Stands in for Jarvis Mobile's Keystore signer in tests."""

    def __init__(self):
        self.key = ec.generate_private_key(ec.SECP256R1())
        self.public_key = _b64url(
            self.key.public_key().public_bytes(
                serialization.Encoding.DER,
                serialization.PublicFormat.SubjectPublicKeyInfo,
            )
        )

    def sign(self, grant):
        signature = self.key.sign(canonical_anchor_grant(grant), ec.ECDSA(hashes.SHA256()))
        return {"signature": _b64url(signature), "public_key": self.public_key}

    def write_pin(self, path):
        path.write_text(
            json.dumps(
                {
                    "public_key": self.public_key,
                    "fingerprint_sha256": anchor_public_key_fingerprint(self.public_key),
                }
            ),
            encoding="utf-8",
        )


def _gateway(tmp_path, anchor=None, pin=True, clock=None):
    pin_path = tmp_path / "anchor_pin.json"
    if anchor is not None and pin:
        anchor.write_pin(pin_path)
    return SessionAuthorizationGateway(
        tmp_path / "session.json",
        clock=clock or (lambda: datetime(2026, 12, 29, 12, tzinfo=timezone.utc)),
        anchor_pin_path=pin_path,
        anchor_signer=anchor.sign if anchor else None,
    )


def test_signed_grant_issues_and_authenticates(tmp_path):
    anchor = _Anchor()
    gateway = _gateway(tmp_path, anchor)
    created = gateway.create_session(profile="termux_developer", ttl_minutes=30)
    assert created["anchor_signed"] is True
    gateway.authenticate(created["pairing_code"])
    assert gateway.require("android.shell.exec")["profile"] == "termux_developer"


def test_create_without_confirmation_fails_closed_once_pinned(tmp_path):
    anchor = _Anchor()
    gateway = _gateway(tmp_path, anchor)
    gateway._anchor_signer = None
    with pytest.raises(SessionAuthorizationError, match="anchor confirmation"):
        gateway.create_session(profile="termux_developer")


def test_legacy_session_grandfathered_until_pin_enrolled(tmp_path):
    gateway = _gateway(tmp_path)  # no pin file
    created = gateway.create_session(profile="termux_developer")
    gateway.authenticate(created["pairing_code"])
    assert gateway.require("android.shell.exec")

    anchor = _Anchor()
    anchor.write_pin(tmp_path / "anchor_pin.json")
    with pytest.raises(SessionAuthorizationError, match="signed anchor grant"):
        gateway.require("android.shell.exec")


def test_shell_editing_lease_past_signed_deadline_fails_closed(tmp_path):
    now = [datetime(2026, 12, 29, 12, tzinfo=timezone.utc)]
    anchor = _Anchor()
    gateway = _gateway(tmp_path, anchor, clock=lambda: now[0])
    created = gateway.create_session(profile="termux_developer", ttl_minutes=30)
    gateway.authenticate(created["pairing_code"])

    # The shell bridge rewrites the JSON directly, zeroing the 7-day clock.
    path = tmp_path / "session.json"
    state = json.loads(path.read_text(encoding="utf-8"))
    state["pairing_consumed_at"] = (now[0] + timedelta(days=30)).isoformat()
    state["last_activity_at"] = (now[0] + timedelta(days=30)).isoformat()
    state["expires_at"] = (now[0] + timedelta(days=31)).isoformat()
    path.write_text(json.dumps(state), encoding="utf-8")
    now[0] += timedelta(days=30)
    with pytest.raises(SessionAuthorizationError):
        gateway.require("android.shell.exec")


def test_tampered_grant_and_profile_escalation_fail_closed(tmp_path):
    anchor = _Anchor()
    gateway = _gateway(tmp_path, anchor)
    gateway.create_session(profile="observer", ttl_minutes=30)
    path = tmp_path / "session.json"
    state = json.loads(path.read_text(encoding="utf-8"))
    state["anchor_grant"]["grant"]["profile"] = "termux_developer"
    path.write_text(json.dumps(state), encoding="utf-8")
    with pytest.raises(SessionAuthorizationError, match="signature"):
        gateway.status() if False else gateway.authenticate("whatever")


def test_wrong_anchor_key_rejected_against_pin(tmp_path):
    anchor = _Anchor()
    impostor = _Anchor()
    gateway = _gateway(tmp_path, anchor)
    gateway._anchor_signer = impostor.sign
    with pytest.raises(SessionAuthorizationError, match="pinned"):
        gateway.create_session(profile="termux_developer")


def test_signed_absolute_deadline_clamps_idle_lease(tmp_path):
    now = [datetime(2026, 12, 29, 12, tzinfo=timezone.utc)]
    anchor = _Anchor()
    gateway = _gateway(tmp_path, anchor, clock=lambda: now[0])
    created = gateway.create_session(profile="termux_developer", ttl_minutes=30)
    gateway.authenticate(created["pairing_code"])
    # Activity near the end of the 7 days cannot push past the signed cap.
    for _ in range(6):
        now[0] += timedelta(hours=23)
        gateway.require("android.shell.exec")
    now[0] += timedelta(hours=23)
    result = gateway.require("android.shell.exec")
    assert datetime.fromisoformat(result["expires_at"]) <= datetime(
        2027, 1, 5, 12, tzinfo=timezone.utc
    )
    now[0] = datetime(2027, 1, 5, 12, 0, 1, tzinfo=timezone.utc)
    with pytest.raises(SessionAuthorizationError, match="maximum lifetime"):
        gateway.require("android.shell.exec")


def test_committed_anchor_pin_is_valid_and_fingerprint_matches(tmp_path):
    """Enrollment guard: the pin in the repo must load and self-verify."""
    pin_path = (
        Path(__file__).resolve().parents[3] / "config" / "session_anchor_pin.json"
    )
    pin = json.loads(pin_path.read_text(encoding="utf-8"))
    assert pin["fingerprint_sha256"] == anchor_public_key_fingerprint(
        pin["public_key"]
    )
    gateway = SessionAuthorizationGateway(
        tmp_path / "session.json", anchor_pin_path=pin_path
    )
    assert gateway._load_anchor_pin() == pin["public_key"]
