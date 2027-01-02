# ADR-007 — World Model: identidade canônica e projeção temporal

- **Status:** Accepted — aprovação arquitetural explícita registrada em 2026-12-06; critério-alvo C1-WORLD-MODEL fechado como `verified` em 2026-12-26 (seção 13), sem reabertura de gate. Camadas seguintes (assertions/change events/estado atual, HMAC) são critérios próprios, não pendência deste ADR
- **Data:** 2026-11-24
- **Depende de:** ADR-002 e ADR-004
- **Pré-requisito do roadmap:** C0-CAPABILITY-MAP, C0-GAPS-RECORDED e C0-NO-NAME-BASED-COMPLETION (verified em `docs/STATUS.md`)
- **Critério-alvo:** C1-WORLD-MODEL
- **Escopo:** primeiro incremento verificável da Fase 1 do Cognitive Roadmap

## 1. Contexto e estado comprovado

O ledger de docs/STATUS.md registra os três critérios C0 como verified no commit 9ad37374465c25a40f9bf3ceb51fa9889622aae9, com os três checks correspondentes. Na main da época (2026-11-24), C1-WORLD-MODEL era o próximo critério pendente. Este ADR propôs o contrato que faltava; o fechamento posterior do C1 está registrado na seção 13 (2026-12-26) e no ledger de critérios de `docs/STATUS.md`.

Há componentes reutilizáveis, mas nenhum deles isoladamente satisfaz o contrato de C1:

1. IntelligenceObservation é um snapshot provider-specific com source_id, entity_type, entity_id, observed_at, posição, atributos limitados e evidências. Não contém scope_id, identidade canônica ou semântica de confiança.
2. intelligence_observation_snapshots já preserva snapshots append-only, com observed_at separado de ingested_at e chave idempotente por fonte, tipo, entidade, instante e hash. ADR-004 já define esse histórico; C1 não deve criar uma segunda cópia da evidência.
3. IntelligenceRecurringWorker coleta e persiste IntelligenceReport sob lease com fencing, mas não projeta as observações para entidades ou relações.
4. GraphStorePort é o contrato do grafo OSINT. Sua implementação é SQLite, permite exclusão de nós/arestas e usa IDs derivados de tipo, seletor e escopo. Node não preserva proveniência temporal da observação; Edge.confidence deriva de heurística do pivô, não da confiabilidade da fonte ou da resolução de identidade. Não deve ser promovido diretamente a fonte canônica do World Model.
5. Existem dois módulos com uma classe chamada SupabaseIntelligenceHistoryAdapter: supabase_intelligence_history.py implementa IntelligenceHistoryRepository e é usado pelo worker; supabase_intelligence_history_adapter.py oferece persist_batch/load_latest e é usado pelas rotas Desktop. Ambos escrevem nas tabelas de ADR-004. A implementação C1 deve reutilizar um contrato de aplicação comum e não introduzir um terceiro escritor de histórico.

A lacuna não é falta de um grafo local: é a ausência de uma fronteira explícita entre observação de fonte, identidade canônica, afirmação temporal e estado materializado.

## 2. Decisão proposta

### 2.1 Separar observação, identidade e estado

- IntelligenceObservation continua sendo a observação imutável emitida pelo provider.
- Entity representa uma entidade canônica dentro de um escopo.
- EntityIdentity representa um identificador observado ou uma chave canônica, sempre com namespace e semântica explícita.
- Observation referencia o snapshot de origem, sem copiar novamente o payload bruto.
- StateAssertion representa uma afirmação temporal sobre um atributo ou estado.
- Relationship representa uma afirmação tipada entre duas entidades.
- EvidenceReference aponta para o snapshot e sua proveniência.
- ChangeEvent registra a alteração produzida na projeção do World Model.

Esses contratos devem ser imutáveis na camada de domínio. A projeção atual pode ser reconstruída a partir das observações e afirmações append-only.

### 2.2 Identidade determinística e aliases

1. O ID canônico é determinístico dentro de scope_id e deriva de uma chave explícita (scope_id, canonical_namespace, canonical_key).
2. O par (source_id, entity_type, entity_id) é uma identidade provider-specific. Ele não autoriza, por si só, fusão com outro provider.
3. Um identificador só pode ser usado como chave compartilhada quando seu namespace estiver declarado como estável e sua semântica de unicidade for conhecida.
4. IP, MAC, nome, coordenada e outros identificadores reutilizáveis ou temporais são aliases observados, não chaves globais. Devem preservar origem e validade quando conhecida.
5. Uma colisão, cardinalidade ambígua ou conflito de escopo impede a fusão automática.
6. Correspondências probabilísticas geram IdentityCandidate com evidências, método, versão e score; permanecem candidatas até uma regra determinística ou revisão explícita. Score não é autorização para fundir.
7. Todo ID, alias, relação e consulta inclui scope_id. Nenhuma resolução atravessa escopos implicitamente.

