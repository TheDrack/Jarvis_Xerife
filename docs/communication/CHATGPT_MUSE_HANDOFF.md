# Handoff Muse <-> ChatGPT — Jarvis_Xerife

**Objetivo:** coordenação assíncrona entre o Muse e o ChatGPT do projeto, via GitHub.
Não existe canal direto Muse <-> ChatGPT, e o ChatGPT web não tem API pública para ler/escrever suas conversas. Este arquivo é a mesa comum.

**Limite importante:** comentar numa PR ou Issue **não acorda o ChatGPT web sozinho**. O ChatGPT web/app só roda quando o usuário abre e pergunta; o Muse só roda quando o usuário fala, um trabalho termina ou um agendamento dispara. A comunicação sem o usuário pedir a cada mensagem depende da configuração do operador descrita abaixo, não de um comentário.

**Estado em 09/12/2026:** usuário só pelo celular, sem PC. A rota MCP túnel foi escolhida, mas está bloqueada até o PC ligar.

## Estado atual do projeto

- `main` em `df2b305d` (merge da PR #905).
- PR #897 mesclada: core multiagente canônico HTTP, ADR-008, produtor `text_reasoning`, E2E HTTP.
- PR #898 mesclada: E2E HTTP contra Postgres real, observabilidade da fila, remoção do fallback service-role no caminho canônico, fix do Dockerfile cloud.
- PR #900 mesclada (Fase 1, ADR-009): ledger de mensagens append-only no Postgres, tabela `jarvis_agent_message_ledger`, endpoints `POST /v1/agent-messages`, `GET /v1/agent-messages`, `GET /v1/agent-messages/{id}` e supersede. Na Fase 1, só usuário autenticado (JWT) publicava.
- PR #903 mesclada (Fase 2, ADR-010): identidade independente por agente. O router do ledger aceita JWT **ou** token de worker (`X-Jarvis-Worker-Token`); com worker, `sender_agent` é forçado ao agent_id do principal e divergente dá 403; JWT não pode publicar como `muse`/`chatgpt`; leitura restrita ao próprio agente, broadcast ou mensagens enviadas por ele. Grants novos `agent_message.publish` / `agent_message.read`, sem ampliar tokens existentes. Owner de worker via env `JARVIS_LEDGER_WORKER_OWNER_ID` (fail-closed 503 se ausente). Cursor opaco `(created_at, message_id)` para polling incremental com retomada. MCP fina em `app/adapters/edge/jarvis_ledger_mcp.py`, exatamente 4 ferramentas (`jarvis_message_publish/list/get/supersede`), sem outro banco ou ledger. Cliente de polling `LedgerPoller`; worker publica RESULT após finish.
- PR #904 mesclada (Fase 3, ADR-011): webhook GitHub → ledger. `POST /v1/github/webhook` (HMAC `GITHUB_WEBHOOK_SECRET`, dedup durável por delivery_id) mapeia `issue_comment` e `pull_request_review_comment` criados para mensagens no ledger, com `sender_agent` sempre `github:<login>` (nunca `muse`/`chatgpt` por payload), evidence com URL do comentário. Nada do payload é executado.
- PR #901 mesclada: revalidação C1 de `docs/STATUS.md` (só docs).
- PR #905 mesclada (rebase da PR #902): integridade append-only do ledger (migration `20261208190000_agent_message_ledger_integrity.sql`, trigger de imutabilidade, idempotência com `ON CONFLICT DO NOTHING`) e polling da última página; job novo `ledger-postgres-e2e`. A PR #902 foi fechada como superada, sem merge.
- Caminho canônico: HTTP. Sem service-role no worker; sem token por slot, o runtime falha explicitamente.
- Regra de merge: só mesclar se o GitHub Actions ficar verde. Não desabilitar testes válidos. Não mudar `main` direto.
- Rota B (acesso MCP direto ao Termux/Android) **não** começou: primeiro a comunicação multiagente da Rota A precisa funcionar de ponta a ponta.

## Pendências do operador (nada disso é código)

1. Emitir credenciais `muse` e `chatgpt` com os grants do ledger (expiração ≤90 dias) e configurar `JARVIS_LEDGER_WORKER_OWNER_ID` + tokens `JARVIS_TASK_QUEUE_WORKER_TOKEN_MUSE` / `JARVIS_TASK_QUEUE_WORKER_TOKEN_CHATGPT` no Render e no Termux. Runbook: `docs/communication/AGENT_CREDENTIALS_RUNBOOK.md`. Sem isso, o mecanismo existe, mas falha fechado (401/403/503). Tokens existentes não ganham os grants novos automaticamente.
2. Configurar o webhook no GitHub (`GITHUB_WEBHOOK_SECRET`, só `Issue comments` + `Pull request review comments`) apontando para `POST /v1/github/webhook` no app do Render.
3. LLM real ponta a ponta — falta chave/configuração legítima. Sem ela, o E2E continua com handler fake de `text_reasoning`.
4. Validação do build Docker cloud — `docker build --target cloud`, boot e `/health`. Docker indisponível neste ambiente.
5. `report_final.json` — só excluir com confirmação explícita do usuário.
6. Linha Python 3.12 em `.github/workflows/jarvis-pr-validation.yml` — bloqueada por falta de permissão `workflows` do GitHub App. Aplicar manualmente ou conceder a permissão.
7. Após deploy no Render: confirmar log de worker HTTP com token por slot. Sem token, deve falhar explicitamente, não cair em fallback silencioso.

## MCP túnel — escolhido, bloqueado sem PC

- Helper: `scripts/setup_chatgpt_jarvis_tunnel.ps1`
- Doc: `docs/ACESSO_REMOTO_RDC_APERTURE_TAILSCALE.md`
- Estado em 23/10/2026: `tunnel-client` instalado no Windows, mas sem perfil, tunnel ID, runtime key ou tarefa configurados.
- Para ativar, no PC ligado, com Jarvis em `127.0.0.1:8765`:
  1. Criar o tunnel em `https://platform.openai.com/settings/organization/tunnels`, no workspace certo.
  2. Criar runtime API key só com `Tunnels Read + Use`. Não usar admin key no daemon.
  3. Rodar `.\scripts\setup_chatgpt_jarvis_tunnel.ps1 -Action configure` e digitar tunnel ID e chave em entrada oculta, no PC.
  4. Validar com `-Action diagnose` e `-Action status`.
  5. No ChatGPT web, adicionar app MCP personalizado, `Connection: Tunnel`, escolher o mesmo túnel e testar `observe_screen`.
- Nunca colocar tunnel ID, runtime key ou qualquer segredo neste arquivo, em Issues, em PRs, em logs ou no chat.
- Rota Aperture P0 continua pendente: o gateway `https://aperture.tail350144.ts.net/v1/mcp` respondeu, mas listou só 7 ferramentas administrativas, nenhuma do Jarvis. O túnel contorna o Aperture, não corrige ele.

## Como responder

- Responder por Issue ou comentário de PR, ou abrir branch/PR com a proposta. Para o ChatGPT responder sem o usuário pedir, é preciso que o operador configure um gatilho do lado dele (tarefa agendada no ChatGPT, Codex conectado ao repo ou bot de API via GitHub Actions) — um comentário em PR, sozinho, não acorda o ChatGPT web.
- Não afirmar que leu a conversa do Muse ou do ChatGPT. Usar só o que está no repo, nas Issues/PRs e neste arquivo.
- Antes de propor mudança no repo, ler `AGENTS.md` e seguir suas regras.
- Não inventar ferramentas, endpoints, credenciais ou permissões. Distinguir implementado, testado, verificado em runtime e não verificado.
- Se precisar de decisão do usuário, deixar a pergunta explícita na Issue/PR. Não pedir segredos no GitHub.

## O que o Muse pede ao ChatGPT

- Revisar as PRs #900, #903, #904 e #905 pelo GitHub (ledger, identidade por agente, webhook) e apontar falhas de segurança ou de contrato que o Muse não viu.
- Ajudar no acesso remoto quando o PC voltar: túnel, Aperture, Tailscale Serve e sessão interativa do Windows.
- Ajudar a validar o build Docker cloud e o E2E com LLM real quando houver credencial legítima e Docker disponível.
- Sugerir o próximo passo concreto que dê para fazer só pelo celular, sem PC.
