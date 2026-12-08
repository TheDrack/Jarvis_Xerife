# ADR-008 — Multiagente: caminho HTTP como canônico de produção

- **Status:** Accepted — decisão do responsável pelo projeto registrada em 2026-12-08; implementação incremental pendente
- **Data:** 2026-12-08
- **Branch:** `feat/multiagent-canonical-http` (a partir de `main @ 4aa7626d`)
- **Depende de:** ADR-006 (capability/host-policy boundaries) e docs/architecture/agent-worker-identity.md
- **Critério-alvo:** terminar o core multiagente (ver seção 5)

## 1. Contexto e estado comprovado

O Jarvis é pensado como um agente dentro de um ambiente de Sistema Operacional
próprio, multiplataforma (Termux/Android, Render/cloud, desktop e local). O
responsável declarou em 2026-12-08 que o caminho canônico não importa — o que
importa é funcionar — e que no momento trabalha só pelo celular, sem desktop.

A auditoria de 2026-12-08 (`main @ 4aa7626d`) encontrou três caminhos de worker
em paralelo, sem um canônico definido:

| Caminho | Código | Estado |
|---|---|---|
| **(A) HTTP** | `app/multiagent/priority_queue_mini_agent.py` + `app/multiagent/agent_worker_runtime.py` | Atual: heartbeat → `POST /v1/agent-tasks/claim-next` → execução → `finish`, com renovação de lease a 1/3 do lease e fail-closed em 401/403/404/409. Token por agente (`X-Jarvis-Worker-Token`). Iniciado por `main.py`/`serve.py` via `start_configured_worker()`, só se `JARVIS_MINI_AGENT_ENABLED=true`. |
| **(B) Supabase direto (legado)** | `app/multiagent/supabase_task_worker.py` | Usa `SUPABASE_SERVICE_ROLE_KEY`. A identidade por agente **não** é aplicada neste caminho (o próprio código admite). |
| **(C) Mensagens Supabase (legado)** | `scripts/run_multiagent_worker.py` + `app/multiagent/supabase_queue.py` + `app/multiagent/worker.py` | Script standalone, RPC `claim_jarvis_agent_message` com `claim_token`. Anunciava `available_tools=("text.analysis", "task.respond")`, vocabulário que nenhum grant aceita (ver seção 4). |

O sistema estava parado por mismatch de capacidades: em 2026-12-04 os workers
só anunciavam `text_reasoning`, mas as tarefas `ready` na fila exigiam
`repository_read`/`github_read`/`production_read`, sem nenhum agente elegível.
Não havia produtor automático de tarefas (só enqueue manual via
`POST /v1/agent-tasks` e rotinas disparadas manualmente) e não havia E2E HTTP
contra a API real — só E2E Supabase, que cobre o worker legado (B), não o HTTP.

## 2. Decisão

1. **O caminho HTTP (A) é o único canônico de produção.**
2. **Os caminhos (B) e (C) são legado documentado.** O código deles NÃO é
   apagado nesta decisão. Eles permanecem no repositório, sem novos
   consumidores, até que se confirme que nada em produção depende deles.
3. **`AgentLeader`/`CostBenefitScheduler` não são o despachante de produção
   hoje.** Eles não têm callers em `app/`/`scripts/` fora do próprio pacote;
   workers fazem pull via `claim-next`. Ou ganham um caller real no serviço
   de fila, ou permanecem como biblioteca. Não inventar despacho por líder
   sem ADR própria.
4. **Nenhum worker em produção usa service-role.** Service-role fica restrito
   a migrations/admin. O runtime do worker usa token por agente via HTTP.
   O fallback service-role em `agent_worker_runtime.start_configured_worker()`
   permanece como legado documentado até a migração completa (ver seção 6);
   novos deployments devem usar o caminho HTTP.

### 2.1 Por que HTTP

- Funciona igual em Termux/Android, Render/cloud, desktop e local: é só HTTP,
  sem SDK de banco nem credencial privilegiada no worker.
- Identidade por agente já existe e é aplicada server-side: o grant vem da
  credencial (`SUPPORTED_WORKER_CAPABILITIES`), não do que o worker anuncia
  no heartbeat (`routers/agent_tasks.py:295,305`).
