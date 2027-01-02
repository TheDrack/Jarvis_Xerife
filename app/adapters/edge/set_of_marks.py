# -*- coding: utf-8 -*-
"""Set-of-Marks semântico: grounding visual sem clique livre por coordenada.

O modelo não prevê pixel. As marcas numeradas nascem da árvore de
acessibilidade (UI Automation no Windows, AccessibilityService no Android):
cada número aponta para um controle real, com nome, tipo e retângulo. O
modelo escolhe o número; a execução continua semântica
(``click_accessibility``) e só acontece se o alvo for único, estiver
habilitado e não tiver se movido desde a observação. Qualquer ambiguidade
falha fechado — nunca cai para clique por coordenada.

Também traz a percepção adaptativa mínima para fechar a diferença de
latência contra streaming de vídeo: comparar quadros e recortar só a região
que mudou, em vez de reenviar a tela inteira a cada passo.
"""

from __future__ import annotations

import hashlib
import json
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple

_MAX_MARKS = 120
_MIN_WIDTH = 4
_MIN_HEIGHT = 4


def _rect(element: Dict[str, Any]) -> Optional[Tuple[int, int, int, int]]:
    raw = element.get("rectangle") or element.get("bounds")
    if not isinstance(raw, (list, tuple)) or len(raw) != 4:
        return None
    try:
        left, top, right, bottom = (int(round(float(v))) for v in raw)
    except (TypeError, ValueError):
        return None
    if right - left < _MIN_WIDTH or bottom - top < _MIN_HEIGHT:
        return None
    return left, top, right, bottom


