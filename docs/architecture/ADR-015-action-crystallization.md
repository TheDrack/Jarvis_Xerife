# ADR-015 — Cristalização de ação (emancipação da ação)

Data: 2026-12-26. Decisão do Comandante, aprovada às 23h35.

## Princípio

Primeira vez raciocina, depois vira método automático. Quando o
Comandante pede algo novo (ex.: "abrir o YouTube"), o agente raciocina
e executa observando; mas tem obrigação de sair dessa execução com um
método automatizado gravado. Na próxima vez, o método executa de forma
determinística, sem rodar raciocínio de IA. O modelo só volta se o
método falhar — aí repara o método, gera nova versão e registra o
porquê.

Motivação medida: parser determinístico de voz responde em 2–4 ms;
cérebro levou ~10 s e falhou na mesma noite. Comando conhecido não
pode depender de modelo: latência, custo do free tier e
confiabilidade.

## O que já existia (não duplicar)

- Receitas com pós-condição no desktop/projetor e Set-of-Marks com
  observação/digest (PRs #952/#953/#955/#956).
- Grafo de navegação que aprende rotas de transições verificadas
  (`navigation_gps`), desktop.
- Parser determinístico de voz + fallback de cérebro
  (`/v1/voice/chat`, PRs #970/#971).
- `CrystallizerEngine` existente é escrita de código em caminhos
  autorizados — outra coisa, nome reaproveitado aqui só no conceito.

O que faltava é o ciclo fechado pedido → método → execução sem modelo
→ falha → reparo versionado, com o mesmo contrato nas plataformas.

## Contrato (fatia 1, esta PR)

`app/domain/action_crystallization.py`, puro e testado:

- `CrystallizedMethod`: nome, intenção normalizada parametrizável,
  plataforma, passos com alvo estável (app/pacote/intent/rótulo/id/
  URL/tecla; coordenada só com verificação), pré/pós-condição,
  risco, versão, origem, contadores e último reparo com o porquê.
- `execute_method`: casa intenção, executa sem modelo, confere
  pós-condição de passo e final; falha escala para reparo, nunca
  repete chute. Risco/irreversível exige confirmação dele a cada vez.
- `crystallize`: trajetória bem-sucedida vira método; risco só ativa
  com confirmação; segredo, login ou dado pessoal embutido é
  recusado, não sanitizado em silêncio.
- `repair` + `MethodRegistry`: reparo gera nova versão auditável com
  motivo; rollback reativa versão anterior sem apagar histórico.

## Confiança e promoção (fila C, fatia 1 — 2026-12-27)

Aprovada pelo Comandante em 27/12/2026. Política de confiança
versionada (`CONFIDENCE_POLICY_VERSION = 1`) no mesmo módulo puro;
sem DDL e sem mudança de persistência — confiança, escopo,
quarentena e histórico são campos do método, gravados como dado
versionado pelo desenho existente.

Nascimento, sempre em escopo de aparelho (global se conquista, nunca
nasce), com confiança inicial declarada por origem:

- `brain_trajectory` 0.50 — uma trajetória observada prova que
  funcionou uma vez naquele aparelho/tela; generalização é hipótese.
- `manual` 0.60 — desenho deliberado vale mais que trajetória bruta,
  mas nunca executou: sem evidência, abaixo de confirmado por ele.
- `user_confirmed` 0.75 — ele viu e confirmou; origem mais forte,
  mas confirmação de desenho não é evidência de repetição, então
  nasce abaixo do limiar de promoção. Declarar esta origem sem a
  confirmação de verdade é recusado.

Movimento:

- Sucesso só conta com pós-condição verificada (`execute_method` é
  quem chama `record_success`): fecha 25% da distância até 1 —
  sobe rápido no começo, desacelera e nunca chega a 1.0.
- Falha multiplica por 0.70: queda mais rápida que a subida, porque
  falha observada refuta mais do que sucesso confirma.
- Promoção aparelho → global exige os três: confiança ≥ 0.80, pelo
  menos 5 sucessos verificados contados e zero falhas consecutivas.
  O piso de sucessos impede método nascido confirmado (0.75 → 0.81
  num sucesso) de virar global com uma repetição: escopo global
  espalha o método para aparelhos onde ele nunca rodou. A plataforma
  de origem continua registrada para auditoria.
- Rebaixamento global → aparelho quando a confiança cai abaixo de
  0.65 após falha. Histerese deliberada (promove a 0.80, rebaixa a
  0.65) para o escopo não oscilar na fronteira.
- Quarentena com 3 falhas consecutivas: o método para de casar
  pedido e de executar (nem pede confirmação), sem apagar
  histórico, contadores ou versões. Uma falha pode ser ruído; três
  seguidas é método quebrado.
- Saída de quarentena só por reparo (nova versão, confiança inicial
  da origem, escopo de aparelho — confiança e global não se herdam)
  ou liberação explícita dele com motivo, que não restaura
  confiança e deixa o método a uma falha de re-quarentenar. Tempo
  passando não libera nada.
- Histórico append-only de eventos (`born`, `success`, `failure`,
  `promoted`, `demoted`, `quarantined`, `released`, `repaired`)
  viaja dentro do método; promoção, rebaixamento, quarentena,
  liberação, reparo e rollback nunca apagam evento anterior.
  Rollback também não libera quarentena nem restaura confiança.

Regra que não negocia, provada em teste: confiança alta e escopo
global nunca substituem confirmação em ação de risco/irreversível.
Confiança mede "o método costuma funcionar"; não autoriza risco.
Método de risco global a 0.99 continua retornando
`needs_confirmation` sem executar passo, e pedir confirmação não
muda confiança nem contadores (não é evidência).

Compatibilidade: campos novos são aditivos com padrão seguro —
registro antigo sem confiança/escopo nasce pela inicial da origem
declarada em escopo de aparelho, nunca com confiança presumida.

## Regras de persistência

Código no repositório, dados no Supabase/aparelho. Método aprendido em
aparelho é dado, não commit automático. A persistência (tabela
append-only de versões + ponteiro ativo, padrão dos recibos do ledger)
é fatia seguinte e DDL em produção segue gate do Comandante.

## Fatias seguintes

1. Persistência de métodos (prova em descartável primeiro).
2. Executor no Remote/Launcher: pedido casa método → executa,
   histórico de voz três lados registra "método automático" com
   latência; falha escala ao cérebro.
3. Cristalizador ligado à trajetória do cérebro/Pilot: sucesso
   verificado propõe método; simples/reversível ativa com registro e
   desfazer fácil; risco só com confirmação.
4. Reparo assistido: tela mudou → cérebro repara, nova versão,
   motivo registrado.
5. Prova real ponta a ponta no projetor: primeira vez com raciocínio,
   segunda o mesmo pedido sem chamada de modelo, evidência no
   histórico.

O contrato espelha para celular e desktop; cada plataforma tem seu
executor de passos e seu conferidor de pós-condição.

## Formato único portátil (fila C, fatia 3 — 2026-12-27)

Aprovada pelo Comandante em 27/12/2026. Inspirado no frontmatter
padronizado (nome/descrição/metadados, como nas skills do
repositório e no ECC), sem importar catálogo nem dependência:
ferramenta própria leve em `app/domain/skill_format.py`.

A unidade que viaja entre projetor, celular e desktop é um
documento JSON canônico versionado (`jarvis.skill`, formato 1),
com o mesmo contrato nas três superfícies: identidade (nome,
descrição, versão, `skill_id` derivado de nome+intenção+versão+
passos), intenção parametrizada (template normalizado com
`{parametro}` e parâmetros tipados texto/número/app/URL),
escopo/confiança/contadores apenas *declarados* da origem, risco
com confirmação derivada, pré/pós-condição, passos com alvo
estável, executor declarado por plataforma (projetor
launcher/remote, celular remote/termux, desktop pilot/desktop) e
origem. O frontmatter é vista humana gerada do pacote validado,
nunca segunda fonte de verdade.

Validação fail-closed na deserialização: versão desconhecida,
campo extra em qualquer nível, chave duplicada, tipo errado,
digest SHA-256 divergente, `skill_id` ou `requires_confirmation`
divergentes e segredo/dado pessoal embutido (senha/token/CPF/
login da cristalização, mais e-mail, celular BR, URL com
credencial ou token opaco longo) recusam o pacote inteiro — nada
é sanitizado em silêncio nem interpretado "no melhor esforço".

Exportar/importar sem carregar segredo nem dado pessoal:
histórico e contadores não viajam como evidência, quarentena e
método inativo não exportam, e importar para plataforma sem
executor declarado é recusado. O método importado nasce em
escopo de aparelho, contadores zerados e confiança recalculada
pela origem declarada; `user_confirmed` vindo de outro aparelho
só vale com confirmação nova dele no destino, senão nasce como
trajetória comum. Global e confiança alta nunca vêm no pacote —
reconquistam-se com evidência local (fatia 1). Método de risco
importado sem confirmação local nasce inativo e confirmar uma
execução não o ativa por tabela.

Execução importada casa a intenção parametrizada, valida valores
(tipo, segredo, parâmetro não declarado), confere a pré-condição
antes dos passos (pré-condição falsa não executa nem pune a
confiança: ambiente não pronto não é método quebrado) e delega
ao executor determinístico da fatia 1, sem chamada de modelo.
Sem DDL: o pacote é dado versionado que a persistência existente
guarda; ligar export/import aos executores reais de cada
plataforma é fatia seguinte.
