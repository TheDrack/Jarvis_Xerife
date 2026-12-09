# Runbook do operador — credenciais dos agentes do ledger (Fase 2/3)

**Para quem:** o dono do deployment (Jesus), operando Render e Termux.
**O que resolve:** a pendência deixada pela PR #903 (Fase 2) e pela
Fase 3 (webhook GitHub → ledger, ADR-011). O código do ledger já
aceita token de worker, mas nenhuma credencial existente tem os grants
do ledger: tokens antigos só têm `text_reasoning` e recebem 403 no
ledger. Sem este runbook, o mecanismo existe, mas falha fechado.

**Regra de ouro:** nenhum token, chave ou segredo vai para chat, PR,
Issue, log ou arquivo no repo. O token aparece **uma vez** na saída do
script; copie direto para o cofre de segredos do Render/Termux.

## 1. O que emitir

Dois agentes, mesma lista de grants, expiração de 30 dias (padrão do
script; o máximo permitido é 90 dias):

| agent_id | grants | variável de segredo |
| --- | --- | --- |
| `muse` | `text_reasoning`, `agent_message.publish`, `agent_message.read` | `JARVIS_TASK_QUEUE_WORKER_TOKEN_MUSE` |
| `chatgpt` | `text_reasoning`, `agent_message.publish`, `agent_message.read` | `JARVIS_TASK_QUEUE_WORKER_TOKEN_CHATGPT` |

Sem `--capability` o script emite **só** `text_reasoning`: é o erro
mais fácil de cometer aqui. Passe as três capabilities sempre.

## 2. Onde rodar

Numa máquina com acesso de rede ao Postgres compartilhado do Jarvis
(o mesmo banco do `JARVIS_TASK_QUEUE_DATABASE_URL` do Render), com o
repo clonado e o venv do projeto. Exemplo no Termux ou no PC:

```bash
export JARVIS_TASK_QUEUE_DATABASE_URL='postgresql://<usuario>:<senha>@<host>:5432/<banco>'
python scripts/manage_agent_worker_credentials.py issue \
  --agent-id muse \
  --capability text_reasoning \
  --capability agent_message.publish \
  --capability agent_message.read \
  --expires-hours 720
```

Repita com `--agent-id chatgpt`. A saída mostra o token uma vez:

```text
Credential issued. Store this value in JARVIS_TASK_QUEUE_WORKER_TOKEN_MUSE:
jarvisw_...
This token is shown only once. Reissuing revokes the previous active token.
```

## 3. Atenção: reemitir revoga o token anterior

`issue` revoga **imediatamente** a credencial ativa anterior daquele
agente. Faça os dois agentes na mesma janela de manutenção:

1. Emita o token novo do `muse`, copie para
   `JARVIS_TASK_QUEUE_WORKER_TOKEN_MUSE` no Render e no Termux.
2. Emita o token novo do `chatgpt`, copie para
   `JARVIS_TASK_QUEUE_WORKER_TOKEN_CHATGPT` no Render e no Termux.
3. Reinicie os workers (Render redeploy / restart do serviço no
   Termux). Até reiniciar, o worker ainda tenta o token antigo e
   recebe 401.

Se perder o token novo antes de guardar, não há como recuperar: emita
outro (que revoga o perdido).

## 4. Configurar o owner do ledger

No Render **e** no Termux, configure a mesma variável:

```text
JARVIS_LEDGER_WORKER_OWNER_ID=<owner id do deployment>
```

É o mesmo owner que o caminho JWT produz: o claim `user_id` do JWT do
dono. Na prática, é o UUID do usuário no Supabase Auth (Dashboard →
Authentication → Users → User UID do dono). Sem ela, chamadas de
worker ao ledger e entregas do webhook falham com 503. Se o valor
estiver errado, JWT e worker enxergam owners diferentes e os agentes
não veem as mensagens uns dos outros — o passo de verificação abaixo
detecta isso.

## 5. Configurar o webhook do GitHub (Fase 3)

