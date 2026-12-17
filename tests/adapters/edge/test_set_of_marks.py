"""Set-of-Marks semântico: grounding numerado sem clique livre por coordenada."""

import json
import time

import pytest
from PIL import Image

from app.adapters.edge.set_of_marks import (
    annotate_image,
    build_marks,
    frame_change,
    marks_fingerprint,
    resolve_mark,
    verify_mark_still_valid,
)

WINDOWS = [
    {
        "title": "Editor",
        "elements": [
            {"name": "Salvar", "control_type": "Button", "automation_id": "save",
             "enabled": True, "rectangle": [100, 50, 180, 80]},
            {"name": "Salvar", "control_type": "Button", "automation_id": "save2",
             "enabled": True, "rectangle": [200, 50, 280, 80]},
            {"name": "Fechar", "control_type": "Button", "automation_id": "close",
             "enabled": True, "rectangle": [900, 10, 940, 40]},
            {"name": "Desabilitado", "control_type": "Button", "automation_id": "off",
             "enabled": False, "rectangle": [100, 100, 220, 130]},
            {"name": "", "control_type": "Pane", "automation_id": "",
             "enabled": True, "rectangle": [0, 0, 800, 600]},
            {"name": "Quebrado", "control_type": "Button", "automation_id": "bad",
             "enabled": True, "rectangle": [10, 10, 11, 11]},
            {"name": "Fora", "control_type": "Button", "automation_id": "out",
             "enabled": True, "rectangle": [5000, 50, 5100, 80]},
        ],
    }
]


def test_build_marks_numbers_real_controls_and_flags_ambiguity():
    marks = build_marks(WINDOWS, viewport=(0, 0, 1024, 768))
    by_name = {}
    for mark in marks:
        by_name.setdefault(mark["name"], []).append(mark)

    assert [m["mark_id"] for m in marks] == list(range(1, len(marks) + 1))
    # Nome repetido na mesma janela: visível, mas nunca acionável.
    assert all(not m["actionable"] for m in by_name["Salvar"])
    assert by_name["Fechar"][0]["actionable"] is True
    assert by_name["Desabilitado"][0]["actionable"] is False
    assert by_name[""][0]["actionable"] is False
    # Retângulo degenerado e fora do viewport ficam de fora.
    assert "Quebrado" not in by_name
    assert "Fora" not in by_name


def test_build_marks_is_stable_and_fingerprint_tracks_movement():
    first = build_marks(WINDOWS, viewport=(0, 0, 1024, 768))
    again = build_marks(WINDOWS, viewport=(0, 0, 1024, 768))
    assert [m["mark_id"] for m in first] == [m["mark_id"] for m in again]
    assert marks_fingerprint(first) == marks_fingerprint(again)

    moved = json.loads(json.dumps(WINDOWS))
    moved[0]["elements"][2]["rectangle"] = [850, 10, 890, 40]
    assert marks_fingerprint(build_marks(moved, viewport=(0, 0, 1024, 768))) != marks_fingerprint(first)


def test_resolve_mark_fails_closed():
    marks = build_marks(WINDOWS, viewport=(0, 0, 1024, 768))
    fechar = next(m for m in marks if m["name"] == "Fechar")
    salvar = next(m for m in marks if m["name"] == "Salvar")
    assert resolve_mark(marks, fechar["mark_id"])[0]["name"] == "Fechar"
    assert resolve_mark(marks, salvar["mark_id"]) == (None, "mark_not_actionable")
    assert resolve_mark(marks, 999) == (None, "mark_not_found")


def test_verify_mark_still_valid_detects_move_vanish_and_ambiguity():
    marks = build_marks(WINDOWS, viewport=(0, 0, 1024, 768))
    fechar = next(m for m in marks if m["name"] == "Fechar")
    assert verify_mark_still_valid(fechar, WINDOWS) == (True, "ok")

    moved = json.loads(json.dumps(WINDOWS))
    moved[0]["elements"][2]["rectangle"] = [700, 10, 740, 40]
    assert verify_mark_still_valid(fechar, moved)[1] == "stale_snapshot_target_moved"

    gone = json.loads(json.dumps(WINDOWS))
    gone[0]["elements"] = [e for e in gone[0]["elements"] if e["name"] != "Fechar"]
    assert verify_mark_still_valid(fechar, gone)[1] == "stale_snapshot_target_gone"

    duplicated = json.loads(json.dumps(WINDOWS))
    duplicated[0]["elements"].append(dict(duplicated[0]["elements"][2]))
    duplicated[0]["elements"][-1]["rectangle"] = [800, 10, 840, 40]
    assert verify_mark_still_valid(fechar, duplicated)[1] == "stale_snapshot_target_ambiguous"


