"""ObservationRef nas receitas do projetor HY320 (projector_fast).

Com captura consentida: frame antes/depois com hash por passo; tap
planejado sobre frame que mudou é reobservado, nunca disparado no
lugar antigo. Sem captura: degrada com registro e a navegação segue
(botões nunca travam esperando captura).
"""

from __future__ import annotations

import importlib.util
import io
import sys
from pathlib import Path

from PIL import Image

REPO = Path(__file__).resolve().parents[2]
TOOL = REPO / "mobile" / "projector" / "tools" / "projector_fast.py"


def _load():
    spec = importlib.util.spec_from_file_location("projector_fast_obs", TOOL)
    module = importlib.util.module_from_spec(spec)
    sys.modules["projector_fast_obs"] = module
    spec.loader.exec_module(module)
    return module


pf = _load()


def _jpeg(color):
    buffer = io.BytesIO()
    Image.new("RGB", (640, 375), color).save(buffer, format="JPEG")
    return buffer.getvalue()


class FakeAdb:
    def __init__(self):
        self.keys = []
        self.taps = []
        self.closed = False

    def key(self, name):
        self.keys.append(name)

    def tap(self, x, y):
        self.taps.append((x, y))

    def audio_state(self):
        return "started"

    def close(self):
        self.closed = True


def _frames(sequence):
    frames = list(sequence)
    state = {"i": 0}

    def source():
        frame = frames[min(state["i"], len(frames) - 1)]
        state["i"] += 1
        return frame

    return source


def test_tap_reobserves_changed_frame_then_taps_when_stable(monkeypatch):
    monkeypatch.setitem(pf.RECIPES, "obs_tap", [("tap", (112, 340), 0.0)])
    adb = FakeAdb()
    # Plano A, recaptura B (mudou -> reobserva), B (estável) -> tap.
    source = _frames([_jpeg((200, 30, 30)), _jpeg((30, 30, 200))])

    result = pf.run_recipe("obs_tap", adb=adb, frame_source=source,
                           sleep=lambda s: None)

    assert result["status"] == "completed"
    assert adb.taps == [(112, 340)]
    observation = result["log"][0]["observation"]
    assert observation["reobserved"] == 1
    assert observation["before"]["observation_id"] == "obs_tap-step0-tap"
    assert len(observation["before"]["content_hash"]) == 64
    assert observation["after"] is not None
    assert observation["degraded"] is None
    assert adb.closed is False  # adb injetado é do chamador


def test_tap_never_fires_on_unstable_screen(monkeypatch):
    monkeypatch.setitem(pf.RECIPES, "obs_tap", [("tap", (112, 340), 0.0)])
    adb = FakeAdb()
    source = _frames([
        _jpeg((200, 30, 30)), _jpeg((30, 30, 200)),
        _jpeg((200, 30, 30)), _jpeg((30, 30, 200)),
        _jpeg((200, 30, 30)),
    ])

    result = pf.run_recipe("obs_tap", adb=adb, frame_source=source,
                           sleep=lambda s: None)

    assert result["status"] == "observation_unstable"
    assert adb.taps == []
    assert result["log"][0]["acted"] is False
    assert result["log"][0]["observation"]["degraded"] == "observation_unstable"


def test_no_capture_degrades_with_record_and_navigation_proceeds(monkeypatch):
    monkeypatch.setitem(
        pf.RECIPES, "obs_keys",
        [("key", "down", 0.0), ("tap", (112, 340), 0.0),
         ("verify_audio", "started", 0.0)],
    )
    adb = FakeAdb()

    result = pf.run_recipe("obs_keys", adb=adb,
                           frame_source=lambda: None,
                           sleep=lambda s: None)

    assert result["status"] == "completed"
    assert adb.keys == ["down"]
    assert adb.taps == [(112, 340)]
    for entry in result["log"][:2]:
        assert entry["acted"] is True
        assert entry["observation"]["before"] is None
        assert entry["observation"]["degraded"] == "capture_unavailable"
    assert result["log"][2]["ok"] is True


def test_key_step_unstable_degrades_instead_of_aborting(monkeypatch):
    monkeypatch.setitem(pf.RECIPES, "obs_key", [("key", "ok", 0.0)])
    adb = FakeAdb()
    source = _frames([
        _jpeg((200, 30, 30)), _jpeg((30, 30, 200)),
        _jpeg((200, 30, 30)), _jpeg((30, 30, 200)),
        _jpeg((200, 30, 30)),
    ])

    result = pf.run_recipe("obs_key", adb=adb, frame_source=source,
                           sleep=lambda s: None)

    # Tecla determinística (sem coordenada): reobserva, registra a
    # instabilidade e segue; quem valida é o passo de verificação.
    assert result["status"] == "completed"
    assert adb.keys == ["ok"]
    observation = result["log"][0]["observation"]
    assert observation["degraded"] == "observation_unstable_degraded"
    assert observation["reobserved"] > 2


def test_observation_ref_mirror_semantics():
    planned = pf.ObservationRef.of("s", {"frame_fingerprint": "a"})
    same = pf.ObservationRef.of("s", {"frame_fingerprint": "a"})
    changed = pf.ObservationRef.of("s", {"frame_fingerprint": "b"})
    other_id = pf.ObservationRef.of("t", {"frame_fingerprint": "a"})
    assert pf.observation_still_valid(planned, same)
    assert not pf.observation_still_valid(planned, changed)
    assert not pf.observation_still_valid(planned, other_id)
