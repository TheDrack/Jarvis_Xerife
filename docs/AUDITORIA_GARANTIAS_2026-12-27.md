# Auditoria de garantias — recorte de segurança e fail-closed

**Status:** auditoria source-only, sem alteração de código.
**Data:** 2026-12-27.
**Base auditada:** `main @ c569b143b905b2d8439bbc65b6ee16405b655723`.
**Escopo:** garantias que decidem executar, autorizar, registrar e concluir
ações: `app/domain/orchestration/guarantee_hooks.py` (ADR-016),
`app/runtime/toolbox/dispatcher.py`, `app/multiagent/tool_gateway.py`,
`app/multiagent/objective_journal.py`, `app/multiagent/persistent_objective_agent.py`,
`app/adapters/infrastructure/routers/agent_tasks.py` (fronteira de tentativa),
`scripts/jarvis-worker` e o serviço runit do Termux.
**Método:** leitura do código versionado + testes focados executados no sandbox.
Sem inspeção autenticada de deploy, banco, aparelho ou provedor.

## 1. Veredito

Os pontos de decisão centrais falham fechados no código de hoje: dispatcher
sem autorizador confiável bloqueia, gateway sem política nega tudo, hook que
quebra em hook fail-closed ou ação de risco bloqueia, avaliação de hook que
lança bloqueia, e a conclusão de inferência exige posse da tentativa
(`owns_active_attempt`). Isso está coberto por testes e passou no sandbox.

O que **não** está garantido hoje é a ativação: as seis convenções do
ADR-016 existem, são testadas, mas nenhum composition root anexa o registro
de hooks ao runtime, e o gateway só é anexado em 1 dos 3 dispatchers. Há
também duas lacunas de fidelidade: um hook fail-open em ação segura não
entra na trilha de auditoria, e o replay do diário de objetivos não compara
o objetivo antes de devolver um resultado antigo.

## 2. Matriz de garantias

| Garantia | Onde no código | Estado no código | Teste executado | Verificado em runtime | Lacuna / risco | Prioridade |
|---|---|---|---|---|---|---|
| Dispatcher exige autorizador confiável e decisão válida | `dispatcher.py` (`_get_authorizer`, `_validate_authorization_decision`) | implementado | sim (toolbox) | não | — | — |
| Gateway nega por padrão: sem política, `forbid` vence `permit`, tool desconhecida = escrita, exceção = `evaluation_error` | `tool_gateway.py` | implementado | `test_tool_gateway.py` | não | anexado só em `app/runtime/pipeline_runner.py` | P1 |
| Hooks-garantia bloqueiam segredo, merge sem CI/revisão, fechar rota sem alternativa, mídia em uso, risco sem confirmação, regressão pós-otimização | `guarantee_hooks.py` | implementado | `test_guarantee_hooks.py`, `test_toolbox_guarantee_hooks.py` | não | nenhum composition root chama `default_guarantee_hooks()`; `guarantee_hooks=` não aparece em `app/` | P0 |
| Hook que quebra não libera ação arriscada em silêncio | `guarantee_hooks.py` (`_error_verdict`) + `dispatcher.py` (`hook_evaluation_failed`) | implementado | sim | não | falha em `check` com `fail_closed=False` em ação segura não entra em `audit_records`/sink | P1 |
| Conclusão de inferência e `finish` exigem posse da tentativa | `agent_tasks.py` (`owns_active_attempt`) | implementado | `test_agent_tasks_worker_identity.py` | não | — | — |
| Diário de objetivos grava só texto já enviado ao modelo e classe de erro | `objective_journal.py`, `persistent_objective_agent.py` | implementado | `test_objective_journal.py`, `test_persistent_objective_agent.py` | não | erro de modelo vira `objective_incomplete`; mensagem não é gravada | — |
| Replay idempotente de objetivo concluído não chama o modelo de novo | `persistent_objective_agent.py` (`completed_result`) | implementado | sim | não | não compara o texto do objetivo; `task_id` com outro objetivo devolve resultado antigo | P1 |
| Diário indisponível não impede o worker de consumir a fila | `persistent_objective_agent.py` (`wrap_handler_with_objective_journal`) | implementado, fail-open de persistência por desenho | sim | não | durabilidade é best-effort; falha é só log | P2 |
| Serviço runit recusa subir sem configuração ou credencial | `deploy/termux/runit/jarvis-agent-worker/run` | implementado | `test_termux_worker_service.py` | não | — | — |