- Lease/fencing já existem e são testáveis sem Postgres real no nível de
  router/worker (ver seção 5 e `tests/multiagent/test_http_e2e.py`).
- É o único caminho que `main.py` e `serve.py` já iniciam de forma supervisionada.

## 3. O que fica legado

| Item | Status após este ADR |
|---|---|
| `app/multiagent/supabase_task_worker.py` | Legado. Não criar novos consumidores. |
| `scripts/run_multiagent_worker.py` | Legado. Vocabulário corrigido para `text_reasoning` (seção 4) para não ficar órfão, mas o caminho continua legado. |
| `app/multiagent/supabase_queue.py`, `worker.py`, `supabase_store.py` | Legado de suporte ao caminho (C). Sem novos consumidores. |
| Fallback service-role em `agent_worker_runtime.py` | Legado, com warning em log. Remoção exige migração comprovada de todos os deployments. |

## 4. Vocabulário canônico de ferramentas

- **Canônico (worker tool): `text_reasoning`** — único valor aceito pela
  allowlist `SUPPORTED_WORKER_CAPABILITIES`
  (`app/adapters/infrastructure/agent_worker_credentials.py:20`). É o que
  `PriorityQueueMiniAgent` anuncia, o que o heartbeat server-side grava e o
  que `POST /v1/agent-inference/complete` exige.
- **Corrigido nesta branch:** `scripts/run_multiagent_worker.py:36` anunciava
  `("text.analysis", "task.respond")`. Nenhum outro arquivo do repo usava
  esses nomes e nenhuma tarefa em código os exigia, então o worker legado
  era inelegível para toda tarefa `text_reasoning` (o scheduler filtra por
  subconjunto e o `claim_next` SQL por contenção `@>`). Mudado para
  `("text_reasoning",)`.
- **Não unificar:** `chat` em `ModelProfile.capabilities`
  (`model_runtime_factory.py`) é capacidade de modelo, não ferramenta de
  worker; `repository_read`/`github_read`/`production_read` são valores já
  persistidos em tarefas `ready` — renomear no código não migra os dados e
  não cria executor; `CAP-[0-9]+` é catálogo legado de roadmap, não ferramenta
  executável. Nenhum worker deve anunciar ferramenta sem executor real.

## 5. Definição de "terminado" para o core multiagente

O core está terminado quando, em ambiente isolado reproduzível, sem
intervenção manual e sem service-role no runtime do worker:

1. Um produtor cria uma tarefa `text_reasoning` (ver
   `app/multiagent/text_reasoning_producer.py`).
2. Um worker elegível a reivindica via `claim-next` (heartbeat + grant).
3. O worker executa `text_reasoning` e finaliza (`finish` com `completed`).
4. O resultado é observável (tarefa `completed` com o resultado do handler).
5. Lease/fencing/identidade funcionam: lease expirado devolve a tarefa à
   fila com novo `attempt_id`; `finish` com attempt stale é rejeitado (409);
   worker sem grant não reivindica; worker não pode se passar por outro agente.
6. O teste E2E HTTP (`tests/multiagent/test_http_e2e.py`) cobre 1–5 no nível
   router + worker real, com fila em memória de mesma semântica (as RPCs SQL
   reais continuam cobertas só pelo E2E Supabase existente, que pula sem
   Supabase real — ver seção 7).
7. Há observabilidade mínima da fila (tarefas `ready` sem worker elegível
   por > 1h geram alerta). **Pendente:** não implementado nesta branch.

## 6. O que esta branch entrega

- Este ADR.
- Python travado em 3.12 (`.python-version`, `Dockerfile` já 3.12,
  `jarvis-pr-validation.yml` e `Dockerfile.evolution-sandbox` alinhados para
  3.12; demais workflows 3.11 — `auto_evolution_triggerV2`, `homeostase`,
  `hourly_curiosity_audit`, `repo_lifecycle` — ficam para alinhamento posterior,
  um por vez).
- Correção do estágio cloud do `Dockerfile`: copia `app/core/` inteiro e
  `app/utils/` (antes copiava só `config.py` + `__init__.py`, mas `serve.py`
  importa `app.core.nexus`, e `nexus.py` importa `nexus_registry`, que importa
  `app.utils.jrvs_codec` em top-level — o boot quebrava antes de qualquer
  outra coisa). Não verificado com `docker build` nesta branch (sem Docker
  no ambiente); validação por build fica pendente.