O scope_id do grafo OSINT é atualmente orientado a casos. Sua equivalência com tenant, usuário, dispositivo ou ambiente ainda precisa ser decidida; não deve ser reutilizada sem mapeamento explícito.

### 2.3 Semântica de confiança

Não usar um único número para representar conceitos diferentes. O contrato deve preservar, quando disponíveis:

- source_reliability: confiabilidade atribuída à fonte por política versionada;
- observation_confidence: confiança declarada ou calculada sobre a observação;
- identity_match_confidence: confiança do vínculo entre o identificador observado e a entidade canônica;
- assertion_confidence: confiança da afirmação temporal.

Cada valor é finito e limitado a [0, 1], acompanhado de método e versão. Valor desconhecido permanece null; não deve virar 1.0 por conveniência. A confiança heurística de Edge/pivô do grafo OSINT não é substituta para essas dimensões.

### 2.4 Semântica temporal e contraditório

- observed_at é o instante informado pela fonte.
- ingested_at é atribuído pelo banco no recebimento.
- valid_from e valid_to são opcionais e só existem quando a fonte ou regra consegue sustentá-los.
- Observações atrasadas ou reordenadas entram no histórico, mas não podem regredir silenciosamente a projeção atual.
- Duas afirmações incompatíveis permanecem preservadas com suas evidências; o sistema não escolhe uma silenciosamente nem apaga a outra.
- Correções são novas evidências/afirmações. O histórico de origem não recebe UPDATE ou DELETE pela aplicação.

A regra de estado atual deve considerar semântica temporal e proveniência, não apenas a ordem de chegada.

## 3. Persistência proposta

PostgreSQL/Supabase permanece a primeira persistência, conforme o roadmap. Não introduzir Neo4j ou outro banco de grafos antes de medir consultas, volume e custo.

O desenho lógico inicial pode ser materializado em:

| Estrutura lógica | Responsabilidade |
|---|---|
| world_entities | projeção rebuildable de entidades canônicas por escopo |
| world_entity_identities | namespaces, aliases, validade e método de resolução |
| world_observation_links | vínculo idempotente entre entidade e snapshot existente |
| world_assertions | estado e relações tipadas, com tempo, confiança e evidência |
| world_identity_candidates | candidatos ambíguos sem fusão automática |
| world_change_events | histórico append-only das mudanças da projeção |

A divisão física final deve ser validada pelos padrões de consulta; a tabela não é autorização para criar todas as estruturas de uma vez.

Invariantes obrigatórias:

- scope_id participa das chaves únicas e das relações entre tabelas.
- world_observation_links referencia a chave natural já única de intelligence_observation_snapshots: (source_id, entity_type, entity_id, observed_at, content_hash).
- Repetir o mesmo snapshot e a mesma versão do projetor não cria uma segunda projeção.
- A tabela de entidades é uma projeção reconstruível; observações, afirmações e eventos são a trilha de evidências.
- Índices iniciais cobrem (scope_id, entity_id, observed_at DESC) e lookup de identidade por escopo/namespace/hash. Índices adicionais dependem de EXPLAIN ANALYZE com volume representativo.
- Conteúdo sensível segue SensitivityPolicy e o armazenamento sensível existente. CPF em texto claro, tokens e segredos não entram no grafo geral.
- Todas as tabelas têm RLS e grants explícitos. O cliente é server-side; não usar anon/authenticated nem fallback para cliente público. Como service_role pode ignorar RLS, os grants SQL continuam sendo a fronteira efetiva.
- Cada escrita da projeção precisa identificar `projector_id` e `projector_version` imutáveis e usar chaves de idempotência determinísticas nas relações, afirmações e eventos. A chave deve incluir escopo, snapshot de origem, versão do projetor e identidade/hash da saída conforme o tipo de registro.
- Reexecutar o mesmo snapshot com a mesma versão do projetor não pode duplicar links, afirmações nem `world_change_events`. Uma nova versão do projetor representa uma revisão distinta, que precisa ser reconstruída/validada e promovida deliberadamente; não pode sobrescrever silenciosamente a projeção ativa nem duplicar eventos visíveis.