## 3. Achados

### P0-1 — Hooks-garantia não estão ativos em nenhum host

`default_guarantee_hooks()` existe e é testado, mas não tem chamador em
`app/` ou `scripts/`; o parâmetro `guarantee_hooks=` do `ToolDispatcher`
não aparece em `app/`. As seis convenções do ADR-016 são, hoje, garantia de
teste, não de runtime. O ADR-016 e `docs/STATUS.md` já dizem que a ativação
é passo separado — este achado confirma que esse passo segue pendente.
**Proposta:** PR seguinte anexando o registro em um host por vez
(começando pelo dispatcher do `pipeline_runner`), com prova por host.

### P1-1 — Hook fail-open em ação segura não entra na trilha de auditoria

Em `guarantee_hooks.py`, falha de `trigger` registra o veredito
(`self._record` explícito), mas falha de `check` só registra quando a
decisão não é `ALLOW`. Resultado comprovado no sandbox:

- `check` lançando, hook `fail_closed=False`, ação `safe`:
  veredito `allow` / `hook_error_fail_open_recorded`, **0** registros em `audit_records()`.
- `trigger` lançando, mesmo cenário: **1** registro.

O motivo diz `..._recorded`, e o sink não recebe nada. Quem confia no sink
para trilha de auditoria perde exatamente o caso de degradação.
**Proposta:** registrar também o veredito `hook_error_fail_open_recorded`
(ou mudar o nome do motivo para não prometer registro).

### P1-2 — Replay do diário ignora mudança de objetivo no mesmo `task_id`

`ObjectiveJournal.begin_attempt` atualiza `objective` e
`acceptance_criteria`, mas mantém `status='completed'` e `result_json`.
Comprovado no sandbox: concluir `task_id=t1` com "Objetivo A" e reabrir
`t1` com "Objetivo B" devolve `completed_result = {'success': True,
'output': 'resultado antigo'}`. O worker não chama o modelo e declara
concluído com a resposta do objetivo anterior.
**Proposta:** só habilitar replay quando objetivo e critérios forem
idênticos aos gravados; caso contrário, resetar para `active` e apagar o
resultado.

### P1-3 — `confirm` do hook de risco é satisfeito por `approval_id` não verificado

`dispatcher.py` monta `ActionContext(confirmed=bool(envelope.approval_id))`
antes da verificação de approval. O hook `risky_action_always_confirms`
passa a liberar com a simples presença de uma referência, que só é
verificada depois. Não há bypass (o gate de approval continua obrigatório),
mas o hook não prova confirmação real, ao contrário do que o nome sugere.
**Proposta:** alimentar `confirmed` só após a verificação do approval, ou
documentar no `ActionContext` que o campo ali significa "referência presente".

### P1-4 — Varredura de segredo cobre só a entrada da ação

`find_secret_class` lê `arguments` e `payload_text` na fase `pre`. Saída de
ferramenta ou de modelo não é varrida por nenhum hook; padrões estritos
(`token=...`, CPF) só valem para `log_write`, `commit` e `ledger_write`, não
para `tool_call`; segredo fora dos formatos conhecidos não é detectado. É o
limite declarado no ADR-016 ("defesa em profundidade"), mas um segredo que
entra pela saída e sai por um log escrito por outro caminho não dispara nada.
**Proposta:** hook `post` de segredo sobre a saída antes de persistir, e
kinds de registro chamando o registro nos fluxos que gravam log/commit/ledger.

