"""Modo Gamer executor: one tap ON / one tap restore, snapshot-first.

Portable reference implementation on top of gamer_mode.py (the plan
contract). No root, no accessibility, no device access here: every
effect goes through an injected adapter with one method per plan
action, so the same executor runs against the Android adapter (see mobile/android/dot-reference/) and against a fake in tests.

Guarantees:
  * Snapshot BEFORE any action, persisted atomically. The snapshot holds
    the previous DND state, what was paused/held, skipped actions with
    their missing gate, and warnings -- degradation is declared in the
    result, never silently assumed.
  * turn_on while already ON is a no-op: re-snapshotting would overwrite
    the original DND state with the gamer state and break restore.
  * Failure mid-ON rolls back what already ran, in reverse order, and
    reports the failure; mode ends OFF (or ON-with-rollback-failures
    declared, snapshot kept for retry).
  * turn_off restores in reverse order and is idempotent. A failed
    restore step keeps the snapshot and the remaining steps, so the
    next turn_off retries only what is left; success is never claimed
    for a step that did not run.
  * Crash recovery: a new executor over the same snapshot file sees the
    mode as ON and can restore it -- a killed process must not leave
    DND/locks/paused jobs behind.
  * Only Jarvis's own jobs are paused (plan contract); nothing here
    kills third-party apps or touches CPU/Wi-Fi band (NOT_POSSIBLE).
"""
from __future__ import annotations

import json
import os
import time
from dataclasses import asdict, dataclass, field

from .gamer_mode import PhoneState, plan_on, should_auto_off  # noqa: E402

# Plan action -> adapter method. "pause_own:<job>"/"resume_own:<job>" are
# parameterised; everything else is a fixed method name. An action with
# no mapping fails closed (rollback), never skipped silently.
_FIXED = {
    "trim_own_caches": "trim_own_caches",
    "release_own_memory": "release_own_memory",
    "wifi_lock_low_latency": "wifi_lock_low_latency",
    "release_wifi_lock": "release_wifi_lock",
    "wake_lock_partial": "wake_lock_partial",
    "release_wake_lock": "release_wake_lock",
    "dnd_on_except_calls": "dnd_on_except_calls",
    # dnd_restore_previous is special: it receives the snapshot value.
}
# One-way actions with no inverse in the plan (cache/memory trim).
_NO_RESTORE = {"trim_own_caches", "release_own_memory"}


@dataclass
class Snapshot:
    started_ts: int
    previous_dnd_on: bool
    grants: list
    planned_actions: list
    restore_steps: list          # remaining inverses, execution order
    skipped: list                # [action, missing_gate] pairs
    warnings: list
    executed: list = field(default_factory=list)


@dataclass
class GamerResult:
    ok: bool
    state: str                   # on | off | already_on | already_off | failed
    executed: list = field(default_factory=list)
    restored: list = field(default_factory=list)
    failed: list = field(default_factory=list)   # (step, error) pairs
    skipped: list = field(default_factory=list)
    warnings: list = field(default_factory=list)


