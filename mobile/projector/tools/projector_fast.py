#!/usr/bin/env python3
"""Fast local perception/control loop for the HY320 Jarvis projector.

Runs on the phone (Termux, same LAN) or any LAN host. Design goal:
Skydive-like fluidity without sending raw video to a model.

- Persistent ADB shell (one connection, batched key/tap/swipe) instead of
  one MCP/HTTP round-trip per button.
- Continuous MJPEG from the consented Jarvis capture, consumed locally;
  only changed-region metadata (bbox, diff ratio) and, on demand, a
  cropped JPEG leave this process.
- App recipes: named composite command sequences with a verify step
  (audio state / focus / frame change), learned from real navigation.
- Honest metrics: frame inter-arrival, bytes/frame, diff cost. No model
  latency is claimed here.

Token: JARVIS_PROJECTOR_TOKEN env only, never written to disk.
ADB is opened by the Jarvis terminal beforehand and closed afterwards
by the operator; this tool never changes adb props itself.

ObservationRef (anti-TOCTOU, mirror of
app/domain/orchestration/action_controls.py — this tool also runs
standalone on Termux, so it cannot import the app package): every
action step captures a frame before and after with a content hash.
A coordinate tap planned from a frame only fires if a fresh frame
still matches the planned observation (id + hash); if the screen
changed, it reobserves instead of tapping the old place, and aborts
the recipe if the screen never stabilizes. Deterministic key/open
steps reobserve too, but degrade with a record instead of aborting
(no coordinate to get wrong; the verify step catches a bad outcome).
Without consented capture the recipe degrades with a record and
keeps going — capture absence never blocks buttons or navigation.
"""
from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import statistics
import subprocess
import sys
import time
import urllib.request

HOST = os.environ.get("JARVIS_PROJECTOR_HOST", "192.168.0.6")
PORT = 18765
TOKEN = os.environ.get("JARVIS_PROJECTOR_TOKEN", "")

KEYS = {
    "up": 19, "down": 20, "left": 21, "right": 22, "ok": 23,
    "back": 4, "home": 3, "menu": 82, "play_pause": 85,
    "vol_up": 24, "vol_down": 25, "enter": 66,
}

# Learned recipes: steps are (kind, value, settle_seconds).
# youcine_continue was proven live on 2026-12-18: home -> down x4 to
# "Continuar Assistindo" (single focused item) -> ok -> detail page ->
# tap "Tela cheia" (112,340) -> fullscreen playback, audio started.
RECIPES = {
    "youcine_continue": [
        ("open_app", "com.world.youcinetv", 6.0),
        ("key", "down", 0.7), ("key", "down", 0.7),
        ("key", "down", 0.7), ("key", "down", 1.2),
        ("key", "ok", 6.0),
        ("tap", (112, 340), 5.0),
        ("verify_audio", "started", 0.0),
    ],
    "pause_resume": [("key", "ok", 1.0), ("verify_audio", "any", 0.0)],
}


class AdbShell:
    """One persistent `adb shell` process; commands are batched lines."""

    def __init__(self, serial: str):
        self.serial = serial
        subprocess.run(["adb", "connect", serial],
                       capture_output=True, text=True, timeout=20)
        self.proc = subprocess.Popen(
            ["adb", "-s", serial, "shell"],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT, text=True, bufsize=1)

    def run(self, command: str, timeout: float = 15.0) -> str:
        marker = f"__DONE_{int(time.time()*1000)}__"
        self.proc.stdin.write(f"{command}; echo {marker}\n")
        self.proc.stdin.flush()
        out, deadline = [], time.time() + timeout
        while time.time() < deadline:
            line = self.proc.stdout.readline()
            if not line:
                break
            if marker in line:
                break
            out.append(line)
        return "".join(out)

    def key(self, name: str) -> None:
        self.run(f"input keyevent {KEYS[name]}", timeout=5)

    def tap(self, x: int, y: int) -> None:
        self.run(f"input tap {x} {y}", timeout=5)

    def swipe(self, x1, y1, x2, y2, ms=300) -> None:
        self.run(f"input swipe {x1} {y1} {x2} {y2} {ms}", timeout=5)

    def audio_state(self) -> str:
        out = self.run("dumpsys audio | grep -m1 'AudioTrack.*state:'")
        for state in ("started", "paused", "stopped", "idle"):
            if f"state:{state}" in out:
                return state
        return "unknown"

    def close(self) -> None:
        try:
            self.proc.stdin.write("exit\n")
            self.proc.stdin.flush()
            self.proc.wait(timeout=5)
        except Exception:
            self.proc.kill()