world_entities pode ser atualizado somente pela transação/RPC controlada do adapter de projeção. A trilha de evidências permanece append-only. A projeção deve poder ser descartada e reconstruída sem perder informação.

## 4. Integração de aplicação

Criar um WorldModelRepository port e um WorldModelProjector determinístico, sem chamadas de rede ou LLM. O projetor recebe observações normalizadas, resolve apenas namespaces explicitamente permitidos e produz um delta idempotente.

A primeira composição usa o caminho existente:

1. IntelligenceRecurringWorker adquire e renova o lease existente.
2. O collector produz IntelligenceReport.
3. O IntelligenceHistoryRepository persiste os snapshots de origem.
4. O projetor aplica a projeção no mesmo scope_id e registra resultado/erro sem apagar o histórico já persistido.
5. Um replay do relatório ou snapshot pode repetir a projeção com segurança.

Não criar outra fila, scheduler ou worker para o C1. O adapter Desktop deve convergir para o mesmo contrato de aplicação antes de duplicar a projeção. A falha do projetor deve ser observável como execução parcial e recuperável por replay idempotente.

## 5. Testes de aceitação obrigatórios

Executar contra PostgreSQL descartável, sem DDL no Supabase de produção:

1. Mesmo snapshot repetido: uma projeção por escopo e versão.
2. Duas fontes com a mesma chave canônica aprovada: uma entidade e duas evidências.
3. IDs provider-specific iguais em fontes diferentes, sem namespace compartilhado: entidades separadas.
4. IP/MAC/nome/posição ambíguos ou reutilizados: nenhum merge automático.
5. Observações atrasadas e reordenadas: histórico preservado e estado atual não regredido.
6. Payloads conflitantes no mesmo instante: variantes e evidências preservadas.
7. Atributos opcionais ausentes: nenhum valor inventado.
8. Escopos diferentes: nenhuma identidade ou relação cruzada.
9. Dados sensíveis: rejeição, HMAC ou store apropriado; nunca texto claro no grafo geral.
10. Replay integral das evidências: mesma projeção e mesmos IDs.
11. Falha após persistir o histórico e antes da projeção: replay conclui sem duplicação.
12. Cliente admin ausente ou grants insuficientes: falha fechada, sem fallback público.
13. Replay do mesmo snapshot e da mesma versão do projetor mantém os mesmos links, afirmações e IDs de change event; uma versão nova gera revisão identificável sem mutar os snapshots de origem.

O critério C1-WORLD-MODEL só pode ser registrado como concluído quando o teste integrado provar consulta por escopo, replay, proveniência, confiança e reconstrução a partir das evidências.

## 6. Alternativas consideradas

- Promover SQLiteGraphStore a fonte canônica: rejeitada. É local, permite exclusão e não modela o histórico de observações, aliases temporais ou dimensões de confiança exigidas.
- Converter diretamente cada IntelligenceObservation em Node OSINT: rejeitada. Perderia a distinção entre ID provider-specific e identidade canônica, além de tratar confiança de pivô como confiança da observação.
- Criar uma segunda tabela de snapshots: rejeitada. ADR-004 já é o histórico de origem; a projeção deve referenciá-lo.
- Adicionar banco de grafos agora: adiada até existirem consultas e benchmarks que justifiquem o custo operacional.
- Fusão probabilística automática: rejeitada. Ambiguidade deve permanecer explícita.

## 7. Segurança, migração e rollout

- Nenhuma migração, segredo, flag ou serviço de produção é alterado por este ADR.
- Implementação inicial deve usar fixtures e PostgreSQL descartável.
- **Reconciliação de versões/nomes (auditoria read-only 2026-11-24):** os 31 arquivos SQL locais correspondem exatamente às 31 entradas retornadas pelo ledger remoto, incluindo `20261103184307_20261103100304_intelligence_history.sql`. A issue #732 permanece aberta: a correspondência de versão/nome não comprova comparação completa de schema, validação descartável, Supabase Preview nem plano de rollback. Nenhuma migração foi aplicada ou reparada nesta execução.
- **Auditoria read-only de privilégios (2026-11-24):** as duas tabelas ADR-004 têm RLS habilitado e nenhuma policy em `pg_policies`; `service_role` possui somente SELECT/INSERT; `anon`, `authenticated` e `PUBLIC` não possuem privilégios. `UPDATE`, `DELETE` e `TRUNCATE` estão negados para os roles verificados.
- **Evidência operacional (2026-11-24):** `intelligence_event_snapshots`, `intelligence_observation_snapshots` e `jarvis_intelligence_worker_runs` têm zero linhas; o registro singleton de lease está sem `worker_id` e `lease_expires_at`. O schema e os grants estão comprovados, mas não há evidência de ciclo recorrente ou ingestão real no momento.
- Qualquer flag C1 deve nascer desabilitada e só ser ativada após revisão, CI, teste de integração e evidência operacional.
- Não habilitar captura contínua de câmeras/RTSP como parte do C1. Câmeras entram depois como fontes de IntelligenceObservation, respeitando consentimento, origem, limites e orçamento.

