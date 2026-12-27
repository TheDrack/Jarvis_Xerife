# ADR-018 — Contraste sem gabarito

Data: 2026-12-27. Harness², fila C, fatia 2, aprovada pelo
Comandante. Inspirado no Propose–Probe–Compose do Harness², sem
importar o pacote; ferramenta própria leve, só stdlib, gates
nossos por cima.

## Problema

A cristalização aprende de sucesso verificado por pós-condição —
mais forte quando há pós-condição, cega quando não há: conversa,
abordagem comercial, desenho de tela, resposta de voz. O
Harness² aprende por contraste entre trajetórias, sem gabarito.
Faltava esse mecanismo, com os nossos gates: custo em chamadas
gratuitas controlado e lição nascendo com os critérios aprovados
na biblioteca de lições (ADR-017).

## O que já existia (não duplicar)

- Biblioteca de lições com evidência, confiança com contagem e
  quarentena: `app/domain/lesson_library.py` (ADR-017). O
  contraste escreve lição nesse formato, não em formato novo.
- Cristalização com pós-condição: `action_crystallization.py`
  (ADR-015). Tarefa com pós-condição continua lá; contraste é
  só para o território sem verificador.
- Hooks-garantia e gates (ADR-016): constituição. Contraste não
  executa ação irreversível nem contato real, e lição de bypass
  continua recusada na construção da biblioteca.

## Contrato (fatia 2, esta PR)

`app/domain/contrast_learning.py`, puro e testado:

- `ContrastTask`: tarefa elegível é sem pós-condição, reversível
  e sem contato real — qualquer um dos três recusa na
  construção. Com pós-condição, o caminho é cristalização.
- `Variant`: invariante (fraqueza geral de agente) ou de domínio
  (conhecimento do campo), como no Harness². k=1 aprovado:
  exatamente uma de cada, textos distintos. Recursão larga
  queimando quota gratuita é o que não copiar.
- `DailyCallBudget`: teto de chamadas gratuitas por dia declarado
  como política versionada (padrão 24, máximo 96). Cada contraste
  reserva 3 chamadas antes de executar (2 execuções em simulação
  + 1 composição); além do teto, recusa fail-closed, sem corte
  em silêncio.
- `plan_contrast`: só ambiente `simulation`. Produção, contato
  real e k≠1 são recusados antes de qualquer execução.
- `ExecutionTrace`: sinais observáveis de vocabulário fechado
  (positivos e negativos declarados), resumo e evidência
  referenciável obrigatória. Sinal fora do vocabulário recusa:
  contraste com critério inventado na hora não ensina nada.
- `compose_contrast`: compara os sinais das duas trajetórias.
  Empate é `inconclusive`, sem lição — vencedor silencioso seria
  gabarito falso. Com diferença, a lição nasce
  `agent_observation` (confiança 0,40, a mais baixa da
  biblioteca), com evidência das duas trajetórias, e sobe só
  com uso e desfecho verificado, como qualquer lição.
- `run_contrast`: executor e editor são papéis injetados pelo
  host. Este módulo não chama modelo, rede nem produção; o teto
  é reservado no plano e cobrado de quem executa.
- Quarentena alinhada ao critério aprovado pelo Comandante em
  27/12/2026 (proposta do Claude, assessor distinto): **duas**
  falhas verificadas seguidas quarentenam a lição, não três —
  lição errada contamina tarefa alheia, por isso é mais rígido
  que o método cristalizado. `QUARANTINE_CONSECUTIVE_UNHELPFUL`
  passa de 3 para 2 na biblioteca, com testes e ADR-017
  atualizados nesta PR.

## Limites honestos

- Contrato puro vs ativado: nenhum host executa contraste ainda.
  Ligar executor/editor reais (modelo gratuito em lote, simulação
  de abordagem/resposta) é fatia seguinte com prova por host e o
  teto diário persistido — hoje o orçamento é valor puro que o
  host carrega.
- Sinal observável é declarado pelo host que simulou; o contrato
  valida vocabulário e evidência, não a verdade do sinal. Quem
  declara sem provar quebra o contrato, igual aos hooks-garantia.
- Score é contagem de sinais positivos menos negativos, sem peso
  inventado. É critério grosseiro de propósito: a lição nasce
  observação de baixa confiança e quem decide se ela presta é o
  desfecho verificado do uso real.

## Fatias seguintes

1. Editor tipado (fatia 3 da fila C): papel nomeado propondo diff
   revisável sobre subconjunto seguro do harness.
2. Executor/editor reais em lote atrás de flag, com orçamento
   diário persistido e prova de teto respeitado.
3. Persistência das lições no Supabase (gate de DDL, ADR-017).

## Testes

`tests/domain/test_contrast_learning.py`: elegibilidade sem
pós-condição/irreversível/contato real, só simulação, k=1 com
uma invariante e uma de domínio, teto diário reservado e
recusado além dele, vocabulário fechado de sinais, empate
inconclusivo, lição nascendo observação com evidência das duas
trajetórias, bypass de gate recusado e quarentena com duas
falhas verificadas.
