# ADR-020 — Render sob demanda: sem keepalive, polling ocioso espaçado

Data: 2026-12-30. Decisão do Comandante: "desativa isso deles ficarem
religando o Render. Consumindo atoa. Render somente quando necessário."

## Problema

O serviço `Jarvis-api` (Render free) foi suspenso em 30/12/2026 por
esgotar os 5 GB de banda gratuita do mês (5.864 MB em dezembro).
Auditoria de banda do mesmo dia mediu 645–785 MB/dia entre 24 e
29/12, com fonte dominante no polling ocioso dos workers da fila:

- 5 pollers (3 slots mini dentro do próprio Render chamando a URL
  pública do próprio serviço + `vm-muse-1` + `jarvis-termux-mini-1`)
  a cada ~2s, 24h/dia, mesmo sem nenhuma tarefa.
- Cada ciclo criava um `httpx.Client` novo e fechava no fim: handshake
  TLS completo por ciclo (~11 KB) para um JSON útil de ~150 B.
- Keepalive do GitHub Actions batendo em `/warmup` a cada 10 min só
  para o Render nunca dormir — consumo sem trabalho real.

Sem correção, janeiro repetiria: quota esgotada em ~7 dias.

## Decisão

Render somente quando necessário. Concretamente:

1. **Keepalive desligado.** `.github/workflows/keepalive.yml` perde o
   `schedule` (*/10) e fica só com `workflow_dispatch` manual, como
   ferramenta de acordar/aquecer e checar alerta uma vez. O Render
   dorme sem tráfego e acorda na primeira requisição real; cold start
   é aceito.
2. **Cliente HTTP persistente por worker.**
   `PriorityQueueMiniAgent` cria um único `httpx.Client` (lazy,
   keepalive de 180s) e o reusa em todos os ciclos; `close()` libera.
   Cliente injetado continua do chamador. Sem handshake TLS por ciclo.
3. **Polling ocioso com backoff.** Fila vazia: espera começa em 2s
   logo após atividade e dobra até teto de 60s, com jitter de ±20%
   para os workers não sincronizarem. Tarefa concluída volta ao ciclo
   imediatamente — trabalho disponível nunca espera o intervalo
   ocioso. Ajustável por `JARVIS_WORKER_IDLE_MIN_SECONDS` /
   `JARVIS_WORKER_IDLE_MAX_SECONDS` sem novo deploy de código.
4. **API indisponível = backoff longo.** HTTP 502/503/504 ou falha de
   transporte (Render suspenso/dormindo) espera 60s dobrando até
   900s, em vez de martelar a cada poucos segundos um host que está
   desligado de propósito.
5. **Worker interno chama localhost.** Worker iniciado dentro do
   processo da API no Render (`RENDER_EXTERNAL_URL` presente) e cuja
   URL configurada aponta para o próprio serviço — ou sem URL
   configurada — usa `http://127.0.0.1:$PORT`. Worker externo (VM,
   Termux) não tem `RENDER_EXTERNAL_URL` e mantém a URL pública.
   Nenhuma env var de produção precisa mudar.

## Por que o heartbeat não foi fundido no claim

O claim RPC exige heartbeat recente (`last_seen_at` dentro de
`greatest(90, lease_seconds)`; lease padrão de 90s) e o claim não
atualiza `last_seen_at`. Como o heartbeat precede o claim no mesmo
ciclo, espaçar os ciclos não quebra a elegibilidade: cada ciclo
renova a presença antes de reivindicar. O teto ocioso de 60s (máx.
~72s com jitter) também fica bem dentro da janela de 300s que o
`queue_health` usa para considerar um agente sumido. Fundir exigiria
mudar o servidor/RPC para economizar uma requisição já mínima —
não vale o risco agora.

## Consequências

- Banda de polling: de ~700 MB/dia para a casa de poucos MB/dia
  (2 workers externos a ~1 ciclo/min com conexão reusada; internos
  fora da banda pública). Mesmo no pior caso de handshake por ciclo
  no teto ocioso, fica em dezenas de MB/dia — dentro dos 5 GB/mês
  com folga larga.
- Latência de pegar tarefa após ócio longo sobe para até ~60–72s
  (antes ~2s). Logo após atividade continua curta, e tarefa nova
  enfileirada via API acorda o Render de qualquer forma.
- Polling externo a cada ~60s ainda é tráfego regular: a banda deixa
  de ser problema, mas o consumo de horas de instância só cai de
  verdade se o teto ocioso subir acima da janela de spin-down do
  Render (~15 min) via `JARVIS_WORKER_IDLE_MAX_SECONDS` — decisão
  separada, porque isso atrasa a coleta externa e estoura a janela
  de agente sumido (300s) do `queue_health`.
- Sem cartão, sem mudança de env var em produção, sem deploy manual:
  o código entra pela `main` e vale na volta do reset de janeiro.

## Adendo 2027-01-01 — desligado quando ocioso

O Render voltou do reset de janeiro saudável, mas medindo ~180 MB/dia
em regime acordado 24h (projeção ~5,58 GB/mês, acima dos 5 GB
gratuitos). A causa restante não era o polling em si — já espaçado e
com conexão reusada — e sim o serviço nunca dormir: o polling externo
do `vm-muse-1` (rodando de checkout antigo, ciclo de poucos segundos)
era tráfego regular que impedia o spin-down, e a supervisão a cada
15 min o religava.

Decisão do Comandante em 2027-01-01: **"Deixa desligado quando
ocioso"**. Concretamente:

1. **Worker externo não faz polling em ocioso.** O `vm-muse-1` fica
   parado; é acordado sob demanda real, quando uma tarefa precisar
   especificamente dele, e parado ao fim do trabalho. As tarefas
   `ready` atuais exigem ferramentas que nenhum worker anuncia, então
   nenhum trabalho real fica esperando esse polling.
2. **Supervisão não acorda o Render.** A vigília do worker passa a
   verificar só localmente (processo rodando sem demanda = parar e
   registrar), sem requisição ao serviço e sem religar o daemon.
3. **Demanda real acorda.** Requisição à API (voz/DOT, enqueue,
   consulta) acorda o serviço com cold start aceito; mini-agentes
   internos e o worker de inteligência retomam ao acordar. Coleta do
   World Model pausa enquanto dorme — consequência aceita da decisão.
4. **Sem cartão, sem keepalive.** Keepalive segue só manual
   (`workflow_dispatch`), como ferramenta de acordar e checar uma vez.

Banda esperada: sem tráfego regular, o consumo passa a ser o das
janelas acordadas por demanda real, em vez do regime contínuo de
~180 MB/dia medido em 2027-01-01. A prova é o spin-down observado nos
eventos do Render após ~15 min sem requisição e o cold start na
primeira requisição seguinte.