## 8. Decisões que exigem revisão antes do código

1. Qual é a semântica canônica de scope_id (tenant, usuário, ambiente, dispositivo, caso) e como ela se relaciona ao escopo OSINT?
2. Quais namespaces de identidade podem ser compartilhados entre fontes e quais permanecem provider-specific?
3. Qual política versionada atribui confiabilidade às fontes e como scores probabilísticos serão calibrados?
4. A projeção atual será uma tabela rebuildable, view ou materialized view? Quais consultas precisam ser atendidas no primeiro slice?
5. Como retenção, exclusão por solicitação e dados sensíveis se aplicam à projeção sem violar a trilha de evidências?
6. Como validar em ambiente descartável/preview a reconciliação de versões já alinhada, incluindo comparação de schema, Supabase Preview e rollback?
7. Como `projector_id`, `projector_version` e as chaves de idempotência serão persistidos e como uma nova versão será reconstruída, comparada e promovida sem duplicar eventos?

8. Qual é a classificação de escopo/visibilidade do snapshot antes da projeção? Hoje `IntelligenceObservation` e `intelligence_observation_snapshots` não carregam `scope_id`, `owner_id` nem classificação de visibilidade; o worker recorrente usa lease singleton e chama o collector sem principal ou escopo. Definir explicitamente quais fontes produzem observações globais compartilháveis e quais são tenant/user/case-scoped, como o escopo é atribuído antes da persistência, e se um snapshot global pode ser ligado a múltiplos escopos. Nunca inferir escopo por `source_id`, `worker_id`, host ou nome da fonte, nem permitir que um snapshot privado seja consultado por outro escopo por meio de um link do World Model.

## 9. Próximo incremento após aceitação

Depois da revisão deste ADR, implementar primeiro os contratos de domínio e o projetor puro com testes determinísticos. Em seguida, implementar o adapter/migração PostgreSQL e só então conectá-lo ao worker existente. Nenhum desses passos deve marcar C1 como concluído antes do teste integrado e do registro de evidência em docs/STATUS.md.


## 10. Revalidação read-only — 2026-11-26

A revalidação foi feita contra `main @ 5359b02505b28751bec4da780bfd3e5951c2f687` e o projeto Supabase ativo, sem DDL/DML, alteração de migration ledger ou escrita de dados.

- **Migrações:** 31 arquivos SQL em `supabase/migrations` e 31 entradas no ledger remoto; pareamento exato `(version, name)` = **31/31**, sem itens locais ou remotos exclusivos. Isso resolve apenas a correspondência de nomes/versões; não fecha a issue #732, pois equivalência schema-a-schema, Supabase Preview e rollback continuam sem evidência suficiente.
- **Idempotência da origem:** a tabela `intelligence_observation_snapshots` possui a constraint única `(source_id, entity_type, entity_id, observed_at, content_hash)`, correspondente ao `on_conflict` usado pelo adapter atual. A chave não contém escopo, pois a tabela de origem também não tem coluna de escopo.
- **Privilégios:** RLS habilitado nas duas tabelas de snapshots; nenhuma policy aparece em `pg_policies`. `service_role` possui SELECT/INSERT; `anon`, `authenticated` e `PUBLIC` não aparecem com privilégios nessas tabelas. O owner `postgres` mantém privilégios administrativos. As cinco RPCs do worker de inteligência existem e EXECUTE está concedido a `service_role` e `postgres`.
- **Runtime:** `intelligence_event_snapshots`, `intelligence_observation_snapshots` e `jarvis_intelligence_worker_runs` continuam com zero linhas. O lease singleton está sem `worker_id` e sem `lease_expires_at`. Portanto, a infraestrutura SQL está presente, mas não há evidência de ciclo recorrente ou ingestão operacional.
- **Contrato de escopo:** a inspeção de `IntelligenceObservation`, `collect_live_intelligence` e `IntelligenceRecurringWorker` confirma que o contrato não recebe escopo/principal e que o worker executa coleta global sob lease singleton. O projetor não pode inventar `scope_id`; a política de visibilidade e a atribuição do escopo precisam ser definidas na origem ou em um vínculo de escopo explicitamente autorizado antes de habilitar projeção.