class GamerExecutor:
    def __init__(self, adapter, snapshot_path: str | None = None):
        self.adapter = adapter
        self.snapshot_path = snapshot_path
        self.snapshot: Snapshot | None = None
        if snapshot_path and os.path.exists(snapshot_path):
            with open(snapshot_path, encoding="utf-8") as fh:
                self.snapshot = Snapshot(**json.load(fh))

    @property
    def is_on(self) -> bool:
        return self.snapshot is not None

    # -- one tap ON ------------------------------------------------------
    def turn_on(self, grants: set, state: PhoneState,
                now_ts: int | None = None) -> GamerResult:
        if self.is_on:
            return GamerResult(True, "already_on",
                               skipped=self.snapshot.skipped,
                               warnings=self.snapshot.warnings)
        plan = plan_on(grants, state)
        snap = Snapshot(
            started_ts=int(now_ts or time.time()),
            previous_dnd_on=state.dnd_on,
            grants=sorted(grants),
            planned_actions=list(plan.actions),
            restore_steps=list(reversed(plan.restore)),
            skipped=[list(s) for s in plan.skipped],
            warnings=list(plan.warnings),
        )
        self.snapshot = snap
        self._persist()          # snapshot durable before first effect
        result = GamerResult(True, "on", skipped=snap.skipped,
                             warnings=snap.warnings)
        done_inverse: list[str] = []
        for action in plan.actions:
            try:
                self._run(action, snap)
            except Exception as exc:  # rollback what already ran
                result.ok, result.state = False, "failed"
                result.failed.append([action, str(exc)])
                for inverse in reversed(done_inverse):
                    try:
                        self._run(inverse, snap)
                        result.restored.append(inverse)
                    except Exception as rb_exc:
                        result.failed.append([inverse, str(rb_exc)])
                if len(result.failed) == 1:
                    self.snapshot = None
                    self._clear_persisted()
                else:
                    # Rollback incomplete: keep snapshot with only the
                    # inverses that still owe a restore, for retry.
                    snap.restore_steps = [f[0] for f in result.failed[1:]]
                    self._persist()
                return result
            result.executed.append(action)
            snap.executed.append(action)
            inverse = _inverse_of(action, plan)
            if inverse:
                done_inverse.append(inverse)
        self._persist()
        return result

    # -- one tap restore ---------------------------------------------------
    def turn_off(self) -> GamerResult:
        if not self.is_on:
            return GamerResult(True, "already_off")
        snap = self.snapshot
        result = GamerResult(True, "off", skipped=snap.skipped,
                             warnings=snap.warnings)
        remaining = []
        for step in snap.restore_steps:
            if remaining:        # preserve order: stop at first failure
                remaining.append(step)
                continue
            try:
                self._run(step, snap)
                result.restored.append(step)
            except Exception as exc:
                result.ok, result.state = False, "failed"
                result.failed.append([step, str(exc)])
                remaining.append(step)
        if remaining:
            snap.restore_steps = remaining
            self._persist()
        else:
            self.snapshot = None
            self._clear_persisted()
        return result

    def tick(self, game_in_foreground: bool, idle_s: int,
             screen_off: bool, timeout_s: int = 1800) -> GamerResult | None:
        """Auto-off when play ends; None while still playing / already off."""
        if self.is_on and should_auto_off(game_in_foreground, idle_s,
                                          screen_off, timeout_s):
            return self.turn_off()
        return None

    # -- adapter dispatch --------------------------------------------------
    def _run(self, action: str, snap: Snapshot) -> None:
        if action.startswith("pause_own:"):
            self.adapter.pause_own(action.split(":", 1)[1])
        elif action.startswith("resume_own:"):
            self.adapter.resume_own(action.split(":", 1)[1])
        elif action == "dnd_restore_previous":
            # Restore the snapshot value, never a blind toggle: if DND was
            # already on before gaming, it stays on (plan omits the step
            # entirely in that case; this is the belt to that suspender).
            self.adapter.dnd_restore_previous(snap.previous_dnd_on)
        elif action in _FIXED:
            getattr(self.adapter, _FIXED[action])()
        else:
            raise ValueError(f"acao desconhecida (fail-closed): {action}")

    # -- persistence ---------------------------------------------------------
    def _persist(self) -> None:
        if not self.snapshot_path or self.snapshot is None:
            return
        tmp = self.snapshot_path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as fh:
            json.dump(asdict(self.snapshot), fh, ensure_ascii=False)
        os.replace(tmp, self.snapshot_path)

    def _clear_persisted(self) -> None:
        if self.snapshot_path and os.path.exists(self.snapshot_path):
            os.remove(self.snapshot_path)


def _inverse_of(action: str, plan) -> str | None:
    if action in _NO_RESTORE:
        return None
    if action.startswith("pause_own:"):
        return "resume_own:" + action.split(":", 1)[1]
    pairs = {"wifi_lock_low_latency": "release_wifi_lock",
             "wake_lock_partial": "release_wake_lock",
             "dnd_on_except_calls": "dnd_restore_previous"}
    inverse = pairs.get(action)
    return inverse if inverse in plan.restore else None
