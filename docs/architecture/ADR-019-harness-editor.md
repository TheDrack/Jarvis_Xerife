# ADR-019 — Editor de harness como papel tipado

Data: 2026-12-27. Harness², fila C, fatia 3, aprovada pelo
Comandante. No Harness² o harness inteiro é arquivo editável e um
editor separado do executor propõe variantes. Aqui o editor vira
papel nomeado com entrada/saída tipadas, sobre subconjunto
seguro — gates nossos por cima.

## Problema

Nosso equivalente de harness está fragmentado (skills, prompts de
voz, regras de método, hooks, config) e nenhum agente consegue
propor "uma variante do Jarvis" como unidade revisável. O editor
do Harness² resolve isso com modelo próprio e contrato; o nosso
princípio de assessor distinto vivia só em processo.

## O que já existia (não duplicar)

- Skill portátil entre aparelhos: `skill_format.py`. O editor
  propõe mudança em skill; o formato que viaja continua o mesmo.
- Cristalização com quarentena e confiança: ADR-015. Regra de
  método proposta entra em quarentena, sem confiança herdada.
- Hooks-garantia e branch protection: ADR-016. Constituição,
  nunca componente editável por agente — nem como proposta.
- Biblioteca de lições: ADR-017. Evidência referenciável e
  varreduras de segredo/bypass são reusadas, não reimplementadas.

## Contrato (fatia 3, esta PR)

`app/domain/harness_editor.py`, puro e testado:

- `HarnessTarget`: só `skill`, `voice_prompt` e `method_rule`.
  Kind de constituição (`gate`, `credential`, `guarantee_hook`,
  `branch_protection`, `policy`) recusa na construção, e caminho
  de constituição (hooks-garantia, `.env`, credencial, workflow
  de CI) recusa mesmo com kind seguro declarado — defesa em
  profundidade sobre o alvo.
- `EditProposal`: editor nomeado, conteúdo atual declarado,
  conteúdo proposto, justificativa curta e evidência
  referenciável obrigatória. Sem mudança não é proposta; segredo,
  dado pessoal e instrução de bypass de gate recusam reusando as
  varreduras da biblioteca de lições. `unified_diff()` gera o diff
  revisável determinístico. Propor não é aplicar: nenhum arquivo
  é lido ou escrito neste módulo.
- Destino declarado: `pull_request` (caminho normal, CI verde e
  revisão adversarial seguram o merge) ou `quarantined_method`
  (só regra de método, entra em quarentena na cristalização).
- `review_proposal`: assessor distinto do executor — editor não
  revisa a própria proposta. Mudança de comportamento (prompt de
  voz, regra de método) exige aprovação do Comandante antes de
  virar vigente; skill segue PR com CI e revisão.

## Limites honestos

- Contrato puro vs ativado: nenhum host monta proposta ainda.
  Ligar o editor a um agente real, ler o conteúdo atual do
  repositório e abrir a PR a partir da proposta são fatias
  seguintes com prova por host.
- O conteúdo atual é declarado pelo host; o contrato não confere
  se ele bate com o arquivo real. Quem declara errado gera diff
  contra base errada — a revisão adversarial e o CI pegam, como
  em qualquer PR.
- A varredura de caminho de constituição é por padrão de nome:
  defesa em profundidade, não substitui revisão de diff.

## Fatias seguintes

1. Host do editor: montar proposta a partir de lição/contraste,
   abrir PR com o diff e registrar no ledger.
2. Executor/editor reais do contraste em lote (ADR-018).
3. Persistência das lições no Supabase (gate de DDL, ADR-017).

## Testes

`tests/domain/test_harness_editor.py`: constituição recusada por
kind e por caminho, kind fora do subconjunto, diff determinístico,
proposta sem mudança/sem evidência recusada, bypass e segredo
recusados, quarentena só para regra de método, editor não revisa
a própria proposta e mudança de comportamento exigindo aprovação
dele.