### Fonte complementar já escopada: observações de ambiente Android/Desktop

A tabela existente `jarvis_environment_observations` é uma fonte distinta do histórico da Universal Intelligence e tem um contrato de escopo mais explícito: `user_id`, `device_id`, `source_device_type`, `observation_type`, `observed_at`, `received_at` e `expires_at`. A rota de ingestão valida a identidade do JWT contra o usuário autenticado, grava o `user_id` derivado do servidor e a rota de leitura filtra pelo mesmo usuário. Localização e uso de aplicativos exigem opt-in explícito; a validação limita payloads e proíbe campos de credenciais.

Snapshot read-only em 2026-11-26: **4.840 registros**, um usuário e um dispositivo; 2.254 `presence`, 2.238 `network_snapshot`, 96 `location_snapshot` e 252 `app_usage_snapshot`. O registro mais recente foi recebido em **2026-11-16 19:37:52 UTC** e todos os 4.840 registros estão expirados segundo `expires_at`. A API os classifica como `stale`; isso não comprova exclusão física nem retenção intencional, portanto a política de retenção continua pendente.

A tabela tem RLS habilitado, sem policies; `service_role` tem SELECT/INSERT e a aplicação aplica o filtro por `user_id`. Como `service_role` ignora RLS, essa autorização no servidor é uma fronteira crítica e não pode ser omitida em novos consumidores. Esta fonte pode informar um mapeamento explícito para escopo de usuário/dispositivo, mas não define o escopo de observações globais da Universal Intelligence nem autoriza importar payload bruto de localização/uso para o World Model. O projetor deve consumir apenas fatos mínimos permitidos, preservando consentimento e validade temporal.

A pendência C1 permanece arquitetural: definir a semântica de escopo/visibilidade na origem, além das decisões já listadas na seção 8. Nenhum dado foi escrito e nenhuma capacidade foi marcada como concluída.

## 11. Resolução arquitetural aprovada — 2026-12-06

**Decisão:** os oito critérios desta seção foram aprovados explicitamente pelo responsável pelo projeto em 2026-12-06. Esta aprovação aceita a direção arquitetural e autoriza sua implementação incremental por PRs. Não autoriza migrations/DDL, alterações de grants, flags, segredos ou dados de produção. As regras abaixo são normativas para a implementação; qualquer desvio que altere escopo, visibilidade, isolamento ou retenção exige novo ADR ou revisão formal.

### 11.1 Taxonomia de escopo

Adotar classes explícitas e IDs opacos:

- `global`: observações públicas que uma política de fonte server-side classificou expressamente como compartilháveis;
- `tenant`, `user`, `device`, `site` e `case`: observações privadas/restritas, cada uma identificada por um ID opaco;
- `quarantine`: observações sem classificação ou autoridade suficiente. Não é um escopo consultável e não pode gerar entidade canônica.

As classes não formam hierarquia implícita. Pertencer a um usuário não concede acesso automático ao escopo do dispositivo, tenant, site ou caso. Qualquer relação entre escopos exige vínculo explícito e autorização server-side. O identificador deve ser representado como par tipado (classe, ID opaco), não por parsing de strings livres.

### 11.2 Autoridade para atribuir escopo e visibilidade

Criar uma política server-side versionada de classificação de fonte (`SourceScopePolicy`), controlada pelo backend, com no mínimo: `source_id`, classe de escopo permitida, classificação de visibilidade, versão da política, permissão de projeção, namespaces compartilháveis e política de retenção.

- Payload de provider nunca pode fornecer ou sobrescrever `scope_id`, `owner_id`, visibilidade ou grants.
- Uma fonte só recebe escopo `global` quando a política server-side a classifica explicitamente como pública e compartilhável.
- Fonte privada exige principal autenticado e vínculo de tenant/usuário/dispositivo obtido de contexto confiável do servidor.
- O worker singleton atual só pode projetar fontes explicitamente globais. Se uma fonte exigir escopo privado e não houver principal/contexto confiável, a observação vai para quarentena e não é projetada.
- Ausência, conflito ou expiração da política resulta em quarentena, nunca em fallback global.

O contexto confiável deve ser um objeto tipado criado na fronteira de autenticação/política. Não aceitar `scope_id` arbitrário de caller genérico como prova de autorização.

### 11.3 Compartilhamento e isolamento entre escopos

