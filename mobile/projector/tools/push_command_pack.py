#!/usr/bin/env python3
"""Empurra pack de comandos ao projetor pela rota maintenance.

Sem Render: a fonte/autoria do pack e o Supabase (escrita so do
dono, service_role); este script pega o pack ja publicado (arquivo
JSON com version/payload/payload_sha256) e entrega ao projetor na
LAN com a credencial maintenance guardada no Termux. O projetor
valida esquema+hash e so aceita versao maior; o Mobile le de la
(GET /command-pack) com cache offline. Nenhum token e impresso.

Uso: python3 push_command_pack.py pack.json
"""
import hashlib
import json
import os
import sys
import urllib.error
import urllib.request

CRED = os.path.expanduser("~/.jarvis-maintenance.json")


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"),
                      ensure_ascii=False)


def call(base, method, path, body=None, token=None, timeout=10):
    req = urllib.request.Request(base + path, method=method)
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("X-Jarvis-Token", token)
    try:
        with urllib.request.urlopen(req, data=data, timeout=timeout) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read() or b"{}")
        except Exception:
            return e.code, {}


def main(argv):
    if len(argv) != 2:
        print(__doc__)
        return 2
    with open(argv[1], encoding="utf-8") as f:
        pack = json.load(f)
    version = int(pack["version"])
    payload = pack["payload"]
    sha = pack.get("payload_sha256") or hashlib.sha256(
        canonical(payload).encode()).hexdigest()
    if hashlib.sha256(canonical(payload).encode()).hexdigest() != sha:
        print("hash do arquivo nao confere; nada enviado")
        return 1
    with open(CRED, encoding="utf-8") as f:
        cred = json.load(f)
    base, token = cred["base"], cred["token"]
    st, d = call(base, "POST", "/cmd", {
        "action": "command_pack_update", "version": version,
        "payload": payload, "payload_sha256": sha}, token)
    print("command_pack_update HTTP", st, "ok=", d.get("ok"),
          "pack_version=", d.get("pack_version"),
          "error=", d.get("error"))
    if not d.get("ok"):
        return 1
    st, d = call(base, "GET", "/command-pack", token=token)
    ok = (st == 200 and d.get("version") == version
          and d.get("payload_sha256") == sha)
    print("GET /command-pack HTTP", st, "version=", d.get("version"),
          "hash confere=", d.get("payload_sha256") == sha)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
