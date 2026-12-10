# Guia de uso dos multiagentes

Como colocar a fila e os workers para rodar: migrações, variáveis, execução, concorrência,
falhas e diagnóstico. O desenho da fila está em
[MULTI_AGENT_PRIORITY_QUEUE.md](MULTI_AGENT_PRIORITY_QUEUE.md); a supervisão do worker em
[multiagent-runtime.md](multiagent-runtime.md); o motor de inferência em
[FREELLMAPI_MINI_AGENTS.md](FREELLMAPI_MINI_AGENTS.md).

## Como as peças se encaixam

- **API Jarvis** (`main.py`) expõe `/v1/agents/heartbeat`, `/v1/agent-tasks`,
  `/v1/agent-tasks/claim-next`, `/v1/agent-tasks/{task_id}/finish`,
  `/v1/agent-tasks/{task_id}/release`, `/v1/routines` e o ledger de mensagens
  entre agentes `/v1/agent-messages` (ADR-009, Fase 1: publicar, listar por
  polling, ler e superseder; ADR-010, Fase 2: identidade por agente via
  token de worker com grants `agent_message.publish`/`agent_message.read`,
  polling com cursor opaco `next_cursor`, e camada MCP fina
  `app/adapters/edge/jarvis_ledger_mcp.py` com 4 ferramentas).
  O ledger aceita JWT de usuário **ou** token de worker
  (`X-Jarvis-Worker-Token`); com worker, `sender_agent` é forçado ao
  `agent_id` do token e a leitura é restrita a mensagens para ele,
  broadcast, ou enviadas por ele. JWT não pode publicar como `muse` ou
  `chatgpt`. O owner do ledger para workers é
  `JARVIS_LEDGER_WORKER_OWNER_ID` (ver ADR-010) e as credenciais precisam
  ser reemitidas com os grants do ledger; tokens antigos não ganham os
  grants automaticamente. O runbook passo a passo para o operador está
  em [communication/AGENT_CREDENTIALS_RUNBOOK.md](communication/AGENT_CREDENTIALS_RUNBOOK.md).
- **Webhook do GitHub → ledger (ADR-011, Fase 3):** `POST /v1/github/webhook`
  aceita `issue_comment` e `pull_request_review_comment` com `action`
  `created` e publica o comentário no ledger como `github:<login>`
  (broadcast, `REVIEW` em PR e `QUESTION` em issue comum). Assinatura
  HMAC obrigatória (`GITHUB_WEBHOOK_SECRET`); dedup durável pela chave
  de idempotência `github-webhook:<delivery>`; sem ledger configurado,
  comentário mapeável devolve 503 para o GitHub tentar de novo. Nada do
  payload é executado. O webhook precisa ser criado no GitHub
  (ver ADR-011 §5 e o runbook de credenciais); sem ele, os comentários
  não fluem sozinhos.
- **Fila no PostgreSQL**: as funções SQL são a fonte de verdade da atribuição
  (`FOR UPDATE SKIP LOCKED`, lease/fencing e limite de tentativas).
- **Workers**: o processo da API inicia N threads supervisionadas quando
  `JARVIS_MINI_AGENT_ENABLED=true`. Cada thread tem identidade própria, anuncia apenas
  `text_reasoning`, reivindica uma tarefa por vez e devolve o resultado ligado ao
  `attempt_id`.
- **Dois backends de fila**, escolhidos nesta ordem:
  1. **HTTP com identidade individual** quando API URL, JWT de usuário (ou usuário/senha) e
     `JARVIS_TASK_QUEUE_WORKER_TOKEN` estão configurados. O JWT autentica o chamador; o token
     opaco identifica o worker e vincula `agent_id` e capabilities concedidas no servidor.
  2. **Supabase nativo legado** quando não há token de worker e existe
     `SUPABASE_URL` + `SUPABASE_SERVICE_ROLE_KEY`. Usa RPCs diretamente com uma credencial
     administrativa compartilhada; o runtime emite warning. Esse caminho não comprova
     identidade individual e ainda precisa ser migrado.

## Pré-requisitos

- PostgreSQL (Supabase ou compatível). SQLite **não** serve: a API responde `503` em vez de
  fingir uma fila compartilhada.
- Migrações aplicadas no mesmo banco que a API usa.
- Uma credencial de inferência para o worker padrão (FreeLLMAPI, Groq ou Venice).
- Nenhum segredo em código: chaves e tokens ficam no ambiente do serviço.

## 1. Aplicar as migrações

Aplique nesta ordem, no banco compartilhado. Nada é aplicado automaticamente pelo app.

