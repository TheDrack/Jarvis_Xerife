# ADR-016 — Hooks-garantia (convenções como checagem executável)

Data: 2026-12-27. Fila C, fatia 2, aprovada pelo Comandante.
Inspirado nos hooks PreToolUse/PostToolUse do ECC; ferramenta própria
leve, sem importar dependência (só stdlib).

## Problema

As convenções permanentes do Comandante viviam em memória/documento e
dependiam de o agente lembrar na hora da ação: sem segredo em
log/commit/ledger; merge só com CI verde e revisão registrada; nunca
fechar rota antes de alternativa provada; regressão obrigatória após
otimização em aparelho; sem interromper vídeo/desenho em uso; ação de
risco confirma sempre. Convenção que depende de lembrança falha
justamente sob pressão — foi assim que botões morreram ao fechar o
ADB (21/12) e que o pula-anúncios abafou o desenho (22/12).

## O que já existia (não duplicar)

- Autorização em camadas + approval ligado à requisição:
  `ToolDispatcher`/`ToolAuthorizationPolicy` (toolbox).
- Gateway fail-closed de ferramentas permitidas/proibidas:
  `app.multiagent.tool_gateway`.
- Digest approval, ação ligada à observação, reconciliação,
  conclusão por evidência e assessor explícito:
  `app.domain.orchestration.action_controls` (NOCA).
- Confirmação de método cristalizado arriscado, recusa de segredo em
  trajetória e pós-condição de receita:
  `app.domain.action_crystallization` (ADR-015).
- `credential_refs` só como referência no manifest e auditoria de
  ferramenta só com metadados (toolbox).
- Merge com CI verde imposto no servidor: branch protection.

A camada que faltava é a decisão uniforme pré/pós-ação sobre as
convenções, com motivo estável e registro auditável de cada
bloqueio — aplicável também a ações que não são tool call (merge,
fechar rota, otimização em aparelho, escrita em ledger/commit/log).

## Contrato (fatia 2, esta PR)

`app/domain/orchestration/guarantee_hooks.py`, puro e testado:

- `ActionContext`: fatos do host sobre a ação (kind, risco,
  argumentos/payload, confirmação e evidências por convenção).
  Contexto é fato provado pelo componente confiável, nunca afirmação
  do modelo (SECURITY_GUARDRAILS §7).
- `GuaranteeHook`: nome, fase (`pre`/`post`), convenção, gatilho,
  checagem pura e política de falha (`fail_closed` por padrão).
- `HookRegistry.evaluate_pre/post`: decisão agregada
  `block > confirm > allow`, vereditos com motivo estável e
  `HookAuditRecord` de cada bloqueio/confirmação/erro — sem
  argumentos nem payload, para a trilha não virar vazamento.
- Hook que quebra não libera ação arriscada em silêncio: exceção vira
  `block` (`hook_error_fail_closed`) em hook fail-closed ou ação de
  risco; degradação para allow só com opt-out explícito em ação
  segura, e registrada no veredito.
- `default_guarantee_hooks()`: as seis convenções embutidas.
  `CONVENTION_COVERAGE` declara ponto de enforcement e ressalva de
  cada uma; nenhuma ficou só registrada nesta fatia.
- `ToolDispatcher(guarantee_hooks=...)` opcional: pré-ação depois de
  schema e antes de aprovação/autorização/execução
  (`hook_blocked`/`hook_confirmation_required`), pós-ação sobre
  sucesso declarado (`hook_post_blocked`, saída retida). Sem
  registro, comportamento atual intacto. Falha de avaliação do
  registro também bloqueia (`hook_evaluation_failed`).

## Limites honestos

- O hook decide sobre o contexto que o host provou; sensor que prova
  `media_in_use`, `ci_green`, `alternative_proven` etc. é integração
  do chamador. O dispatcher já alimenta `tool_call`; fluxos de
  merge/aparelho/ledger alimentam os seus kinds ao rotear pelo
  registro. Sem alimentação, o hook correspondente não dispara — o
  módulo não finge observar o mundo sozinho.
- Varredura de segredo é por padrão de formato/atribuição: defesa em
  profundidade, não substitui `credential_refs`, revisão de diff nem
  branch protection. Segredo ofuscado fora dos padrões não é achado.
- Pós-ação bloqueia declarar concluído; não desfaz efeito já
  ocorrido. Rollback continua do fluxo dono da ação.
- `confirm` pede confirmação real ao chamador; approval/digest
  existentes continuam exigidos depois dele.

## Testes

`tests/domain/test_guarantee_hooks.py` (bloqueio real de cada hook,
caminho permitido, hook falhando fechado, registro auditável sem o
valor do segredo, cobertura declarada) e
`tests/runtime/test_toolbox_guarantee_hooks.py` (wiring no
dispatcher: bloqueio antes do adapter, confirmação para intervenção
sem approval, caminho permitido, registro quebrado fail-closed,
comportamento sem hooks intacto).

Sem DDL, sem dependência nova, sem mudança de produção nesta fatia:
anexar o registro nos hosts (Render/desktop/aparelho) é passo de
ativação separado, com prova por host.
