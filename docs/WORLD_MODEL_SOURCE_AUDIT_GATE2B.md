# World Model Gate 2b — auditoria de fontes e decisão de rota

**Data:** 2026-12-16
**Base auditada:** `main` @ `f761c5cd` (código versionado; nenhuma escrita em produção)
**Decisão:** conversor evento→observação para USGS/EONET atrás das flags
existentes. **Nenhuma fonte `osiris_*` é classificada global/pública por
esta auditoria**, e nada é ligado em produção por esta fatia: sem
`JARVIS_WORLD_MODEL_INGESTION_ENABLED`, sem allowlist nova em `render.yaml`,
sem DDL.

## O problema

A ingestão do World Model (`app/application/services/world_model_ingestion.py`)
só recebe `IntelligenceObservation`. As fontes da allowlist antiga proposta,
`usgs_earthquakes` e `nasa_eonet`, só existem como `IntelligenceEvent`
(`app/adapters/infrastructure/intelligence/public_intelligence_adapter.py` e
rotas de eventos do `app/adapters/infrastructure/intelligence/osiris_rest_adapter.py`).
Ligar a allowlist antiga resultaria em 100% quarantine e 0 projeções.
Observações hoje só vêm de `osiris_flights`, `osiris_maritime`,
`osiris_satellites`, `osiris_cctv` e, condicionalmente (entrypoint + área
configurados), `gods_eye_view`.

## Auditoria `osiris_*` (licença, escopo, origem)

Origem comum: agregador terceiro `https://osirisai.live` (padrão no código,
ligado por padrão salvo `JARVIS_OSIRIS_ENABLED` desligado), repositório
`simplifaisoul/osiris`. O adaptador é somente leitura, com rotas fixas e
limites de tamanho, mas os `license_or_terms` gravados na evidência são
strings descritivas escritas no próprio adaptador — não são licença
verificada do agregador nem dos datasets upstream. A evidência de toda
observação OSIRIS aponta para o repositório do agregador, não para o
registro upstream. Classificar qualquer `osiris_*` como GLOBAL/PUBLIC na
`SourceScopePolicy` afirmaria um direito de redistribuição pública que o
código não comprova; pela regra fail-closed do ADR-007
(`docs/architecture/ADR-007-world-model-identity-and-observation-projection.md`),
ausência de classificação comprovada é quarantine, não fallback global.
O ADR-003 (`docs/architecture/ADR-003-osiris-gods-eye-provider-integration.md`)
já registrava o mesmo princípio para datasets: licença de código não
relicencia dataset.

| Fonte | O que projeta | Risco para escopo global |
|---|---|---|
| `osiris_flights` | Aeronaves ADS-B (OpenSky/comunidade), incl. buckets privado/militar, callsign, registro, squawk | Rastreamento de entidade; termos upstream não verificados |
| `osiris_maritime` | Portos/chokepoints (referência estática, estimativas do provedor) + navios AIS (MMSI/IMO/destino) | Sem licença upstream identificada p/ referência nem AIS; ver abaixo |
| `osiris_satellites` | Posições propagadas de TLE CelesTrak | Propagação do provedor, não verificada; termos não auditados |
| `osiris_cctv` | Diretório de câmeras **com `stream_url` nos atributos** | Projetar em escopo global republicaria URLs de stream de operadores terceiros |
| `gods_eye_view` | Observações via MCP local condicional | Depende de runtime local e termos por dataset; fora do worker no Render |

### Candidato mínimo `osiris_maritime`: não aprovado

Era o candidato de menor sensibilidade aparente (portos são referência
estática), mas a auditoria no código reprova como primeira fonte global:

1. **Licença/origem não comprovadas:** os termos gravados dizem apenas que
   figuras estáticas "permanecem estimativas do provedor"; nenhum dataset
   upstream nem licença é identificado para portos/chokepoints, e a parte
   AIS não nomeia provedor. Não há base para PUBLIC/compartilhável.
2. **Identidade instável:** `entity_id` de porto/chokepoint é o nome
   (`row.get("name")`); renomear ou colidir nomes funde/divide entidades.
