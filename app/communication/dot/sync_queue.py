"""DOT voice-log sync queue: idempotent, consent-gated, redacted, revocable.

Portable reference implementation (no network, no credential). It sits
between the on-phone local log (7 days / 500, see dot_voice_log.py)
and whatever transport later uploads to the append-only table in
supabase/migrations/. The sender is injected; this module never opens a socket.

Rules enforced here, by construction:
  * Consent OFF or record marked private ("isso nao sobe") -> the record
    is refused at enqueue time, never held for a later upload. Toggling
    consent ON later must not retroactively upload what was said while
    it was OFF.
  * Only the redacted copy (VoiceRecord.synced_copy) enters the queue.
    Raw heard/answered text never touches queue storage.
  * Idempotency: every entry carries a deterministic client_record_id.
    Re-enqueueing the same record, retrying a flush, or restarting the
    process (JSON persistence) never duplicates an upload; the server
    side dedupes on the same id (UNIQUE in the migration).
  * Corrections are new entries (kind="correction") pointing at the
    original id. The original entry is never edited (append-only).
  * Revocation: revoking a pending entry purges it locally; revoking an
    already-acked entry enqueues a content-free tombstone
    (kind="revoke") so the server hides/deletes it. Revoking consent
    purges everything pending and enqueues one purge_all tombstone.
    Tombstones are the only entries allowed to flush while consent is
    OFF -- otherwise revocation could never reach the server.
  * Retention: pending entries older than SYNC_RETENTION_DAYS (30) are
    dropped instead of uploaded stale; acked receipts are pruned after
    the same window (the server copy expires on its own schedule).
"""
from __future__ import annotations

import hashlib
import json
import os
import time
from dataclasses import asdict, dataclass, field

from .dot_voice_log import SYNC_RETENTION_DAYS, VoiceRecord, may_sync, redact  # noqa: E402

KINDS = ("record", "correction", "revoke", "purge_all")
TOMBSTONE_KINDS = ("revoke", "purge_all")
MAX_BATCH = 50
BACKOFF_BASE_S = 30
BACKOFF_CAP_S = 3600


def _hash(*parts: object) -> str:
    raw = "|".join(str(p) for p in parts)
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:32]


def record_id(rec: VoiceRecord, seq: int | None = None) -> str:
    """Deterministic idempotency key for a voice record.

    With a per-device monotonic `seq` (preferred on Android: persisted
    counter) identical utterances stay distinct. Without it, the key is
    derived from the redacted content, so a retry of the same record
    collapses but two identical commands in the same second also would.
    """
    if seq is not None:
        return f"dot-{rec.device}-{seq}-{_hash(rec.device, seq, rec.ts)[:8]}"
    copy = rec.synced_copy()
    return "dot-" + _hash(rec.device, rec.ts, copy["heard"],
                           copy["understood"], copy["answered"])


@dataclass
class QueueEntry:
    client_record_id: str
    kind: str                      # record | correction | revoke | purge_all
    payload: dict                  # redacted copy only; {} for tombstones
    enqueued_ts: int
    target_id: str | None = None   # correction/revoke -> original id
    consent_epoch: int = 0
    attempts: int = 0
    next_retry_ts: int = 0
    state: str = "pending"         # pending | acked
    acked_ts: int | None = None

    def wire(self) -> dict:
        """What the injected sender may transmit. Nothing else leaves."""
        return {"client_record_id": self.client_record_id, "kind": self.kind,
                "target_id": self.target_id, "consent_epoch": self.consent_epoch,
                "payload": self.payload}


@dataclass
class EnqueueResult:
    accepted: bool
    reason: str
    entry: QueueEntry | None = None
    duplicate: bool = False


@dataclass
class FlushResult:
    sent: list = field(default_factory=list)      # ids acked this flush
    failed: list = field(default_factory=list)    # ids kept pending
    skipped_reason: str | None = None


