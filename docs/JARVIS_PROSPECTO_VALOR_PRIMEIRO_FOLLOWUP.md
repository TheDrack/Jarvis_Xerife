# Prospecto: valor primeiro, follow-up D1/D3/D7 e priorização de decisor

Três correções de funil (2026-12-14), sem mudar a política aprovada
(10 contatos novos com WhatsApp confirmado/dia, 9h–18h em dias úteis,
score mínimo 6, um canal por comprador, opt-out imediato, agentes nunca
disparam — quem envia é o operador, do WhatsApp dele).

## 1. Abordagem "valor primeiro" (`valor_primeiro_v1`)

O template aprovado (`aprovado_v1`, preservado em
`seller.draft_first_message`) pede permissão antes de dar valor. O novo
template abre com um dado concreto e real do segmento/região do
destinatário, computado da base estruturada (Receita Federal, DuckDB),
e só depois oferece a amostra:

> Um dado rápido do seu segmento: hoje são 24.622 empresas de construção
> civil ativas na Grande Florianópolis, e 2.525 delas abriram desde maio
> de 2026 (base pública da Receita Federal). …

(exemplo real: CNAE 41–43, Florianópolis/São José/Palhoça/Biguaçu,
`situacao_cadastral='02'`, competência 2026-11.)

Regras de honestidade, por construção:

- Número nunca é inventado: vem de `SegmentInsight` com `source_ref`
  (proveniência), computado por `DuckDbSegmentInsightProvider`
  (`app/adapters/infrastructure/prospecting/segment_insight_store.py`),
  por `insight_from_rows` ou de CSV de agregados (`load_insights_csv`,
  artefato operacional fora do repo).
- Sem insight utilizável (ausente, total < 20, recentes < 5 ou
  inconsistentes), o rascunho é o template aprovado **verbatim**.
- `run_seller(..., insight_provider=...)` é opt-in; sem provider o
  comportamento é o anterior. Cada candidato registra `template_id` e
  `insight_source` para auditoria. O gancho continua marcado para
  verificação do operador antes da aprovação.

## 2. Fila de follow-up D1/D3/D7

`app/application/prospecting/followup.py` computa quem está devido a
partir do registro operacional de contatos (JSON fora do repo):
WhatsApp confirmado, sem opt-out/resposta negativa/fechamento, estágio
D1/D3/D7 ainda não enviado. Offsets contam **dias úteis** (contato de
sexta vence o D1 na segunda). Se vários estágios venceram, entra só o
mais recente. CLI da rotina da manhã, antes dos contatos novos:

```bash
python scripts/prospecto_followup.py --registry ~/seller-contacts.json [--json]
```

**Follow-up não é contato novo**: não consome o teto de 10 novos/dia
(`counts_toward_daily_new_limit=False` em cada item). A CLI não envia
nada nem grava estado; o operador envia e registra o resultado
(`followups_sent`, `opt_out`, `negative_reply`, `closed`) no registro.
Quem respondeu com interesse e sumiu (ex.: recebeu a amostra) continua
na fila — silêncio após interesse é exatamente o caso do follow-up.

## 3. Priorização de decisor

`classify_decisor` usa só sinais registrados (menu automático, atendente
IA, perfil correto, pessoa nomeada): `provavel_dono`, `desconhecido`
(sem sinal — nunca inventado) ou `menu_atendente` (sinal de menu vence
sinal de perfil). A fila ordena provável dono → desconhecido → menu,
depois maior atraso.

## Integração com a rotina do vendedor

1. Manhã: rodar a CLI de follow-up, entregar os devidos (fora do teto).
2. Preparar os até 10 contatos novos do dia com `run_seller` +
   `insight_provider` do segmento da campanha.
3. Registrar cada resultado (resposta, opt-out, sinal de menu/dono) no
   registro operacional e na base própria de validação — é esse sinal
   que alimenta a priorização do dia seguinte.