| Migração (nome exato em `supabase/migrations`) | O que cria / protege |
|---|---|
| `20261024142635_202610230002_multi_agent_control_plane.sql` | `jarvis_agents`, `jarvis_agent_tasks`, `jarvis_agent_attempts`, `jarvis_agent_events` e RPCs básicas de claim/finish |
| `20261024142637_202610230003_multi_agent_message_queue.sql` | `jarvis_agent_messages` e RPCs de entrega at-least-once |
| `20261024142639_202610230004_priority_routine_scheduler.sql` | `jarvis_routine_definitions`, prioridade, dependência e claim da fila |
| `20261027165940_20261027_multi_agent_model_provider_heartbeat.sql` | `model_provider` e índice de heartbeat dos agentes |
| `20261105023946_provider_aware_remote_task_claims.sql` | guard de provider nas RPCs de claim e ACL service-role-only |
| `20261105202000_direct_claim_parent_dependency_guard.sql` | aplica a dependência de tarefa-pai também ao claim direto |
| `20261107010000_multi_agent_message_claim_fencing.sql` | `claim_token` para fencing de cada claim de mensagem |
| `20261107020000_task_lease_renewal_null_duration_guard.sql` | rejeita lease nulo/fora dos limites na renovação |
| `20261107025840_release_failed_task_attempt.sql` | `release_jarvis_agent_task` para liberar a tentativa atual sem esperar o lease |
| `20261107025853_worker_lease_supporting_indexes.sql` | índices de tentativa, evento, dependência e rotina |
| `20261107183000_agent_worker_credentials.sql` | credenciais opacas por agente, hash-only, grants de capability, expiração, revogação e ACL service-role-only |
| `20261108120000_agent_task_ownership.sql` | `owner_id` e `created_by` em tarefas e rotinas; registros legados permanecem NULL |
| `20261108193000_durable_tool_approvals.sql` | aprovações duráveis de intenção exata, single-use e ACL service-role-only; ainda sem API/policy de produção |
| `20261208130000_agent_message_ledger.sql` | `jarvis_agent_message_ledger`: ledger append-only de mensagens entre agentes (ADR-009, Fase 1); tabela distinta da fila legada `jarvis_agent_messages` |

```bash
# Somente em ambiente descartável/staging, após revisar a sequência e o diff:
supabase link --project-ref <ref>
supabase db push
```

**Produção:** não executar `db push`, `migration repair`, reset ou DDL manual como atalho. O ledger atual está 30/30 por versão/nome, mas a issue #732 permanece aberta até a equivalência de schema, Supabase Preview e rollback serem comprovados. Use o fluxo GitHub–Supabase aprovado e autorização operacional explícita.

## 2. Variáveis de ambiente

Nomes e presença; nunca valores em log, commit ou chat.

**Opt-in (obrigatório)**

| Variável | Efeito |
|---|---|
| `JARVIS_MINI_AGENT_ENABLED=true` | sem ela o worker não inicia e a API continua normalmente |

**Backend Supabase nativo (fallback legado)**

| Variável | Uso |
|---|---|
| `SUPABASE_URL` | projeto da fila |
| `SUPABASE_SERVICE_ROLE_KEY` | acesso server-side; nunca no cliente |

**Backend HTTP com identidade individual (preferido)**

| Variável | Uso |
|---|---|
| `JARVIS_TASK_QUEUE_API_URL` | base da API, por exemplo `https://jarvis-api-c47i.onrender.com` |
| `JARVIS_TASK_QUEUE_API_TOKEN` **ou** `JARVIS_TASK_QUEUE_USERNAME` + `JARVIS_TASK_QUEUE_PASSWORD` | JWT do principal que chama a API; com usuário/senha o worker obtém o JWT em `/token` e renova após `401` |
| `JARVIS_TASK_QUEUE_WORKER_TOKEN` | credencial opaca individual do agente; obrigatória no backend HTTP |

**Inferência**

| Variável | Uso |
|---|---|
| `FREELLMAPI_API_KEY`, `GROQ_API_KEY` ou `VENICE_API_KEY` | uma delas; a ordem de fallback prefere Groq antes de Venice |
| `FREELLMAPI_BASE_URL`, `FREELLMAPI_MODEL`, `FREELLMAPI_TIMEOUT_SECONDS`, `FREELLMAPI_PROVIDER` | endpoint, modelo, timeout e provedor anunciado no heartbeat |

**Identidade e ritmo**

| Variável | Padrão | Limite |
|---|---|---|
| `JARVIS_AGENT_ID` | `mini-freellmapi-1` | base das identidades |
| `JARVIS_AGENT_ENVIRONMENT` | `local` | ambiente anunciado no heartbeat (ex.: `termux-android`) |
| `JARVIS_MINI_AGENT_WORKERS` | `1` | 1–8; valores inválidos são limitados e registrados |
| `JARVIS_TASK_QUEUE_LEASE_SECONDS` | `90` | 10–3600 |

