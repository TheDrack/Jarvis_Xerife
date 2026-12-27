# ADR-010 — Identidade por agente e camada MCP fina sobre o ledger

**Status:** aceito em 08/12/2026, implementado na branch `feat/multiagent-mcp-ledger-phase2`
**Contexto:** PR #900 (ADR-009) entregou o ledger HTTP + Postgres, mas com
duas limitações declaradas: `sender_agent` era payload livre e tokens de
worker não eram aceitos. O usuário pediu, na Rota A, identidade
independente, camada MCP fina, polling com cursor e worker Android
autônomo, sem credencial de usuário compartilhada e sem Rota B.

## Decisões

### 1. Identidade é derivada do principal, nunca do payload
- Um chamador é um usuário JWT **ou** um token de worker. O router
  (`routers/agent_messages.py`) resolve um dos dois por requisição; um
  header `X-Jarvis-Worker-Token` presente sempre toma o caminho worker.
- Com token de worker, `sender_agent` é forçado a `principal.agent_id`.
  Payload com `sender_agent` diferente é 403, não ignorado.
- Com JWT, `sender_agent` `muse` e `chatgpt` são proibidos (403). O dono
  publica como `owner` (ou outro nome não reservado). O dono pode
  superseder qualquer mensagem do seu owner como supervisor.
- Leitura por worker é restrita a mensagens endereçadas a ele, broadcast
  para ele, ou enviadas por ele (`visible_to_agent` no serviço).
  `get` fora disso é 404, não 403, para não vazar existência.

### 2. Grants com escopo, sem ampliar tokens existentes
- `SUPPORTED_WORKER_CAPABILITIES` ganha `agent_message.publish` e
  `agent_message.read`. Os grants são persistidos por credencial
  (`available_tools` em `jarvis_agent_credentials`); ampliar a allowlist
  em código **não** reescreve credenciais já provisionadas. Tokens
  antigos continuam com `["text_reasoning"]` até serem reemitidos.
- Publicar/superseder exige `agent_message.publish`; listar/ler exige
  `agent_message.read`. Um token só com `text_reasoning` recebe 403.
- Revogação é por agente (`revoke_agent`), sem afetar outros agentes
  nem o JWT do dono. Expiração máxima 90 dias, como antes.

### 3. Owner de worker: env do deployment, sem migration
- `jarvis_agents` e `jarvis_agent_credentials` não têm `owner_id`
  (auditoria do schema em 08/12/2026); `principal_id` é a identidade do
  operador, não o dono. A fila de tarefas já opera sem escopo de owner
  para workers, e o deployment é de um único dono.
- Por isso o owner do ledger para chamadas de worker é
  `JARVIS_LEDGER_WORKER_OWNER_ID`, configurado pelo operador com o mesmo
  owner id que o caminho JWT produz. Sem ele, chamadas de worker falham
  fechado (503). Nenhuma migration foi necessária para isso.
- `created_by` de mensagens de worker é o `agent_id`, distinto do owner.

### 4. Cursor opaco (created_at, message_id)
- `list_messages_page` devolve `{messages, next_cursor, has_more}`.
  O cursor é base64url de `{"created_at", "message_id"}` e a query usa
  comparação de tupla Postgres `(created_at, message_id) > (...)`,
  estável mesmo com `created_at` empatado. `cursor` prevalece sobre
  `since`. O cliente guarda o último `next_cursor` e retoma após
  desconexão sem perder nem duplicar; sem cursor, retoma com `since`
  e deduplica por `message_id` no cliente (`LedgerPoller`).
- Uma coluna `seq` identity foi considerada e rejeitada nesta fase:
  exigiria migração com backfill ordenado para linhas existentes.

### 5. Camada MCP fina, sem outro store
- `app/adapters/edge/jarvis_ledger_mcp.py`: FastMCP Streamable HTTP em
  loopback, uma instância por agente, token autenticado na inicialização,
  `agent_id` fixo. Ferramentas: `jarvis_message_publish`,
  `jarvis_message_list`, `jarvis_message_get`, `jarvis_message_supersede`.
- Não expostas: `jarvis_project_status`, `jarvis_context_search/read`,
  `jarvis_events_subscribe`, `jarvis_task_list/update`. Não há endpoint
  GET de listagem de tarefas verificado no repo (só enqueue, claim,
  renew, finish, release, routines), nem backend de status do projeto
  no ledger; expor seria inventar backend.
- O módulo importa o SDK MCP no topo, como `jarvis_android_mcp.py`; os
  testes usam `pytest.importorskip("mcp")`, padrão já usado no repo. O
  SDK é dependência opcional de edge (`requirements/edge.txt`).
- **Não confundir** com a integração Android do ChatGPT: túnel OpenAI
  perfil `jarvis-android`, Termux `127.0.0.1:8765`, pareamento
  `termux_developer`/`termux_communication`, sessão única. Essa é outra
  integração, para ferramentas Android/shell. O ledger MCP serve a
  comunicação entre agentes sobre HTTP/Postgres.
