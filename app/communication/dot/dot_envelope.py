"""DOT LAN envelope contract (reference model, no secrets, no network).

Android implementation signs the canonical bytes with the non-exportable
EC P-256 Keystore key (pairing anchor); this model injects the signer so
envelope, replay and ACL semantics are testable without a device.
"""
from __future__ import annotations
import hashlib, hmac, json, time
from dataclasses import dataclass, field

SCOPES = {"presence", "navigate", "media", "power", "agent.read", "agent.dispatch"}
# Irreversible/high-impact types never execute on envelope validity alone.
CONFIRM_TYPES = {"projector.power_off", "agent.dispatch"}

def canonical(env: dict) -> bytes:
    body = {k: env[k] for k in ("v","src","dst","seq","ts","nonce","type","payload")}
    return json.dumps(body, sort_keys=True, separators=(",",":"), ensure_ascii=False).encode()

def make(src, dst, seq, typ, payload, signer, ts=None, nonce=None):
    env = {"v":1,"src":src,"dst":dst,"seq":int(seq),"ts":int(ts or time.time()),
           "nonce":nonce or hashlib.sha256(f"{src}{seq}{time.time_ns()}".encode()).hexdigest()[:16],
           "type":typ,"payload":payload}
    env["sig"] = signer(canonical(env))
    return env

@dataclass
class Peer:
    peer_id: str
    scopes: set
    epoch: int = 0
    revoked: bool = False
    last_seq: int = -1
    seen_nonces: set = field(default_factory=set)

class DotGuard:
    """Fail-closed receiver: identity, scope, freshness, replay, revocation."""
    def __init__(self, peers, verifier, max_skew_s=300):
        self.peers, self.verifier, self.max_skew_s = peers, verifier, max_skew_s
    def check(self, env, scope, now=None, confirmed=False):
        now = int(now or time.time())
        peer = self.peers.get(env.get("src",""))
        if peer is None or peer.revoked: return False, "unknown_or_revoked_peer"
        if scope not in SCOPES or scope not in peer.scopes: return False, "scope_denied"
        if abs(now - int(env.get("ts",0))) > self.max_skew_s: return False, "stale"
        if int(env.get("seq",-1)) <= peer.last_seq: return False, "replay_seq"
        if env.get("nonce") in peer.seen_nonces: return False, "replay_nonce"
        if env.get("type") in CONFIRM_TYPES and not confirmed: return False, "confirmation_required"
        if not self.verifier(peer.peer_id, canonical(env), env.get("sig","")):
            return False, "bad_signature"
        peer.last_seq = int(env["seq"]); peer.seen_nonces.add(env["nonce"])
        return True, "ok"

def hmac_signer(key: bytes):
    return lambda data: hmac.new(key, data, hashlib.sha256).hexdigest()
def hmac_verifier(keys: dict):
    return lambda pid, data, sig: pid in keys and hmac.compare_digest(
        hmac.new(keys[pid], data, hashlib.sha256).hexdigest(), sig or "")