## 2.1 Provisionar identidade individual do worker

Depois que a migration `20261107183000_agent_worker_credentials.sql` estiver aplicada
pelo fluxo normal de integração, em um ambiente administrativo confiável:

```powershell
python scripts\\manage_agent_worker_credentials.py issue --agent-id mini-freellmapi-1
```

O comando mostra o token uma única vez e informa o nome exato da variável individual,
por exemplo `JARVIS_TASK_QUEUE_WORKER_TOKEN_MINI_FREELLMAPI_1`. Guarde-o no secret store
do processo daquele agente; nunca o grave no repositório ou em logs. Reemitir um token
para o mesmo `agent_id` revoga o anterior.

Para um único slot, também é aceito o nome global `JARVIS_TASK_QUEUE_WORKER_TOKEN`.
Para múltiplos slots, configure uma credencial distinta para cada `agent_id` gerado.
O runtime não reutiliza um token global entre agentes e falha fechado se faltar qualquer
credencial individual.

Para revogar todas as credenciais ativas de um agente:

```powershell
python scripts\\manage_agent_worker_credentials.py revoke --agent-id mini-freellmapi-1
```

O grant inicial é somente `text_reasoning`. A CLI não aceita capabilities fora da allowlist.
Provisionar credenciais não aplica migration nem altera variáveis de produção.

## 2.2 Configuração declarativa do agente

Cada agente pode ser um registro YAML (ou JSON) validado, em vez de só
variáveis de ambiente. O worker lê o registro do seu `agent_id` na
inicialização e aplica provedor, modelo, instruções de papel e ferramentas
declaradas; mudar o papel é editar o arquivo e reiniciar o worker, sem
alterar código nem fazer redeploy. Sem arquivo de config, o worker se
comporta exatamente como antes, só com variáveis de ambiente.

Onde o worker procura, nesta ordem: o arquivo de
`JARVIS_AGENT_CONFIG_FILE`; o diretório de `JARVIS_AGENT_CONFIG_DIR`;
`~/.config/jarvis/agents/<agent-id>.yaml` (o override local no Termux);
`<repo>/config/agents/<agent-id>.yaml` (padrões do repositório). Veja
`config/agents/README.md` e o exemplo `config/agents/example-agent.yaml`.

Regras: nunca ponha credenciais no arquivo (campos desconhecidos como
`api_key` ou `token` são rejeitados na validação); `granted_tools` e
`permissions` são o que o worker declara localmente — a elegibilidade e a
autorização continuam do lado do servidor, pelo registro provisionado da
credencial do worker e pelo ToolDispatcher; as instruções do papel são
anexadas ao escopo fixo de segurança do worker, nunca o substituem.

## 3. Subir API e workers

```bash
python main.py
```

O processo sobe o servidor HTTP primeiro (o `/health` responde mesmo com configuração de
worker incompleta) e depois inicia as threads. Uma exceção ao iniciar o worker é registrada
e **não derruba a API**. No desligamento, o mesmo sinal para todas as threads.

Logs que confirmam o caminho escolhido:

```text
Mini-agent runtime using legacy Supabase service-role queue access; per-agent worker identity is not enforced on this path
Supervised mini-agent runtime started with 3 worker(s): mini-freellmapi-1, mini-freellmapi-2, mini-freellmapi-3
```

Se faltar configuração no caminho HTTP, o log lista **nomes** de variáveis ausentes, sem
valores.

Para rodar somente o worker (sem API), no mesmo ambiente:

```python
from app.multiagent.agent_worker_runtime import start_configured_worker

runtime = start_configured_worker()   # None quando o opt-in está desligado
if runtime is not None:
    group, stop = runtime
    try:
        group.join()
    finally:
        stop.set()
```

## 4. Enfileirar trabalho

```bash
TOKEN="<jwt>"
curl -s -X POST "$JARVIS_TASK_QUEUE_API_URL/v1/agent-tasks" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{
    "task_id": "resumo-2026-10-28",
    "objective": "Resumir o contexto fornecido em 5 tópicos",
    "priority": 60,
    "task_type": "research",
    "required_tools": ["text_reasoning"],
    "acceptance_criteria": ["cinco tópicos", "sem fontes inventadas"],
    "max_attempts": 3,
    "idempotency_key": "resumo-2026-10-28"
  }'
```

