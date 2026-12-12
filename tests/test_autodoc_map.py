"""The committed module map must match a fresh generation.

Decision A (2026-12-12): the map is generated inside the PR that touches
app/** instead of being pushed to the protected main by a bot. This test
enforces freshness in the required pytest checks; the autodoc workflow
verifies the same thing on pull requests. Regenerate with
``python scripts/autodoc.py`` and include docs/ARQUIVO_MAP.md in the PR.
"""

import importlib.util
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]


def _load_autodoc():
    spec = importlib.util.spec_from_file_location(
        "jarvis_autodoc", REPO_ROOT / "scripts" / "autodoc.py"
    )
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def test_committed_module_map_is_current():
    autodoc = _load_autodoc()
    generated = autodoc.generate_jarvis_graph(str(REPO_ROOT))
    committed = (REPO_ROOT / "docs" / "ARQUIVO_MAP.md").read_text(
        encoding="utf-8"
    )
    assert generated == committed, (
        "docs/ARQUIVO_MAP.md está desatualizado; rode "
        "'python scripts/autodoc.py' e inclua o mapa atualizado na PR"
    )
