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
        if acao not in ALLOWED_ACTIONS:
            errors.append(f"{cid}: ação fora do enum: {acao}"); continue
        if acao == "remote_key" and c.get("tecla") not in ALLOWED_KEYS:
            errors.append(f"{cid}: tecla fora da allowlist")
        if acao == "volume_set" and not (isinstance(c.get("percent"), int)
                                         and 0 <= c["percent"] <= 100):
            errors.append(f"{cid}: percent inválido")
        if acao == "speak" and not (isinstance(c.get("texto"), str)
                                    and 0 < len(c["texto"]) <= 200):
            errors.append(f"{cid}: texto inválido")
        if acao == "automation":
            passos = c.get("passos")
            if not isinstance(passos, list) or not passos or len(passos) > 8:
                errors.append(f"{cid}: passos 1..8")
            else:
                for p in passos:
                    if p.get("acao") not in ALLOWED_ACTIONS - {"automation"}:
                        errors.append(f"{cid}: passo fora do enum")
    return errors

SEED_V1 = {"commands": [
    {"id": "pause", "frases": ["pausa", "pause", "pausar"],
     "acao": "remote_key", "tecla": "play_pause"},
    {"id": "play", "frases": ["continua", "play", "retoma"],
     "acao": "remote_key", "tecla": "play_pause"},
]}