- `app/multiagent/text_reasoning_producer.py`: produtor mínimo, sem LLM e
  sem Supabase, que constrói `TaskSpec` com `required_tools=("text_reasoning",)`
  e enfileira via `AgentTaskQueueService.enqueue()` (com `idempotency_key`
  determinístico).
- `tests/multiagent/test_text_reasoning_producer.py`: testes do produtor.
- `tests/multiagent/test_http_e2e.py`: E2E HTTP com app FastAPI real
  (só o router de tarefas), `PriorityQueueMiniAgent` real via
  `httpx.WSGITransport` e fila em memória (`InMemoryAgentTaskQueueService`)
  com a mesma semântica de claim/lease/fencing. Ver seção 7 para os limites.
- Correção do vocabulário no worker legado (seção 4).

## 7. Limites conhecidos desta branch (não verificado)

- **E2E HTTP não testa as RPCs SQL reais** (`claim_next_jarvis_agent_task`,
  `recover_expired_jarvis_agent_tasks`, etc.). Elas só existem em Postgres
  com as migrations aplicadas. O fake em memória reimplementa a semântica
  documentada nas migrations; divergência entre fake e SQL só aparece no
  E2E Postgres, que ainda não existe para o caminho HTTP.
- **Autenticação worker real não testada:** o teste injeta
  `get_current_worker`; `AgentWorkerCredentialStore.authenticate` exige
  Postgres real.
- **LLM real não testado:** o E2E usa handler fake `text_reasoning`. O
  handler de produção (`FreeLLMAPIClient`) continua sem teste ponta a ponta.
- **Docker cloud não validado por build** (sem Docker no ambiente).
- **Observabilidade da fila (item 7 da seção 5) não implementada.**
- **Fallback service-role em `agent_worker_runtime.py` não removido** —
  apenas documentado como legado.
- **`report_final.json` (2,5 MB, suíte falhando de março/2026) não removido:**
  ação pendente de confirmação do dono.

## 9. Atualização — 2026-12-08 (branch `feat/multiagent-real-postgres-observability`)

- **E2E Postgres real concluído:** `tests/multiagent/test_http_e2e_postgres.py` — 6 testes contra
  PostgreSQL 16 local com as RPCs reais (ver `docs/STATUS.md`). O fake in-memory
  continua existindo para o E2E rápido, mas agora se sabe onde ele mente
  (status do agente e trilha de auditoria).
- **Observabilidade (item 7 da seção 5) implementada:** `queue_health()` em
  `AgentTaskQueueService` + log de leases recuperados em `claim_next()`.
- **Dockerfile cloud:** `app/multiagent/` agora é copiado (sem ele a API nem
  subia na imagem cloud); HEALTHCHECK alinhado com a porta padrão 10000.
- **Fallback service-role REMOVIDO em 2026-12-08:** o dono confirmou que os
  tokens por slot existem no dashboard do Render; o ramo `elif` em
  `agent_worker_runtime.start_configured_worker()` foi apagado e, sem token
  por agente, o runtime levanta `RuntimeError` explícito. O checker de
  ambiente também não reporta mais o modo legado como pronto. Nenhum valor
  de token foi usado ou registrado — só a confirmação de existência.
- **LLM real / auth worker real:** continua pendente de credencial legítima;
  o E2E usa handler fake.

## 8. Alternativas consideradas

- **Manter os três caminhos como iguais:** rejeitada. Sem canônico, "terminar"
  não tem critério de aceite e cada caminho anuncia identidade/capacidades
  diferentes.
- **Canônico = Supabase direto (B):** rejeitada. Exige service-role no
  worker, sem identidade por agente, e não funciona no modelo de SO próprio
  multiplataforma sem expor credencial privilegiada no dispositivo.
- **Canônico = script standalone (C):** rejeitada. É fila de mensagens, não
  de tarefas com prioridade/lease; não tem scheduler nem router HTTP.
- **Apagar B/C agora:** rejeitado. Sem prova de que nada em produção depende
  deles, a remoção seria destrutiva. Legado documentado primeiro; remoção
  depois, com evidência.