### P1-5 — Gateway fail-closed anexado em 1 de 3 dispatchers

`pipeline_runner.py` constrói o dispatcher com `gateway=_build_tool_gateway()`.
`app/adapters/edge/prospecting_mcp_tools.py` e `app/communication/dispatcher.py`
constroem `ToolDispatcher` sem gateway e sem hooks; dependem do autorizador.
O `ToolGateway` é opt-in por desenho (documentado), portanto esses dois
caminhos não têm a negação por política.
**Proposta:** avaliar anexar `ToolGateway.from_agent_config` também nesses
dois hosts, com config declarativa para o agente correspondente.

### P2-1 — `HookRegistry._records` cresce sem limite

Lista em memória acumula todo bloqueio/confirmação/erro do processo.
Em worker de longa duração (Termux/Render) isso cresce sem teto.
**Proposta:** limite circular ou só sink.

### P2-2 — Detalhe do gateway pode carregar texto de exceção

`tool_gateway.py` devolve `detail=f"policy evaluation failed: {exc}"` e o
dispatcher repassa `detail` no `hook`/`gateway_denied`. O texto de exceção
de uma política pode vir do payload. `hook_evaluation_failed` já usa só o
nome do tipo.
**Proposta:** usar só `type(exc).__name__` nesses detalhes.

### P2-3 — Regex de CPF bloqueia qualquer sequência de 11 dígitos

`_SECRET_STRICT_PATTERNS` (`cpf`) casa com `\d{3}\.?\d{3}\.?\d{3}-?\d{2}`.
Em `ledger_write`/`commit`/`log_write`, identificadores numéricos legítimos
de 11 dígitos viram bloqueio indevido.
**Proposta:** exigir pontuação ou contexto, ou rebaixar CPF para
confirmação em vez de bloqueio.

### P2-4 — Diário de objetivos é fail-open por desenho

`wrap_handler_with_objective_journal` devolve o handler original quando o
diário não abre, e `PersistentObjectiveHandler` segue sem persistência em
qualquer erro do diário. É a escolha declarada (o worker continua
consumindo a fila), mas significa que durabilidade de objetivo não é
garantia imposta: é best-effort com log. O serviço runit não verifica
escrita no arquivo do diário.
**Proposta:** nada a mudar agora; declarar assim no relatório de operação
do Termux.

## 4. Testes executados

```text
pytest tests/domain/test_guarantee_hooks.py
       tests/runtime/test_toolbox_guarantee_hooks.py
       tests/multiagent/test_objective_journal.py
       tests/multiagent/test_persistent_objective_agent.py
       tests/scripts/test_termux_worker_service.py
       tests/multiagent/test_tool_gateway.py -q
→ 87 passed

pytest tests/adapters/infrastructure/test_agent_tasks_worker_identity.py -q
→ 19 passed
```

Os achados P1-1 e P1-2 foram reproduzidos por script pontual no sandbox
(ver corpo dos achados).

## 5. Corte declarado

- Não rodei a suíte completa do repositório. O `report_final.json`
  versionado é de ambiente antigo e registra falhas; não foi usado como
  evidência de garantia.
- Não auditados nesta rodada, por tempo: `action_crystallization.py` e
  `action_controls.py` em profundidade, revisão de segredos versionados,
  DDL/RLS do Supabase, hosts desktop/Render, deploy ativo e aparelho Termux
  real.
- Nenhuma correção foi aplicada: esta auditoria só propõe. Os itens P0/P1
  pedem PRs seguintes, cada um com teste de regressão e prova no host.

## 6. Referências

- `docs/architecture/ADR-016-guarantee-hooks.md`
- `app/domain/orchestration/guarantee_hooks.py`
- `app/runtime/toolbox/dispatcher.py`
- `app/multiagent/tool_gateway.py`
- `app/multiagent/objective_journal.py`
- `app/multiagent/persistent_objective_agent.py`
- `app/adapters/infrastructure/routers/agent_tasks.py`
- `deploy/termux/README.md`
