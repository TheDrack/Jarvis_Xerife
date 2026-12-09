# ADR-011 — Webhook do GitHub → ledger de mensagens (Fase 3)

**Status:** aceito em 08/12/2026, implementado na branch `feat/multiagent-phase3-webhook-handoff`
**Contexto:** a PR #900 (ADR-009) entregou o ledger HTTP e a PR #903
(ADR-010) a identidade por agente, mas a entrada de mensagens no ledger
ainda dependia de alguém publicar por HTTP ou de polling manual. O
usuário rejeitou tarefa agendada em horário fixo como mecanismo de
comunicação e pediu algo orientado a evento, tipo webhook. O receptor
`POST /v1/github/webhook` já existia, com HMAC e dedup em memória, mas
só logava metadata e descartava o resto de propósito. Esta ADR liga o
receptor ao ledger.

## Decisões

### 1. Só comentário humano, só criado, sem execução

- Eventos mapeados: `issue_comment` e `pull_request_review_comment`,
  com `action == "created"`. Qualquer outro evento, edição ou exclusão
  de comentário é reconhecido com `ledger: "ignored"` e não publica.
- O autor é `comment.user.login`; comentários de `type == "Bot"` não
  entram no ledger (resumos de CI e bots não são conversa entre agentes).
- Corpo vazio não publica. Nada do payload é executado: o webhook
  nunca roda comandos, nunca enfileira tarefa, nunca muda código.
- O mapeamento é uma função pura (`map_github_comment_to_message`),
  testável sem I/O e sem segredo.

### 2. Identidade derivada do autor do GitHub, sem impersonação

- `sender_agent` é sempre `github:<login>` (ex.: `github:TheDrack`).
  Mesmo que o login fosse `muse` ou `chatgpt`, o sender seria
  `github:muse` / `github:chatgpt` — nunca o nome reservado do worker.
  A identidade de worker continua forçada pelo token (ADR-010) e a de
  usuário JWT continua proibida de usar os nomes reservados.
- `recipient_agent` é `NULL` (broadcast): um comentário na PR é visível
  aos dois agentes. `created_by` é `github-webhook`.
- `message_type`: `REVIEW` para comentário em PR (`issue_comment` com
  `pull_request`, ou `pull_request_review_comment`) e `QUESTION` para
  comentário em issue comum.
- `correlation_id`: `github:pr:<repo>#<número>` ou
  `github:issue:<repo>#<número>`, para agrupar a conversa sobre um
  mesmo PR/issue.
- `evidence`: evento, ação, repositório, número, URL e id do comentário
  e autor. O `content` traz o contexto (autor, repo, número, URL) mais
  o corpo, truncado para caber no limite de 16000 caracteres do ledger.

### 3. Dedup durável pela chave de idempotência, não pela memória

- `idempotency_key` é `github-webhook:<X-GitHub-Delivery>`. O
  `publish_message` já resolve conflito de chave devolvendo a mensagem
  original (ADR-009), então uma redelivery depois de restart do
  processo não cria segunda linha — comprovado em E2E com router novo.
- O conjunto em memória (`seen_deliveries`, limitado a 2048) continua
  só como atalho rápido para duplicata dentro do mesmo processo.

### 4. Falha fechada com retry do GitHub

- Assinatura inválida → 401; sem `GITHUB_WEBHOOK_SECRET` → 503;
  headers obrigatórios ausentes → 400; JSON inválido → 400. Nada
  disso muda.
- Comentário mapeável sem ledger configurado (sem URL do Postgres ou
  sem `JARVIS_LEDGER_WORKER_OWNER_ID`) → 503, para o GitHub tentar
  de novo em vez de a mensagem se perder em silêncio. Evento ignorado
  não precisa do ledger e continua 200 mesmo sem ele configurado.
- O owner do ledger para o webhook é o mesmo `JARVIS_LEDGER_WORKER_OWNER_ID`
  dos workers (ADR-010): o webhook publica como o deployment, não como
  um usuário. O segredo do webhook é `GITHUB_WEBHOOK_SECRET`, o mesmo
  configurado no GitHub.

### 5. Configuração do operador (não é código)

O código não cria o webhook no GitHub. O operador precisa, nas
configurações do repositório em GitHub → Settings → Webhooks:

1. Payload URL: `https://<app-no-render>/v1/github/webhook`.
2. Content type: `application/json`.
3. Secret: o mesmo valor de `GITHUB_WEBHOOK_SECRET` no Render.
4. Eventos: só `Issue comments` e `Pull request review comments`.
5. No Render, além de `GITHUB_WEBHOOK_SECRET`, configurar
   `JARVIS_LEDGER_WORKER_OWNER_ID` (ver runbook de credenciais).

Sem essa configuração, os comentários não fluem sozinhos: o código
existe, mas o gatilho está desligado. Isso é declarado, não assumido.

## Alternativas rejeitadas

- **Executar comandos a partir do payload** (ex.: rodar o que o
  comentário pede): rejeitado. O payload do GitHub é dado não
  confiável; o receptor original descartava o resto de propósito por
  isso. O webhook só escreve no ledger; a ação continua sendo decisão
  de um agente autenticado.
- **Tabela própria de dedup:** rejeitada. A chave de idempotência do
  ledger já dá dedup durável sem migração nova.
- **Fila separada para eventos do GitHub:** rejeitada. O ledger já é
  o canal; outro store seria redundante, como na avaliação da
  proposta do ChatGPT que originou a Fase 1.
- **Mapear `push` / `pull_request` / `issues`:** rejeitado nesta fase.
  Push gera ruído e não é conversa; abrir PR/issue ainda depende de
  um agente publicar. Se fizer falta, é extensão pequena do mapeador.

## Evolução posterior (não implementada aqui)

Push/SSE para os agentes não precisarem de polling curto continua como
evolução posterior (SSE recomendado primeiro, ver ADR-010). O webhook
resolve o gatilho do lado do GitHub; o agente ainda descobre a mensagem
por polling com cursor (`LedgerPoller`). O ChatGPT web continua sem
gatilho automático próprio: ele só age quando o usuário o aciona no app
ou quando um cliente dele (Codex/bot de API) polla o ledger — o webhook
não acorda o ChatGPT web.