Manter a regra default: identidade canônica é isolada por escopo; fusão entre escopos é desabilitada.

- Identidade provider-specific usa o par estruturado (`source_id`, `entity_type`) e o ID do provider; os componentes devem ser codificados sem ambiguidade antes do digest.
- Identidade compartilhada só é permitida em namespace explicitamente allowlisted por política versionada, dentro do mesmo escopo.
- Um snapshot `global` pode ser referenciado de forma read-only por outro escopo apenas por uma referência explícita de evidência pública. Isso não funde automaticamente a entidade global com uma entidade privada nem permite que dados privados alterem o registro global.
- Snapshot privado nunca pode ser referenciado por outro escopo. Consultas e joins devem validar o escopo de cada lado.
- Correspondência probabilística permanece `IdentityCandidate`; score não concede permissão de fusão.

### 11.4 Confiança, identificadores sensíveis e tempo

Manter quatro dimensões independentes: confiabilidade da fonte, confiança da observação, confiança do vínculo de identidade e confiança da afirmação. Cada valor é nullable, finito e limitado a [0, 1], acompanhado de método e versão da política. Ausência de valor permanece `null`; não assumir confiança perfeita.

Identificadores de baixa entropia ou sensíveis não devem usar SHA-256 simples como proteção contra enumeração. A fronteira de identidade deve aplicar HMAC com segredo versionado, ou encaminhar o valor ao armazenamento sensível existente. Sem chave/política adequada, não emitir claim compartilhável nem persistir o identificador em claro no World Model.

Normalizar instantes para UTC na geração de IDs/chaves de idempotência. Preservar `observed_at` como tempo informado pela fonte e gerar `ingested_at` no banco. `valid_from`/`valid_to` só são preenchidos quando sustentados pela fonte ou por regra documentada. Dados atrasados e contraditórios são preservados; não substituir estado atual apenas por ordem de chegada.

### 11.5 Persistência e promoção de versões

Manter PostgreSQL/Supabase e reutilizar os snapshots ADR-004. A primeira migration deve conter somente estruturas necessárias ao slice aceito; a lista da seção 3 é um modelo lógico, não uma obrigação de criar todas as tabelas de uma vez.

A projeção deve ser rebuildable e identificada por `projector_id` e `projector_version`. A chave idempotente deve incluir escopo, referência natural do snapshot, versão do projetor e identidade/saída relevante. Uma versão nova produz revisão isolada; comparação e promoção para estado ativo são explícitas. Não sobrescrever silenciosamente a projeção ativa nem duplicar eventos visíveis.

A validação de migration exige PostgreSQL descartável em CI, comparação schema-a-schema e Supabase Preview quando disponível, além de plano de rollback. A correspondência de nomes/versões do ledger não substitui essas verificações. Nenhuma migration de produção é autorizada por este ADR.

### 11.6 Retenção e exclusão

Cada fonte precisa de política de retenção e classificação de sensibilidade antes de ser habilitada para projeção. Sem política definida, usar quarentena. Referências do World Model não duplicam payload bruto. Expiração deve retirar dados da projeção consultável conforme política; pedidos de exclusão e obrigações legais devem acionar o procedimento de eliminação do armazenamento de origem/sensível e tombstones auditáveis quando aplicável. O caráter append-only não é justificativa para reter dado pessoal contra uma obrigação de exclusão.

### 11.7 Critérios para aceitar este ADR

A revisão arquitetural deve confirmar ou alterar explicitamente cada item abaixo:

1. Taxonomia de escopos e ausência de hierarquia implícita.
2. Autoridade server-side de `SourceScopePolicy` e quarentena fail-closed.
3. Isolamento entre escopos; referências públicas read-only sem fusão entre escopos.
4. Namespaces compartilhados allowlisted e versionados.
5. Confiança multidimensional e tratamento de identificadores de baixa entropia/sensíveis.
6. Semântica temporal UTC, ingestão e contradições.
7. Estratégia mínima de persistência, idempotência, reconstrução e promoção de versões.
8. Retenção, exclusão e validação de migrations em ambiente descartável/Preview.

**Após a aprovação:** ADR-007 está Accepted. Nenhum worker recebe permissão nova por consequência deste ADR; nenhum escopo é inferido; nenhuma migration ou integração de produção é habilitada sem processo próprio de revisão e rollout. Todo incremento deve manter `scope_id` obrigatório e nunca tratar sua presença como prova de autorização.

## 12. Política de confiança do produtor — aprovada em 2026-12-26