def test_annotate_image_draws_without_mutating_original():
    image = Image.new("RGB", (1024, 768), (255, 255, 255))
    marks = build_marks(WINDOWS, viewport=(0, 0, 1024, 768))
    annotated = annotate_image(image, marks)
    assert annotated.size == image.size
    assert image.getpixel((920, 25)) == (255, 255, 255)
    assert annotated.getpixel((920, 25)) != (255, 255, 255) or annotated.getpixel((900, 10)) != (255, 255, 255)


def test_frame_change_identical_and_localized():
    base = Image.new("RGB", (400, 300), (10, 10, 10))
    assert frame_change(base, base.copy())["changed"] is False

    changed = base.copy()
    for x in range(100, 140):
        for y in range(80, 110):
            changed.putpixel((x, y), (250, 250, 250))
    result = frame_change(base, changed, padding=10)
    assert result["changed"] is True
    assert 0 < result["changed_ratio"] < 0.05
    left, top, right, bottom = result["bbox"]
    assert left <= 100 and top <= 80 and right >= 140 and bottom >= 110
    # Recorte bem menor que a tela: é o ganho de percepção adaptativa.
    assert (right - left) * (bottom - top) < 0.1 * 400 * 300


def test_frame_change_size_change_is_total():
    result = frame_change(Image.new("RGB", (10, 10)), Image.new("RGB", (20, 10)))
    assert result["changed"] is True
    assert result["changed_ratio"] == 1.0


# --- Integração MCP: click_mark fail-closed ---------------------------------

pytest.importorskip("mcp", reason="SDK MCP instalado pelo workflow edge/Portas.")
from app.adapters.edge import jarvis_desktop_mcp as desktop_mcp  # noqa: E402


def _handler(name):
    registered = getattr(desktop_mcp, name)
    return getattr(registered, "__wrapped__", registered)


def _seed_snapshot(age_seconds=0.0):
    marks = build_marks(WINDOWS, viewport=(0, 0, 1024, 768))
    desktop_mcp._MARK_SNAPSHOT.clear()
    desktop_mcp._MARK_SNAPSHOT.update({
        "marks": marks,
        "fingerprint": marks_fingerprint(marks),
        "window_title_contains": "",
        "created_monotonic": time.monotonic() - age_seconds,
    })
    return marks


def test_click_mark_without_snapshot_refuses(monkeypatch):
    desktop_mcp._MARK_SNAPSHOT.clear()
    payload = json.loads(_handler("click_mark")(1)[0].text)
    assert payload["success"] is False
    assert payload["status"] == "no_mark_snapshot"


def test_click_mark_expired_snapshot_refuses(monkeypatch):
    marks = _seed_snapshot(age_seconds=3600)
    fechar = next(m for m in marks if m["name"] == "Fechar")
    payload = json.loads(_handler("click_mark")(fechar["mark_id"])[0].text)
    assert payload["status"] == "mark_snapshot_expired"


def test_click_mark_stale_target_never_clicks(monkeypatch):
    marks = _seed_snapshot()
    fechar = next(m for m in marks if m["name"] == "Fechar")
    moved = json.loads(json.dumps(WINDOWS))
    moved[0]["elements"][2]["rectangle"] = [700, 10, 740, 40]
    monkeypatch.setattr(
        desktop_mcp, "_read_accessibility_windows",
        lambda *a, **k: {"success": True, "windows": moved},
    )
    clicks = []
    monkeypatch.setattr(
        desktop_mcp.navigator, "click_accessibility",
        lambda *a, **k: clicks.append(a) or {"success": True},
    )
    payload = json.loads(_handler("click_mark")(fechar["mark_id"])[0].text)
    assert payload["success"] is False
    assert payload["status"] == "stale_snapshot_target_moved"
    assert clicks == []
    # Snapshot é uso único mesmo em falha.
    assert desktop_mcp._MARK_SNAPSHOT == {}


def test_click_mark_valid_target_clicks_semantically(monkeypatch):
    marks = _seed_snapshot()
    fechar = next(m for m in marks if m["name"] == "Fechar")
    monkeypatch.setattr(
        desktop_mcp, "_read_accessibility_windows",
        lambda *a, **k: {"success": True, "windows": WINDOWS},
    )
    monkeypatch.setattr(desktop_mcp, "_show_agent_target", lambda *a: None)
    clicks = []

    def fake_click(name, window, control_type, expected, timeout):
        clicks.append((name, window, control_type, expected))
        return {"success": True, "status": "clicked"}

    monkeypatch.setattr(desktop_mcp.navigator, "click_accessibility", fake_click)
    payload = json.loads(_handler("click_mark")(fechar["mark_id"])[0].text)
    assert payload["success"] is True
    assert clicks == [("Fechar", "Editor", "Button", "")]
