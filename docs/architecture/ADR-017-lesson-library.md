# ADR-017 — Biblioteca de lições com evidência

Data: 2026-12-27. Harness², fila C, fatia 1, aprovada pelo
Comandante. Inspirado na destilação de lições reutilizáveis do
Harness², sem importar o pacote; ferramenta própria leve, só
stdlib, gates nossos por cima.

## Problema

O que o trabalho ensina (merge só com CI verde e revisão, nunca
fechar rota antes de alternativa provada, regressão após
otimização) vivia em memória, documento e RESULT de ledger. Quem
começa uma tarefa nova depende de lembrar ou de reler histórico
inteiro. Faltava a unidade transferível: lição curta, com gatilho
casável, evidência verificável e confiança que sobe e cai com o
uso — injetada na tarefa certa, sem custo de modelo por tarefa.

## O que já existia (não duplicar)

- Método cristalizado executável, confiança/promoção/quarentena de
  receita: `app/domain/action_crystallization.py` (ADR-015). Lição
  não executa passo nenhum; reusa normalização de cue e os fatores
  de subida/queda de confiança da política vigente.
- Pacote portátil de skill entre aparelhos:
  `app/domain/skill_format.py`. Lição não viaja como pacote; é
  conhecimento consultivo dentro do escopo dela.
- Hooks-garantia e gates: `app/domain/orchestration/guarantee_hooks.py`
  (ADR-016) e branch protection. São constituição, nunca componente
  editável por agente — e lição nenhuma os alcança (abaixo).
- Memória/protocolo de contexto: `CONTEXT_MEMORY_PROTOCOL.md`. A
  lição é a forma destilada e casável de um item `lesson` desse
  protocolo, com proveniência obrigatória.

## Contrato (fatia 1, esta PR)

`app/domain/lesson_library.py`, puro e testado:

- `Lesson`: cue normalizado (casa por contenção de tokens na
  tarefa), texto transferível, escopo (`global` ou etiqueta),
  origem com confiança inicial declarada (observação de agente
  0,40; RESULT de ledger 0,55; histórico consolidado 0,60; PR
  mesclada 0,65; confirmado por ele 0,75, exigindo a confirmação
  de verdade), contadores de uso/desfecho, estado
  ativa/quarentena/aposentada e histórico append-only.
- `EvidenceRef`: referência verificável (id de mensagem do ledger,
  PR, commit, RESULT, histórico, teste) com formato validado por
  tipo. Referência e nota curta — nunca dado operacional copiado.
  Lição sem evidência não nasce.
- `distill_lessons`: destilação em lote, função pura e
  determinística sobre registros de evidência já estruturados.
  Sem modelo, sem rede. Duplicata no lote funde evidências e fica
  com a origem mais forte; já conhecida não renasce; registro com
  segredo/dado pessoal, instrução de bypass de gate, sem evidência
  ou origem forte sem confirmação é recusado com a classe do
  motivo, sem ecoar o conteúdo. Falar de token como tema é lição
  válida; valor de segredo embutido é recusado.
- `select_lessons`/`LessonLibrary.inject`: injeção por casamento de
  cue — só ativas, dentro do escopo, ordenadas por confiança e uso,
  teto declarado (padrão 5, máximo 10; acima do teto é recusado,
  não cortado em silêncio). O resultado declara `advisory_only` e
  `confirmation_required` a partir do risco da tarefa: confiança
  de lição nunca substitui confirmação em risco.
- `mark_used` + `record_outcome`: desfecho só move confiança com
  verificação do host e evidência referenciada, e exige uso
  registrado antes. Útil fecha 25% da distância até 1 (nunca
  certeza); não útil multiplica por 0,70 — mesmos fatores da
  cristalização. Duas falhas verificadas seguidas quarentenam
  (critério aprovado pelo Comandante em 27/12/2026, ADR-018); confiança
  abaixo de 0,20 com 5+ usos aposenta. Sair de circulação não
  apaga histórico. Liberação de quarentena é só dele, com motivo,
  sem restaurar confiança; aposentada é terminal — lição nova com
  evidência nova é o caminho.
- Constituição: lição que instrui desativar/ignorar hook, gate,
  confirmação, CI ou revisão é recusada na construção e na
  destilação (proibição que reforça o gate, "não ignorar os
  hooks", é válida). É defesa em profundidade sobre o conteúdo; o
  enforcement de verdade continua nos hooks e na branch
  protection, que a lição não alcança.
- Serialização canônica estrita (`to_dict`/`from_dict`, campo
  extra ou `lesson_id` divergente recusam), pronta para a tabela.

## Persistência: fatia seguinte, por gate

Dados ficam no Supabase pela regra dele, mas DDL em produção é
gate: esta fatia não cria tabela nem aplica nada em produção. A
migration é a fatia seguinte — provada primeiro em banco
descartável (inclusive testes negativos de UPDATE/DELETE/TRUNCATE
com os papéis reais, lição da tabela de recibos), atrás de flag
desligada, e só então ativação com aprovação dele. Até lá, a
biblioteca é contrato em memória; nenhum host injeta lição ainda.

## Limites honestos

- Contrato puro vs ativado: nada em produção muda com esta PR.
  Alimentar a destilação a partir do ledger/PRs reais, persistir e
  injetar nos hosts (Render/desktop/aparelho) são fatias seguintes
  com prova por host.
- Casamento de cue é contenção de tokens normalizados: simples,
  determinístico e auditável, mas não entende sinônimo. Cue mal
  escolhido não casa; o desfecho verificado é o que corrige a
  biblioteca com o tempo.
- A varredura de segredo/bypass é por padrão de formato: defesa em
  profundidade, não substitui revisão de diff nem os gates.
  Conteúdo ofuscado fora dos padrões não é achado.
- `verified` no desfecho é fato que o host prova, não afirmação do
  modelo; quem chama sem provar quebra o contrato, igual aos
  hooks-garantia.

## Fatias seguintes

1. Migration + persistência no Supabase (descartável primeiro, flag
   desligada, testes negativos de escrita) e destilação alimentada
   de RESULTs/PRs reais em lote.
2. Injeção nos hosts com registro de uso/desfecho ligado à tarefa.
3. Contraste sem gabarito: confrontar lições que casam o mesmo cue
   com textos divergentes e expor o conflito em vez de escolher em
   silêncio.
4. Editor tipado: corrigir texto/cue de lição como nova versão
   auditável, sem reescrever histórico — e sem nunca editar
   hook/gate, que são constituição.

## Testes

`tests/domain/test_lesson_library.py`: nascimento por origem,
evidência como referência, serialização fail-closed, recusa de
bypass de gate e de segredo/dado pessoal, destilação pura com
fusão de duplicatas e recusas sem eco, injeção ordenada com teto
e escopo, confiança por desfecho verificado, quarentena/liberação/
aposentadoria sem apagar histórico e ciclo completo
destila→injeta→usa→audita.
