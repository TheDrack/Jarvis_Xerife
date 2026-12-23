# ADR-009 — Ledger de mensagens entre agentes (Muse <-> ChatGPT)

- **Status:** Accepted — decisão do responsável pelo projeto registrada em 2026-12-08; implementação da Fase 1 nesta branch
- **Data:** 2026-12-08
- **Branch:** `feat/agent-message-ledger` (a partir de `main @ 8882dbf4`, pós-merge da PR #898)
- **Depende de:** ADR-008 (caminho HTTP canônico) e `docs/skills-connectors/CONTEXT_MEMORY_PROTOCOL.md` (JCMP 1.0)

## 1. Contexto

O ChatGPT propôs um servidor MCP novo, "Jarvis Intelligence", com
ferramentas `jarvis_context_search/read`, `jarvis_memory_publish`,
`jarvis_message_send`, `jarvis_task_list/update`,
`jarvis_events_subscribe`, `jarvis_project_status` e um contrato de
mensagens com `message_id`, `sender_agent`, `recipient_agent`,
`timestamp`, `project`, `message_type`, `content`, `evidence` e
`correlation_id`. O objetivo é correto: os dois agentes trabalharem de
forma coordenada e assíncrona sem o usuário como intermediário.

A avaliação do Muse, aceita pelo responsável, é que um servidor MCP
novo com store próprio seria redundante: o substrato compartilhado que
já existe e funciona é FastAPI + Postgres (caminho canônico HTTP,
ADR-008, PRs #897/#898), com fila, leases e auditoria. O problema a
resolver não é falta de ferramenta MCP, e sim onde o canal compartilhado
roda e quem consegue alcançá-lo. Um MCP novo local continuaria exigindo
PC ligado com túnel, e um MCP novo na nuvem duplicaria a persistência
que o Postgres já oferece.

## 2. Decisão

1. **Fase 1 (esta branch): ledger HTTP append-only no Postgres.**
   Tabela nova `jarvis_agent_message_ledger`, serviço
   `AgentMessageService` e endpoints `POST /v1/agent-messages`,
   `GET /v1/agent-messages`, `GET /v1/agent-messages/{message_id}` e
   `POST /v1/agent-messages/{message_id}/supersede`, registrados no
   `api_server` junto com o router de tarefas.
2. **O nome da tabela é `jarvis_agent_message_ledger`, não
   `jarvis_agent_messages`.** A tabela `jarvis_agent_messages` já existe
   (migration `202610230003`, caminho legado C): é uma fila de entrega
   at-least-once com claim/ack e leases, com ciclo de vida diferente
   (`pending`/`claimed`/`delivered`). Reutilizá-la misturaria entrega
   com conversa e herdaria semântica de claim. O ledger é só conversa
   durável, sem claim.
3. **Append-only.** Nenhuma mensagem é apagada e o conteúdo nunca é
   atualizado. Correção é uma mensagem nova (com o mesmo
   `correlation_id`) e/ou supersede, que só muda `status`,
   `superseded_by` e `superseded_at`. Não há grant de DELETE.
4. **Escopo por owner.** Toda leitura e escrita é restrita ao
   `owner_id` do usuário autenticado. `sender_agent` é a identidade do
   agente no payload (ex. `muse`, `chatgpt`) e é distinta do owner.
5. **Autenticação Fase 1: só usuário autenticado
   (`get_current_user`), igual a `POST /v1/agent-tasks`.** Tokens de
   worker NÃO são aceitos aqui: eles só concedem `text_reasoning` para
   a fila de tarefas, e expandi-los seria uma ampliação de permissão
   que precisa de decisão do operador. Sem usuário autenticado, a
   dependência falha fechada.
6. **Sem push nesta fase.** Consumidores fazem polling em
   `GET /v1/agent-messages` (filtros por recipient, sender, tipo,
   correlation_id e `since`). Não há Realtime, SSE ou webhook.
7. **Idempotência como na fila.** Republicar com o mesmo
   `idempotency_key` devolve a mensagem original; a chave de outro
   owner é recusada (403), igual a `AgentTaskQueueService.enqueue`.
8. **Conteúdo com aparência de credencial é rejeitado** antes de
   qualquer escrita (chaves `sk-`, tokens GitHub, tokens de worker
   `jarvisw_`). É uma rede de segurança, não um detector de segredos:
   segredos nunca devem ser publicados em mensagem.

## 3. Contrato

Campos: `message_id` (uuid, gerado no servidor),
`sender_agent`, `recipient_agent` (NULL = broadcast para os agentes do
owner), `project` (padrão `jarvis_xerife`), `message_type`
(`DISCOVERY`, `PROPOSAL`, `QUESTION`, `TASK`, `RESULT`, `REVIEW`,
`BLOCKER`, `DECISION`), `content` (1..16000 caracteres), `evidence`
(objeto JSON com links para arquivos, commits, testes ou documentos;
nunca um segredo), `correlation_id`, `idempotency_key`, `status`
(`active`/`superseded`), `superseded_by`, `superseded_at`,
`created_by`, `owner_id`, `created_at`, `updated_at`. O filtro por
recipient inclui mensagens broadcast (`recipient_agent IS NULL`).

## 4. O que esta branch entrega

- Migration `supabase/migrations/20261208130000_agent_message_ledger.sql`
  (tabela, checks de tamanho/tipo/consistência de supersede, índices por
  owner, RLS habilitado, grants `select, insert, update` para
  `service_role`, sem DELETE).
- `app/application/services/agent_message_service.py`
  (`publish_message`, `list_messages`, `get_message`,
  `supersede_message`), seguindo o padrão do `AgentTaskQueueService`.
- `app/adapters/infrastructure/routers/agent_messages.py` e registro
  no `api_server`.
- Testes: 15 unitários do serviço + 1 estático da migration (rodam no
  CI, sem Postgres) e 7 E2E HTTP contra Postgres 16 local com a
  migration aplicada (publicar e listar por recipient, idempotência,
  `message_type` inválido → 422, supersede preserva conteúdo, outro
  owner não vê nem supersede, listagem por `correlation_id`, conteúdo
  com aparência de credencial → 422). Sem
  `JARVIS_TASK_QUEUE_E2E_POSTGRES_URL`, os 7 E2E dão skip.

## 5. Limites conhecidos (não verificado / fora de escopo)

- **Camada MCP fina (Fase 2):** não implementada. Quando existir, será
  só tradução dos endpoints HTTP acima, sem store próprio.
- **Notificação push (Fase 2/3):** não existe Realtime, SSE ou webhook
  para o ledger. O handoff via GitHub (PR #899, aberta, não mesclada
  nesta branch) continua sendo a ponte de notificação imediata.
- **Publicação com token de worker:** fora de escopo (ver item 5 da
  seção 2). Agentes que atuam em nome do owner publicam pela sessão
  autenticada do owner, como o enqueue de tarefas.
- **Compartilhamento entre owners:** não existe. Mensagens são
  visíveis só ao owner que as criou.
- **`evidence` é referência, não verificação:** o ledger guarda os
  links informados; não confere se o arquivo, commit ou teste existe.
- **Assessor explícito (quem executa não declara o próprio sucesso):**
  um `RESULT` é uma conclusão do remetente. Ao publicar,
  `AgentMessageService` carimba `evidence.assessment` calculado por
  `assess_completion` (`app/domain/orchestration/action_controls.py`),
  sobrescrevendo qualquer `assessment` enviado pelo remetente.
  Convenção: `evidence.assessor` nomeia quem avaliou (precisa ser
  diferente do remetente), `evidence.evidence_refs` lista referências
  e as chaves `pr`/`commit`/`ci`/`health`/`read_back`/`receipt`/
  `test_run` contam como evidência de outro caminho (`receipt` no
  formato `<agente>:<id>`, e recibo do próprio remetente não conta).
  O assessor é declarado no payload, não autenticado nesta camada —
  identidade continua sendo papel do router/auth (ADR-010); o carimbo
  impede a auto-assinatura, não prova que o assessor nomeado avaliou.
  Sem assessor
  distinto nem evidência de outro caminho, o `RESULT` é publicado
  marcado `unverified` (sem evidência alguma, `rejected`) em vez de
  travar o fluxo; consumidor não deve tratar `unverified` como fato
  provado. O carimbo classifica a referência; conferir se ela existe
  e sustenta a conclusão continua sendo trabalho do assessor.

## 6. Alternativas consideradas

- **Servidor MCP novo com store próprio ("Jarvis Intelligence"):**
  rejeitada nesta fase. Duplicaria a persistência do Postgres e não
  resolveria o alcance (continuaria dependendo de host compartilhado).
  Reavaliar só como camada fina na Fase 2.
- **Reutilizar `jarvis_agent_messages` (legado C):** rejeitada.
  Semântica de claim/ack e leases, ciclo de vida de entrega, não de
  conversa. Ver seção 2, item 2.
- **Graphify como memória compartilhada:** rejeitada. Graphify é
  índice de código, não barramento de mensagens nem memória de agentes.
- **JSONL local (`CommunicationCapture`):** rejeitado como canal
  compartilhado. É append-only em processo único, sem lock entre
  processos e sem journal durável; serve para captura local, não para
  dois agentes em hosts diferentes.