3. **Churn sem dedup:** `observed_at` é o timestamp do payload (ou o
   instante da coleta) para dado estático; cada ciclo do worker mintaria
   snapshot e projeção novos dos mesmos portos, sem replay idempotente.
4. **Escopo misto na mesma fonte:** a mesma `source_id` mistura referência
   estática com AIS de navios (MMSI/IMO/destino) — não dá para aprovar
   "só portos" pela allowlist atual, que classifica por `source_id`.

Conclusão: `osiris_maritime` só volta à pauta com licença upstream
documentada, identidade estável, `observed_at` semântico e separação
portos×AIS. Até lá, quarantine é o comportamento correto.

## Viabilidade USGS/EONET evento→observação

- **Origem oficial e já coletada:** feeds diretos USGS (GeoJSON) e NASA
  EONET (API v3), já normalizados como eventos e já persistidos no
  histórico de eventos. A fatia não adiciona rede, provedor nem credencial.
- **Termos no código:** USGS — feed público, reter atribuição e URL da
  fonte; EONET — metadados da API, verificar termos da fonte linkada antes
  de redistribuir. A conversão preserva a evidência verbatim (atribuição,
  publisher, `license_or_terms`, URL do evento), inclusive a variante
  "via OSIRIS" quando o evento vencedor da deduplicação vem do agregador.
  Ressalva EONET: o que projeta é metadado (título, categoria, posição,
  resumo truncado), não o dataset linkado; redistribuição externa além do
  World Model interno continua exigindo a verificação dos termos linkados.
- **Sem PII nem rastreamento de entidade:** terremoto e evento natural são
  fenômenos públicos, não pessoas/veículos/câmeras.
- **Identidade já canônica:** adaptador público e OSIRIS derivam o mesmo
  `event_id` do id do provedor, então a entidade é estável entre rotas.
- **Idempotência desenhável:** `observed_at` = tempo do evento (não da
  coleta) faz replay virar `duplicate`; `observation_id`
  content-addressed faz revisão upstream (magnitude corrigida) e variante
  de evidência (direto × OSIRIS) virarem snapshot novo da mesma entidade,
  nunca `idempotency_conflict` silencioso.

## Fatia implementada

- `app/domain/intelligence/event_observations.py` — conversor puro:
  só `usgs_earthquakes`→`earthquake` e `nasa_eonet`→`natural_event`
  (entity_type fixo por fonte; categoria vira atributo); evento sem tempo
  de evento não converte; evidência com `source_id` divergente é
  rejeitada; magnitude não finita é omitida; resumo trunca em 1000 chars
  (contrato de atributos; texto completo fica no histórico de eventos).
- `app/application/services/intelligence_recurring_worker.py` — conversão
  dentro de `_ingest_world_model`, ou seja, só quando a ingestão já está
  composta pelas flags existentes. Collector, report e histórico não
  mudam; sem as flags, comportamento histórico byte a byte. Métrica nova
  `event_observations_converted` nas métricas do ciclo.
- Conversão não concede escopo: fonte convertida fora da allowlist
  quarentena como qualquer outra.

## Etapa 2 de flags (proposta, só após evidência da etapa 1)

Pré-condição: worker + histórico ligados (etapa 1) com ciclos completando
e esta fatia na `main` deployada. Aí, nesta ordem, um deploy por variável:

1. `JARVIS_WORLD_MODEL_GLOBAL_SOURCES=usgs_earthquakes,nasa_eonet`
2. `JARVIS_WORLD_MODEL_INGESTION_ENABLED=true`

Verificação no primeiro ciclo: métricas `world_model` no run do worker com
`event_observations_converted > 0`, `inserted > 0` e `quarantined`
correspondente às observações `osiris_*` não allowlistadas; no ciclo
seguinte, os mesmos eventos devem virar `duplicate` (não `inserted` de
novo). Reversão: `JARVIS_WORLD_MODEL_INGESTION_ENABLED=false` (histórico e
worker seguem intactos). Não incluir nenhum `osiris_*` nem `gods_eye_view`
na allowlist sem nova auditoria.
