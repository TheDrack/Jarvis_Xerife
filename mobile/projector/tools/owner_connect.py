#!/usr/bin/env python3
"""Conexao de dono direta pelo token da Home (desenho do Comandante).

Sem codigo de 6 digitos: esse fica so para cliente escopado/DOT na
entrega. Sem digitar IP: o script descobre o projetor sozinho na LAN
(broadcast UDP de discovery que o Launcher ja responde, com
varredura /24 no /health como reserva), mostra o IP achado e pede so
o token da Home aqui no Termux (oculto, nunca no chat). Prova o
acesso, enrola a funcao maintenance do Termux/Muse autorizada pelo
proprio token de dono, guarda so a credencial maintenance neste
aparelho (chmod 600) e prova o D-pad executando com trace e
latencia. Nenhum valor de token e impresso.
"""
import concurrent.futures
import getpass
import json
import os
import socket
import sys
import time
import urllib.error
import urllib.request

CRED = os.path.expanduser("~/.jarvis-maintenance.json")
PORT = 18765
UDP_PORT = 18766


def call(base, method, path, body=None, token=None, timeout=10):
    req = urllib.request.Request(base + path, method=method)
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("X-Jarvis-Token", token)
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, data=data, timeout=timeout) as r:
            return r.status, json.loads(r.read() or b"{}"), time.time() - t0
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read() or b"{}"), time.time() - t0
        except Exception:
            return e.code, {}, time.time() - t0


def local_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    except OSError:
        return None
    finally:
        s.close()


def discover_udp(wait=2.5):
    """Broadcast {"action":"discover"}; Launcher responde identidade."""
    targets = {"255.255.255.255"}
    ip = local_ip()
    if ip:
        targets.add(ip.rsplit(".", 1)[0] + ".255")
    found = {}
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    s.settimeout(0.5)
    try:
        for t in targets:
            try:
                s.sendto(b'{"action":"discover"}', (t, UDP_PORT))
            except OSError:
                pass
        deadline = time.time() + wait
        while time.time() < deadline:
            try:
                data, addr = s.recvfrom(4096)
            except socket.timeout:
                continue
            except OSError:
                break
            try:
                hello = json.loads(data)
            except Exception:
                continue
            if hello.get("app") == "jarvis-launcher":
                found[addr[0]] = hello
    finally:
        s.close()
    return found


def health_at(ip, timeout=0.6):
    try:
        st, h, _ = call("http://%s:%d" % (ip, PORT), "GET", "/health",
                        timeout=timeout)
    except Exception:
        return None
    if st == 200 and h.get("app") == "jarvis-launcher":
        return h
    return None


def discover_scan():
    """Reserva: varre o /24 local procurando /health do Launcher."""
    ip = local_ip()
    if not ip:
        return {}
    prefix = ip.rsplit(".", 1)[0]
    hosts = ["%s.%d" % (prefix, i) for i in range(1, 255)
             if "%s.%d" % (prefix, i) != ip]
    found = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=64) as ex:
        for host, h in zip(hosts, ex.map(health_at, hosts)):
            if h:
                found[host] = h
    return found


def discover():
    found = discover_udp()
    if not found:
        print("discovery UDP sem resposta; varrendo a rede local...")
        found = discover_scan()
    return found


def prove_dpad(base, owner_token):
    st, r, dt = call(base, "POST", "/cmd",
                     {"action": "remote_key", "key": "down"}, owner_token)
    print("remote_key down HTTP", st, "ok=", r.get("ok"),
          "rota=", r.get("execution_route"),
          "inject_ms=", r.get("inject_ms"), "em %.0f ms" % (dt * 1000))
    if not r.get("ok"):
        print("erro:", r.get("error"), r.get("helper_error"))
        return False
    st, r, dt = call(base, "POST", "/cmd",
                     {"action": "remote_key", "key": "up"}, owner_token)
    print("remote_key up HTTP", st, "ok=", r.get("ok"),
          "rota=", r.get("execution_route"),
          "inject_ms=", r.get("inject_ms"), "em %.0f ms" % (dt * 1000))
    # /status completo e lento no HY320 (estoura o limite de leitura);
    # lite=1 traz os mesmos campos de versao/update/helper.
    st, s, dt = call(base, "GET", "/status?lite=1", token=owner_token,
                     timeout=30)
    # button_trace_tail e string de linhas, nao lista: len()
    # contava caracteres e bt[-1] era o ultimo caractere.
    bt = s.get("button_trace_tail") or ""
    lines = bt.splitlines() if isinstance(bt, str) else list(bt)
    print("button_trace_tail:", len(lines), "linhas; ultima:",
          lines[-1] if lines else None)
    return bool(r.get("ok"))


def main():
    print("Procurando o projetor na rede...")
    found = discover()
    if not found:
        print("Nao achei o projetor na LAN. Confira se ele esta ligado "
              "e no mesmo Wi-Fi e rode de novo.")
        return 1
    for ip in sorted(found):
        h = found[ip]
        print("projetor achado:", ip, h.get("version_name"),
              h.get("product_mode") or "")
    ip = sorted(found)[0]
    base = "http://%s:%d" % (ip, PORT)
    st, h, dt = call(base, "GET", "/health")
    print("health HTTP", st, h.get("version_name"), h.get("product_mode"),
          "em %.0f ms" % (dt * 1000))
    if h.get("product_mode") != "owner":
        print("modo cliente: dono direto nao se aplica; entrega escopada.")
        return 1
    token = getpass.getpass("Token da Home (nao aparece): ").strip()
    st, s, dt = call(base, "GET", "/status?lite=1", token=token,
                     timeout=30)
    print("status dono HTTP", st, "em %.0f ms" % (dt * 1000))
    if st != 200:
        print("erro:", s.get("error"))
        return 1
    for k in ("version_name", "version", "product_mode",
              "maintenance_route_live", "input_helper_alive",
              "input_helper_last_error", "device_owner",
              "launcher_update_status", "launcher_update_available",
              "launcher_update_busy"):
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