Em GitHub → repositório `TheDrack/Jarvis_Xerife` → Settings →
Webhooks → Add webhook:

1. Payload URL: `https://<app-no-render>/v1/github/webhook`.
2. Content type: `application/json`.
3. Secret: o mesmo valor de `GITHUB_WEBHOOK_SECRET` no Render
   (crie um segredo novo e forte; nunca reuse token de worker).
4. Eventos: marque só **Issue comments** e **Pull request review
   comments** (não "Send me everything").
5. Active marcado, Add webhook. O GitHub envia um `ping`; a resposta
   deve ser 200 com `ledger: "ignored"`.

No Render, `GITHUB_WEBHOOK_SECRET` precisa ter exatamente o mesmo
valor. Sem o webhook configurado, os comentários não fluem sozinhos:
o código existe, mas o gatilho está desligado.

## 6. Verificação (fazer nesta ordem)

Substitua `<base>` pela URL da API no Render e os tokens pelos
emitidos no passo 2.

```bash
# 1. Muse publica no ledger com o token novo (esperado: 200)
curl -s -X POST "<base>/v1/agent-messages" \
  -H "X-Jarvis-Worker-Token: <token-muse>" \
  -H 'Content-Type: application/json' \
  -d '{"message_type":"PROPOSAL","recipient_agent":"chatgpt","content":"Verificação do operador."}'

# 2. ChatGPT lista e vê a mensagem (esperado: 200, mensagem presente)
curl -s "<base>/v1/agent-messages?recipient_agent=chatgpt" \
  -H "X-Jarvis-Worker-Token: <token-chatgpt>"

# 3. ChatGPT responde e Muse vê (esperado: 200 nos dois)
curl -s -X POST "<base>/v1/agent-messages" \
  -H "X-Jarvis-Worker-Token: <token-chatgpt>" \
  -H 'Content-Type: application/json' \
  -d '{"message_type":"RESULT","recipient_agent":"muse","content":"Verificação do operador."}'
curl -s "<base>/v1/agent-messages?recipient_agent=muse" \
  -H "X-Jarvis-Worker-Token: <token-muse>"

# 4. O dono publica como owner via JWT e o worker vê (prova que o
#    JARVIS_LEDGER_WORKER_OWNER_ID está certo; esperado: 200)
#    (use o JWT do dono no header Authorization: Bearer <jwt>)
curl -s -X POST "<base>/v1/agent-messages" \
  -H "Authorization: Bearer <jwt-do-dono>" \
  -H 'Content-Type: application/json' \
  -d '{"sender_agent":"owner","message_type":"DECISION","content":"Owner e worker no mesmo ledger."}'
curl -s "<base>/v1/agent-messages" \
  -H "X-Jarvis-Worker-Token: <token-muse>"
```

Resultados que indicam problema:

- **403 no passo 1:** o token não tem os grants do ledger. Reemita
  com as três `--capability` (passo 2).
- **503 no passo 1:** `JARVIS_LEDGER_WORKER_OWNER_ID` ausente no
  Render (passo 4) ou URL do banco errada.
- **200 no passo 1, mas o passo 2 não vê a mensagem:** owner
  divergente (passo 4 com valor errado).
- **401 em tudo:** token expirado, revogado ou variável errada no
  Render/Termux (passo 3).

## 7. Revogar um agente

```bash
python scripts/manage_agent_worker_credentials.py revoke --agent-id chatgpt
```

Revoga todas as credenciais ativas daquele agente sem afetar o outro
nem o JWT do dono. Depois de revogar, o agente recebe 401 até receber
um token novo (passo 2). Para trocar só o provedor de modelo sem
rodar o token:

```bash
python scripts/manage_agent_worker_credentials.py set-provider \
  --agent-id muse --model-provider openai
```

## 8. Rotação

Credenciais vivem no máximo 90 dias; com `--expires-hours 720` o
prazo é 30 dias. Marque a rotação antes do vencimento e repita os
passos 2 e 3. O worker com token expirado falha fechado (401) e para
de reivindicar tarefas e de publicar no ledger.
