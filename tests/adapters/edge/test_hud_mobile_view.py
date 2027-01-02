from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
HTML = (ROOT / "app" / "static" / "jarvis-desktop.html").read_text(encoding="utf-8")


def test_mobile_view_filters_desktop_clutter():
    assert "mobile-view" in HTML
    assert "view')==='mobile'" in HTML or 'view")==="mobile"' in HTML
    for panel in ("telemetry", "network", "orbital", "devices"):
        assert f'body.mobile-view .panel[data-panel="{panel}"]' in HTML
