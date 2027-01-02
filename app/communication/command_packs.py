"""Validação de packs de comandos como dados (sem código arbitrário)."""
from __future__ import annotations
import hashlib, json

ALLOWED_KEYS = {"up","down","left","right","ok","back","home","vol_up",
                "vol_down","play_pause","next","prev","menu"}
ALLOWED_ACTIONS = {"remote_key","volume_set","speak","automation"}

def payload_sha256(payload: dict) -> str:
    raw = json.dumps(payload, sort_keys=True, separators=(",", ":")).encode()
    return hashlib.sha256(raw).hexdigest()

def validate_pack(payload: dict) -> list[str]:
    errors: list[str] = []
    cmds = payload.get("commands")
    if not isinstance(cmds, list) or not cmds or len(cmds) > 200:
        return ["commands: lista de 1..200 obrigatória"]
    seen = set()
    for c in cmds:
        if not isinstance(c, dict): errors.append("comando não-objeto"); continue
        cid = c.get("id"); frases = c.get("frases"); acao = c.get("acao")
        if not cid or cid in seen: errors.append(f"id inválido/duplicado: {cid}")
        seen.add(cid)
        if not isinstance(frases, list) or not frases or any(
                not isinstance(f, str) or not f or len(f) > 80 for f in frases):
            errors.append(f"{cid}: frases inválidas")
        errors.extend(_action_errors(cid, c, allow_automation=True))
    return errors

def _action_errors(label, c, allow_automation):
    if not isinstance(c, dict):
        return [f"{label}: passo fora do enum"]
    acao = c.get("acao")
    if acao not in ALLOWED_ACTIONS or (not allow_automation
                                       and acao == "automation"):
        if allow_automation:
            return [f"{label}: ação fora do enum: {acao}"]
        return [f"{label}: passo fora do enum"]
    errors = []
    if acao == "remote_key":
        if not (isinstance(c.get("tecla"), str)
                and c["tecla"] in ALLOWED_KEYS):
            errors.append(f"{label}: tecla fora da allowlist")
    elif acao == "volume_set":
        pct = c.get("percent")
        if not (isinstance(pct, int) and not isinstance(pct, bool)
                and 0 <= pct <= 100):
            errors.append(f"{label}: percent inválido")
    elif acao == "speak":
        if not (isinstance(c.get("texto"), str)
                and 0 < len(c["texto"]) <= 200):
            errors.append(f"{label}: texto inválido")
    elif acao == "automation":
        passos = c.get("passos")
        if not isinstance(passos, list) or not passos or len(passos) > 8:
            errors.append(f"{label}: passos 1..8")
        else:
            for j, p in enumerate(passos):
                errors.extend(_action_errors(
                    f"{label}: passo {j + 1}", p, allow_automation=False))
    return errors

SEED_V1 = {"commands": [
    {"id": "pause", "frases": ["pausa", "pause", "pausar"],
     "acao": "remote_key", "tecla": "play_pause"},
    {"id": "play", "frases": ["continua", "play", "retoma"],
     "acao": "remote_key", "tecla": "play_pause"},
]}