def build_marks(
    windows: Iterable[Dict[str, Any]],
    *,
    max_marks: int = 60,
    viewport: Optional[Tuple[int, int, int, int]] = None,
) -> List[Dict[str, Any]]:
    """Numera controles reais da árvore de acessibilidade, de forma estável.

    ``windows`` segue o formato de ``read_accessibility_tree``:
    ``[{"title": str, "elements": [{name, control_type, automation_id,
    enabled, rectangle}]}]``. Elementos sem retângulo válido, duplicados
    (mesmo nome/tipo/retângulo) ou fora do ``viewport`` (left, top, width,
    height) são descartados. A ordenação é por janela, depois topo/esquerda,
    para o mesmo layout gerar os mesmos números entre observações.
    """
    limit = min(max(int(max_marks), 1), _MAX_MARKS)
    candidates: List[Dict[str, Any]] = []
    seen = set()
    for window in windows or []:
        title = str(window.get("title") or "")
        for element in window.get("elements") or []:
            rect = _rect(element)
            if rect is None:
                continue
            left, top, right, bottom = rect
            if viewport is not None:
                vx, vy, vw, vh = viewport
                if right <= vx or bottom <= vy or left >= vx + vw or top >= vy + vh:
                    continue
            name = str(element.get("name") or "").strip()
            control_type = str(element.get("control_type") or "").strip()
            key = (title, name, control_type, rect)
            if key in seen:
                continue
            seen.add(key)
            candidates.append({
                "window_title": title,
                "name": name,
                "control_type": control_type,
                "automation_id": str(element.get("automation_id") or ""),
                "enabled": bool(element.get("enabled", True)),
                "rectangle": [left, top, right, bottom],
                "center": [(left + right) // 2, (top + bottom) // 2],
            })
    candidates.sort(key=lambda m: (m["window_title"], m["rectangle"][1], m["rectangle"][0]))
    marks = candidates[:limit]

    semantic_counts: Dict[Tuple[str, str, str], int] = {}
    for mark in marks:
        key = (mark["window_title"], mark["name"], mark["control_type"])
        semantic_counts[key] = semantic_counts.get(key, 0) + 1
    for index, mark in enumerate(marks, start=1):
        key = (mark["window_title"], mark["name"], mark["control_type"])
        mark["mark_id"] = index
        mark["semantic_unique"] = bool(mark["name"]) and semantic_counts[key] == 1
        # Acionável = dá para clicar semanticamente sem adivinhar: nome único
        # na janela e controle habilitado. O resto é só referência visual.
        mark["actionable"] = bool(mark["enabled"] and mark["semantic_unique"])
    return marks


def marks_fingerprint(marks: Sequence[Dict[str, Any]]) -> str:
    """Hash estável do snapshot; muda se qualquer alvo se mover ou sumir."""
    canonical = json.dumps(
        [
            [m["window_title"], m["name"], m["control_type"], m["rectangle"]]
            for m in marks
        ],
        ensure_ascii=False,
        separators=(",", ":"),
    )
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()[:16]


def resolve_mark(
    marks: Sequence[Dict[str, Any]], mark_id: int
) -> Tuple[Optional[Dict[str, Any]], Optional[str]]:
    """Resolve o número escolhido pelo modelo; erro nomeado se não der."""
    for mark in marks:
        if mark.get("mark_id") == mark_id:
            if not mark.get("actionable"):
                return None, "mark_not_actionable"
            return mark, None
    return None, "mark_not_found"


def verify_mark_still_valid(
    mark: Dict[str, Any],
    fresh_windows: Iterable[Dict[str, Any]],
    *,
    max_center_drift_px: int = 8,
) -> Tuple[bool, str]:
    """Reconfere o alvo numa árvore fresca antes de clicar.

    O snapshot pode ter envelhecido entre observar e agir (janela moveu,
    lista rolou, diálogo abriu). Só valida se existir exatamente um controle
    com o mesmo nome/tipo/janela e o centro não tiver driftado além da
    tolerância. Caso contrário, quem chama deve reobservar — nunca clicar
    na coordenada antiga.
    """
    matches = []
    for window in fresh_windows or []:
        if str(window.get("title") or "") != mark["window_title"]:
            continue
        for element in window.get("elements") or []:
            if str(element.get("name") or "").strip() != mark["name"]:
                continue
            if str(element.get("control_type") or "").strip() != mark["control_type"]:
                continue
            rect = _rect(element)
            if rect is None:
                continue
            matches.append((element, rect))
    if not matches:
        return False, "stale_snapshot_target_gone"
    if len(matches) != 1:
        return False, "stale_snapshot_target_ambiguous"
    element, rect = matches[0]
    if not bool(element.get("enabled", True)):
        return False, "stale_snapshot_target_disabled"
    center = ((rect[0] + rect[2]) // 2, (rect[1] + rect[3]) // 2)
    drift = max(abs(center[0] - mark["center"][0]), abs(center[1] - mark["center"][1]))
    if drift > max_center_drift_px:
        return False, "stale_snapshot_target_moved"
    return True, "ok"


def annotate_image(image: Any, marks: Sequence[Dict[str, Any]], *, origin: Tuple[int, int] = (0, 0)):
    """Desenha caixa + número de cada marca sobre uma cópia da captura.

    ``origin`` é a coordenada de tela do canto superior esquerdo da imagem
    (monitores secundários podem ter origem negativa). Marcas fora da imagem
    são ignoradas no desenho, mas continuam na lista retornada ao modelo.
    """
    from PIL import ImageDraw

    annotated = image.convert("RGB").copy()
    draw = ImageDraw.Draw(annotated)
    ox, oy = origin
    for mark in marks:
        left, top, right, bottom = mark["rectangle"]
        x0, y0, x1, y1 = left - ox, top - oy, right - ox, bottom - oy
        if x1 <= 0 or y1 <= 0 or x0 >= annotated.width or y0 >= annotated.height:
            continue
        color = (0, 200, 120) if mark.get("actionable") else (240, 170, 0)
        draw.rectangle([x0, y0, x1, y1], outline=color, width=2)
        label = str(mark["mark_id"])
        text_w = 7 * len(label) + 6
        badge_y0 = max(0, y0 - 16)
        draw.rectangle([x0, badge_y0, x0 + text_w, badge_y0 + 16], fill=color)
        draw.text((x0 + 3, badge_y0 + 3), label, fill=(0, 0, 0))
    return annotated


def frame_change(
    previous: Any,
    current: Any,
    *,
    threshold: int = 16,
    padding: int = 24,
) -> Dict[str, Any]:
    """Percepção adaptativa: o que mudou entre dois quadros, e onde.

    Retorna ``changed=False`` para quadros idênticos (nada para reenviar ao
    modelo) ou a caixa da região alterada com margem, para recortar só ela.
    Tamanhos diferentes contam como mudança total. É a versão honesta e
    barata do streaming: em vez de vídeo contínuo, diff determinístico local
    decide se há algo novo e qual recorte vale o custo de visão.
    """
    from PIL import ImageChops

    if previous.size != current.size:
        return {
            "changed": True,
            "changed_ratio": 1.0,
            "bbox": [0, 0, current.width, current.height],
            "reason": "size_changed",
        }
    diff = ImageChops.difference(previous.convert("L"), current.convert("L"))
    mask = diff.point(lambda value: 255 if value > threshold else 0)
    bbox = mask.getbbox()
    if bbox is None:
        return {"changed": False, "changed_ratio": 0.0, "bbox": None, "reason": "identical"}
    histogram = mask.histogram()
    changed_pixels = histogram[255] if len(histogram) > 255 else 0
    total = current.width * current.height
    left = max(0, bbox[0] - padding)
    top = max(0, bbox[1] - padding)
    right = min(current.width, bbox[2] + padding)
    bottom = min(current.height, bbox[3] + padding)
    return {
        "changed": True,
        "changed_ratio": round(changed_pixels / total, 6) if total else 0.0,
        "bbox": [left, top, right, bottom],
        "reason": "pixels_changed",
    }
