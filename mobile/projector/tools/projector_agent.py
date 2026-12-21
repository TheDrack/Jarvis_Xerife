#!/usr/bin/env python3
"""Cliente do agente embutido no Jarvis Launcher (projetor HY320).

Sem SSH e sem abrir app no projetor: fala direto com o servidor LAN do
launcher (porta 18765), autenticado pelo token mostrado na tela dele.
O token vem da variável JARVIS_PROJECTOR_TOKEN ou de --token; nunca é
gravado em arquivo por este cliente.

Exemplos:
  export JARVIS_PROJECTOR_TOKEN=...   # lido na tela do projetor
  ./projector_agent.py health
  ./projector_agent.py status
  ./projector_agent.py exec 'id; pm list packages | head'
  ./projector_agent.py shell          # sessão interativa persistente
  ./projector_agent.py put jarvis-launcher.apk
  ./projector_agent.py cmd update_jarvis sha256=<hash>
"""
import argparse
import hashlib
import json
import os
import sys
import urllib.request

DEFAULT_HOST = os.environ.get("JARVIS_PROJECTOR_HOST", "192.168.0.6")
PORT = 18765


class Agent:
    def __init__(self, host, token):
        self.base = f"http://{host}:{PORT}"
        self.token = token

    def _req(self, method, path, body=None, raw=None, timeout=30):
        data = raw
        headers = {}
        if self.token:
            headers["X-Jarvis-Token"] = self.token
        if body is not None:
            data = json.dumps(body).encode()
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(self.base + path, data=data,
                                     headers=headers, method=method)
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            payload = resp.read()
            ctype = resp.headers.get("Content-Type", "")
            if "application/json" in ctype:
                return json.loads(payload.decode() or "{}")
            return payload

    def health(self):
        return self._req("GET", "/health")

    def status(self):
        return self._req("GET", "/status")

    def packages(self):
        return self._req("GET", "/packages")

    def files(self, with_hash=False):
        return self._req("GET", "/files" + ("?hash=1" if with_hash else ""))

    def logs(self):
        return self._req("GET", "/logs")

    def cmd(self, action, **kw):
        return self._req("POST", "/cmd", {"action": action, **kw})

    def exec(self, command, timeout=30):
        return self._req("POST", "/exec",
                         {"cmd": command, "timeout": timeout},
                         timeout=timeout + 10)

    def put(self, path):
        data = open(path, "rb").read()
        sha = hashlib.sha256(data).hexdigest()
        name = os.path.basename(path)
        return self._req("POST", f"/upload?name={name}&sha256={sha}",
                         raw=data, timeout=120)

    def get(self, name, dest):
        data = self._req("GET", f"/file?name={name}", timeout=120)
        open(dest, "wb").write(data)
        return {"ok": True, "name": name, "bytes": len(data),
                "sha256": hashlib.sha256(data).hexdigest(), "dest": dest}

    def shell(self):
        opened = self._req("POST", "/shell/open", {})
        session = opened["session"]
        offset = 0
        print(f"sessão {session} (uid {opened.get('uid')}); Ctrl-D encerra",
              file=sys.stderr)
        try:
            while True:
                out = self._req(
                    "GET", f"/shell/output?session={session}&offset={offset}")
                if out.get("output"):
                    sys.stdout.write(out["output"])
                    sys.stdout.flush()
                offset = out.get("next_offset", offset)
                if not out.get("alive"):
                    break
                try:
                    line = input()
                except EOFError:
                    break
                self._req("POST", "/shell/input",
                          {"session": session, "text": line + "\n"})
                # brief poll so the prompt/output returns before next input
                import time
                time.sleep(0.35)
        finally:
            try:
                self._req("POST", "/shell/close", {"session": session})
            except Exception:
                pass
        return {"ok": True, "session": session, "closed": True}


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--host", default=DEFAULT_HOST)
    ap.add_argument("--token",
                    default=os.environ.get("JARVIS_PROJECTOR_TOKEN", ""))
    ap.add_argument("command")
    ap.add_argument("args", nargs="*")
    a = ap.parse_args()
    agent = Agent(a.host, a.token)
    cmd, args = a.command, a.args
    if cmd == "health":
        result = agent.health()
    elif cmd == "status":
        result = agent.status()
    elif cmd == "packages":
        result = agent.packages()
    elif cmd == "files":
        result = agent.files(with_hash="--hash" in args)
    elif cmd == "logs":
        result = agent.logs()
    elif cmd == "exec":
        result = agent.exec(" ".join(args))
    elif cmd == "shell":
        result = agent.shell()
    elif cmd == "put":
        result = agent.put(args[0])
    elif cmd == "get":
        result = agent.get(args[0], args[1] if len(args) > 1 else args[0])
    elif cmd == "cmd":
        kw = {}
        for pair in args[1:]:
            k, _, v = pair.partition("=")
            kw[k] = v
        result = agent.cmd(args[0], **kw)
    else:
        ap.error(f"comando desconhecido: {cmd}")
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