Resolve a decisão 3 da seção 8 para as duas fontes públicas projetadas
(`usgs_earthquakes`, `nasa_eonet`), sem DDL e sem backfill:

- `source_reliability = 0.95`, método `official-public-feed`, versão `1`
  — valor de política declarada (feeds oficiais das agências
  responsáveis), versionado; recalibração futura é nova versão, nunca
  reescrita silenciosa de perfis armazenados.
- `observation_confidence` = completude ponderada do registro, método
  `weighted-record-completeness`, versão `1`: bloco essencial
  (identidade, título, URL, categoria, instante do evento) pesa 0,50;
  os opcionais relevantes somam 0,50 (USGS: localização 0,25, magnitude
  0,20, unidade 0,05 — unidade só conta com magnitude; EONET:
  localização 0,30, resumo 0,20). Registro completo = 1,0; cada campo
  opcional ausente reduz exatamente o seu peso.
- `identity_match_confidence` e `assertion_confidence` permanecem
  `null` até existirem resolução de identidade e afirmação pontuadas.
- O perfil é declarado pelo produtor na conversão evento→observação
  (`app/domain/intelligence/confidence_policy.py`), persiste no JSONB
  do payload da evidência ADR-004 e é exposto em
  `WorldModelSnapshotView.confidence`, lido de volta do payload com
  validação de chave natural e hash semântico. Snapshots legados sem
  perfil expõem `null` (desconhecido), sem backfill de scores.
- O perfil integra o conteúdo semântico (hash e `observation_id`
  content-addressed): replay com a mesma política é duplicata
  idempotente; mudança de política/completude é novo snapshot, nunca
  conflito de idempotência contra o perfil anterior.

## 13. Fechamento do C1 — decisão aprovada em 2026-12-26

O responsável pelo projeto aprovou em 2026-12-26 o fechamento do critério
`C1-WORLD-MODEL` sobre o slice identidade + evidência + confiança +
reconstrução, provado ponta a ponta pelas PRs #958 (perfil de confiança,
merge `bf40a4e`), #959 (política do produtor USGS/NASA da seção 12, merge
`f84037f`), #960 (consulta por escopo com proveniência e confiança, merge
`7c801402`) e #962 (aceitação dos itens 2/5/10/11/12 da seção 5 e
reconstrução integral determinística, merge `a67ad4ce`), todas com os três
checks obrigatórios verdes. As evidências imutáveis estão no ledger de
critérios de `docs/STATUS.md`.

Decisões registradas neste fechamento:

- **Assertions, change events e estado atual por entidade ficam fora do
  C1** e passam a ser o próximo critério. A projeção do slice atual é link
  de identidade por snapshot com evidências preservadas; afirmações
  temporais tipadas, trilha de change events e materialização de estado
  atual (itens 5, 6 e 13 da seção 5 em leitura literal) são a camada
  seguinte, com desenho e DDL próprios. Nada disso é declarado como
  entregue pelo C1.
- **HMAC de identificadores sensíveis (item 9 da seção 5) é pendência
  conhecida.** O slice atual não emite claim sensível nem de baixa entropia
  (fontes públicas USGS/NASA, identidade provider-specific), então o digest
  SHA-256 simples vigente não protege identificador sensível nenhum. Antes
  de qualquer fonte com identificador sensível entrar, a fronteira de
  identidade deve aplicar HMAC com segredo versionado ou encaminhar ao
  armazenamento sensível, conforme a seção 11.4.
- A política de confiança aprovada é a da seção 12
  (`source_reliability = 0.95`, método `official-public-feed`, versão `1`;
  `observation_confidence` por completude ponderada; identidade e asserção
  `null`).

## 14. Próximo critério WM-FACT-LINKS-01 — desenho aprovado em 2026-12-26

O responsável pelo projeto aprovou em 2026-12-26 o desenho do critério
`WM-FACT-LINKS-01` (subcritério de fechamento da Fase 1, sem renumerar
C2–C8): dado o fluxo contínuo de notícias de áreas diferentes que o
Jarvis desktop já traz, registrar afirmações tipadas e mudanças de
estado, propor ligações entre fatos com método declarado, julgar cada
ligação contra evidência contrária e cobertura, e responder o que está
ligado, o que está desligado e o que não dá para saber — sempre com
proveniência e confiança por dimensão. Ligação sem evidência auditável
não existe; desconexão é resultado registrado, não ausência de registro.

Correção do responsável registrada no desenho: **as fontes não são
fixas**. Não há lista fechada de fontes aprovada uma a uma nem ordem de
saída de quarentena; o desktop já traz notícias continuamente e o que
falta é a inteligência para ligar inúmeras notícias. Fonte nova se
registra dinamicamente e conquista confiança pelo próprio histórico.

