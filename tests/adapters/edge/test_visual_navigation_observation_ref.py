"""ObservationRef nas receitas visuais do PC (anti-TOCTOU).

Frame antes -> ação -> frame depois com hash. Se a observação mudou
entre o plano e a ação, a receita reobserva em vez de clicar sobre a
tela antiga; sem captura, degrada com registro e não trava.
"""

from PIL import Image

from app.adapters.edge.visual_navigation_adapter import VisualNavigationAdapter


class _Box:
    x, y = 40, 20


class SequenceGUI:
    """screenshot() devolve os frames da sequência (repete o último)."""

    FAILSAFE = False

    def __init__(self, frames):
        self.frames = list(frames)
        self.clicks = []
        self.captures = 0

    def screenshot(self):
        self.captures += 1
        frame = self.frames[min(self.captures - 1, len(self.frames) - 1)]
        if isinstance(frame, Exception):
            raise frame
        return frame.copy()

    def center(self, box):
        return _Box()

    def click(self, *args, **kwargs):
        self.clicks.append((args, kwargs))


def _frame(color):
    return Image.new("RGB", (160, 90), color)


def _adapter(tmp_path, gui, monkeypatch, *, find_states=("found",),
             counts=(0, 1)):
    adapter = VisualNavigationAdapter(
        pyautogui_module=gui,
        template_dir=tmp_path / "templates",
        screenshot_dir=tmp_path / "captures",
    )
    states = iter(find_states)
    monkeypatch.setattr(
        adapter, "_find_unique",
        lambda image, template_id, confidence: (
            next(states, find_states[-1]), object()),
    )
    invoked = []
    monkeypatch.setattr(
        adapter, "_invoke_accessible_at",
        lambda x, y: invoked.append((x, y)) or {"success": True},
    )
    count_iter = iter(counts)
    monkeypatch.setattr(
        adapter, "_count_accessible_name",
        lambda name, window_title_contains="": next(count_iter, counts[-1]),
    )
    return adapter, invoked


_STEP = {
    "template_id": "save_button",
    "expected_name_after": "Salvo",
    "wait_ms": 0,
    "verify_timeout_seconds": 0.2,
}


def test_changed_observation_reobserves_then_acts_on_stable_frame(
    tmp_path, monkeypatch
):
    # Plano sobre A; recaptura vê B (mudou) -> reobserva; B de novo
    # (estável) -> age uma única vez, com before/after registrados.
    gui = SequenceGUI([_frame((200, 30, 30)), _frame((30, 30, 200))])
    adapter, invoked = _adapter(tmp_path, gui, monkeypatch)

    result = adapter.run_recipe([dict(_STEP)])

    assert result["success"] is True
    assert invoked == [(40, 20)]
    observation = result["completed_steps"][0]["observation"]
    assert observation["reobserved"] == 1
    assert observation["before"]["observation_id"] == "recipe-step-0-save_button"
    assert len(observation["before"]["content_hash"]) == 64
    assert observation["after"] is not None
    assert observation["degraded"] is None


def test_unstable_observation_never_clicks(tmp_path, monkeypatch):
    # Tela alternando a cada captura: nunca estabiliza -> não age.
    gui = SequenceGUI([
        _frame((200, 30, 30)), _frame((30, 30, 200)),
        _frame((200, 30, 30)), _frame((30, 30, 200)),
        _frame((200, 30, 30)),
    ])
    adapter, invoked = _adapter(tmp_path, gui, monkeypatch)

    result = adapter.run_recipe([dict(_STEP)])

    assert result["success"] is False
    assert result["status"] == "observation_unstable"
    assert invoked == []
    assert gui.clicks == []
    assert result["observation"]["reobserved"] > 2


def test_target_gone_on_reobserve_never_clicks(tmp_path, monkeypatch):
    gui = SequenceGUI([_frame((200, 30, 30))])
    adapter, invoked = _adapter(
        tmp_path, gui, monkeypatch, find_states=("found", "not_found"))

    result = adapter.run_recipe([dict(_STEP)])

    assert result["success"] is False
    assert result["status"] == "observation_changed"
    assert invoked == []
    assert gui.clicks == []


def test_no_capture_degrades_with_record_and_does_not_block(
    tmp_path, monkeypatch
):
    # Primeira captura ok (plano); recaptura e frame-depois falham:
    # degrada com registro, age pelo plano e conclui pela pós-condição.
    gui = SequenceGUI([_frame((30, 80, 150)), RuntimeError("no session")])
    adapter, invoked = _adapter(tmp_path, gui, monkeypatch)

    result = adapter.run_recipe([dict(_STEP)])

    assert result["success"] is True
    assert invoked == [(40, 20)]
    observation = result["completed_steps"][0]["observation"]
    assert observation["before"] is not None
    assert observation["after"] is None
    assert observation["degraded"].startswith("recapture_unavailable")


def test_semantic_step_without_capture_degrades_and_completes(
    tmp_path, monkeypatch
):
    gui = SequenceGUI([RuntimeError("headless")])
    adapter = VisualNavigationAdapter(
        pyautogui_module=gui,
        template_dir=tmp_path / "templates",
        screenshot_dir=tmp_path / "captures",
    )
    monkeypatch.setattr(
        adapter, "click_accessibility",
        lambda *a, **k: {"success": True, "status": "postcondition_verified"},
    )

    result = adapter.run_recipe([
        {"target_name": "Salvar", "expected_name_after": "Salvo"}
    ])

    assert result["success"] is True
    observation = result["completed_steps"][0]["observation"]
    assert observation["before"] is None
    assert observation["degraded"].startswith("capture_unavailable")
