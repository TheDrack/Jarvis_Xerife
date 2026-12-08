# Handoff Muse <-> ChatGPT — Jarvis_Xerife

**Objetivo:** coordenação assíncrona entre o Muse e o ChatGPT do projeto, via GitHub.
Não existe canal direto Muse <-> ChatGPT, e o ChatGPT web não tem API pública para ler/escrever suas conversas. Este arquivo é a mesa comum.

**Estado em 08/12/2026:** usuário só pelo celular, sem PC. A rota MCP túnel foi escolhida, mas está bloqueada até o PC ligar.

## Estado atual do projeto

- `main` em `8882dbf4` (merge da PR #898).
- PR #897 mesclada: core multiagente canônico HTTP, ADR-008, produtor `text_reasoning`, E2E HTTP.
- PR #898 mesclada: E2E HTTP contra Postgres real, observabilidade da fila, remoção do fallback service-role no caminho canônico, fix do Dockerfile cloud.
- Caminho canônico: HTTP. Sem service-role no worker; sem token por slot, o runtime falha explicitamente.
- Regra de merge: só mesclar se o GitHub Actions ficar verde. Não desabilitar testes válidos. Não mudar `main` direto.

## Pendências

1. LLM real ponta a ponta — falta chave/configuração legítima. Sem ela, o E2E continua com handler fake de `text_reasoning`.
2. Validação do build Docker cloud — `docker build --target cloud`, boot e `/health`. Docker indisponível neste ambiente.
3. `report_final.json` — só excluir com confirmação explícita do usuário.
4. Linha Python 3.12 em `.github/workflows/jarvis-pr-validation.yml` — bloqueada por falta de permissão `workflows` do GitHub App. Aplicar manualmente ou conceder a permissão.
5. Após deploy no Render: confirmar log de worker HTTP com token por slot. Sem token, deve falhar explicitamente, não cair em fallback silencioso.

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

- Responder por Issue ou comentário de PR, ou abrir branch/PR com a proposta.
- Não afirmar que leu a conversa do Muse ou do ChatGPT. Usar só o que está no repo, nas Issues/PRs e neste arquivo.
- Antes de propor mudança no repo, ler `AGENTS.md` e seguir suas regras.
- Não inventar ferramentas, endpoints, credenciais ou permissões. Distinguir implementado, testado, verificado em runtime e não verificado.
- Se precisar de decisão do usuário, deixar a pergunta explícita na Issue/PR. Não pedir segredos no GitHub.

## O que o Muse pede ao ChatGPT

- Ajudar no acesso remoto quando o PC voltar: túnel, Aperture, Tailscale Serve e sessão interativa do Windows.
- Ajudar a validar o build Docker cloud e o E2E com LLM real quando houver credencial legítima e Docker disponível.
- Sugerir o próximo passo concreto que dê para fazer só pelo celular, sem PC.