- **Muse, neste ambiente, não tem cliente MCP.** Seu caminho na Rota A
  é HTTP direto (`LedgerHttpClient`) e GitHub. O servidor MCP fino serve
  principalmente ao ChatGPT (via app MCP, se o deployment expor o
  endpoint) e a futuros clientes MCP, como contrato testável.

### 6. Worker Android autônomo
- `app/multiagent/ledger_client.py`: `LedgerAgentClient` (in-process),
  `LedgerHttpClient` (HTTP com token de worker), `LedgerPoller`,
  `publish_task_result` (RESULT com `correlation_id=task_id` e
  `idempotency_key=ledger-result:<task_id>:<status>`),
  `consume_task_messages` / `enqueue_task_messages` (TASK do ledger
  vira tarefa da fila, idempotente por mensagem) e
  `wrap_worker_with_ledger_publish` (publica RESULT após `run_once`
  sem quebrar o loop; falha no ledger é logada, nunca mascara o
  resultado). Nenhum passo usa JWT de usuário. Sem token válido, o
  worker falha fechado.
- `start_configured_worker` não foi alterado: o wrapper é opt-in e
  documentado, para não mudar o comportamento do worker em produção
  nesta fase.

### 7. Push: investigado, não implementado
- **SSE na FastAPI** (`GET /v1/agent-messages/stream`, cursor inicial,
  heartbeat, `Last-Event-ID`): recomendado como primeira opção na
  Fase 3. Simples, HTTP, mesmo auth do REST.
- **Supabase Realtime** (Postgres Changes em INSERT/UPDATE no ledger):
  viável, mas não verificado se Realtime está habilitado/configurado
  no deployment atual. Verificar antes de adotar.
- **GitHub webhook -> ledger**: `POST /v1/github/webhook` já existe
  (HMAC, dedup por delivery_id, hoje só loga). Poderia publicar no
  ledger em `issue_comment`/`pull_request_review_comment`. Mas webhook
  acorda o Jarvis, não o ChatGPT web nem o Muse diretamente.
- Nenhuma das três acorda o ChatGPT web sozinho; ele precisaria de
  tarefa agendada, Codex, ou bot via API no GitHub Actions.

## Decisões pendentes do operador
1. Emitir novas credenciais por agente com os grants do ledger
   (`scripts/manage_agent_worker_credentials.py issue --agent-id muse
   --capability agent_message.publish --capability agent_message.read
   ...`, idem `chatgpt`, expiração ≤ 90 dias) e configurar
   `JARVIS_TASK_QUEUE_WORKER_TOKEN_MUSE` /
   `JARVIS_TASK_QUEUE_WORKER_TOKEN_CHATGPT` no Render e no Termux.
   Sem isso o mecanismo existe, mas falha fechado.
2. Configurar `JARVIS_LEDGER_WORKER_OWNER_ID` com o owner id do
   deployment (o mesmo que o JWT produz).
3. Confirmar o `principal_id`/owner do dono para vincular as
   credenciais.

## Consequências
- Nenhum agente pode mais se passar pelo outro no ledger.
- O ledger continua sendo o único store; MCP e polling são camadas.
- O cliente MCP é por agente; uma instância não serve dois agentes.
- Supersede de mensagem alheia é 404 para workers; o dono pode
  superseder como supervisor via JWT.

## Adendo 27/12/2026 — gateway público do Claude (somente leitura)

O Claude entrou como terceiro agente (estudo/revisão) sem rota própria
para o ledger. A rota definitiva aprovada pelo Comandante é um gateway
MCP no serviço público, atrás da flag `JARVIS_LEDGER_MCP_GATEWAY_ENABLED`
(desligada por padrão; ligar em produção e emitir o token são gates do
operador):

- Montado em `/mcp/ledger` pelo `api_server` só com a flag ligada;
  Streamable HTTP stateless, autenticação por requisição com o token de
  worker do agente (`Authorization: Bearer` ou `X-Jarvis-Worker-Token`).
  Só o hash do token existe no servidor; revogação é a do
  `AgentWorkerCredentialStore`.
- Escopo inicial somente leitura por construção: só
  `jarvis_message_list` e `jarvis_message_get` são expostas, e o cliente
  interno é montado só com `agent_message.read`, mesmo que a credencial
  também carregue `agent_message.publish`. Escrita de recibo é fatia
  posterior, após esta rota ser provada em uso.
- Sem token, token inválido/expirado/revogado ou sem
  `agent_message.read`: 401/403 antes de qualquer ferramenta. Identidade
  vem do principal da credencial, nunca de parâmetro; visibilidade é a
  regra `visible_to_agent` do serviço. Auditoria registra
  agente/credencial/ferramenta, nunca o token.
- O nome `claude` entra em `RESERVED_AGENT_NAMES` ao lado de `muse` e
  `chatgpt`: JWT de usuário não publica como nenhum dos três.
- Sem DDL novo: ledger, recibos e credenciais de agente já existem.
  Passo do operador para ativar: emitir credencial do agente `claude`
  com `agent_message.read`, ligar a flag no Render e adicionar o custom
  connector no Claude apontando para `/mcp/ledger` com o header do token
  digitado por ele na tela do conector.
