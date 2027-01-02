"""Durable single-use pairing and renewable capability authorization for remote host tools.

The local CLI issues a one-time high-entropy code. The MCP process stores only
its SHA-256 digest, consumes it once, and then checks the active session,
expiry, revocation and capability on every host operation. This is an
additional authorization layer; it does not replace Tailscale or transport TLS.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import hmac
import json
import os
import secrets
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any

SCHEMA_VERSION = 1
MAX_PAIRING_ATTEMPTS = 5
MIN_TTL_MINUTES = 5
MAX_TTL_MINUTES = 120
AUTHENTICATED_IDLE_TIMEOUT_MINUTES = 24 * 60
# Absolute ceiling on an authenticated session, counted from pairing. Activity
# renews the idle lease, but never past this point: without a hard cap a
# session used at least once per idle window would live forever, and its
# declared expiry would keep moving instead of ever taking effect.
AUTHENTICATED_MAX_LIFETIME_MINUTES = 7 * 24 * 60
ANCHOR_GRANT_VERSION = 1
ANCHOR_GRANT_FIELDS = frozenset(
    {
        "version",
        "session_id",
        "profile",
        "capabilities",
        "secret_sha256",
        "issued_at",
        "pairing_expires_at",
        "absolute_expires_at",
        "nonce",
    }
)

PROFILES: dict[str, frozenset[str]] = {
    "observer": frozenset(
        {
            "host.fs.list",
            "host.fs.read",
            "host.command.profiles",
            "host.command.readonly",
        }
    ),
    "developer": frozenset(
        {
            "host.fs.list",
            "host.fs.read",
            "host.command.profiles",
            "host.command.readonly",
            "host.command.git_read",
            "host.command.inspect_d",
        }
    ),
    "termux_developer": frozenset(
        {
            "android.shell.exec",
        }
    ),
    "termux_communication": frozenset(
        {
            "communication.chatgpt.prompt",
        }
    ),
    "termux_jarvis": frozenset(
        {
            "android.shell.exec",
            "communication.chatgpt.prompt",
            "prospecting.cnpj.read",
            "prospecting.outreach.manage",
            "prospecting.demand.manage",
        }
    ),
}


def _now() -> datetime:
    return datetime.now(timezone.utc)


def _timestamp(value: datetime) -> str:
    if value.tzinfo is None or value.utcoffset() is None:
        raise ValueError("timestamps must be timezone-aware")
    return value.astimezone(timezone.utc).isoformat()


def _parse_timestamp(value: str) -> datetime:
    parsed = datetime.fromisoformat(value)
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise ValueError("stored timestamp is not timezone-aware")
    return parsed.astimezone(timezone.utc)


def default_state_path() -> Path:
    configured = os.environ.get("JARVIS_SESSION_AUTH_STATE", "").strip()
    if configured:
        return Path(configured).expanduser()
    if os.name == "nt":
        root = Path(os.environ.get("LOCALAPPDATA", Path.home() / "AppData/Local"))
        return root / "Jarvis" / "session_authorization.json"
    return Path.home() / ".local" / "state" / "jarvis" / "session_authorization.json"


def default_anchor_pin_path() -> Path:
    """Pin of the Jarvis Mobile anchor public key, committed in the repo.

    The pin deliberately does not live beside the session state: the shell
    bridge shares the Termux UID and can rewrite any file there silently,
    while replacing a committed pin is a visible repository diff. Until the
    pin is enrolled and committed, legacy sessions are grandfathered.
    """

    configured = os.environ.get("JARVIS_SESSION_ANCHOR_PIN", "").strip()
    if configured:
        return Path(configured).expanduser()
    return Path(__file__).resolve().parents[3] / "config" / "session_anchor_pin.json"


def _b64url_decode(value: Any) -> bytes:
    if not isinstance(value, str) or not value or len(value) > 4096:
        raise SessionAuthorizationError("anchor grant encoding is invalid")
    try:
        return base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
    except (ValueError, base64.binascii.Error) as exc:
        raise SessionAuthorizationError("anchor grant encoding is invalid") from exc


def canonical_anchor_grant(grant: Any) -> bytes:
    """Canonical bytes signed by Jarvis Mobile; exact field set, sorted keys."""

    if not isinstance(grant, dict) or set(grant) != ANCHOR_GRANT_FIELDS:
        raise SessionAuthorizationError("anchor grant fields are invalid")
    if grant["version"] != ANCHOR_GRANT_VERSION:
        raise SessionAuthorizationError("anchor grant version is unsupported")
    for field in ("session_id", "profile", "secret_sha256", "nonce"):
        if not isinstance(grant[field], str) or not grant[field]:
            raise SessionAuthorizationError("anchor grant fields are invalid")
    capabilities = grant["capabilities"]
    if (
        not isinstance(capabilities, list)
        or not all(isinstance(item, str) and item for item in capabilities)
        or capabilities != sorted(set(capabilities))
    ):
        raise SessionAuthorizationError("anchor grant capabilities are invalid")
    return json.dumps(grant, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode(
        "utf-8"
    )


def verify_anchor_signature(grant: Any, signature_b64url: Any, public_key_b64url: Any) -> None:
    """Verify ECDSA P-256/SHA-256 (DER) over the canonical grant bytes."""

    payload = canonical_anchor_grant(grant)
    signature = _b64url_decode(signature_b64url)
    public_key_der = _b64url_decode(public_key_b64url)
    try:
        from cryptography.exceptions import InvalidSignature
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import ec
    except ImportError as exc:  # pragma: no cover - core dependency
        raise SessionAuthorizationError("anchor verification dependency is unavailable") from exc
    try:
        public_key = serialization.load_der_public_key(public_key_der)
        if not isinstance(public_key, ec.EllipticCurvePublicKey) or not isinstance(
            public_key.curve, ec.SECP256R1
        ):
            raise SessionAuthorizationError("anchor public key is invalid")
        public_key.verify(signature, payload, ec.ECDSA(hashes.SHA256()))
    except SessionAuthorizationError:
        raise
    except (InvalidSignature, ValueError, TypeError) as exc:
        raise SessionAuthorizationError("anchor grant signature is invalid") from exc


def anchor_public_key_fingerprint(public_key_b64url: str) -> str:
    return hashlib.sha256(_b64url_decode(public_key_b64url)).hexdigest()


class SessionAuthorizationError(PermissionError):
    """Raised when a remote operation lacks a valid session capability."""


class SessionAuthorizationGateway:
    """Single-active-session gateway with one-time pairing and per-call checks."""

    def __init__(
        self,
        state_path: str | Path | None = None,
        *,
        clock: Callable[[], datetime] = _now,
        anchor_pin_path: str | Path | None = None,
        anchor_signer: Callable[[dict[str, Any]], dict[str, Any]] | None = None,
    ) -> None:
        self.state_path = Path(state_path) if state_path else default_state_path()
        self._clock = clock
        self._lock = threading.RLock()
        self.anchor_pin_path = (
            Path(anchor_pin_path) if anchor_pin_path else default_anchor_pin_path()
        )
        self._anchor_signer = anchor_signer

    def _load_anchor_pin(self) -> str | None:
        try:
            raw = self.anchor_pin_path.read_text(encoding="utf-8")
        except FileNotFoundError:
            return None
        except OSError as exc:
            raise SessionAuthorizationError("anchor pin is unreadable") from exc
        try:
            pin = json.loads(raw)
            public_key = pin["public_key"]
            _b64url_decode(public_key)
            fingerprint = pin.get("fingerprint_sha256")
            if fingerprint is not None and fingerprint != (
                anchor_public_key_fingerprint(public_key)
            ):
                raise ValueError("fingerprint mismatch")
            return public_key
        except (ValueError, KeyError, TypeError, SessionAuthorizationError) as exc:
            raise SessionAuthorizationError("anchor pin is invalid") from exc

    def _assert_no_live_session(self) -> None:
        current = self._read_state(required=False)
        if current and not current.get("revoked_at"):
            expires = _parse_timestamp(current["expires_at"])
            consumed_at = current.get("pairing_consumed_at")
            grant = (current.get("anchor_grant") or {}).get("grant") or {}
            if grant.get("absolute_expires_at"):
                past_absolute_lifetime = self._now() >= _parse_timestamp(
                    grant["absolute_expires_at"]
                )
            else:
                past_absolute_lifetime = bool(
                    consumed_at
                    and self._now()
                    >= _parse_timestamp(consumed_at)
                    + timedelta(minutes=AUTHENTICATED_MAX_LIFETIME_MINUTES)
                )
            if expires > self._now() and not past_absolute_lifetime:
                raise ValueError("an unexpired session exists; revoke it before creating another")

    def create_session(self, *, profile: str = "observer", ttl_minutes: int = 30) -> dict[str, Any]:
        if not isinstance(profile, str) or profile not in PROFILES:
            raise ValueError(f"unsupported profile: {profile}")
        if isinstance(ttl_minutes, bool) or not isinstance(ttl_minutes, int):
            raise ValueError("ttl_minutes must be an integer")
        if not MIN_TTL_MINUTES <= ttl_minutes <= MAX_TTL_MINUTES:
            raise ValueError(f"ttl_minutes must be between {MIN_TTL_MINUTES} and {MAX_TTL_MINUTES}")
        pin = self._load_anchor_pin()
        if pin is not None and self._anchor_signer is None:
            raise SessionAuthorizationError(
                "anchor confirmation in Jarvis Mobile is required to issue a session"
            )
        with self._lock, self._exclusive_file_lock():
            self._assert_no_live_session()
        code = secrets.token_urlsafe(32)
        now = self._now()
        session_id = uuid.uuid4().hex
        pairing_expires = now + timedelta(minutes=ttl_minutes)
        state: dict[str, Any] = {
            "schema_version": SCHEMA_VERSION,
            "session_id": session_id,
            "profile": profile,
            "capabilities": sorted(PROFILES[profile]),
            "created_at": _timestamp(now),
            "expires_at": _timestamp(pairing_expires),
            "secret_sha256": hashlib.sha256(code.encode("utf-8")).hexdigest(),
            "pairing_consumed_at": None,
            "last_activity_at": None,
            "failed_attempts": 0,
            "revoked_at": None,
        }
        if self._anchor_signer is not None:
            grant = {
                "version": ANCHOR_GRANT_VERSION,
                "session_id": session_id,
                "profile": profile,
                "capabilities": state["capabilities"],
                "secret_sha256": state["secret_sha256"],
                "issued_at": state["created_at"],
                "pairing_expires_at": state["expires_at"],
                "absolute_expires_at": _timestamp(
                    now + timedelta(minutes=AUTHENTICATED_MAX_LIFETIME_MINUTES)
                ),
                "nonce": secrets.token_urlsafe(24),
            }
            # Signing waits for the owner's tap in Jarvis Mobile; it runs
            # outside the state lock so status/revoke stay responsive and a
            # refusal or timeout issues nothing.
            signed = self._anchor_signer(grant)
            if not isinstance(signed, dict):
                raise SessionAuthorizationError("anchor confirmation was refused")
            signature = signed.get("signature")
            public_key = signed.get("public_key")
            if pin is not None and public_key != pin:
                raise SessionAuthorizationError("anchor public key does not match the pinned key")
            verify_anchor_signature(grant, signature, public_key)
            state["anchor_grant"] = {
                "grant": grant,
                "signature": signature,
                "public_key": public_key,
            }
        with self._lock, self._exclusive_file_lock():
            self._assert_no_live_session()
            self._write_state(state)
        return {
            "session_id": session_id,
            "profile": profile,
            "expires_at": state["expires_at"],
            "capabilities": state["capabilities"],
            "pairing_code": code,
            "anchor_signed": "anchor_grant" in state,
        }

    def authenticate(self, pairing_code: str) -> dict[str, Any]:
        if not isinstance(pairing_code, str) or not pairing_code or len(pairing_code) > 256:
            raise SessionAuthorizationError("invalid or expired pairing code")
        with self._lock, self._exclusive_file_lock():
            state = self._read_state(required=True)
            self._validate_live_state(state)
            expected = state.get("secret_sha256")
            supplied = hashlib.sha256(pairing_code.encode("utf-8")).hexdigest()
            if (
                state.get("pairing_consumed_at")
                or not expected
                or state.get("failed_attempts", 0) >= MAX_PAIRING_ATTEMPTS
                or not hmac.compare_digest(expected, supplied)
            ):
                if (
                    not state.get("pairing_consumed_at")
                    and state.get("failed_attempts", 0) < MAX_PAIRING_ATTEMPTS
                ):
                    state["failed_attempts"] = int(state.get("failed_attempts", 0)) + 1
                    if state["failed_attempts"] >= MAX_PAIRING_ATTEMPTS:
                        state["secret_sha256"] = None
                    self._write_state(state)
                raise SessionAuthorizationError("invalid, consumed, or locked pairing code")
            authenticated_at = self._now()
            state["pairing_consumed_at"] = _timestamp(authenticated_at)
            state["last_activity_at"] = _timestamp(authenticated_at)
            absolute_deadline = self._validate_anchor_grant(state)
            lease_deadline = authenticated_at + timedelta(
                minutes=AUTHENTICATED_IDLE_TIMEOUT_MINUTES
            )
            if absolute_deadline is not None:
                lease_deadline = min(lease_deadline, absolute_deadline)
            state["expires_at"] = _timestamp(lease_deadline)
            state["secret_sha256"] = None
            self._write_state(state)
            return self._public_state(state, authenticated=True)

    def require(self, capability: str) -> dict[str, Any]:
        with self._lock, self._exclusive_file_lock():
            state = self._read_state(required=True)
            self._validate_live_state(state)
            if not state.get("pairing_consumed_at"):
                raise SessionAuthorizationError("remote session is not paired")
            capabilities = state.get("capabilities", [])
            if capability not in capabilities:
                raise SessionAuthorizationError(f"session lacks capability: {capability}")
            # The consumed pairing is the durable authentication record. Renew
            # the idle lease atomically so MCP process restarts do not revoke it,
            # but never past the absolute lifetime counted from pairing.
            now = self._now()
            paired_at = _parse_timestamp(state["pairing_consumed_at"])
            absolute_deadline = self._validate_anchor_grant(state) or (
                paired_at + timedelta(minutes=AUTHENTICATED_MAX_LIFETIME_MINUTES)
            )
            state["last_activity_at"] = _timestamp(now)
            state["expires_at"] = _timestamp(
                min(
                    now + timedelta(minutes=AUTHENTICATED_IDLE_TIMEOUT_MINUTES),
                    absolute_deadline,
                )
            )
            self._write_state(state)
            return {
                "session_id": state["session_id"],
                "profile": state["profile"],
                "capability": capability,
                "expires_at": state["expires_at"],
            }

    def status(self) -> dict[str, Any]:
        with self._lock, self._exclusive_file_lock():
            state = self._read_state(required=False)
            if not state:
                return {"status": "no_session"}
            try:
                self._validate_live_state(state)
            except SessionAuthorizationError as exc:
                try:
                    return self._public_state(state, authenticated=False) | {"status": "inactive"}
                except (KeyError, TypeError):
                    return {"status": "inactive", "error": str(exc)}
            authenticated = bool(state.get("pairing_consumed_at"))
            status = (
                "authenticated"
                if authenticated
                else (
                    "pairing_locked"
                    if state.get("failed_attempts", 0) >= MAX_PAIRING_ATTEMPTS
                    else "awaiting_pairing"
                )
            )
            return self._public_state(state, authenticated=authenticated) | {"status": status}

    def revoke(self) -> dict[str, Any]:
        with self._lock, self._exclusive_file_lock():
            state = self._read_state(required=False)
            if not state:
                return {"status": "no_session"}
            if not state.get("revoked_at"):
                state["revoked_at"] = _timestamp(self._now())
                state["secret_sha256"] = None
                self._write_state(state)
            return {"status": "revoked", "session_id": state["session_id"]}

    def _now(self) -> datetime:
        value = self._clock()
        if value.tzinfo is None or value.utcoffset() is None:
            raise SessionAuthorizationError("authorization clock must be timezone-aware")
        return value.astimezone(timezone.utc)

    def _validate_anchor_grant(self, state: dict[str, Any]) -> datetime | None:
        """Return the signed absolute deadline, or None for grandfathered legacy.

        Legacy state without a grant is accepted only while no anchor pin is
        committed. Once enrolled, deleting the grant (or editing lease fields
        past the signed deadline) fails closed; the shell bridge cannot mint
        a signature because the key never leaves Jarvis Mobile's Keystore.
        """

        pin = self._load_anchor_pin()
        block = state.get("anchor_grant")
        if block is None:
            if pin is not None:
                raise SessionAuthorizationError("session lacks a signed anchor grant")
            return None
        if not isinstance(block, dict) or set(block) != {
            "grant",
            "signature",
            "public_key",
        }:
            raise SessionAuthorizationError("anchor grant state is invalid")
        grant = block["grant"]
        public_key = block["public_key"]
        if pin is not None and public_key != pin:
            raise SessionAuthorizationError("anchor public key does not match the pinned key")
        verify_anchor_signature(grant, block["signature"], public_key)
        if (
            grant["session_id"] != state.get("session_id")
            or grant["profile"] != state.get("profile")
            or grant["capabilities"] != state.get("capabilities")
            or grant["issued_at"] != state.get("created_at")
        ):
            raise SessionAuthorizationError("anchor grant does not match session state")
        try:
            issued_at = _parse_timestamp(grant["issued_at"])
            pairing_expires_at = _parse_timestamp(grant["pairing_expires_at"])
            absolute_expires_at = _parse_timestamp(grant["absolute_expires_at"])
            expires_at = _parse_timestamp(state["expires_at"])
        except (KeyError, TypeError, ValueError) as exc:
            raise SessionAuthorizationError("anchor grant timestamps are invalid") from exc
        if (
            pairing_expires_at <= issued_at
            or pairing_expires_at - issued_at > timedelta(minutes=MAX_TTL_MINUTES)
            or absolute_expires_at <= pairing_expires_at
            or absolute_expires_at - issued_at
            > timedelta(minutes=AUTHENTICATED_MAX_LIFETIME_MINUTES)
            or expires_at > absolute_expires_at
        ):
            raise SessionAuthorizationError("anchor grant time window is invalid")
        consumed_at = state.get("pairing_consumed_at")
        if consumed_at:
            if _parse_timestamp(consumed_at) > pairing_expires_at:
                raise SessionAuthorizationError(
                    "pairing was consumed after the signed pairing window"
                )
        elif state.get("failed_attempts", 0) < MAX_PAIRING_ATTEMPTS:
            if state.get("secret_sha256") != grant["secret_sha256"]:
                raise SessionAuthorizationError("pairing digest does not match the signed grant")
            if expires_at != pairing_expires_at:
                raise SessionAuthorizationError("pairing expiry does not match the signed grant")
        if self._now() >= absolute_expires_at:
            raise SessionAuthorizationError("remote session expired (maximum lifetime reached)")
        return absolute_expires_at

    def _validate_live_state(self, state: dict[str, Any]) -> None:
        if state.get("schema_version") != SCHEMA_VERSION:
            raise SessionAuthorizationError("unsupported session state version")
        absolute_deadline = self._validate_anchor_grant(state)
        profile = state.get("profile")
        if (
            not isinstance(profile, str)
            or profile not in PROFILES
            or state.get("capabilities") != sorted(PROFILES[profile])
        ):
            raise SessionAuthorizationError("session capability state is invalid")
        session_id = state.get("session_id")
        if not isinstance(session_id, str) or not session_id:
            raise SessionAuthorizationError("session identity is invalid")
        attempts = state.get("failed_attempts")
        if (
            isinstance(attempts, bool)
            or not isinstance(attempts, int)
            or not 0 <= attempts <= MAX_PAIRING_ATTEMPTS
        ):
            raise SessionAuthorizationError("pairing attempt state is invalid")
        if state.get("revoked_at"):
            try:
                _parse_timestamp(state["revoked_at"])
            except (KeyError, TypeError, ValueError):
                raise SessionAuthorizationError("session revocation timestamp is invalid") from None
            raise SessionAuthorizationError("remote session was revoked")
        consumed_at = state.get("pairing_consumed_at")
        secret_digest = state.get("secret_sha256")
        if consumed_at:
            try:
                authenticated_at = _parse_timestamp(consumed_at)
                last_activity_at = _parse_timestamp(state.get("last_activity_at") or consumed_at)
            except (TypeError, ValueError):
                raise SessionAuthorizationError("pairing activity timestamp is invalid") from None
            if secret_digest is not None:
                raise SessionAuthorizationError("consumed pairing secret was not cleared")
            if last_activity_at < authenticated_at or last_activity_at > self._now():
                raise SessionAuthorizationError("session activity timestamp is invalid")
        elif attempts >= MAX_PAIRING_ATTEMPTS:
            if secret_digest is not None:
                raise SessionAuthorizationError("locked pairing digest was not cleared")
        elif (
            not isinstance(secret_digest, str)
            or len(secret_digest) != 64
            or any(character not in "0123456789abcdef" for character in secret_digest)
        ):
            raise SessionAuthorizationError("pairing digest state is invalid")
        try:
            created_at = _parse_timestamp(state["created_at"])
            expires_at = _parse_timestamp(state["expires_at"])
        except (KeyError, TypeError, ValueError):
            raise SessionAuthorizationError("session timestamps are invalid") from None
        now = self._now()
        if created_at > now or expires_at <= created_at:
            raise SessionAuthorizationError("session time window is invalid")
        if consumed_at:
            last_activity_at = _parse_timestamp(state.get("last_activity_at") or consumed_at)
            if expires_at <= last_activity_at or expires_at - last_activity_at > timedelta(
                minutes=AUTHENTICATED_IDLE_TIMEOUT_MINUTES
            ):
                raise SessionAuthorizationError("authenticated session lease is invalid")
            # Activity renews the idle lease, but the session still dies at
            # the absolute lifetime counted from pairing. This also retires
            # legacy sessions whose stored expiry was renewed past the cap
            # by older code.
            paired_at = _parse_timestamp(consumed_at)
            if absolute_deadline is None and now >= paired_at + timedelta(
                minutes=AUTHENTICATED_MAX_LIFETIME_MINUTES
            ):
                raise SessionAuthorizationError("remote session expired (maximum lifetime reached)")
        elif expires_at - created_at > timedelta(minutes=MAX_TTL_MINUTES):
            raise SessionAuthorizationError("session time window is invalid")
        if expires_at <= now:
            raise SessionAuthorizationError("remote session expired")

    @contextmanager
    def _exclusive_file_lock(self) -> Iterator[None]:
        """Serialize state transitions across the CLI and MCP server processes."""
        self.state_path.parent.mkdir(parents=True, exist_ok=True)
        if os.name != "nt":
            self.state_path.parent.chmod(0o700)
        lock_path = self.state_path.with_name(self.state_path.name + ".lock")
        with lock_path.open("a+b") as lock_file:
            if os.name != "nt":
                os.chmod(lock_path, 0o600)
            lock_file.seek(0, os.SEEK_END)
            if lock_file.tell() == 0:
                lock_file.write(b"\0")
                lock_file.flush()
            lock_file.seek(0)
            if os.name == "nt":
                import msvcrt

                msvcrt.locking(lock_file.fileno(), msvcrt.LK_LOCK, 1)
            else:
                import fcntl

                fcntl.flock(lock_file.fileno(), fcntl.LOCK_EX)
            try:
                yield
            finally:
                if os.name == "nt":
                    lock_file.seek(0)
                    msvcrt.locking(lock_file.fileno(), msvcrt.LK_UNLCK, 1)
                else:
                    fcntl.flock(lock_file.fileno(), fcntl.LOCK_UN)

    def _read_state(self, *, required: bool) -> dict[str, Any] | None:
        try:
            raw = self.state_path.read_text(encoding="utf-8")
        except FileNotFoundError:
            if required:
                raise SessionAuthorizationError("no session has been issued") from None
            return None
        try:
            state = json.loads(raw)
            if not isinstance(state, dict):
                raise ValueError("session state must be an object")
            return state
        except (json.JSONDecodeError, ValueError) as exc:
            raise SessionAuthorizationError(
                f"session state is invalid ({type(exc).__name__})"
            ) from None

    def _write_state(self, state: dict[str, Any]) -> None:
        self.state_path.parent.mkdir(parents=True, exist_ok=True)
        if os.name != "nt":
            self.state_path.parent.chmod(0o700)
        fd, temporary_name = tempfile.mkstemp(
            prefix=f".{self.state_path.name}.",
            suffix=".tmp",
            dir=self.state_path.parent,
        )
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as stream:
                json.dump(state, stream, sort_keys=True, separators=(",", ":"))
                stream.flush()
                os.fsync(stream.fileno())
            if os.name != "nt":
                os.chmod(temporary_name, 0o600)
            os.replace(temporary_name, self.state_path)
            if os.name != "nt":
                self.state_path.chmod(0o600)
        finally:
            try:
                os.unlink(temporary_name)
            except FileNotFoundError:
                pass

    @staticmethod
    def _public_state(state: dict[str, Any], *, authenticated: bool) -> dict[str, Any]:
        return {
            "session_id": state["session_id"],
            "profile": state["profile"],
            "capabilities": list(state.get("capabilities", [])),
            "expires_at": state["expires_at"],
            "authenticated": authenticated,
            "revoked": bool(state.get("revoked_at")),
            "pairing_consumed": bool(state.get("pairing_consumed_at")),
        }


def _mobile_anchor_signer(grant: dict[str, Any]) -> dict[str, Any]:
    """Ask Jarvis Mobile to sign after the owner's tap; fail closed.

    The grant (hash only, never the code) travels in the intent extra. The
    signed answer returns through Download/jarvis-pairing-grant.json, which
    the shell can read or overwrite but cannot forge: the gateway verifies
    the signature against the pinned key before issuing anything.
    """

    response_path = Path(
        os.environ.get(
            "JARVIS_ANCHOR_RESPONSE_PATH",
            "/storage/emulated/0/Download/jarvis-pairing-grant.json",
        )
    ).expanduser()
    try:
        response_path.unlink()
    except OSError:
        pass
    launch = subprocess.run(
        [
            "am",
            "start",
            "-a",
            "com.thedrack.jarvismobile.PAIRING_ANCHOR_REQUEST",
            "-n",
            "com.thedrack.jarvismobile/.PairingAnchorActivity",
            "--es",
            "grant_json",
            json.dumps(grant, sort_keys=True, separators=(",", ":")),
        ],
        capture_output=True,
        text=True,
        timeout=30,
        check=False,
    )
    if launch.returncode != 0:
        raise SessionAuthorizationError("could not open Jarvis Mobile anchor confirmation")
    print(
        "Confirme a emissão no Jarvis Mobile (um toque)…",
        file=sys.stderr,
    )
    timeout_seconds = int(os.environ.get("JARVIS_ANCHOR_TIMEOUT_SECONDS", "120"))
    deadline = time.monotonic() + max(10, min(timeout_seconds, 600))
    while time.monotonic() < deadline:
        try:
            answer = json.loads(response_path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            time.sleep(0.5)
            continue
        signed_grant = answer.get("grant") or {}
        if signed_grant.get("nonce") != grant["nonce"]:
            time.sleep(0.5)
            continue
        if answer.get("error"):
            raise SessionAuthorizationError("anchor confirmation was refused")
        return {
            "signature": answer.get("signature"),
            "public_key": answer.get("public_key"),
        }
    raise SessionAuthorizationError("anchor confirmation timed out; no session was issued")


# Shared by all MCP tool modules inside this server process.
SESSION_GATEWAY = SessionAuthorizationGateway()


def _main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Issue or revoke a local one-time Jarvis remote session."
    )
    subparsers = parser.add_subparsers(dest="action", required=True)
    create = subparsers.add_parser("create", help="issue a one-time pairing code locally")
    create.add_argument("--profile", choices=sorted(PROFILES), default="observer")
    create.add_argument("--ttl-minutes", type=int, default=30)
    subparsers.add_parser("status", help="show local session metadata")
    subparsers.add_parser("revoke", help="revoke the active session immediately")
    subparsers.add_parser("anchor-status", help="show whether the Mobile anchor pin is enrolled")
    args = parser.parse_args(argv)
    # Grandfathered legacy issuance stays untouched until the pin is
    # enrolled; from then on every create needs the Mobile confirmation.
    anchor_enrolled = default_anchor_pin_path().exists()
    gateway = SessionAuthorizationGateway(
        anchor_signer=(
            _mobile_anchor_signer if args.action == "create" and anchor_enrolled else None
        )
    )
    try:
        if args.action == "create":
            result = gateway.create_session(profile=args.profile, ttl_minutes=args.ttl_minutes)
            print("PAIRING CODE (shown once; do not reuse):")
            print(result.pop("pairing_code"))
            print(json.dumps(result, indent=2))
        elif args.action == "status":
            print(json.dumps(gateway.status(), indent=2))
        elif args.action == "anchor-status":
            pin = gateway._load_anchor_pin()
            print(
                json.dumps(
                    {
                        "anchor_enrolled": pin is not None,
                        "fingerprint_sha256": (anchor_public_key_fingerprint(pin) if pin else None),
                        "pin_path": str(gateway.anchor_pin_path),
                    },
                    indent=2,
                )
            )
        else:
            print(json.dumps(gateway.revoke(), indent=2))
    except (ValueError, SessionAuthorizationError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(_main())
