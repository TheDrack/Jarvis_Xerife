# ADR-014: Auto-suprimento como loop de receita separado da auto-evolução

Status: Accepted (fatia 1, 2026-12-14)

## Contexto

O usuário determinou uma frente separada da auto-evolução: o Jarvis deve
pesquisar e tentar diversas formas autônomas de rentabilizar, gerando
dinheiro para pagar ferramentas melhores. Meta inicial: primeiros
R$ 1.000, investimento proporcional a retorno mensurável. A frente de
lucro atual é o Jarvis Prospecto (lista B2B, vendedor com política
aprovada, usuário envia pelo próprio WhatsApp e fecha via Pix PF, sem
CNPJ).

Auto-evolução (capacidades CAP + descoberta externa) melhora o Jarvis;
auto-suprimento financia o Jarvis. São loops distintos com métricas
distintas e não devem ser misturados.

## Decisão

Loop contínuo e mensurável em `app/domain/self_funding/`:

1. **Pesquisa de monetização** periódica e ampla (dados B2B, automações
   vendáveis, micro-SaaS/APIs, serviços de agente, conteúdo/afiliados,
   o que o Jarvis já sabe fazer virando produto), com dedup e registro
   do pesquisado. Fonte inicial: catálogo versionado
   `config/self_funding/research_catalog.json`; pesquisas web/GitHub
   alimentam o mesmo formato nas fatias seguintes.
2. **Avaliação** de cada ideia: esforço, custo (zero primeiro), tempo
   até primeira receita, encaixe com capacidades atuais, risco
   legal/LGPD e dependência de gate. Score 0–100 e decisão registrada
   (`testar`/`propor`/`descartar`) com justificativa.
3. **Experimentos** pequenos com hipótese, métrica, prazo e critério de
   matar/escalar. O Prospecto é o experimento nº 1, com métricas
   próprias (contatos, respostas, amostras, vendas, receita).
4. **Contabilidade**: receita, custos e custos evitados registrados;
   saldo destinado a ferramentas melhores; relatório legível com
   progresso para a meta de R$ 1.000.
5. **Garantia de execução**: workflow semanal somente-leitura
   (`.github/workflows/self_funding_research.yml`) roda o ciclo e
   publica o relatório como artefato; CLI
   `scripts/self_funding_cycle.py` roda o mesmo ciclo no host do
   operador (Termux), onde o store durável vive. Saúde do loop
   (`health`) alerta quando fica idle.

## Gates (inegociáveis)

- Nenhum gasto, nenhuma conta em nome do usuário, nenhum DDL em
  produção, nenhum disparo fora da política de vendas aprovada.
- Ideia que exige capital, CNPJ, conta em plataforma ou disparo fora da
  política vira **proposta registrada** (`propor`), nunca execução,
  independentemente do score.
- Risco legal/LGPD alto descarta a ideia.
- Códigos no repositório, dados no store fora do repo (JSONL local na
  fatia 1; Supabase quando houver DDL aprovado pelo usuário).
- Anti-ruído: teto de ideias por ciclo, score mínimo para experimento,
  ideia descartada só reabre com fato novo.

## Consequências

- O usuário acompanha receita e experimentos pelo relatório
  (`scripts/self_funding_cycle.py report`) e pelos artefatos do
  workflow semanal.
- Receita e métricas do Prospecto passam a ser registradas no mesmo
  livro, ligando venda → saldo → ferramentas melhores.
- Fatias seguintes: fonte de pesquisa web/GitHub real, store no
  Supabase (DDL é gate do usuário), alerta proativo de idle e de
  experimento vencendo o prazo, e propostas com decisão em uma palavra.

## Fatia 2 (2026-12-14): frentes novas pontuadas e ofertas prontas

Seis frentes registradas no catálogo com evidência por score e
experimento desenhado (hipótese/métrica/prazo/matar-escalar no próprio
catálogo; o loop grava o desenho, não um genérico):

| Frente | Score | Decisão |
|---|---|---|
| Relatório de mercado local por segmento (PDF) | 87 | testar |
| Atendente de WhatsApp com IA (instalação + mensalidade) | 77 | testar |
| Templates/skills de agente para desenvolvedores | 69 | propor (gate: conta em plataforma) |
| Monitoramento de concorrente/CNPJ por assinatura | 68 | testar |
| Automação sob medida para escritório | 64 | testar |
| Conteúdo técnico com afiliado | 55 | propor (gate: conta de afiliado) |

As duas mais fortes fora do Prospecto ganharam oferta pronta
(materiais do operador fora do repo): relatório de mercado
(R$ 147/relatório; gerador em `app/domain/self_funding/market_report.py`
+ `render_market_report_pdf`, dado real só da base existente com
competência registrada, exemplo sempre marcado) e atendente de
WhatsApp (instalação R$ 497 + R$ 147/mês; conta/número oficiais do
cliente, sem disparo em massa, sem automação não-oficial).

Entrada na fila sem quebrar a política aprovada: as frentes novas
**compartilham o mesmo teto** de 10 contatos com WhatsApp/dia
(9h–18h, dias úteis), um canal por comprador e dedup contra quem já
foi abordado pelo Prospecto — empresa abordada por uma frente não
recebe abordagem de outra no mesmo ciclo; opt-out vale para todas.
O relatório entra primeiro como upsell/amostra para quem já conversa
(não consome contato novo); o atendente usa no máximo 3 dos 10
contatos/dia, priorizando empresas que já exibem menu/atendimento
automatizado (demanda visível) e que não estão na fila do Prospecto.