def jarvis_cmd(action: str, **kw) -> dict:
    body = json.dumps({"action": action, **kw}).encode()
    req = urllib.request.Request(
        f"http://{HOST}:{PORT}/cmd", data=body, method="POST",
        headers={"X-Jarvis-Token": TOKEN,
                 "Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=20) as resp:
        return json.loads(resp.read().decode())


class ObservationRef:
    """Identity of one observation (frame): id + content hash.

    Mirror of app.domain.orchestration.action_controls.ObservationRef;
    keep the semantics identical (canonical JSON, SHA-256).
    """

    __slots__ = ("observation_id", "content_hash")

    def __init__(self, observation_id: str, content_hash: str):
        self.observation_id = observation_id
        self.content_hash = content_hash

    @classmethod
    def of(cls, observation_id: str, content: dict) -> "ObservationRef":
        raw = json.dumps(content, sort_keys=True, separators=(",", ":"),
                         ensure_ascii=False)
        return cls(observation_id,
                   hashlib.sha256(raw.encode("utf-8")).hexdigest())

    def as_dict(self) -> dict:
        return {"observation_id": self.observation_id,
                "content_hash": self.content_hash}


def observation_still_valid(planned: ObservationRef,
                            current: ObservationRef) -> bool:
    """Anti-TOCTOU: the action only holds on the exact observation
    that planned it (same id and same hash)."""
    return (planned.observation_id == current.observation_id
            and planned.content_hash == current.content_hash)


def frame_fingerprint(jpeg: bytes, region_center=None) -> str:
    """Noise-tolerant frame hash: downscaled grayscale, quantized.

    With region_center (display coords, 1024x600), only the area
    around the planned tap is fingerprinted, so video elsewhere on
    screen does not invalidate a tap on a static button.
    """
    try:
        from PIL import Image
        img = Image.open(io.BytesIO(jpeg)).convert("L")
        if region_center is not None:
            w, h = img.size
            cx = int(region_center[0] / 1024 * w)
            cy = int(region_center[1] / 600 * h)
            half_w, half_h = max(16, w // 8), max(12, h // 8)
            img = img.crop((max(0, cx - half_w), max(0, cy - half_h),
                            min(w, cx + half_w), min(h, cy + half_h)))
        small = img.resize((48, 27))
        quantized = bytes(v // 16 for v in small.tobytes())
        return hashlib.sha256(quantized).hexdigest()
    except Exception:
        return hashlib.sha256(jpeg).hexdigest()


def fetch_frame_jpeg(timeout: float = 3.0):
    """Latest consented-capture frame, or None when unavailable.

    None covers: no token, projector off/LAN unreachable, capture not
    consented (HTTP 409). Callers degrade with a record; they never
    block navigation on capture. Token goes in the header, never in
    the URL (URLs end up in logs).
    """
    if not TOKEN:
        return None
    req = urllib.request.Request(
        f"http://{HOST}:{PORT}/capture.jpg",
        headers={"X-Jarvis-Token": TOKEN})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            data = resp.read()
        return data if data[:2] == b"\xff\xd8" else None
    except Exception:
        return None


def _observe(frame_source, observation_id: str, kind: str, value):
    jpeg = frame_source()
    if not jpeg:
        return None
    region = value if kind == "tap" else None
    return ObservationRef.of(observation_id, {
        "frame_fingerprint": frame_fingerprint(jpeg, region),
        "kind": kind,
        "value": str(value),
    })


def diff_bbox(prev, cur, thresh: int = 18):
    """Changed-region bbox on downscaled grayscale PIL images.

    Returns (bbox_or_None, changed_ratio). Pure local compute; the
    model only ever needs the crop inside bbox, not the full frame.
    """
    if prev is None or prev.size != cur.size:
        return (0, 0, cur.size[0], cur.size[1]), 1.0
    w, h = cur.size
    pa, ca = prev.load(), cur.load()
    minx, miny, maxx, maxy, changed = w, h, -1, -1, 0
    for y in range(h):
        for x in range(w):
            if abs(pa[x, y] - ca[x, y]) > thresh:
                changed += 1
                minx, miny = min(minx, x), min(miny, y)
                maxx, maxy = max(maxx, x), max(maxy, y)
    if changed == 0:
        return None, 0.0
    return (minx, miny, maxx + 1, maxy + 1), changed / float(w * h)


def stream_metrics(seconds: float = 8.0) -> dict:
    """Consume the consented MJPEG mirror locally and measure it."""
    from PIL import Image  # Termux: pip install pillow (already present)

    url = f"http://{HOST}:{PORT}/stream.mjpg?token={TOKEN}"
    req = urllib.request.Request(url)
    frames, sizes, arrivals, diffs, ratios = 0, [], [], [], []
    prev_small = None
    start = time.time()
    buf = b""
    with urllib.request.urlopen(req, timeout=20) as resp:
        while time.time() - start < seconds:
            chunk = resp.read(65536)
            if not chunk:
                break
            buf += chunk
            while True:
                soi = buf.find(b"\xff\xd8")
                eoi = buf.find(b"\xff\xd9", soi + 2) if soi >= 0 else -1
                if soi < 0 or eoi < 0:
                    break
                frame = buf[soi:eoi + 2]
                buf = buf[eoi + 2:]
                now = time.time()
                frames += 1
                sizes.append(len(frame))
                arrivals.append(now)
                t0 = time.time()
                img = Image.open(io.BytesIO(frame)).convert("L")
                small = img.resize((160, 94))
                bbox, ratio = diff_bbox(prev_small, small)
                diffs.append((time.time() - t0) * 1000)
                ratios.append(ratio)
                prev_small = small
    elapsed = time.time() - start
    gaps = [(b - a) * 1000 for a, b in zip(arrivals, arrivals[1:])]
    return {
        "seconds": round(elapsed, 2),
        "frames": frames,
        "fps": round(frames / elapsed, 2) if elapsed else 0,
        "bytes_per_frame_median": int(statistics.median(sizes)) if sizes else 0,
        "kib_per_s": round(sum(sizes) / elapsed / 1024, 1) if elapsed else 0,
        "interarrival_ms_median": round(statistics.median(gaps), 1) if gaps else None,
        "diff_ms_median": round(statistics.median(diffs), 2) if diffs else None,
        "changed_ratio_median": round(statistics.median(ratios), 4) if ratios else None,
    }


def run_recipe(name: str, adb=None, frame_source=None,
               sleep=time.sleep, reobserve_attempts: int = 2,
               reobserve_interval: float = 0.3) -> dict:
    """Run a recipe with ObservationRef frame-before/after per step.

    frame_source() returns JPEG bytes or None (no consented capture).
    A tap whose planned observation changed is reobserved, never
    fired at the old place; if the screen never stabilizes the
    recipe aborts before the tap. Key/open steps degrade with a
    record instead of aborting. No capture at all degrades every
    step with a record and navigation proceeds — buttons never wait
    on capture.
    """
    steps = RECIPES[name]
    own_adb = adb is None
    if own_adb:
        adb = AdbShell(f"{HOST}:5555")
    if frame_source is None:
        frame_source = fetch_frame_jpeg
    log = []
    status = "completed"
    try:
        for index, (kind, value, settle) in enumerate(steps):
            t0 = time.time()
            if kind == "verify_audio":
                state = adb.audio_state()
                log.append({"step": kind, "audio": state,
                            "ok": value in ("any", state),
                            "ms": round((time.time() - t0) * 1000)})
                continue

            observation_id = f"{name}-step{index}-{kind}"
            before = _observe(frame_source, observation_id, kind, value)
            degraded = None
            reobserved = 0
            stable = True
            if before is None:
                degraded = "capture_unavailable"
            else:
                planned = before
                while True:
                    sleep(reobserve_interval)
                    current = _observe(frame_source, observation_id,
                                       kind, value)
                    if current is None:
                        degraded = "capture_lost"
                        break
                    if observation_still_valid(planned, current):
                        before = planned
                        break
                    reobserved += 1
                    planned = current
                    before = planned
                    if reobserved > reobserve_attempts:
                        stable = False
                        break
            observation = {
                "before": before.as_dict() if before else None,
                "after": None,
                "reobserved": reobserved,
                "degraded": degraded,
            }
            if not stable and kind == "tap":
                # Coordinate planned from a frame that kept changing:
                # reobserving did not settle it, so do not tap.
                observation["degraded"] = "observation_unstable"
                log.append({"step": kind, "value": str(value),
                            "acted": False, "observation": observation,
                            "ms": round((time.time() - t0) * 1000)})
                status = "observation_unstable"
                break
            if not stable:
                observation["degraded"] = "observation_unstable_degraded"

            entry = {"step": kind, "value": str(value), "acted": True}
            if kind == "open_app":
                entry["result"] = jarvis_cmd("open_app", package=value)
            elif kind == "key":
                adb.key(value)
            elif kind == "tap":
                adb.tap(*value)
            if settle:
                sleep(settle)
            after = _observe(frame_source, observation_id + "-after",
                             kind, value)
            observation["after"] = after.as_dict() if after else None
            if after is None and observation["degraded"] is None:
                observation["degraded"] = "capture_unavailable_after"
            entry["observation"] = observation
            entry["ms"] = round((time.time() - t0) * 1000)
            log.append(entry)
    finally:
        if own_adb:
            adb.close()
    return {"recipe": name, "status": status, "log": log}


def self_test() -> dict:
    from PIL import Image, ImageDraw
    a = Image.new("L", (160, 94), 30)
    b = a.copy()
    ImageDraw.Draw(b).rectangle([40, 30, 70, 55], fill=200)
    bbox, ratio = diff_bbox(a, b)
    bbox0, ratio0 = diff_bbox(a, a.copy())
    assert bbox is not None and bbox[0] <= 40 and bbox[2] >= 71
    assert bbox0 is None and ratio0 == 0.0
    ref_a = ObservationRef.of("step", {"frame_fingerprint": "x"})
    ref_b = ObservationRef.of("step", {"frame_fingerprint": "x"})
    ref_c = ObservationRef.of("step", {"frame_fingerprint": "y"})
    assert observation_still_valid(ref_a, ref_b)
    assert not observation_still_valid(ref_a, ref_c)
    return {"self_test": "ok", "bbox": bbox, "ratio": round(ratio, 4)}


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("command", choices=["stream", "recipe", "self-test"])
    ap.add_argument("arg", nargs="?", default="")
    ap.add_argument("--seconds", type=float, default=8.0)
    args = ap.parse_args()
    if args.command == "self-test":
        result = self_test()
    elif args.command == "stream":
        result = stream_metrics(args.seconds)
    else:
        result = run_recipe(args.arg)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
