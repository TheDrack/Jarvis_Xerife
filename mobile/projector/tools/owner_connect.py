#!/usr/bin/env python3
"""Conexao de dono direta pelo token/IP da Home (desenho do Comandante).

Sem codigo de 6 digitos: esse fica so para cliente escopado/DOT na
entrega. O dono digita o token da Home aqui no Termux (oculto, nunca
no chat); o script prova o acesso, enrola a funcao maintenance do
Termux/Muse autorizada pelo proprio token de dono, guarda so a
credencial maintenance neste aparelho (chmod 600) e prova o D-pad
executando com trace e latencia. Nenhum valor e impresso.
"""
import getpass
import json
import os
import sys
import time
import urllib.error
import urllib.request

CRED = os.path.expanduser("~/.jarvis-maintenance.json")
PORT = 18765


def call(base, method, path, body=None, token=None):
    req = urllib.request.Request(base + path, method=method)
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("X-Jarvis-Token", token)
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, data=data, timeout=10) as r:
            return r.status, json.loads(r.read() or b"{}"), time.time() - t0
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read() or b"{}"), time.time() - t0
        except Exception:
            return e.code, {}, time.time() - t0


def prove_dpad(base, owner_token):
    st, r, dt = call(base, "POST", "/cmd",
                     {"action": "remote_key", "key": "down"}, owner_token)
    print("remote_key down HTTP", st, "ok=", r.get("ok"),
          "inject_ms=", r.get("inject_ms"), "em %.0f ms" % (dt * 1000))
    if not r.get("ok"):
        print("erro:", r.get("error"), r.get("helper_error"))
        return False
    st, r, dt = call(base, "POST", "/cmd",
                     {"action": "remote_key", "key": "up"}, owner_token)
    print("remote_key up HTTP", st, "ok=", r.get("ok"),
          "inject_ms=", r.get("inject_ms"), "em %.0f ms" % (dt * 1000))
    st, s, dt = call(base, "GET", "/status", token=owner_token)
    bt = s.get("button_trace_tail") or []
    print("button_trace_tail:", len(bt), "itens; ultimo:",
          bt[-1] if bt else None)
    return bool(r.get("ok"))


def main():
    ip = input("IP da Home [192.168.0.3]: ").strip() or "192.168.0.3"
    base = "http://%s:%d" % (ip, PORT)
    st, h, dt = call(base, "GET", "/health")
    print("health HTTP", st, h.get("version_name"), h.get("product_mode"),
          "em %.0f ms" % (dt * 1000))
    if h.get("product_mode") != "owner":
        print("modo cliente: dono direto nao se aplica; entrega escopada.")
        return 1
    token = getpass.getpass("Token da Home (nao aparece): ").strip()
    st, s, dt = call(base, "GET", "/status", token=token)
    print("status dono HTTP", st, "em %.0f ms" % (dt * 1000))
    if st != 200:
        print("erro:", s.get("error"))
        return 1
    for k in ("version_name", "version", "product_mode",
              "maintenance_route_live", "input_helper_alive",
              "input_helper_last_error"):
        if k in s:
            print(k, "=", s[k])
    st, r, dt = call(base, "POST", "/pair/device/enroll", {
        "function": "maintenance", "device_name": "Termux",
        "name": "Termux/Muse"}, token)
    print("enroll maintenance HTTP", st, "ok=", r.get("ok"),
          "escopos:", r.get("scopes"), "em %.0f ms" % (dt * 1000))
    if not r.get("ok"):
        print("erro:", r.get("error"))
        return 1
    cred = {"token": r["token"], "client_id": r.get("client_id"),
            "scopes": r.get("scopes"), "base": base}
    fd = os.open(CRED, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    os.write(fd, json.dumps(cred).encode())
    os.close(fd)
    print("credencial maintenance guardada em", CRED)
    st, d, dt = call(base, "POST", "/cmd",
                     {"action": "companion_diagnostic"}, r["token"])
    print("companion_diagnostic maintenance HTTP", st, "ok=", d.get("ok"),
          "em %.0f ms" % (dt * 1000))
    return 0 if prove_dpad(base, token) else 1


if __name__ == "__main__":
    sys.exit(main())
