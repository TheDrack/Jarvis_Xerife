"""Sync queue: consent, redaction, idempotency, revocation, retention."""
from app.communication.dot.dot_voice_log import VoiceRecord
from app.communication.dot.sync_queue import SyncQueue, record_id

NOW = 1_800_000_000


def _rec(**kw):
    base = dict(ts=NOW, device="celular", heard="coloca desenho",
                understood="media.play", agent="local", answered="tocando",
                outcome="ok")
    return VoiceRecord(**{**base, **kw})


def _ack_all(batch):
    return [e["client_record_id"] for e in batch]


def test_no_consent_or_private_never_queues_nor_uploads_later():
    q = SyncQueue(consent_on=False)
    assert not q.enqueue_record(_rec(), seq=1, now_ts=NOW).accepted
    q.set_consent(True)
    # Said while consent was OFF: not held, so nothing to upload now.
    assert q.pending() == []
    assert not q.enqueue_record(_rec(private=True), seq=2, now_ts=NOW).accepted
    assert q.flush(_ack_all, now_ts=NOW).sent == []


def test_only_redacted_copy_enters_queue():
    q = SyncQueue(consent_on=True)
    r = _rec(heard="minha senha é abc123", answered="token: xyz789")
    res = q.enqueue_record(r, seq=1, now_ts=NOW)
    blob = str(res.entry.wire())
    assert "abc123" not in blob and "xyz789" not in blob
    assert "[redigido]" in blob


def test_idempotent_enqueue_and_flush_retry():
    q = SyncQueue(consent_on=True)
    first = q.enqueue_record(_rec(), seq=7, now_ts=NOW)
    again = q.enqueue_record(_rec(), seq=7, now_ts=NOW)
    assert again.duplicate and len(q.entries) == 1
    assert first.entry.client_record_id == record_id(_rec(), seq=7)
    # Transport failure: stays pending with backoff, not lost, not resent early.
    def boom(batch):
        raise ConnectionError("sem rede")
    failed = q.flush(boom, now_ts=NOW)
    assert failed.failed and q.pending()
    assert q.flush(_ack_all, now_ts=NOW + 1).sent == []       # backoff
    sent = q.flush(_ack_all, now_ts=NOW + 31)
    assert sent.sent == [first.entry.client_record_id]
    # Re-flush after ack: nothing resent (server dedupes on id anyway).
    assert q.flush(_ack_all, now_ts=NOW + 60).sent == []


def test_partial_ack_keeps_rest_pending_fifo():
    q = SyncQueue(consent_on=True)
    ids = [q.enqueue_record(_rec(ts=NOW + i), seq=i, now_ts=NOW).entry.client_record_id
           for i in range(3)]
    seen = []
    def ack_first(batch):
        seen.extend(e["client_record_id"] for e in batch)
        return [batch[0]["client_record_id"]]
    res = q.flush(ack_first, now_ts=NOW)
    assert seen == ids                       # FIFO order preserved
    assert res.sent == ids[:1] and res.failed == ids[1:]
    assert [e.client_record_id for e in q.pending()] == ids[1:]


def test_correction_is_append_only_entry():
    q = SyncQueue(consent_on=True)
    rec = q.enqueue_record(_rec(), seq=1, now_ts=NOW).entry
    corr = q.enqueue_correction(rec.client_record_id,
                                "era música, senha é abc123", by="Muse",
                                now_ts=NOW)
    assert corr.accepted and corr.entry.kind == "correction"
    assert corr.entry.target_id == rec.client_record_id
    assert "abc123" not in str(corr.entry.wire())
    assert rec.payload["heard"] == "coloca desenho"   # original untouched
    dup = q.enqueue_correction(rec.client_record_id,
                               "era música, senha é abc123", by="Muse",
                               now_ts=NOW)
    assert dup.duplicate
    q.set_consent(False)
    assert not q.enqueue_correction(rec.client_record_id, "x", by="Muse").accepted


def test_revoke_pending_purges_acked_tombstones():
    q = SyncQueue(consent_on=True)
    a = q.enqueue_record(_rec(), seq=1, now_ts=NOW).entry
    b = q.enqueue_record(_rec(ts=NOW + 1), seq=2, now_ts=NOW).entry
    assert q.revoke_record(a.client_record_id, now_ts=NOW).reason == "purged_pending"
    assert [e.client_record_id for e in q.pending()] == [b.client_record_id]
    q.flush(_ack_all, now_ts=NOW)
    tomb = q.revoke_record(b.client_record_id, now_ts=NOW)
    assert tomb.entry.kind == "revoke" and tomb.entry.payload == {}
    # Tombstone flushes even after consent is turned off.
    q.set_consent(False)
    assert q.flush(_ack_all, now_ts=NOW).sent == [tomb.entry.client_record_id]


def test_revoke_consent_purges_and_purge_all_flushes():
    q = SyncQueue(consent_on=True)
    q.enqueue_record(_rec(), seq=1, now_ts=NOW)
    q.enqueue_record(_rec(ts=NOW + 1), seq=2, now_ts=NOW)
    q.flush(lambda batch: [batch[0]["client_record_id"]], now_ts=NOW)
    res = q.revoke_consent(now_ts=NOW)
    assert not q.consent_on and res.entry.kind == "purge_all"
    assert [e.kind for e in q.pending()] == ["purge_all"]  # content gone
    assert q.flush(_ack_all, now_ts=NOW).sent == [res.entry.client_record_id]
    # New consent epoch: future records queue again, old ones do not return.
    q.set_consent(True)
    assert q.enqueue_record(_rec(ts=NOW + 2), seq=3, now_ts=NOW).accepted
    assert len(q.pending()) == 1


def test_retention_drops_stale_pending_and_receipts():
    q = SyncQueue(consent_on=True)
    old = q.enqueue_record(_rec(), seq=1, now_ts=NOW).entry
    later = NOW + 31 * 86400
    assert q.flush(_ack_all, now_ts=later).sent == []   # dropped, not uploaded
    assert old.client_record_id not in q.entries
    fresh = q.enqueue_record(_rec(ts=later), seq=2, now_ts=later).entry
    q.flush(_ack_all, now_ts=later)
    assert q.purge_expired(later + 31 * 86400) == [fresh.client_record_id]


def test_persistence_survives_restart_without_duplicates(tmp_path):
    path = str(tmp_path / "queue.json")
    q = SyncQueue(consent_on=True, storage_path=path)
    entry = q.enqueue_record(_rec(), seq=1, now_ts=NOW).entry
    q2 = SyncQueue(storage_path=path)          # process restart
    assert q2.consent_on
    assert q2.enqueue_record(_rec(), seq=1, now_ts=NOW).duplicate
    assert q2.flush(_ack_all, now_ts=NOW).sent == [entry.client_record_id]
    q3 = SyncQueue(storage_path=path)
    assert q3.flush(_ack_all, now_ts=NOW).sent == []   # ack receipt kept