class SyncQueue:
    """FIFO queue with consent state. One instance per device."""

    def __init__(self, consent_on: bool = False, storage_path: str | None = None):
        self.consent_on = consent_on
        # Epoch bumps on every consent revocation; entries and tombstones
        # carry it so the server can tell pre/post-revocation uploads apart.
        self.consent_epoch = 0
        self.entries: dict[str, QueueEntry] = {}   # insertion order = FIFO
        self.storage_path = storage_path
        if storage_path and os.path.exists(storage_path):
            self._load()

    # -- enqueue ---------------------------------------------------------
    def enqueue_record(self, rec: VoiceRecord, seq: int | None = None,
                       now_ts: int | None = None) -> EnqueueResult:
        ok, reason = may_sync(rec, self.consent_on)
        if not ok:
            return EnqueueResult(False, reason)
        rid = record_id(rec, seq)
        if rid in self.entries:
            return EnqueueResult(True, "duplicate", self.entries[rid], duplicate=True)
        entry = QueueEntry(rid, "record", rec.synced_copy(),
                           int(now_ts or time.time()),
                           consent_epoch=self.consent_epoch)
        self.entries[rid] = entry
        self._save()
        return EnqueueResult(True, "ok", entry)

    def enqueue_correction(self, target_id: str, note: str, by: str,
                           private: bool = False,
                           now_ts: int | None = None) -> EnqueueResult:
        """Append-only correction. Refused without consent / if private,
        exactly like a record; the original entry is never mutated."""
        if not self.consent_on:
            return EnqueueResult(False, "consentimento desligado")
        if private:
            return EnqueueResult(False, "marcado privado por ele")
        payload = {"note": redact(note), "by": by}
        cid = "dot-corr-" + _hash(target_id, payload["note"], by)
        if cid in self.entries:
            return EnqueueResult(True, "duplicate", self.entries[cid], duplicate=True)
        entry = QueueEntry(cid, "correction", payload,
                           int(now_ts or time.time()), target_id=target_id,
                           consent_epoch=self.consent_epoch)
        self.entries[cid] = entry
        self._save()
        return EnqueueResult(True, "ok", entry)

    # -- revocation ------------------------------------------------------
    def revoke_record(self, target_id: str,
                      now_ts: int | None = None) -> EnqueueResult:
        """Pending -> purge locally, nothing to tell the server.
        Acked   -> content-free tombstone so the server hides/deletes it.
        Unknown -> tombstone anyway (it may have acked before a restart
        that lost receipts); harmless if the server never saw it."""
        existing = self.entries.get(target_id)
        if existing is not None and existing.state == "pending":
            del self.entries[target_id]
            self._save()
            return EnqueueResult(True, "purged_pending")
        tid = "dot-revoke-" + _hash(target_id)
        if tid in self.entries:
            return EnqueueResult(True, "duplicate", self.entries[tid], duplicate=True)
        entry = QueueEntry(tid, "revoke", {}, int(now_ts or time.time()),
                           target_id=target_id,
                           consent_epoch=self.consent_epoch)
        self.entries[tid] = entry
        self._save()
        return EnqueueResult(True, "tombstone_queued", entry)

    def revoke_consent(self, now_ts: int | None = None) -> EnqueueResult:
        """Consent OFF + forget everything: purge pending content, queue a
        single purge_all tombstone for whatever already uploaded."""
        self.consent_on = False
        self.consent_epoch += 1
        self.entries = {k: v for k, v in self.entries.items()
                        if v.kind in TOMBSTONE_KINDS and v.state == "pending"}
        pid = f"dot-purge-all-{self.consent_epoch}"
        entry = QueueEntry(pid, "purge_all", {}, int(now_ts or time.time()),
                           consent_epoch=self.consent_epoch)
        self.entries[pid] = entry
        self._save()
        return EnqueueResult(True, "consent_revoked", entry)

    def set_consent(self, on: bool) -> None:
        # Turning ON never resurrects refused/purged records: they were
        # never queued. Only future records enqueue.
        self.consent_on = on
        self._save()

    # -- flush -----------------------------------------------------------
    def flush(self, sender, now_ts: int | None = None,
              batch_size: int = MAX_BATCH) -> FlushResult:
        """Send due pending entries FIFO via injected `sender(list[wire])`.

        sender returns the iterable of client_record_ids the server acked
        (server dedupes on that id, so a re-send after a lost ack is
        safe), or raises on transport failure -> whole batch stays
        pending with exponential backoff. Partial acks are honoured.
        Content entries flush only while consent is ON; tombstones
        always flush."""
        now = int(now_ts or time.time())
        self.purge_expired(now)
        due = [e for e in self.entries.values()
               if e.state == "pending" and e.next_retry_ts <= now
               and (self.consent_on or e.kind in TOMBSTONE_KINDS)]
        if not due:
            reason = None if self.consent_on else "consentimento desligado"
            return FlushResult(skipped_reason=reason)
        batch = due[:batch_size]
        try:
            acked = set(sender([e.wire() for e in batch]) or ())
        except Exception:
            acked = set()
        result = FlushResult()
        for e in batch:
            if e.client_record_id in acked:
                e.state, e.acked_ts = "acked", now
                result.sent.append(e.client_record_id)
            else:
                e.attempts += 1
                delay = min(BACKOFF_CAP_S, BACKOFF_BASE_S * 2 ** (e.attempts - 1))
                e.next_retry_ts = now + delay
                result.failed.append(e.client_record_id)
        self._save()
        return result

    def purge_expired(self, now_ts: int | None = None) -> list:
        now = int(now_ts or time.time())
        cutoff = now - SYNC_RETENTION_DAYS * 86400
        dropped = [k for k, e in self.entries.items()
                   if e.enqueued_ts < cutoff
                   or (e.acked_ts is not None and e.acked_ts < cutoff)]
        for k in dropped:
            del self.entries[k]
        if dropped:
            self._save()
        return dropped

    def pending(self) -> list:
        return [e for e in self.entries.values() if e.state == "pending"]

    # -- persistence (atomic JSON; receipts survive restart) -------------
    def _save(self) -> None:
        if not self.storage_path:
            return
        data = {"consent_on": self.consent_on,
                "consent_epoch": self.consent_epoch,
                "entries": [asdict(e) for e in self.entries.values()]}
        tmp = self.storage_path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as fh:
            json.dump(data, fh, ensure_ascii=False)
        os.replace(tmp, self.storage_path)

    def _load(self) -> None:
        with open(self.storage_path, encoding="utf-8") as fh:
            data = json.load(fh)
        self.consent_on = bool(data.get("consent_on", False))
        self.consent_epoch = int(data.get("consent_epoch", 0))
        self.entries = {}
        for raw in data.get("entries", []):
            entry = QueueEntry(**raw)
            self.entries[entry.client_record_id] = entry