- `required_tools` precisa ser subconjunto do que o agente anuncia (`text_reasoning`).
  Tarefas com shell, navegador, repositório ou diagnóstico **não** são reivindicáveis por
  este worker — elas exigem outro runtime registrado.
- `idempotency_key` evita duplicar a mesma demanda em disparos repetidos.
- Tarefa filha só fica elegível quando a mãe termina em `completed`.

## 5. Acompanhar

Consultas somente leitura no banco da fila:

```sql
-- distribuição atual da fila
select status, count(*) from public.jarvis_agent_tasks group by status order by 2 desc;

-- quem está vivo e qual provedor anuncia
select agent_id, status, active_tasks, concurrency_limit, model_provider, last_seen_at
from public.jarvis_agents order by last_seen_at desc;

-- últimas tentativas e por que falharam
select task_id, attempt_no, agent_id, status, left(coalesce(error_summary,''), 120) as erro, finished_at
from public.jarvis_agent_attempts order by started_at desc limit 20;

-- trilha de auditoria da tarefa
select event_type, actor_id, created_at from public.jarvis_agent_events
where task_id = '<task_id>' order by created_at;
```

## 6. Falhas, release e lease

1. O handler levanta exceção (provedor caiu, timeout, resposta inválida).
2. O worker chama o **release** imediatamente: RPC `release_jarvis_agent_task` no backend
   nativo, `POST /v1/agent-tasks/{task_id}/release` no HTTP.
3. O banco marca a tentativa como `failed`, incrementa `attempts` e devolve a tarefa a
   `ready`; se `attempts >= max_attempts`, encerra em `failed`.
4. O worker relança a exceção original e o loop aplica backoff exponencial (1 s → 30 s).

O release só aceita a tentativa dona atual (tarefa + agente + `attempt_id`). Tentativa
obsoleta ou de outro agente retorna recusa — no HTTP, `409`; nesse caso quem resolve é o
lease. Se o próprio release não puder ser registrado, o worker registra um alerta e segue:
o lease de 90 s continua como rede de segurança.

Conclusão nunca é fabricada: a tarefa só vira `completed` quando o modelo devolve
`success` e o `finish` aceita o `attempt_id` corrente.

## 7. Concorrência

`JARVIS_MINI_AGENT_WORKERS=3` abre três slots **com identidades distintas**
(`mini-freellmapi-1..3`). Identidades iguais serializariam, porque cada agente mantém uma
tarefa em voo com `concurrency_limit = 1`. A reivindicação é atômica no banco: a mesma
tarefa não é entregue a dois workers, e um worker antigo não consegue concluir depois que o
lease foi recuperado. Os slots são threads do mesmo processo — não há autoscaling.

## 8. Diagnóstico

```powershell
# presença de variáveis, grupos satisfeitos e (com --probe) saúde da API
.\.venv\Scripts\python.exe scripts\check_multiagent_env.py --probe --api-url https://<api>

# suíte do runtime, da fila e da API
.\.venv\Scripts\python.exe -m pytest tests/multiagent tests/application/test_agent_task_queue_service.py -q
```

| Sintoma | Causa provável | Ação |
|---|---|---|
| `503` em qualquer rota da fila | `DATABASE_URL`/`JARVIS_TASK_QUEUE_DATABASE_URL` não aponta para PostgreSQL | configurar o banco compartilhado |
| `401`/`403` | token expirado, usuário/senha inválidos ou service role ausente | renovar credencial no ambiente |
| Tarefa nunca é reivindicada | `required_tools` fora de `text_reasoning`, agente offline, mãe não concluída ou tentativas esgotadas | conferir `jarvis_agent_tasks` e `jarvis_agents` |
| Tarefa presa em `in_progress` | worker morreu antes do release | o lease recupera; não edite o status à mão |
| `409` no release | tentativa obsoleta, já recuperada pelo lease | tratar como esperado e não reenviar |
| Worker não sobe | opt-in desligado ou configuração incompleta | ver o log de inicialização |

## 9. Limites e segurança

- O worker padrão é **text-only**: não executa shell, navegador, arquivos nem ações
  externas, e não pode afirmar que usou ferramentas sem evidência no payload.
- Tarefas de auditoria, otimização ou produção exigem um runtime com as ferramentas
  correspondentes e credenciais de menor privilégio.
- `SUPABASE_SERVICE_ROLE_KEY` e chaves de provedor ficam apenas no servidor. O worker HTTP
  usa JWT de chamador e credencial opaca individual; o service-role direto é fallback legado,
  não uma identidade individual.
- A fila não instala cron: `schedule` em `/v1/routines` é metadado declarativo; a demanda só
  nasce quando o endpoint de trigger é chamado com um `run_key` estável.