Decisões aprovadas (A2 + B1 + C1):

- **A2 — LLM extrai e propõe, determinístico julga.** O LLM pode extrair
  afirmações do texto e propor ligações candidatas citando evidência
  existente; nunca atribui força, nunca promove status, nunca escreve
  assertion de fato. Sem citação válida, a proposta é descartada e o
  descarte fica registrado. Causalidade fica fora do critério: a
  relação mais forte é `affects_candidate`.
- **B1 — fonte desconhecida nasce com `source_reliability = 0,20`**
  (método `source-class-default`, versão `1`) em quarentena de
  confiança: entra como evidência, mas não sustenta ligação `supported`,
  não corrobora ninguém e não vira estado atual vigente; sai por
  histórico limpo. Defaults por classe: oficial 0,90, mídia
  estabelecida 0,60, agregador 0,50, social 0,30, desconhecida 0,20,
  com teto por classe para reputação aprendida. Quarentena é estado de
  confiança, não porta de entrada; escopo e autorização de leitura
  continuam fail-closed.
- **C1 — desenho das tabelas aprovado, migration só após prova em
  descartável.** Persistência (`world_assertions`,
  `world_change_events`, `world_relations`, `world_link_evaluations`,
  fontes dinâmicas) é fatia própria com DDL como gate do responsável.

Fatias menor-primeiro: (1) contratos de domínio + projetor puro
determinístico, sem DDL; (2) ingestão do fluxo existente do desktop →
observação → extração determinística → assertion, com deduplicação e
mesma origem; (3) persistência com prova em descartável; (4) clusters +
julgador determinístico e desconexão com cobertura; (5) reputação de
fonte aprendida; (6) extração/proposta por LLM atrás de flag; (7)
consulta de ligações na ferramenta dos agentes.

### Fatia 4 — decisões de 2026-12-27 (revisão adversarial do Claude)

- **Método de confiança (desenho aprovado em 2026-12-27):**
  `identity_match_confidence` pelo método `identity-namespace-match`
  v1 — 1,0 só com identificador oficial único em namespace da
  allowlist versionada; nome/posição/score é candidato com `null`;
  identificador sensível só via HMAC com segredo versionado, sem
  chave ativa é `null` e nada persiste em claro; rotação de chave
  com re-hash auditado em lote, chave antiga só aposenta após prova.
  `assertion_confidence` pelo método
  `assertion-independent-corroboration` v1 — quarentena não
  contribui, contraprova sustentante derruba para `null` com
  evidências preservadas, identidade `null` não herda confiança.
  Limiar de `supported`: duas origens independentes com
  independência por cadeia de fonte (mesma agência/agregador conta
  uma origem só; cadeia não declarada pesa metade no valor).
  Produtor deixa as duas dimensões `null`; o julgador computa.
- **Conflito temporal é contradição:** assertions ativas incompatíveis
  com `valid_from` diferentes geram `contradicted` com as duas
  evidências preservadas, sem vencedor silencioso (projetor v2).
- **Origens no próximo gate de DDL:** migration
  `20261227090000_fact_links_origins.sql` preparada, não aplicada;
  produção continua gate separado, junto de `20261226193000`.
- Correções A/C/F/G: sustaining com conjunto completo de fontes e
  projeção sobre todas as assertions armazenadas; quórum só com
  origens `can_sustain`; título curto não colapsa por tokens;
  `touched_sources` persiste `items_seen`.

- **Cadeia de origem completa (2026-12-27):** mapa curado por
  evidência, começando vazio, sem inferir pelo domínio; entrada só
  com `evidence_ref` e versão de política
  (`curated-evidence-chain-map`). Ingestão atribui
  `chain_id/chain_status/chain_method/chain_version` na observação,
  antes do agrupamento de origem, e no registro dinâmico da fonte;
  evidência tardia promove `unknown -> declared`, política vazia
  nunca apaga cadeia declarada. Cadeia desconhecida reduz peso,
  é nomeada pelo julgador e nunca sustenta `supported` sozinha
  (F1, PR #988), sem excluir a fonte da contagem de evidência.
  Migration `20261227140000_fact_links_source_chain.sql` preparada
  e provada em descartável, não aplicada; produção e flag seguem
  gate separado, junto das migrations anteriores. Reescrita de
  agência com similaridade abaixo de 0,8 não agrupada como mesma
  origem é limitação declarada (teste g, xfail estrito).
