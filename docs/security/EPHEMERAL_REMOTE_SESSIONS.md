# Ephemeral remote sessions for Jarvis host operations

## Scope

This is a second authorization layer for the opt-in host-operations MCP tools. It does not replace Tailscale identity, transport security, Windows account permissions, the host filesystem allowlist, or the structured command allowlists.

The first increment exposes two fixed profiles:

- `observer`: bounded directory listing, bounded/redacted text reads, and command-profile metadata.
- `developer`: observer capabilities plus the existing read-only Git and D: inspection command profiles.

Neither profile grants filesystem writes, arbitrary shell execution, process termination, privilege elevation, service administration, credential access, or unrestricted desktop input. There is no `administrator` or `full-control` profile in this increment.

## Local setup

Host operations remain disabled unless the Jarvis Desktop MCP server process has:

```powershell
$env:JARVIS_HOST_OPS_ENABLED = "1"
```

Set that variable in the environment used to start the MCP server (for example, the scheduled-task launcher); setting it in an unrelated terminal does not change an already-running process. Do not enable the tools on a multi-tenant or untrusted MCP endpoint.

From the repository root on the Jarvis PC, issue a session locally:

```powershell
python -m app.adapters.infrastructure.session_authorization create --profile developer --ttl-minutes 30
```

The CLI prints a random, high-entropy pairing code once. Share it only with the intended authenticated ChatGPT session, then call the MCP tool `host_session_authenticate` with that code. The code is consumed on first successful authentication and is not stored in plaintext. The gateway stores only its SHA-256 digest until pairing, then clears the digest.

**Important:** the pairing code is a bearer credential. A value entered into a chat or tool call may be retained in that service's conversation/tool history. It is single-use and short-lived, but this does not make disclosure risk zero. Do not reuse it. If it may have been exposed, revoke the session immediately.

## Session controls

- MCP `host_session_status`: returns non-secret session metadata.
- MCP `host_session_revoke`: revokes the active session.
- Local CLI: `python -m app.adapters.infrastructure.session_authorization status`
- Local CLI: `python -m app.adapters.infrastructure.session_authorization revoke`

The default state file is under `%LOCALAPPDATA%\Jarvis\session_authorization.json` on Windows, or `~/.local/state/jarvis/session_authorization.json` on POSIX. POSIX permissions are restricted to the owner (directory 0700, file 0600). On Windows, the file inherits the current user's LocalAppData ACL; deployments with custom ACL requirements should provision that directory accordingly.

Sessions last 5–120 minutes (default 30). Only one unexpired session may exist at a time. Five failed pairing attempts lock the code. Every host operation re-reads the state and checks expiry, revocation, profile integrity, and the exact required capability. Revocation from the local CLI is observed by the running MCP server on the next operation.

The authenticated session is held in MCP-process memory. Restarting the MCP process requires a new pairing; a consumed code cannot be reused. Before issuing a replacement for an unexpired, already-paired session, revoke it locally with the CLI, then run `create` again.

## Audit and transport

Host-operation audit records include the session ID, profile, capability or command profile, and operation metadata. They never include the pairing code. Keep the existing Tailscale-only ingress and transport security enabled. This implementation does not add a challenge-response protocol or make an insecure transport safe.

## Remaining integration boundary

This increment gates the opt-in host filesystem and structured host-command tools, the bounded shell navigator, and the restricted Desktop MCP PowerShell command tool. It is not yet a global authorization middleware for every desktop/Android input or browser-navigation tool registered by the Desktop MCP server. Those tools must not be described as covered by this session gateway until their own capability checks are composed into the server's request dispatch path. Starting the tunnel task requires a separate `host.tunnel.control` capability, which neither profile grants.

## Âncora de pareamento no Jarvis Mobile (29/12/2026)

O teto absoluto de 7 dias era convenção enquanto a emissão morava só no
Termux: quem tem `android_shell_exec` pela ponte compartilha o UID do Termux,
podia rodar a CLI de emissão, editar o JSON de estado zerando o relógio ou
escalar o próprio perfil. A correção mantém o processo do operador idêntico
(`jarvis-connect`, código de uso único na tela) e muda só o token:

- A CLI gera o código e manda ao **Jarvis Mobile** (app oficial no celular,
  não o Remote do projetor) apenas hash, perfil, capacidades e prazos.
- O Mobile mostra o diálogo "Emitir sessão? Teto de 7 dias" e, com um toque
  de confirmação, assina um grant imutável (sessão, perfil, capacidades,
  hash, janela de pareamento, prazo absoluto de 7 dias da emissão) com chave
  EC P-256 não exportável no Android Keystore.
- A resposta assinada volta por `Download/jarvis-pairing-grant.json`; o shell
  pode ler ou sobrescrever o arquivo, mas não forjar a assinatura.
- O gateway verifica a assinatura contra o pin commitado em
  `config/session_anchor_pin.json` a cada operação e grampeia o lease no
  prazo assinado. Editar o estado, apagar o grant ou escalar perfil falha
  fechado. Substituir o pin é diff visível no repositório.
- Sem pin na árvore que o gateway lê, sessões legadas são grandfathered.
  Com o pin presente nessa árvore, sessão sem grant assinado falha fechado
  na validação — por isso o enrollment no repositório e a atualização da
  árvore do gateway são passos separados, e o segundo anda junto com a
  reemissão confirmada no Mobile. Desligar a exigência também passa pelo
  repositório, nunca pelo shell.
- Limite declarado: agente com shell que patcheie o código do servidor MCP
  continua dono do Termux — mas isso vira adulteração visível em diff e
  auditoria, não renovação silenciosa. Fechar isso exigiria o servidor em
  outro UID, fora do escopo "só o token".

Enrollment: abrir Jarvis Mobile → Âncora de pareamento, copiar a chave
pública/fingerprint e commitar `config/session_anchor_pin.json` via PR.
Chave pública não é segredo. Estado em 29/12/2026: mecanismo e testes
mesclados, build nova instalada no aparelho e pin enrolled nesta PR
(fingerprint conferido contra a chave pública antes do commit). Restam a
prova física do fluxo CLI → diálogo → toque → assinatura → pareamento e a
prova de que emissão pelo shell sem o toque não produz código. Atenção ao
sequenciamento: a sessão legada vigente não tem grant assinado, então ela
falha fechado assim que a árvore que o gateway lê passar a conter o pin;
atualizar essa árvore deve andar junto com a nova emissão confirmada no
Mobile, não antes. O ícone do HUD PWA aposenta no aparelho; a página
servida continua para desktop/navegador e para a aba HUD do Mobile.
