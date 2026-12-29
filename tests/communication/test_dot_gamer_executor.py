"""Gamer executor: snapshot, rollback, honest degradation, recovery."""
from app.communication.dot.gamer_executor import GamerExecutor
from app.communication.dot.gamer_mode import OWN_JOBS, PhoneState

ALL_GRANTS = {"dnd_policy", "usage_access", "battery_unrestricted", "autostart"}


class FakeAdapter:
    """Records every effect; can be told to fail specific methods."""

    def __init__(self, fail=()):
        self.calls = []
        self.fail = set(fail)
        self.dnd = False
        self.paused = set()
        self.locks = set()

    def _do(self, name, effect=None):
        self.calls.append(name)
        if name in self.fail:
            raise RuntimeError(f"falhou: {name}")
        if effect:
            effect()

    def pause_own(self, job):
        self._do(f"pause_own:{job}", lambda: self.paused.add(job))

    def resume_own(self, job):
        self._do(f"resume_own:{job}", lambda: self.paused.discard(job))

    def trim_own_caches(self):
        self._do("trim_own_caches")

    def release_own_memory(self):
        self._do("release_own_memory")

    def wifi_lock_low_latency(self):
        self._do("wifi_lock_low_latency", lambda: self.locks.add("wifi"))

    def release_wifi_lock(self):
        self._do("release_wifi_lock", lambda: self.locks.discard("wifi"))

    def wake_lock_partial(self):
        self._do("wake_lock_partial", lambda: self.locks.add("wake"))

    def release_wake_lock(self):
        self._do("release_wake_lock", lambda: self.locks.discard("wake"))

    def dnd_on_except_calls(self):
        self._do("dnd_on_except_calls", lambda: setattr(self, "dnd", True))

    def dnd_restore_previous(self, previous):
        self._do(f"dnd_restore_previous:{previous}",
                 lambda: setattr(self, "dnd", previous))


def test_one_tap_on_off_restores_everything():
    fake = FakeAdapter()
    ex = GamerExecutor(fake)
    on = ex.turn_on(ALL_GRANTS, PhoneState(dnd_on=False), now_ts=1000)
    assert on.ok and on.state == "on" and ex.is_on
    assert fake.paused == set(OWN_JOBS) and fake.dnd
    assert fake.locks == {"wifi", "wake"}
    off = ex.turn_off()
    assert off.ok and off.state == "off" and not ex.is_on
    assert fake.paused == set() and fake.locks == set() and not fake.dnd
    assert ex.turn_off().state == "already_off"      # idempotent


def test_double_on_does_not_overwrite_snapshot():
    fake = FakeAdapter()
    ex = GamerExecutor(fake)
    ex.turn_on(ALL_GRANTS, PhoneState(dnd_on=False))
    calls_before = list(fake.calls)
    again = ex.turn_on(ALL_GRANTS, PhoneState(dnd_on=True))  # gamer DND state
    assert again.state == "already_on" and fake.calls == calls_before
    ex.turn_off()
    assert not fake.dnd        # restored to pre-gamer OFF, not gamer ON


def test_dnd_already_on_before_gaming_stays_on():
    fake = FakeAdapter()
    fake.dnd = True
    ex = GamerExecutor(fake)
    ex.turn_on(ALL_GRANTS, PhoneState(dnd_on=True))
    assert "dnd_on_except_calls" not in fake.calls
    ex.turn_off()
    assert fake.dnd            # his DND untouched


def test_without_grants_degrades_honestly():
    fake = FakeAdapter()
    ex = GamerExecutor(fake)
    on = ex.turn_on(set(), PhoneState(wifi_band="2.4ghz", ping_p95_ms=80))
    assert on.ok and fake.paused == set(OWN_JOBS)     # own house still pauses
    assert not fake.dnd                                # no grant, no DND
    skipped = {tuple(s) for s in on.skipped}
    assert ("dnd_on_except_calls", "dnd_policy") in skipped
    assert ("auto_off_on_game_exit", "usage_access") in skipped
    assert any("2.4ghz" in w for w in on.warnings)
    assert ex.turn_off().ok


def test_failure_mid_on_rolls_back_in_reverse():
    fake = FakeAdapter(fail={"wifi_lock_low_latency"})
    ex = GamerExecutor(fake)
    on = ex.turn_on(ALL_GRANTS, PhoneState())
    assert not on.ok and on.state == "failed" and not ex.is_on
    assert fake.paused == set() and fake.locks == set() and not fake.dnd
    assert on.failed[0][0] == "wifi_lock_low_latency"
    # Rollback ran the inverses of what had executed, reversed.
    assert on.restored == [f"resume_own:{j}" for j in reversed(OWN_JOBS)]


def test_failed_restore_keeps_snapshot_and_retries_rest():
    fake = FakeAdapter()
    ex = GamerExecutor(fake)
    ex.turn_on(ALL_GRANTS, PhoneState())
    fake.fail = {"release_wifi_lock"}
    off = ex.turn_off()
    assert not off.ok and ex.is_on                     # not claimed restored
    assert "wifi" in fake.locks
    fake.fail = set()
    retry = ex.turn_off()
    assert retry.ok and not ex.is_on
    assert fake.locks == set() and fake.paused == set() and not fake.dnd
    # Steps already restored before the failure were not re-run on retry.
    assert fake.calls.count("dnd_restore_previous:False") == 1


def test_crash_recovery_from_persisted_snapshot(tmp_path):
    path = str(tmp_path / "gamer-snapshot.json")
    fake = FakeAdapter()
    GamerExecutor(fake, snapshot_path=path).turn_on(
        ALL_GRANTS, PhoneState(dnd_on=False))
    assert fake.dnd and fake.paused
    revived = GamerExecutor(fake, snapshot_path=path)  # process restarted
    assert revived.is_on
    assert revived.turn_off().ok
    assert not fake.dnd and fake.paused == set() and fake.locks == set()
    assert not GamerExecutor(fake, snapshot_path=path).is_on  # file cleared


def test_tick_auto_off_only_when_play_ends():
    fake = FakeAdapter()
    ex = GamerExecutor(fake)
    ex.turn_on(ALL_GRANTS, PhoneState())
    assert ex.tick(game_in_foreground=True, idle_s=10, screen_off=False) is None
    assert ex.is_on
    result = ex.tick(game_in_foreground=False, idle_s=0, screen_off=False)
    assert result is not None and result.ok and not ex.is_on
