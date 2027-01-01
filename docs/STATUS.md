# Estado do projeto — leitura do código versionado

**Data da revisão documental:** 2027-01-01 (reconciliação C1/ADR-007 e Render ocioso; revisão anterior 2026-12-27, checkpoint C1-STATUS-RECONCILIATION-01)
**Base de código auditada:** main @ 9f420703 (merge da PR #1039) — reconciliação documental pontual, não reauditoria integral dos subsistemas abaixo
**Escopo:** árvore de código e documentação versionada. Não foi realizada nesta página uma inspeção autenticada do deploy, banco, dispositivos ou serviços externos.

## Como interpretar este documento

| Estado | Significado |
|---|---|
| Presente no código | Há implementação versionada no branch de referência. |
| Coberto por teste | Existe teste relevante; é necessário consultar o resultado do CI/execução para afirmar que passou. |
| Integrado no fluxo | Há ligação entre os componentes no código; não prova que o ambiente esteja configurado. |
| Runtime verificado | Foi exercitado no ambiente real, com evidência datada e identificável. |
| Produção verificada | Foi confirmado no serviço implantado, banco ou dispositivo de destino. |
| Parcial / condicionado | A implementação depende de política, credenciais, feature flag, serviço externo, permissão ou integração ainda não comprovada. |
| Planejado | Existe como objetivo/documento, mas não deve ser apresentado como comportamento entregue. |

A presença de arquivo, migration, manifest, skill ou variável de ambiente não é prova de integração ativa. Um teste existente não é prova de que ele passou no commit atual.


## Checkpoint 2027-01-01 — C1/ADR-007 reconciliados, Render dorme ocioso

Seções datadas abaixo são histórico; onde divergirem deste checkpoint,
vale este. Esta reconciliação **não reabre gate nenhum**: apenas alinha
afirmações históricas contraditórias com o estado já decidido.

- **C1-WORLD-MODEL: `verified`, mantido** (fechamento em 2026-12-26,
  PRs #958–#963, merge de fechamento `c89cc4da`; ADR-007 §13). As
  menções abaixo a C1 `pending`/bloqueado são registro datado anterior
  ao fechamento e estão superseded por este checkpoint e pelo de
  2026-12-27. Assertions/change events/estado atual por entidade seguem
  fora do C1 como próximo critério; HMAC de identificadores sensíveis
  segue pendência conhecida (ADR-007 §13).
- **ADR-007: Accepted, mantido** (aprovação arquitetural em 2026-12-06;
  fechamento do C1 registrado na §13 do próprio ADR). A aceitação
  autoriza implementação incremental; não autoriza por si DDL, grants,
  segredos ou dados de produção.
- **Render dorme quando ocioso** (decisão do Comandante em 2027-01-01,
  adendo à ADR-020): sem keepalive e sem polling externo acordando o
  serviço à toa; requisição real acorda (cold start aceito). O worker
  externo `vm-muse-1` não faz polling em ocioso — é acordado sob
  demanda quando uma tarefa precisar dele. Coleta interna (World Model)
  e mini-agentes internos pausam com o serviço dormindo e retomam ao
  acordar.
- **Gap de capacidade da fila, sem gate reaberto**: nenhum worker Jarvis
  anuncia `repository_read` + `github_read` + `production_read`; as
  tarefas `ready` que exigem essas ferramentas seguem inelegíveis para
  os workers atuais (só `text_reasoning`, exceto `mini-freellmapi-1`
  com `intelligence.world_model.read`). Isso é bloqueio de capacidade
  dos workers, não pendência do C1 nem do ADR-007.


## Checkpoint 2026-12-27 — estado atual consolidado

Seções datadas abaixo são histórico; onde divergirem deste checkpoint,
vale este. Evidências detalhadas nas PRs citadas e no ledger de agentes.

- **C1-WORLD-MODEL: `verified`** (26/12/2026, PRs #958–#963, merge de
  fechamento `c89cc4da`; ADR-007 §13). Assertions/change events/estado
  atual por entidade ficaram fora do C1 como próximo critério; HMAC de
  identificadores sensíveis é pendência conhecida.
- **Consulta ao World Model como ferramenta**: PR #964; grant de leitura
  ativado em produção no Render (principal interno, só
  `usgs_earthquakes`/`nasa_eonet`). Mini-agentes seguem text-only e não
  consultam sozinhos.
- **WM-FACT-LINKS-01, fatias 1–3 mescladas** (PRs #965–#967): contratos/
  projetor puro, ingestão do fluxo de notícias do desktop e persistência
  provada em banco descartável. **Produção em gate**: migration
  `20261226193000_fact_links_persistence.sql` não aplicada no Supabase
  real e flag `JARVIS_FACT_LINKS_PERSISTENCE_ENABLED` desligada.
- **Voz instalada e provada no uso** (26/12/2026): Launcher v4.77 no
  HY320 (sem motor TTS/STT na build; síntese pelo Remote), Remote v5.6
  embutido, roteamento exclusivo um aparelho por vez, volume percentual,
  histórico local três lados (7 dias/500, só texto no celular), botão
  Laser escrito. Cérebro de fala livre ativo em produção
  (`JARVIS_VOICE_CHAT_ENABLED` ligada, modelo
  `gemini-3.5-flash-lite` após aposentadoria do `gemini-2.5-flash`,
  PR #972, fallback Groq em qualquer falha). Prova pendente: repetir
  "coloca a Galinha Pintadinha" com histórico declarando método
  automático. Wake word, Voice ID e loop Pilot seguem não implementados.
- **Cristalização de ação** (PR #973, ADR-015) + **confiança/promoção**
  (PR #975) + **hooks-garantia** (PR #977) + **skill espelhável**
  (PR #976): contratos puros mesclados e testados, **nada ativado em
  produção** além dos merges; persistência de métodos e executores
  reais consumindo confiança/quarentena são fatias seguintes, DDL em
  produção segue gate.
- **Intenção de mídia** `PLAY_MEDIA` (PR #974): "coloca/toca X" e
  "abrir X no YouTube" são conteúdo, não aplicativo; confirmação só
  para risco real.

## Inventário por subsistema

| Subsistema | Estado sustentado pela árvore de código | Limite que deve ser preservado na comunicação |
|---|---|---|
| Nexus DI e composição | Presente no código; usado pelos entrypoints e wrappers de compatibilidade. | Não confundir wrapper app/container.py com um segundo container independente. |
| Domínio e aplicação | Presentes: tools, capabilities, intelligence, memory, context, graph, missions, orchestration, services, ports e security. | A separação é incremental; existem módulos históricos e compatibilidade. |
| Universal Tool Registry | Contratos tipados/versionados e registry em app/domain/tools; catálogo em config/tool_registry.json. | Registry é metadado. Não autentica, autoriza, verifica saúde ou executa. |
| Tool Dispatcher | Implementação em app/runtime/toolbox com validação, resolução, autorização e eventos. | Sem política/principal autorizados, execução deve falhar fechada. Controles locais em memória não são garantias distribuídas. |
| Pipelines | Pipeline runner e definições YAML presentes. | Compatibilidade legada permanece; não declarar migração integral para tool_id/dispatcher. |
| Multiagente | Contratos, scheduler, queue, workers, transport e execution plans presentes em app/multiagent. | Opt-in e dependente de backend, credenciais, grants e configuração. Código não prova worker ativo. |
| Identidade de worker | Existe caminho autenticado com token opaco individual e grants do lado do servidor, além de um caminho legado Supabase direto. | O caminho legado service-role não oferece a mesma fronteira de identidade. Verificar migration e runtime no ambiente alvo. |
| Inteligência | Domínio e adaptadores de fontes estão presentes. | Consulta sob demanda, persistência, execução recorrente e apresentação são capacidades distintas. Fontes externas podem falhar parcialmente. |
| Android | Cliente nativo e integração com serviços Jarvis estão versionados. | VPN, acessibilidade, shell, captura e inspeção dependem de permissões, consentimento, pareamento e testes no dispositivo. |
| Desktop | Cliente Windows/WebView2, API local e scripts de build/start estão presentes. | Listener, firewall, pairing e sessão interativa dependem do host real. |
| MCP e acesso remoto | Servidores/adaptadores e runbooks de transporte estão presentes. | STDIO, HTTP local, Secure MCP Tunnel e gateways privados são rotas diferentes; não inferir conectividade atual. |
| Prospecto | Discovery por CNPJ, outreach multicanal, demand matching B2B/B2C/C2B, extração de endereço, contratos geoespaciais, cache DuckDB, integração opcional GeocodeBR/CNEFE ao CLI e mapa empresarial Desktop estão no código. | A geocodificação é opt-in; execução real CNEFE e benchmark de volume não foram comprovados. O mapa empresarial lê apenas o cache existente, sem geocodificar durante a consulta; smoke test Desktop Windows/Android ainda pendente. Runtime Android, relays externos, providers de vagas/catálogos e isolamento multi-tenant hospedado seguem não verificados; ACATE continua sem consumer operacional e com filtros incompletos. |
| Auto-evolução e reparo | Serviços, gatekeeper, sandbox, scripts e workflows estão presentes; `homeostase.yml` usa código confiável de `main` e `scripts/jarvis_healer.py` para falhas elegíveis. | `homeostase.yml` não dispara para PR Validation/Task Queue; o endpoint protegido `/v1/github/ci-heal/{run_id}` baixa logs e registra pensamento, mas não produz patch/PR. Não declarar autocorreção automática de PRs ponta a ponta. |
| Deploy e persistência | Manifestos, migrations e adapters estão presentes. | Só inspeção no ambiente confirma deploy, schema aplicado, RLS/grants, feature flags e saúde. |

## Voz projetor + celular — fatia (a) (2026-12-26, histórico superseded pelo checkpoint 2026-12-27)

Frente de voz aprovada pelo Comandante (opção C). Fatia (a)
implementada e buildada em 26/12/2026, registrada no snapshot
`mobile/projector/` (sincronizado com a fonte completa do Launcher
4.74 / Remote 5.3; detalhe e regras em `mobile/projector/README.md`):

| Item | Estado sustentado | Limite |
|---|---|---|
| Launcher 4.74 (versionCode 79) | Presente no código + build verde fora do repo (`jarvis-launcher-v4.74.apk`, sha256 `c0e139b8…d74a`, embute Remote 5.3). TTS pt-BR preguiçoso sem duck/audio focus; ações LAN `voice_speak/voice_stop/voice_state` (`message`), `voice_status` (`status`), `voice_command` (`navigate` + escopo do comando); nenhum escopo novo; rate limit fala 12/min e comando 30/min; fala ≤500, comando ≤200 chars. | Não instalado no HY320; motor TTS do aparelho não provado. |
| Remote 5.3 (versionCode 53) | Presente no código + build verde (`jarvis-remote-v5.3.apk`, sha256 `533861cb…a477`). Botão 🎤 Voz, STT pt-BR por toque com permissão só no toque, parser determinístico PT, ambíguo/não reconhecido responde falando sem executar, power por voz recusado, fallback TTS local. | Não instalado no Redmi 12; STT no aparelho não provado. |
| Contrato de estados | `idle/listening/thinking/executing/speaking` com transições e TTL, espelhado nos dois apps; testes JVM novos verdes no build (Launcher 43+26+43 checks; Remote 13 existentes + 3 novos) e cobertos no pytest (`tests/projector/`). | Ponta a ponta e regressão de botões após atualização silenciosa pendentes. |

Prova física pendente: a tentativa de instalação de 26/12/2026 não
alcançou o Termux (conexão fechada pelo outro lado). Passo exato em
`mobile/projector/README.md` (instalar os dois APKs, ouvir o TTS do
HY320, falar comandos no Redmi 12 incluindo um ambíguo, conferir
estados via `voice_status`, regressão de botões). Até lá, voz é
"implementada e buildada", não "funcionando no aparelho". Próximas
fatias, não implementadas: wake word local leve, Voice ID
fail-closed, loop Pilot.

## Entrypoints

- main.py — bootstrap principal cloud/edge.
- serve.py — entrada headless/API.
- app/bootstrap_edge.py — bootstrap local/edge.
- scripts/start_jarvis_desktop.ps1 — inicialização desktop Windows.
- app/adapters/edge/jarvis_desktop_mcp.py — servidor MCP desktop.
- scripts/run_multiagent_worker.py — worker multiagente opt-in.
- mobile/android — cliente Android nativo.

## Evidência necessária para atualizar estados operacionais

Para declarar um componente runtime-verified ou production-verified, registre:
1. ambiente/serviço/dispositivo exato;
2. commit ou versão implantada;
3. data/hora e comando ou operação executada;
4. resultado bruto relevante, sanitizado;
5. feature flags, grants e pré-requisitos relevantes;
6. falhas parciais e limitações.

Para Supabase, verifique migrations remotas, schema, RLS, grants e uma operação de leitura/escrita controlada quando autorizada. Para Render, confirme serviço, commit implantado, health e logs. Para Android/Desktop, confirme build e teste real no dispositivo/host.

## Atualização

Esta página substitui snapshots antigos como descrição geral de estado. Resultados históricos continuam úteis como histórico, mas devem permanecer datados e não ser copiados para uma afirmação de estado atual sem revalidação.
- Revalidação source-only em 2026-11-18 contra `main @ 17c52c4`: `homeostase.yml` continua como recuperação de falhas elegíveis de `main`, sem gatilho para PR Validation/Task Queue; `GitHubWorker.auto_heal_ci_failure()` apenas baixa logs e registra pensamento. O caminho legado C2 chama `AutoFixer.attempt_repair()`, método ausente da classe `AutoFixer`, e captura a exceção. Além disso, `scripts/pr_manager.py::attempt_repair()` executa `pytest tests/` no checkout original antes de aplicar o candidato; o código temporário gerado não é executado pela suíte e não há pytest pós-aplicação antes do commit/PR. Portanto, não há evidência de correção automática de PR CI ponta a ponta. Nenhum reparo foi executado; não conectar esse caminho a PRs até validar o candidato em worktree/container isolado, preservar testes e separar publisher privilegiado.


## Revalidação de CI — 2026-11-19

- `main` @ `2bf151052f1a25f088030bfafec5d31d58f18e11`: `JARVIS Hourly Curiosity Audit` run [44619680908](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/44619680908) — success; pytest **3.626 passed, 39 skipped, 8 warnings**, coverage **69%**.
- Mesma SHA: `Jarvis Task Queue Tests` run [44552097344](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/44552097344) — success; pytest **3.649 passed, 21 skipped, 181 warnings**, coverage **70%**.
- CI verde não altera o estado dos critérios cognitivos. O ledger abaixo mantém os três critérios C0 como `pending`; C1 continua bloqueado.


## Revalidação técnica — 2026-11-20

### Base, CI e PRs
- `main` está em `32cf7e94ed54d577c85cc503b1480ef1c765399d`. O último commit funcional da linha principal é `fc30d6ab215ea428e77e794bbd9f9c99fbdd53e7`; os commits posteriores `290010f` e `32cf7e9` atualizam documentação gerada e baseline.
- `Jarvis Task Queue Tests`, run [44819128465](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/44819128465), executou no commit funcional `fc30d6a`: **3.672 passed, 21 skipped, 181 warnings**; job concluído com sucesso em Windows/Python 3.12.10. `Auto-Documentation JARVIS`, run [44819127851](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/44819127851), também concluiu com sucesso.
- No snapshot anterior à integração (main `32cf7e9`), a PR [#867](https://github.com/TheDrack/Jarvis_Xerife/pull/867) estava aberta, head `f52e68d7352809e372f235b18710254ffafea8d5`, base `32cf7e9`, **12 commits ahead / 0 behind**. No head exato: PR Validation run [44822315142](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/44822315142) passou com **3.661 passed, 38 skipped, 8 warnings** (Linux/Python 3.11.18); Task Queue run [44822314948](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/44822314948) passou com **3.683 passed, 21 skipped, 181 warnings** e teste específico da fila **15/15** (Windows/Python 3.12.10). Supabase Preview foi `skipped`, sem branch de preview. Não há review formal; a PR não foi mesclada.
- Esses resultados comprovam CI dos respectivos SHAs, não download/execução real do CNEFE, benchmark, runtime Android ou mapa. A situação da PR #867 neste parágrafo é histórica; ela foi mesclada posteriormente.

### C0 e ordem do roadmap
- Naquela revalidação, Graphify estava indexado em `main @ 32cf7e94ed54d577c85cc503b1480ef1c765399d`; o índice antecede as PRs #867 e #869. `CognitiveRouter.execute()` tem como único caller estrito o teste `test_execute_initializes_missing_metadata()`. `run_pipeline()` tem callers estritos no CLI do próprio módulo e em testes; não foi localizado consumer de aplicação. `AssistantService.process_command()` não alcança o router nem o runner no grafo de chamadas.
- `config/pipelines/jarvis_chat.yml` aparece em configuração/documentação/teste, mas não foi comprovado um caminho de aplicação nem um teste integrado input → CognitiveRouter → LlmEngine. O runner CLI não recebe `inputs`; sem `inputs.metadata.user_input`, o router observa texto vazio. O roteador atual é uma heurística de marcha com fallback, não um Reasoning Engine.
- `data/roadmap_missions.json` continua com `missions: []`. O run [44753845068](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/44753845068) concluiu o gate, mas `EVOLUTION_ENABLED` estava vazio e os jobs de geração/validação e publicação foram `skipped`. Não houve candidato nem publicação.
- O ledger permanece com `C0-CAPABILITY-MAP`, `C0-GAPS-RECORDED` e `C0-NO-NAME-BASED-COMPLETION` em `pending`; **C1 — World Model — continua bloqueado**. Esta atualização não altera esses estados.

### Governança e self-healing
- A API da branch reporta `main.protected=false`; a consulta de rulesets retorna `[]`. A leitura do endpoint de branch protection retorna 403 para a integração; nenhuma configuração foi alterada. Issue [#682](https://github.com/TheDrack/Jarvis_Xerife/issues/682) continua aberta.
- Self Healing V3 run [44753874490](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/44753874490) foi `skipped`; não houve reparo nessa execução. `homeostase.yml` continua limitado a workflows confiáveis originados em `main` e não observa PR Validation/Task Queue. O fluxo trusted-main permanece preservado; autocorreção automática de PRs continua não comprovada.

## Revalidação técnica — 2026-11-23 — Cognitive Capability Audit

- Snapshot da `main` após as PRs #879 e #880: `0a5fa590`; merge C0 da PR #880: `9ad37374465c25a40f9bf3ceb51fa9889622aae9`. O mapa técnico detalhado está em `docs/COGNITIVE_CAPABILITY_AUDIT.md`; a classificação usa callers, testes, workflow e runtime, não nomes de módulos.
- Worker Termux `jarvis-termux-mini-1`: PID `6598`, `running`, sem erro reportado; Supabase `available`, provider `groq`, `active_tasks=0`, `available_tools=["text_reasoning"]`. O diário local tinha zero objetivos e zero etapas.
- A fila Supabase continha duas tarefas `ready` (`prod-agent-audit-20261027-01`, prioridade 90; `prod-agent-optimize-20261027-02`, prioridade 80). Ambas exigem `repository_read`, `github_read` e `production_read`; o worker não anuncia essas ferramentas e corretamente não as reivindica.
- O Termux não tinha GitHub CLI autenticado nem credenciais locais de Render/Supabase. Não foram adicionadas capacidades fictícias nem alteradas as tarefas existentes.
- O bridge Android tinha token pareado, mas nenhum listener em `127.0.0.1:18766`. ChatGPT, Claude, Gemini, Qwen e Grok estavam instalados; o serviço de acessibilidade ainda precisava ser habilitado no Android.
- Implementação local adicionada nesta branch: provider-neutral UI runtime para ChatGPT/Claude/Gemini/Grok/Qwen; launch/index actions protegidas por allowlist no bridge Android; seleção de provider e modo de inferência por agente no Termux; provider do scheduler derivado de binding server-side por identidade autenticada. A suíte Python cobre o contrato, mas o APK ainda precisa passar no workflow Android e o smoke test real depende da ativação manual da acessibilidade.
- O worker ativo continua com `JARVIS_AGENT_REMOTE_INFERENCE=true`; nenhuma configuração de produção foi trocada para UI inference. O caminho de API permanece intacto até a validação local.
- A execução integrada de evolução [45151249242](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/45151249242) concluiu o gate, mas `EVOLUTION_ENABLED` estava vazio; geração/validação e publicação foram `skipped`. `data/roadmap_missions.json` continuava com `missions: []`.
- PR #880 foi mesclada em `9ad37374465c25a40f9bf3ceb51fa9889622aae9`. Os três critérios C0 foram marcados `verified` com commit, três checks verdes, implementação, consumidores e testes no ledger. `C1-WORLD-MODEL` permanecia `pending` naquela data (histórico superseded: verified em 2026-12-26), com geração autônoma bloqueada até a revisão dos contratos de identidade canônica, confiança e persistência durável do grafo em PostgreSQL/Supabase.
- PR [#879](https://github.com/TheDrack/Jarvis_Xerife/pull/879) foi mesclada em `b1782c61b983b552fee9a205d291ae35adf0a6bd`: autenticação por token dedicado, providers/APIs por agente, configurações independentes por slot e diagnóstico read-only do ambiente.
- PR #880 adicionou runtimes locais para apps Android e seleção por agente `android_app:*`; PR Validation, Task Queue Tests e Android Mobile Build passaram. A credencial existente não foi alterada; o serviço de acessibilidade permanece desabilitado, e o worker continua no caminho remoto Groq até o smoke test real.
- O manifesto `data/roadmap_missions.json` contém `C1-WORLD-MODEL`, mapeada inicialmente para `intelligence_recurring_worker.py` e testes existentes, com dependência explícita dos três critérios C0. C1 era o próximo critério pendente naquela data (histórico superseded: verified em 2026-12-26); a missão de autoevolução permanecia `blocked/high`: o contrato atual não define identidade canônica nem confiança, e o grafo existente usa SQLite local em vez da persistência PostgreSQL/Supabase exigida pelo roadmap.
- O caminho `CognitiveRouter`/`jarvis_chat.yml` foi classificado como isolado; o caminho de produção de conversação é `AssistantService → IntentProcessor → llm_service/ai_gateway`. A decisão evita adicionar um segundo classificador sem contrato funcional de `llm_engine`.

## Ledger verificável dos critérios cognitivos

Este bloco é consumido por `RoadmapMissionSelector`. Um critério só pode ser tratado como concluído quando estiver como `verified` e trouxer referência imutável de commit, execução de Actions, implementação, consumidor e testes. A presença das referências é validada pelo selector; a autenticidade e a suficiência técnica continuam sujeitas à revisão humana.

<!-- JARVIS_COGNITIVE_EVIDENCE_START -->
```json
{
  "schema_version": 1,
  "roadmap_path": "docs/COGNITIVE_ROADMAP.md",
  "criteria": [
    {
      "criterion_id": "C0-CAPABILITY-MAP",
      "state": "verified",
      "evidence": {
        "commit_url": "https://github.com/TheDrack/Jarvis_Xerife/commit/9ad37374465c25a40f9bf3ceb51fa9889622aae9",
        "check_urls": [
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/45194770911",
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/45194771350",
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/45194772160"
        ],
        "implementation_paths": [
          "docs/COGNITIVE_CAPABILITY_AUDIT.md"
        ],
        "consumer_paths": [
          "app/application/services/assistant_service.py",
          "app/multiagent/priority_queue_mini_agent.py",
          "app/application/services/intelligence_recurring_worker.py"
        ],
        "test_paths": [
          "tests/application/test_roadmap_mission_selector.py",
          "tests/multiagent/test_priority_queue_mini_agent.py",
          "tests/adapters/infrastructure/test_android_app_model_runtime.py"
        ]
      }
    },
    {
      "criterion_id": "C0-GAPS-RECORDED",
      "state": "verified",
      "evidence": {
        "commit_url": "https://github.com/TheDrack/Jarvis_Xerife/commit/9ad37374465c25a40f9bf3ceb51fa9889622aae9",
        "check_urls": [
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/45194770911",
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/45194771350",
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/45194772160"
        ],
        "implementation_paths": [
          "docs/COGNITIVE_CAPABILITY_AUDIT.md",
          "data/roadmap_missions.json"
        ],
        "consumer_paths": [
          ".github/workflows/auto_evolution_triggerV2.yml",
          "app/application/services/roadmap_mission_selector.py"
        ],
        "test_paths": [
          "tests/application/test_roadmap_mission_selector.py",
          "tests/test_auto_evolution_workflow_contract.py"
        ]
      }
    },
    {
      "criterion_id": "C0-NO-NAME-BASED-COMPLETION",
      "state": "verified",
      "evidence": {
        "commit_url": "https://github.com/TheDrack/Jarvis_Xerife/commit/9ad37374465c25a40f9bf3ceb51fa9889622aae9",
        "check_urls": [
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/45194770911",
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/45194771350",
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/45194772160"
        ],
        "implementation_paths": [
          "app/application/services/auto_evolutionV2.py",
          "app/application/services/roadmap_mission_selector.py"
        ],
        "consumer_paths": [
          "app/adapters/infrastructure/routers/health.py",
          "app/adapters/infrastructure/routers/utility.py",
          "app/static/index.html",
          ".github/workflows/auto_evolution_triggerV2.yml"
        ],
        "test_paths": [
          "tests/test_workflow_fixes.py",
          "tests/adapters/infrastructure/test_roadmap_progress_router.py",
          "tests/test_roadmap_hud_contract.py",
          "tests/test_auto_evolution_workflow_contract.py"
        ]
      }
    },
    {
      "criterion_id": "C1-WORLD-MODEL",
      "state": "verified",
      "evidence": {
        "commit_url": "https://github.com/TheDrack/Jarvis_Xerife/commit/a67ad4ce950cbd3c08cb8479f0441bf8c53356de",
        "check_urls": [
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/51965849557",
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/51965849552",
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/51972727707",
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/51972727676",
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/51969725636",
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/51969725610",
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/51977343733",
          "https://github.com/TheDrack/Jarvis_Xerife/actions/runs/51977343660"
        ],
        "implementation_paths": [
          "app/domain/intelligence/contracts.py",
          "app/domain/intelligence/confidence_policy.py",
          "app/domain/intelligence/event_observations.py",
          "app/domain/intelligence/world_model_repository.py",
          "app/adapters/infrastructure/intelligence/supabase_world_model_repository.py",
          "app/application/services/world_model_ingestion.py",
          "app/application/services/intelligence_recurring_worker.py"
        ],
        "consumer_paths": [
          "app/application/services/world_model_query.py",
          "app/application/services/world_model_ingestion.py"
        ],
        "test_paths": [
          "tests/domain/test_c1_confidence_evidence_contract.py",
          "tests/domain/test_c1_confidence_producer_policy.py",
          "tests/application/test_world_model_query.py",
          "tests/application/test_world_model_ingestion.py",
          "tests/adapters/infrastructure/intelligence/test_world_model_persist_e2e_postgres.py",
          "tests/adapters/infrastructure/intelligence/test_supabase_world_model_repository.py",
          "tests/application/test_intelligence_recurring_worker.py",
          "tests/adapters/infrastructure/graph/test_graph_store.py"
        ]
      }
    }
  ]
}
```
<!-- JARVIS_COGNITIVE_EVIDENCE_END -->


### Atualização Prospecto geoespacial — 2026-11-20
- PR #867 mesclada: adapter opcional GeocodeBR/CNEFE e cache batch.
- PR #869 mesclada: campanhas e CLI aceitam geocodificação opt-in; CSV/manifesto recebem coordenadas e metadados.
- PR #871 mesclada em `a9a80816aa1155af8f8ef4153c7efb985d25a104`: mapa empresarial no Desktop, enriquecimento autenticado a partir do cache existente, rota local do asset, clusters selecionáveis e leitura DuckDB estritamente read-only.
- CI da PR #871: suíte Python completa, testes frontend geoespaciais e testes da fila de tarefas passaram. Revisão Codex concluída sem findings no SHA `e973016f5e83ec4606b7cac0cd8fa7b2d229347a`.
- O fluxo padrão continua offline sem `--geocode`. Não há comprovação de download real CNEFE, benchmark de produção ou smoke test Desktop/Android.
- A tela Desktop de descoberta empresarial já oferece alternância LISTA/MAPA e anexa coordenadas existentes do cache à busca autenticada; não geocodifica sob demanda. A geração de coordenadas em campanhas continua opt-in via CLI `--geocode`; o mapa de dispositivos permanece separado.


## Revalidação C1 — 2026-12-04

- Base auditada: `main @ ddc4a987a71e3f15f42c424d8efcc6543ba9fde2` (merge da PR #887).
- Graphify: índice atualizado no mesmo SHA `ddc4a987a71e3f15f42c424d8efcc6543ba9fde2`, build `d3c93349-95e8-4311-a91c-a15aa0f1e583`, 15.883 nós e 36.599 arestas. O grafo confirma que `WorldModelProjector` é consumido apenas pelos contratos/testes indexados; não há caller de aplicação identificado no grafo estrito.
- ADR-007 `docs/architecture/ADR-007-world-model-identity-and-observation-projection.md`: **Proposed**. Nenhuma aceitação formal foi localizada. Permanecem bloqueadas decisões de semântica de escopo/visibilidade, namespaces compartilhados, política de confiança, materialização/reconstrução e retenção.
- PR #887 foi mesclada em `ddc4a987a71e3f15f42c424d8efcc6543ba9fde2`. Seu escopo foi exclusivamente testes de contrato puro, sem comportamento de produção, persistência, migrations, grants ou configuração. Head testado: `731298c68444861efd6705911eb2906d7e99c23c`.
- Checks no head da PR #887: [JARVIS PR Validation — 47355142545](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/47355142545) e [Jarvis Task Queue Tests — 47355142569](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/47355142569), ambos success. No SHA de merge da main, [Jarvis Task Queue Tests — 47356304018](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/47356304018) success. Não há evidência aqui de PR Validation disparada no SHA de merge.
- Cobertura comprovada no código: identidade provider-specific separada, compartilhamento apenas por claim explícito em namespace allowlisted, isolamento de escopo no projetor puro, aliases reutilizáveis não determinam identidade, versão do projetor e da resolução de identidade participam da idempotência, normalização UTC, validação de hash/escopo/timestamp e imutabilidade do contrato.
- Não comprovado: persistência PostgreSQL do World Model, replay transacional, reconstrução integral, observações atrasadas sem regressão do estado atual, claims contraditórios, falha parcial entre histórico e projeção, grants insuficientes no adapter C1 e integração com o worker recorrente. O projetor atual é puro e não tem caller de aplicação confirmado.
- PR #876 continua aberta, com head `eacb1685b71a1439b695a5acb173b321665de865`, `mergeable=false`, divergência e bloqueios ADR-006 descritos na própria PR. Não é PR de implementação C1; não foi mesclada.
- Branch `main` reportada pelo GitHub como `protected=false`; endpoint de proteção indica `enabled=false`, sem required status checks. Nenhuma configuração de proteção foi alterada.
- Runtime Supabase verificado em leitura-only em 2026-12-04 22:03 UTC: `jarvis-termux-mini-1` está `offline`, último heartbeat `2026-11-23 16:09:29 UTC`, com apenas `text_reasoning`; não atribuir tarefas de repositório. `mini-freellmapi-1/2/3` estão `available` via Groq, mas também anunciam somente `text_reasoning` e `active_tasks=0`. Fila `jarvis_agent_tasks`: 3 `cancelled`, 8 `completed`, 2 `ready`; as duas prontas exigem `repository_read`, `github_read` e `production_read`, não têm agente atribuído e não são elegíveis para esses workers. Lease do `IntelligenceRecurringWorker`: `worker_id=null`, `lease_expires_at=null`, última atualização `2026-11-07 03:22:23 UTC`; `jarvis_intelligence_worker_runs` não tem execução registrada. Nenhuma tarefa foi reivindicada nem configuração alterada.
- Estado C1: **BLOCKED_APPROVAL** para decisões dependentes do ADR-007. O critério `C1-WORLD-MODEL` permanecia `pending` naquela data (histórico superseded: verified em 2026-12-26); PR #887 não alterou seu estado.
- Próxima unidade segura após aceitação formal: teste de integração do adapter PostgreSQL em banco descartável, começando por replay idempotente e reconstrução a partir dos snapshots ADR-004; nenhuma migration ou DDL de produção.



## Correção das falhas pré-existentes da suíte — 2026-12-09 (branch, não main)

- Branch: `fix/no-proxy-bracketed-ipv6`, a partir de `main @ b0298b78` (pós-merge da PR #899).
- **Causa raiz única, ambiental:** o sandbox exporta `NO_PROXY`/`no_proxy` com IPv6 entre colchetes (`[::1]` etc.) e o httpx 0.28.1 não aceita essa forma em `get_environment_proxies()` — qualquer `httpx.Client()`/`AsyncClient()` explode com `InvalidURL: Invalid port: ':1]'` antes de qualquer requisição (encode/httpx#3221). Não é bug do código do Jarvis; no CI, que não define essas variáveis, os testes sempre passaram.
- **Correção:** fixture `autouse` nova em `tests/conftest.py` (`_no_proxy_sem_colchetes`, com normalização também no import do conftest) reescrevendo entradas IPv6 entre colchetes para a forma nua (`[::1]` → `::1`), mantendo demais entradas e o proxy intactos. Nenhum teste desabilitado ou alterado; nenhum código de produção tocado; sem `trust_env=False` e sem downgrade de httpx.
- **Falha extra encontrada na mesma rodada:** `test_ledger_e2e_service_role_cannot_rewrite_immutable_fields` falhava num banco local recém-criado porque o `service_role` local não tinha `BYPASSRLS` — o RLS default-deny (sem policies) bloqueava silenciosamente a transição active→superseded. No Supabase, o `service_role` ignora RLS por desenho, então o papel local precisa espelhar isso. Correção só nos docstrings de setup dos E2E (`tests/multiagent/test_http_e2e_postgres.py` e `tests/multiagent/test_agent_messages_e2e_postgres.py`): `CREATE ROLE service_role NOLOGIN BYPASSRLS;`. Nenhuma migration alterada.
- **Prova controlada:** nos 4 módulos afetados, sem a correção **8 failed / 114 passed**; com a correção **122 passed**. Suíte completa local com Postgres E2E: **3974 passed, 35 skipped, 0 failed** (antes: 3966 passed, 8 failed).
- **Não tocado nesta branch:** `report_final.json`; `.github/workflows/jarvis-pr-validation.yml`; deploy/Render/produção; Docker (sem Docker no ambiente); Rota B; PR #876 (avaliação própria pendente).

## Revalidação multiagente — 2026-12-08 (branch, não main)

- Branch: `feat/multiagent-phase3-webhook-handoff`, a partir de `main @ fec5d6e` (pós-merge da PR #903).
- **Webhook GitHub → ledger, Fase 3 (ADR-011):** `POST /v1/github/webhook` agora publica comentários no ledger, não só loga. Mapeados `issue_comment` e `pull_request_review_comment` com `action == "created"`, autor humano e corpo não vazio; `sender_agent` é sempre `github:<login>` (nunca `muse`/`chatgpt`), `REVIEW` em PR e `QUESTION` em issue comum, broadcast, `correlation_id` `github:pr|issue:<repo>#<número>`, `evidence` com URL do comentário. Dedup durável pela chave de idempotência `github-webhook:<delivery>` (redelivery após restart não duplica, comprovado em E2E); o conjunto em memória continua só como atalho. Comentário mapeável sem ledger configurado → 503 para o GitHub tentar de novo; evento ignorado continua 200 sem ledger. Nada do payload é executado.
- **Runbook do operador:** `docs/communication/AGENT_CREDENTIALS_RUNBOOK.md` — emitir `muse`/`chatgpt` com `text_reasoning` + `agent_message.publish` + `agent_message.read` via `scripts/manage_agent_worker_credentials.py` (script já existia; sem `--capability` ele emite só `text_reasoning`), configurar `JARVIS_LEDGER_WORKER_OWNER_ID` e `GITHUB_WEBHOOK_SECRET` no Render/Termux e criar o webhook no GitHub. Reemitir revoga o token anterior: atualizar os dois ambientes na mesma janela e reiniciar os workers. Verificação com `curl` por token e por owner incluída. Nenhum token emitido, pedido ou armazenado nesta branch.
- **Handoff (PR #899):** conteúdo atualizado para o estado pós-Fase 2 (ledger, identidade por agente, MCP fina, webhook, runbook) e enviado para a branch `feat/chatgpt-muse-handoff` para merge após CI verde; esta branch não duplica o arquivo.
- **Testes novos, 15 no total:** 10 unitários do webhook (mapeamento, impersonação, truncagem, fake ledger, 503 sem config) e **5 E2E HTTP contra Postgres 16 local** (`jarvis_test`, migrations aplicadas): comentário assinado publica 1 linha, redelivery com router novo não duplica (mesmo `message_id`), assinatura inválida → 401 sem linha, evento irrelevante ignorado, sem config → 503. Sem `JARVIS_TASK_QUEUE_E2E_POSTGRES_URL`, os 5 E2E dão skip.
- Regressão local: `tests/multiagent/` + fila + rotas de tarefas + webhook — **320 passed, 5 failed, 2 skipped**, os 5 pré-existentes (`test_chatgpt_plan_auth` 3 e `test_chatgpt_plan_factory` 2). Suíte completa local: **3960 passed, 8 failed, 35 skipped**; os 8 falhos são os pré-existentes (os 5 acima + `test_jarvis_desktop_local` 1 e `test_github_adapter` 2), reproduzidos idênticos na `main` limpa (stash). Nenhuma regressão desta branch.
- **Não tocado nesta branch:** `report_final.json`; `.github/workflows/jarvis-pr-validation.yml`; deploy/Render/produção; Docker (sem Docker no ambiente); Rota B. Pendente do operador: credenciais (runbook), `JARVIS_LEDGER_WORKER_OWNER_ID`, webhook no GitHub. Push/SSE continua como evolução posterior (ver ADR-011).

## Revalidação multiagente — 2026-12-08 (branch, não main)

- Branch: `feat/multiagent-mcp-ledger-phase2`, a partir de `main @ 83c5dfe5` (pós-merge da PR #900).
- **Identidade por agente, Fase 2 (ADR-010):** `sender_agent` não é mais payload livre no ledger. O router aceita JWT de usuário **ou** token de worker (`X-Jarvis-Worker-Token`); com worker, o sender é forçado ao `agent_id` do principal (payload diferente → 403) e a leitura é restrita a mensagens para ele, broadcast, ou enviadas por ele. JWT não pode publicar como `muse` ou `chatgpt` (403). Grants novos `agent_message.publish`/`agent_message.read` em `SUPPORTED_WORKER_CAPABILITIES`; tokens existentes não ganham os grants automaticamente. Owner do ledger para workers é `JARVIS_LEDGER_WORKER_OWNER_ID` (sem migration: o schema de credenciais não tem `owner_id`). Pendente do operador: reemitir credenciais `muse`/`chatgpt` com os grants e configurar o env no Render/Termux; sem isso, falha fechado.
- **Cursor e polling:** `list_messages_page` com cursor opaco `(created_at, message_id)`, `next_cursor`/`has_more`; `LedgerPoller` retoma após desconexão sem perder nem duplicar; `LedgerAgentClient` (in-process), `LedgerHttpClient` (HTTP com token) e helpers de worker (`publish_task_result`, `consume_task_messages`, `enqueue_task_messages`, `wrap_worker_with_ledger_publish`).
- **MCP fina:** `app/adapters/edge/jarvis_ledger_mcp.py`, FastMCP Streamable HTTP loopback, uma instância por agente, 4 ferramentas (`jarvis_message_publish/list/get/supersede`). Sem `jarvis_project_status`, `jarvis_context_search/read`, `jarvis_events_subscribe` ou `jarvis_task_list/update` — sem backend real verificado. Não confundir com o túnel OpenAI `jarvis-android` do Termux.
- **Testes novos:** 9 E2E Fase 2 contra Postgres 16 local (dois agentes simultâneos, isolamento leitura/publicação/owner, revogação, cursor/reconexão, concorrência idempotente, supersede, MCP fim a fim) + unitários do cliente/poller/worker + 2 unitários de grants. Sem `JARVIS_TASK_QUEUE_E2E_POSTGRES_URL`, os E2E dão skip; sem o SDK MCP, o teste MCP dá skip.
- Regressão local: `tests/multiagent/` + fila + rotas de tarefas — **295 passed, 5 failed, 2 skipped**, os 5 pré-existentes (`test_chatgpt_plan_auth` 3 e `test_chatgpt_plan_factory` 2). Suíte completa local: **3945 passed, 8 failed, 35 skipped**; os 8 falhos são os pré-existentes da Fase 1 (os 5 acima + `test_jarvis_desktop_local` 1 e `test_github_adapter` 2). Nenhuma regressão desta branch.
- **Não tocado nesta branch:** PR #899 (handoff, aberta) e PR #900 (mesclada); `report_final.json`; `.github/workflows/jarvis-pr-validation.yml`; deploy/Render/produção; Docker (sem Docker no ambiente); Rota B. Pendente para Fase 3: push (SSE recomendado primeiro, ver ADR-010).

## Revalidação multiagente — 2026-12-08 (branch, não main)

- Branch: `feat/agent-message-ledger`, a partir de `main @ 8882dbf4` (pós-merge da PR #898).
- **Ledger de mensagens entre agentes, Fase 1 (ADR-009):** tabela append-only nova `jarvis_agent_message_ledger` (migration `20261208130000_agent_message_ledger.sql`), serviço `AgentMessageService` e endpoints `POST /v1/agent-messages`, `GET /v1/agent-messages`, `GET /v1/agent-messages/{message_id}` e `POST /v1/agent-messages/{message_id}/supersede`, registrados no `api_server`. Nome distinto da tabela legada `jarvis_agent_messages` (fila at-least-once do caminho C), encontrada durante a implementação. Auth só por usuário autenticado, como o enqueue de tarefas; tokens de worker NÃO são aceitos aqui (só concedem `text_reasoning` para a fila). Sem push: só polling. Conteúdo com aparência de credencial é rejeitado (422).
- **Testes novos, 23 no total:** 15 unitários do serviço + 1 estático da migration (rodam no CI, sem Postgres) e **7 E2E HTTP contra Postgres 16 local** (`jarvis_test`, migration aplicada): publicar e listar por recipient (broadcast visível), idempotência sem duplicar e chave de outro owner → 403, `message_type` inválido → 422, supersede preserva conteúdo e segundo supersede → 404, outro owner não vê/lê/supersede (404), listagem por `correlation_id`, credencial aparente → 422. Sem `JARVIS_TASK_QUEUE_E2E_POSTGRES_URL`, os 7 E2E dão skip.
- Regressão local: `tests/multiagent/` + fila + rotas de tarefas — **295 passed, 5 failed, 2 skipped**, os 5 pré-existentes (`test_chatgpt_plan_auth` 3 e `test_chatgpt_plan_factory` 2), reproduzidos idênticos na `main` limpa (stash). Suíte completa local: **3918 passed, 8 failed, 38 skipped**; os 8 falhos são pré-existentes (os 5 acima + `test_jarvis_desktop_local` 1 e `test_github_adapter` 2), reproduzidos idênticos na `main` limpa. Nenhuma regressão desta branch.
- **Não tocado nesta branch:** PR #899 e branch `feat/chatgpt-muse-handoff` (o handoff continua lá, aberto); `report_final.json`; `.github/workflows/jarvis-pr-validation.yml`; deploy/Render/produção; Docker (sem Docker no ambiente). Pendente para Fase 2: camada MCP fina por cima dos endpoints HTTP e notificação push.

## Revalidação multiagente — 2026-12-08 (branch, não main)

- Branch: `feat/multiagent-real-postgres-observability`, a partir de `main @ 8f4a8572` (pós-merge da PR #897).
- **E2E HTTP contra Postgres real:** PostgreSQL 16 instalado via apt neste ambiente (sem Docker), banco de teste local `jarvis_test` em 127.0.0.1:5432, 8 migrations aplicadas (as 7 do workflow de CI + ownership). Novo teste `tests/multiagent/test_http_e2e_postgres.py`: **6 passed** (enqueue → claim → finish `completed`; lease expirado com reclaim e novo `attempt_id`, finish stale → 409; worker sem grant não reivindica; falha do handler → release; renew de lease), com `AgentTaskQueueService` real e RPCs reais. Sem `JARVIS_TASK_QUEUE_E2E_POSTGRES_URL`, os 6 testes dão skip (CI seguro). Divergências encontradas vs. o fake in-memory: o fake nunca muda o status do agente (`busy`/`available`) nem preserva `busy` no heartbeat, e não guarda a trilha de auditoria (`jarvis_agent_attempts`/`jarvis_agent_events`).
- **Observabilidade da fila (ADR-008 §5.7):** `AgentTaskQueueService.queue_health()` — tarefas `ready` sem worker elegível, órfãs > 1h (warning) e tarefas com lease expirado (warning); `claim_next()` agora loga quantas tarefas tiveram o lease recuperado (antes o retorno do RPC era descartado). 5 testes novos.
- **Dockerfile (estágio cloud):** adicionado `COPY app/multiagent/` — sem ele, a importação de `api_server` falha (`No module named 'app.multiagent'`), comprovado por simulação do conjunto de arquivos do estágio; com a cópia, importa OK. HEALTHCHECK corrigido para `${PORT:-10000}` (padrão real do `serve.py`, antes 8000). Build com Docker não validado (sem Docker no ambiente); o CI não builda o `Dockerfile` principal.
- **Fallback service-role REMOVIDO em 2026-12-08:** o dono confirmou que os tokens `JARVIS_TASK_QUEUE_WORKER_TOKEN*` por slot já existem no dashboard do Render, liberando a remoção. O ramo `elif` em `agent_worker_runtime.start_configured_worker()` foi apagado; sem token por agente o runtime agora levanta `RuntimeError` explícito em vez de cair no caminho legado (o `SupabaseTaskQueueMiniAgent` continua existindo como código legado sem consumidor no runtime, e o script standalone `scripts/run_multiagent_worker.py` continua legado). O checker `scripts/check_multiagent_env.py` também não reporta mais o modo legado como pronto. Nenhum valor de token foi usado ou registrado aqui — só a confirmação de existência.
- **LLM real / autenticação worker real:** sem credencial neste ambiente (nenhuma variável de LLM/Supabase/Postgres). O E2E continua com handler fake `text_reasoning`; falta uma chave de LLM legítima para rodar o caminho real.
- Regressão local: `tests/multiagent/` + rotas de tarefas + fila — **268 passed, 5 failed**, os 5 pré-existentes (`test_chatgpt_plan_auth` 3 e `test_chatgpt_plan_factory` 2), reproduzidos idênticos sem as mudanças.

## Revalidação multiagente — 2026-12-08 (branch, não main)

- Branch: `feat/multiagent-canonical-http`, a partir de `main @ 4aa7626d`. Nada foi enviado ao GitHub, nenhuma produção foi alterada.
- ADR-008 (`docs/architecture/ADR-008-multiagent-canonical-http.md`): caminho HTTP (A) é o canônico de produção; caminhos Supabase direto (B) e script standalone (C) são legado documentado, sem remoção de código nesta branch.
- Verificado localmente em Python 3.12.3, venv limpo, 2026-12-08: `pytest tests/multiagent/test_text_reasoning_producer.py tests/multiagent/test_http_e2e.py` — **10 passed** (5 do produtor + 5 do E2E HTTP). O E2E usa app FastAPI real (só o router de tarefas) servida por uvicorn em loopback, `PriorityQueueMiniAgent` real por HTTP e fila em memória de mesma semântica; não testa as RPCs SQL reais nem autenticação worker real nem LLM real.
- Regressão local no mesmo venv: `pytest tests/multiagent/ tests/adapters/infrastructure/test_agent_tasks_*.py` — **238 passed, 5 failed**. Os 5 falhos (`test_chatgpt_plan_auth.py` 3 testes e `test_chatgpt_plan_factory.py` 2 testes) foram reproduzidos idênticos em `main` limpa (stash), portanto são pré-existentes e não regressão desta branch. Parte das falhas envolve `httpx` com o `NO_PROXY` deste ambiente (ver ADR-008, seção 7 e o relatório da branch).
- Python travado em 3.12 (`.python-version`, `jarvis-pr-validation.yml`, `Dockerfile.evolution-sandbox`); Dockerfile já era 3.12. Estágio cloud do Dockerfile corrigido para copiar `app/core/` inteiro e `app/utils/` (antes só `config.py` + `__init__.py`, mas `serve.py` importa `app.core.nexus`). **Não validado por `docker build`** (sem Docker no ambiente).
- Não verificado nesta branch: RPCs SQL reais, autenticação worker real, LLM real, build Docker cloud, observabilidade da fila (alerta de tarefas `ready` sem worker elegível) e remoção do fallback service-role em `agent_worker_runtime.py`.
- `report_final.json` não foi removido: ação pendente de confirmação do dono.

## Revalidação C1 — 2026-12-08 20:27 BRT

### Base, índice e governança
- Base confirmada pela referência Git refs/heads/main: 83c5dfe575f9b03d7251dbe51ca9ab8e8240b08f.
- Graphify está alinhado a esse SHA: build 1b6a1e42-55c2-4249-962f-232b1698217b, 16.293 nós, 37.793 arestas, indexado em 2026-12-08T17:51:10Z.
- ADR-007 está Accepted; o documento versionado registra aprovação explícita em 2026-12-06. A aceitação autoriza implementação incremental, não DDL/migrations/grants/segredos/dados de produção.
- Endpoint de branch protection retornou 403 (Resource not accessible by integration); leitura de rulesets retornou lista vazia. Portanto, branch protection não pôde ser verificada integralmente e não se presume que revisão ou checks sejam dispensáveis.

### PRs abertas confirmadas
- PR #896 (https://github.com/TheDrack/Jarvis_Xerife/pull/896), branch adr006-r4-r5, head 1063652a076dee0cdf11154603b88174e8b86a4c, base SHA 4aa7626d04ecc6854d5c887652d26617094eb6fe, mergeable=false. Actions no head: JARVIS PR Validation #47726289661 e Task Queue Tests #47726289668, ambos success. Devin Review status success. Nenhuma review formal; Graphify reporta not_reviewed; Codex review falhou por limite de uso; Strix não executou por trial expirado. O autor solicitou revisão read-only ao Copilot, sem resultado confirmável nesta auditoria.
- PR #899 (https://github.com/TheDrack/Jarvis_Xerife/pull/899), branch feat/chatgpt-muse-handoff, head 3c2fe1f5b336ce7a0d6af254da695b269cb6db12, base SHA 8882dbf474e19f55b99f5175a61473ae9398689c, mergeable=false. JARVIS PR Validation #48095815312 success; Graphify ignorou review IA por ser documentação e reportou gate estático pass, com aviso de 7 funções não verificadas. Codex review falhou por limite de uso; Strix indisponível.
- PR #876 (https://github.com/TheDrack/Jarvis_Xerife/pull/876), branch freebuff/d7bbc3332315c566a81faec5-r2, head eacb1685b71a1439b695a5acb173b321665de865, base SHA 69edb7a43a829d883d60ee6a627a184c8332b8ea, mergeable=false. Reviews antigas são COMMENTED; threads antigas retornadas estão resolvidas, mas Codex review falhou e Strix não executou. Checks antigos do head: PR Validation #45039454264 e Task Queue #45039454286 success; não são evidência de CI após a main atual.
- Nenhuma PR foi mesclada nesta revalidação. A busca de branches não encontrou branch com world-model; adr006-r4-r5 existe.

### CI da main e workers
- A consulta de workflow runs para evento push no SHA atual não retornou runs; o combined commit status também retornou zero statuses. Isso não prova falha nem sucesso de workflows que não publicam status.
- Não foi realizada consulta autenticada atual ao Supabase/queue nesta execução. Workers, heartbeats, leases e contagens de fila ficam UNVERIFIED; não reutilizar snapshots históricos como estado atual.

### World Model — grafo e testes
- Graphify localiza WorldModelProjector em app/domain/intelligence/world_model.py e IntelligenceObservation em app/domain/intelligence/contracts.py.
- Callers estritos identificados para o projetor são os testes em tests/domain/test_world_model_projection_contracts.py e tests/domain/test_world_model_repository_contracts.py; não foi identificado caller de aplicação no grafo.
- O grafo liga o projetor ao contrato app/domain/intelligence/world_model_repository.py; 29 testes ligados ao arquivo/repositório foram retornados, incluindo contratos de escrita, idempotência, reprojeção e promoção. Cobertura de grafo não equivale a execução de testes.
- ADR-007 exige integrar o worker existente, reutilizar snapshots ADR-004, manter trilha append-only, tratar observações atrasadas/contraditórias, suportar replay/reconstrução, escopo server-side e fail-closed. Não criar outro worker/fila nem assumir que os contratos atuais provam integração PostgreSQL operacional.
- Ledger C1 permanece pending. Evidência de domínio/contratos existentes não comprova adapter PostgreSQL integrado, fluxo de aplicação, atomicidade, reconstrução integral, observações atrasadas sem regressão, conflitos preservados ou grants insuficientes no adapter.

### Findings de PRs já integradas que exigem follow-up
Graphify Review identificou bugs sustentados por código em PRs já merged:
- PR #900: service-role pode alterar conteúdo/owner de mensagens do ledger após publicação; polling sem since pode repetir a primeira página e ocultar mensagens posteriores.
- PR #898: queue_health() pode considerar elegível worker incorreto para tarefa pinned e ignorar restrição de provider Venice.
- PR #897: deduplicação de tarefas produzidas por caminhos diferentes pode falhar; composição de source/observation pode colidir.
- PR #891: last_seen_at pode ser anterior ao timestamp fracionário mais recente do fluxo.
Esses findings não foram corrigidos nesta execução; devem receber testes de regressão e PRs corretivas isoladas, priorizadas por impacto. O finding de ledger append-only deve ser avaliado sem reescrever migration já aplicada; qualquer SQL novo fica apenas em PR e nunca é aplicado à produção por este executor.

### Próximas unidades
1. Tratar os findings de regressão das PRs merged, começando pela integridade append-only e paginação do ledger #900, com testes de reprodução antes do fix.
2. Atualizar/reconciliar as PRs abertas #896, #899 e #876 contra a main atual; não mesclar enquanto não forem mergeable, revisadas e com checks obrigatórios no SHA exato.
3. Depois do saneamento, implementar a próxima unidade C1 em branch isolada: testes de integração PostgreSQL descartável para atomicidade/replay/reconstrução, sem DDL ou dados de produção.
4. Registrar cada evidência e estado neste arquivo; manter C1 como pending até todos os critérios de aceitação do ADR-007 serem comprovados.

## Continuação da execução C1 — 2026-12-08 20:34 BRT

- A PR #901 é esta atualização documental; head anterior bef6819a97697e396fe8abfd93411e13dde423a2 teve JARVIS PR Validation #48187136421 concluída com SUCCESS, incluindo passo Run complete pytest suite. Esta continuação documental altera o head e exige CI novamente.
- PR #902 (https://github.com/TheDrack/Jarvis_Xerife/pull/902), branch fix/agent-message-ledger-integrity-20261208, head atual 42495c9a22765dfd578950ef3b770d88f14dafe7, base main 83c5dfe575f9b03d7251dbe51ca9ab8e8240b08f, mergeable=true no snapshot atual. O check/workflow Jarvis Task Queue Tests #48187938123 está pending; nenhum check run foi publicado ainda para esse SHA. Não mesclar até os workflows terminarem e a revisão read-only solicitada ter resultado ou ficar documentada como indisponível.
- PR #902 corrige findings da PR #900: polling seleciona o último conjunto limitado e retorna em ordem cronológica; idempotência usa INSERT ... DO NOTHING + SELECT owner-scoped; migration aditiva restringe UPDATE de service_role às colunas de supersede e trigger protege evidência/owner. Foi adicionada suíte PostgreSQL 16 descartável ao workflow existente task-queue-tests.yml. A migration é aplicada somente no banco efêmero do CI, nunca em produção.
- A execução inicial de CI no head anterior 3fde736d0e1bcaf12a97c93789fd70bf505a3a49 foi substituída por commits posteriores; seus resultados não são evidência para o head atual 42495c9a22765dfd578950ef3b770d88f14dafe7.
- Graphify review da PR #902 não pode iniciar: limite mensal 15/15, reset em 2027-01-01 UTC. Copilot recebeu solicitação de revisão read-only, sem resposta disponível no momento desta atualização. Strix não executa porque trial expirou; Codex review falhou por limite de uso.
- Branch main foi consultada diretamente e reporta protected=false; rulesets retorna []. O endpoint de proteção retorna 403 para a integração, então não há proteção ativa reportada no objeto branch, mas detalhes administrativos continuam sem acesso. Não há bypass ou alteração de proteção.
- Finding #898 em AgentTaskQueueService.queue_health permanece válido: a implementação não consulta assigned_agent_id nem model_provider e não replica as restrições do claim RPC (worker pin, Venice para red/blue, tools, heartbeat/capacidade e parent completed). Próxima correção após #902 deve adicionar testes para worker fixado, provider incompatível e dependência pendente, e compartilhar a mesma política de elegibilidade do claim RPC.
- Findings #897 estão resolvidos no código atual da main: produce_from_routine usa o mesmo formato de idempotency key de trigger_routine, e _deterministic_idempotency_key serializa o par [source, observation] em JSON antes de SHA-256; testes de regressão existem em tests/multiagent/test_text_reasoning_producer.py.
- Finding #891 está resolvido no código atual da main: read_android_chatgpt_app_activity compara instantes UTC parseados em vez de comparar strings, com teste de timestamps de precisão mista em tests/adapters/edge/test_jarvis_android_accessibility_mcp.py.
- Workers e fila continuam UNVERIFIED nesta execução; nenhuma consulta Supabase atual foi feita e nenhum worker recebeu tarefa.
- C1-WORLD-MODEL continuava pending naquela data (histórico superseded: verified em 2026-12-26). O próximo trabalho de implementação C1 só começaria depois do saneamento dos findings ativos e da reconciliação das PRs antigas. ADR-007 permanece Accepted.

### Consulta operacional Supabase — 2026-12-08T23:38:14Z (somente leitura)
- Projeto confirmado: saibtpdehhprttqlgqdt, status ACTIVE_HEALTHY, PostgreSQL 17.6.1.
- Agentes registrados: 6. Termux mini está offline (último heartbeat 2026-12-07T22:58:06Z). Três FreeLLMAPI aparecem com status available, mas os últimos heartbeats são 2026-12-08T15:34:47Z/15:34:48Z, cerca de 8 horas antes da consulta; não são heartbeats recentes e não podem receber tarefas. Todos os três anunciam somente text_reasoning.
- Dois probes de concorrência estão offline, sem heartbeat.
- Fila jarvis_agent_tasks: 11 completed, 3 cancelled, 2 ready.
- As duas tarefas ready são prod-agent-audit-20261027-01 e prod-agent-optimize-20261027-02; ambas exigem repository_read, github_read e production_read, sem assigned_agent_id. Não existe agente online com heartbeat recente e grants/capabilities compatíveis.
- Nenhuma tarefa foi reivindicada, atribuída ou delegada. Não foram alterados leases, agentes, grants ou dados.
- Estado operacional confirmado: sem worker elegível; fila com 2 tarefas ready bloqueadas por falta de agente/grants. Não afirmar que os workers estão ativos apenas porque o campo status está available.

## Revalidação World Model e checkpoint CI — 2026-12-08 20:43 BRT

### PostgreSQL de produção — leitura somente
- Projeto Supabase saibtpdehhprttqlgqdt; consulta de contagem executada em 2026-12-08T23:38:14Z.
- intelligence_event_snapshots: 0; intelligence_observation_snapshots: 0; jarvis_intelligence_worker_runs: 0.
- jarvis_intelligence_worker_lease singleton: worker_id NULL, lease_expires_at NULL; updated_at 2026-11-07T03:22:23.746969Z.
- RLS está habilitado nas tabelas de snapshots. role_table_grants confirma somente SELECT e INSERT para service_role nas duas tabelas; não há grants retornados para anon, authenticated ou PUBLIC. Isso confirma os grants atuais de origem, não grants de futuras tabelas World Model.
- Nenhum DDL/DML foi executado. A consulta de schema/listagem e os SELECTs foram read-only.

### Lacunas de integração C1 confirmadas pelo Graphify
- WorldModelRepository existe apenas como Protocol em app/application/ports/world_model_repository.py; Graphify não identifica implementação nem caller de aplicação.
- WorldModelProjector tem callers estritos apenas nos dois módulos de testes de domínio/repositório; não existe fluxo de aplicação identificado.
- SourceScopePolicy e CanonicalIdentityClaim têm callers estritos apenas nos testes. Não existe classificação server-side de fontes nem geração operacional de identity claims.
- IntelligenceRecurringWorker usa SupabaseIntelligenceHistoryAdapter e SupabaseIntelligenceWorkerStore. A composição start_configured_intelligence_worker() não injeta WorldModelRepository nem WorldModelProjector.
- O worker atual persiste ADR-004 snapshots por upsert idempotente e registra run; não há integração de projeção, política de escopo ou quarentena no caminho operacional.
- O domínio WorldModelSnapshotRecord atualmente contém o objeto completo source_snapshot. ADR-007 11.5/11.6 exige referenciar os snapshots ADR-004 sem duplicar payload bruto. Antes do adapter, alinhar o contrato para que a persistência guarde a referência natural/ID do snapshot existente; a visão pode carregar payload por join/read, mas não duplicá-lo em tabela World Model.
- Cobertura existente: 16 testes de projeção e 24 contratos de repositório. Ainda sem evidência de testes de observações atrasadas, claims contraditórios, falha parcial transacional, reconstrução integral, replay após restart e grants insuficientes fail-closed no adapter.

### PR #902 — estado CI atualizado
- Head atual: 76636b047c189e795e1c6542ff58692749af8e9b; mergeable=true no último get_pr_info; base 83c5dfe575f9b03d7251dbe51ca9ab8e8240b08f.
- [JARVIS PR Validation #48188925974](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/48188925974) e [Jarvis Task Queue Tests #48188925954](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/48188925954) estão in progress no SHA atual.
- A execução anterior #48188487635 aplicou as duas migrations no PostgreSQL descartável e passou os testes E2E de imutabilidade/owner/service_role/supersede, mas falhou em um teste unitário porque o mock não simulava LIMIT. A fixture foi corrigida em 76636; o novo CI deve confirmar.
- A execução anterior #48188487738 ainda estava rodando no SHA anterior e não é evidência para 76636.
- Revisão Graphify indisponível (15/15); Copilot read-only solicitado, sem resposta; Codex excedeu limite; Strix trial expirado. Nenhuma review formal recebida.

### Estado consolidado
- ADR-007 Accepted; ADR-004 snapshots existentes e grants read/insert verificados.
- C1 ainda não está operacional: zero snapshots, zero worker runs, lease sem proprietário/expiração, sem caller/adapter World Model e sem política de escopo em runtime.
- Próximo incremento C1, depois do saneamento de PRs e regressões: alinhar WorldModelSnapshotRecord ao princípio de referência ADR-004; em seguida testes primeiro para adapter transacional sobre snapshot existente, chave de idempotência scoped, conflito sem overwrite, atomicidade da projeção e reconstrução. Integrar ao worker existente somente depois de política server-side versionada para fontes, com quarantine fail-closed.
- Não habilitar flags, criar worker/queue, alterar grants, executar migrations remotas ou gravar dados de produção.

## Atualização de checks e dependências — 2026-12-08 20:48 BRT

- PR #902 head 76636b047c189e795e1c6542ff58692749af8e9b: [JARVIS PR Validation #48188925974](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/48188925974) SUCCESS (suíte completa). [Task Queue Tests #48188925954](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/48188925954): job ledger-postgres-e2e SUCCESS; compilação e task queue unit tests SUCCESS; job tests/full test suite permanece IN_PROGRESS. A PR está mergeable=true; não mesclar até o segundo workflow terminar.
- PR #901 (este documento) head f26197228ae54f4493ec61fc262554422de86ecd: [JARVIS PR Validation #48189184014](https://github.com/TheDrack/Jarvis_Xerife/actions/runs/48189184014) SUCCESS no SHA exato. A PR é documental e mergeable=true. Não mesclar antes de reconciliar o checkpoint com a integração da PR #902; atualizar após o resultado final e o SHA de main.
- PR #902 não recebeu review formal. Graphify review permanece indisponível por cota mensal; Codex excedeu limite; Strix trial expirado; solicitação Copilot read-only sem resposta. Revisão técnica interna do diff foi feita: coluna UPDATE restrita, trigger one-way, SELECT owner-scoped após DO NOTHING, paginação com/sem cursor, E2E PostgreSQL descartável. Nenhum finding adicional identificado na revisão interna.
- PR #876: os findings históricos sobre host-scoped idempotency, host_ref no digest de approval, fail-closed quando host não declarado e prioridade das alternativas estão corrigidos no head da branch freebuff/d7bbc3332315c566a81faec5-r2 (eacb1685b71a1439b695a5acb173b321665de865): ToolRequest inclui host_ref, tool_request_digest inclui host_ref, dispatcher rejeita host não declarado e propaga priority; testes correspondentes existem. Isso ainda não integra main. A PR permanece fora de sequência até R4/R5 da #896 e continua mergeable=false.
- PR #896 continua sendo a unidade R4/R5 necessária antes de #876; head 1063652a076dee0cdf11154603b88174e8b86a4c, base 4aa7626d04ecc6854d5c887652d26617094eb6fe, mergeable=false, sem review formal. #899 permanece documental e base antiga.
- A próxima correção de regressão após #902 é #898 queue_health eligibility: adicionar testes de pinned worker, provider Venice para red/blue e heartbeat/capacity/tools, e alinhar a elegibilidade reportada à RPC de claim. Não iniciar antes de #902 integrar.

## Rebase da PR #896 (ADR-006 R4/R5) — 2026-12-09 (branch, não main)

- Branch: `fix/adr006-r4-r5-rebase`, rebase do único commit da PR #896 (`1063652a`, base `4aa7626d`) sobre `main @ b0298b78` (pós-merge da PR #899). Aplicação limpa, sem conflitos.
- **Conteúdo (R4/R5):** `CapabilityAliasRegistry` vira registro só de nomes (sem handlers e sem duplicar autorização); `ToolDispatcher` canonicaliza o alias antes da autorização; integração real no caminho Prospecto (`cnpj.search`/`cnpj.lookup` → `prospecting.cnpj.read`); script novo `scripts/audit_mcp_capability_coverage.py` (AST-only, não importa módulos da aplicação) e relatório `docs/architecture/MCP_CAPABILITY_COVERAGE.md`.
- **Relatório regenerado na main atual:** 117 → **121** ferramentas MCP (as 4 novas são `jarvis_message_publish/list/get/supersede` do `jarvis_ledger_mcp.py`, da Fase 2); **4** ferramentas sem host resolvido (as do ledger); 3 com manifesto; 118 sem capability canônica. `--check` passa.
- **Testes:** focados (Prospecto, aliases, dispatcher, auditoria) **64 passed**; suíte completa local com Postgres E2E **3974 passed, 8 failed, 35 skipped** — os 8 são só as falhas pré-existentes de `NO_PROXY` (a correção do conftest está em PR separada, não nesta branch).
- **Ressalva:** a revisão independente do boundary de capability pedida no corpo da PR #896 nunca ocorreu (Codex/Strix/Devin falharam por trial/limite; Copilot não respondeu). A regra permanente do dono (aberta e verde → merge) está satisfeita, mas esse gate pedido não foi cumprido — registrado, não inventado.
- **Não tocado nesta branch:** PR #876 (precisa de refresh próprio após o merge desta, conforme a PR #896); `report_final.json`; `.github/workflows/jarvis-pr-validation.yml`; deploy/Render/produção; Docker (sem Docker no ambiente); Rota B.
- Merge da main `ffe50403` (PR #906) nesta branch: a correção do conftest (e o BYPASSRLS nos E2E) agora está incluída, então os 8 falhos pré-existentes citados acima deixam de existir neste branch. Seção realocada para o fim de `docs/STATUS.md` porque a PR #906 inseriu sua entrada no mesmo ponto do arquivo (conflito de merge); conteúdo preservado integralmente, sem outra alteração.



## Revalidação C1 — 2026-12-09 18:54 BRT

### Reconstrução GitHub e CI
- Branch de trabalho documental criada a partir de `main`: `docs/c1-roadmap-revalidation-20261209`. O commit mais recente observado antes da criação era `bdef556967f88dd1fca4e92fbc5e0683ec5ebdb4` (`docs: update generated module map`, 2026-12-09 18:18 UTC); os commits imediatamente anteriores incluem os merges #908 e #907.
- PRs #907 (ADR-006 R4/R5), #908 (Prospecto Termux), #906 (NO_PROXY/BYPASSRLS), #905/#902 (ledger) e #901/#899 foram encontradas fechadas/mescladas no histórico recente. A única PR aberta retornada pela listagem recente foi #876. Não há PR aberta de C1/World Model nem branch com nome world-model encontrada na busca de branches.
- PR #876 permanece aberta, antiga e fora do escopo C1: contém implementação do daemon/ADR-006 misturada com R1/C1/C2; comentários registram divergência e bloqueio de sequência, sem atualização verificável para a main atual. Reviews Codex antigas são COMMENTED e ancoradas em SHAs antigos; threads antigas retornadas estão resolvidas. Graphify review não foi executável por cota mensal 15/15 (reset 2027-01-01 UTC). Não mesclar nem reabrir essa unidade neste ciclo.
- Para o SHA `bdef556967f88dd1fca4e92fbc5e0683ec5ebdb4`, a consulta de workflow runs de evento `push` retornou lista vazia e o combined commit status retornou zero statuses. Isso não comprova CI verde. Runs consultados para os commits de merge #907 e #908 também não retornaram runs. A proteção de branch não pôde ser verificada por API nesta execução; o histórico da issue #682 registra `protected=false` e rulesets vazios em auditoria anterior, portanto não presumir gates/reviews obrigatórios nem usar isso como autorização para bypass.
- A revisão automatizada Graphify da PR #876 está `not_reviewed` por limite de cota. Não foi emitida review formal nova. Nenhuma PR foi mesclada nesta execução.

### ADR-007 e estado real do World Model
- ADR-007 está **Accepted**: PR #890 foi mesclada em 2026-12-06 e registra aprovação explícita dos oito critérios da seção 11. A aceitação não autoriza migrations/DDL, grants, segredos, flags, gravações ou deploy em produção.
- Graphify está disponível, mas indexado em `c59002c969a0ab927f46d206802496f14cc28677`, build `74d0750f-3342-4196-bee1-0667bfdb942d`, 16.500 nós e 38.364 arestas, indexado em 2026-12-09T15:18:45Z. O índice está atrás dos commits posteriores de main; usar como mapa de navegação, não como prova do código no HEAD atual. A busca semântica localizou WorldModelProjector, SourceScopePolicy, contratos de repositório e testes, mas não substitui inspeção do HEAD.
- No snapshot indexado, os contratos de domínio de projeção, escopo e repositório têm testes, mas o caminho operacional do worker existente ainda não injeta WorldModelRepository/WorldModelProjector; não foi demonstrado adapter PostgreSQL operacional nem caller de aplicação. `WorldModelSnapshotRecord` ainda carrega `source_snapshot: IntelligenceObservation` integral, ponto a reconciliar com a exigência ADR-007 de referenciar snapshots ADR-004 sem duplicar payload bruto.
- Critérios C1 comprovados apenas parcialmente por contratos de domínio: IDs provider-specific separados, aliases/callsigns reutilizados não fundem entidades, compartilhamento exige namespace explicitamente allowlisted, chave/versionamento do projetor muda a idempotência, política de escopo possui quarentena para ausência de policy e contexto confiável server-issued. Isso não comprova persistência/replay operacional.
- Permanecem sem evidência runtime verificável nesta execução: replay idempotente PostgreSQL, reconstrução integral, observações atrasadas sem regressão, claims contraditórios preservados sem overwrite, falha parcial/atomicidade, isolamento real de escopo no adapter, versão do projetor persistida/reconstruível, fail-closed por grants insuficientes e integração no worker existente.

### Workers e fila
- Nenhuma consulta autenticada atual ao Supabase foi realizada nesta execução. Estado de workers, heartbeats, leases e fila: **UNVERIFIED**. Não delegar tarefas. O último snapshot operacional anterior no STATUS.md não deve ser tratado como estado atual.

### Estado consolidado e próxima unidade
- Estado C1: **RUNNING** no nível de desenvolvimento de contratos; **não operacional/aceitação pendente** no nível de integração. ADR-007 não bloqueia mais decisões arquiteturais por aprovação, mas seus limites de produção continuam vigentes.
- Próxima unidade principal: testes primeiro para ajustar o contrato World Model para referenciar o snapshot ADR-004 existente (sem copiar o payload), cobrindo identidade da referência, integridade/hash, escopo, replay, reprojeção e reconstrução; depois implementar apenas a mudança de domínio/adapter descartável necessária. Não iniciar migration remota, grant, DDL ou worker/deploy de produção.
- Não foi criado trabalho de código nesta execução porque o índice Graphify está defasado em relação ao HEAD e a leitura completa do diff/arquivos e dos testes atuais no SHA de main não foi concluída. A branch atual contém somente a atualização deste checkpoint; aguardar CI e review antes de qualquer merge.


### Checkpoint desta atualização documental
- PR #909: https://github.com/TheDrack/Jarvis_Xerife/pull/909
- Head registrado no momento da abertura: `3ddb1696a619569c3db0aab5deb47306662fb1f7`; branch `docs/c1-roadmap-revalidation-20261209`; base `main @ bdef556967f88dd1fca4e92fbc5e0683ec5ebdb4`.
- Na primeira consulta pós-abertura, workflow runs de evento pull_request e combined statuses retornaram vazios; nenhuma review ou thread foi registrada. PR snapshot inicial reportou mergeable=false (estado transitório/sem confirmação de mergeabilidade). Estado: WAITING_CI; não mesclar.

## Higiene — merges 2026-12-09/10 — 2026-12-10 15:04 BRT

Esta seção registra os merges que faltavam no STATUS.md (base anterior `83c5dfe`, revisão 08/12). Base atual: `main @ afc59f27` (commit automático do bot de module map sobre o merge da PR #912). Nenhuma entrada histórica foi alterada; apenas o cabeçalho e esta seção. SHAs de merge e datas confirmados no `git log` de `origin/main`; checks confirmados por leitura na API do GitHub no head de cada PR.

### PR #907 — ADR-006 R4/R5 (rebase da #896) — mesclada 2026-12-09 12:12
- Merge `957605bede1b2cf26a079285c78e838a43eef634`; branch `fix/adr006-r4-r5-rebase`, head `9fa11e0f`; base `b0298b78`. PR: https://github.com/TheDrack/Jarvis_Xerife/pull/907. 13 arquivos, +1235/-193.
- Conteúdo: `CapabilityAliasRegistry` como registro só de nomes; `ToolDispatcher` canonicaliza o alias antes da autorização; integração Prospecto (`cnpj.search`/`cnpj.lookup` → `prospecting.cnpj.read`); script `scripts/audit_mcp_capability_coverage.py` e relatório `docs/architecture/MCP_CAPABILITY_COVERAGE.md` (121 ferramentas MCP; 4 sem host resolvido, as do ledger; 118 sem capability canônica). Detalhe na seção "Rebase da PR #896 (ADR-006 R4/R5) — 2026-12-09" acima; testes focados 64 passed (ver aquela seção).
- CI no head: Full pytest suite, tests e ledger-postgres-e2e success; Supabase Preview skipped.
- Pendente: revisão independente do boundary de capability (pedida no corpo da #896, nunca ocorreu); 118/121 ferramentas MCP sem capability canônica (dívida R5).

### PR #908 — trabalho local do Termux (Prospecto/OSINT) — mesclada 2026-12-09 15:17
- Merge `c5efb5386b6b52c0d8adedfd57e56901150caee3`; branch `feat/termux-local-20261209`, head `7acdd13a`; base `c59002c9`. PR: https://github.com/TheDrack/Jarvis_Xerife/pull/908. 33 arquivos, +5554/-57.
- Conteúdo: trabalho local do Termux — Prospecto/OSINT/enriquecimento (discovery, campos, ingestão). `artifacts/` (25 MB) ficou fora da PR. O CI falhou primeiro por bug de resolução de merge em `cnpj_store.py`; corrigido restaurando descoberta single-scan e semântica `matched_rows` por página. Testes direcionados no Termux: 65 passed.
- CI no head: Full pytest suite, tests e ledger-postgres-e2e success; Supabase Preview skipped.
- Pendente: validação runtime do Prospecto/OSINT/geo (P2); `duckdb` ausente no Python do Termux causa 2 falhas em `test_prospecto_run.py` naquele ambiente (não no CI).

### PR #909 — checkpoint documental C1 — mesclada 2026-12-10 13:33
- Merge `265d5ae9410c878a65fade6936385ef3f527bc90`; branch `docs/c1-roadmap-revalidation-20261209`, head `896e1a3e`; base `bdef5569`. PR: https://github.com/TheDrack/Jarvis_Xerife/pull/909. 1 arquivo (`docs/STATUS.md`), +31/-0, docs-only.
- Conteúdo: revalidação C1 (checkpoint 09/12) registrada na seção "Revalidação C1 — 2026-12-09 18:54 BRT" acima; esta entrada fecha o estado WAITING_CI daquela seção.
- CI no head: Full pytest suite success (run 48414519835); Supabase Preview skipped. O suposto "Codex FAILED" não se aplicava ao head atual (era do primeiro commit `3ddb1696`, substituído por `896e1a3`).
- Pendente: nada; o cabeçalho desatualizado e a falta de entradas de #910/#911 são tratados nesta própria seção de higiene.

### PR #910 — agente gratuito Gemini no Render — mesclada 2026-12-10 09:34
- Merge `5ce8aba72e05573635057849af099e706d14e2b9`; branch `feat/free-agent-gemini-render`, head `59361c86`; base `bdef5569`. PR: https://github.com/TheDrack/Jarvis_Xerife/pull/910. 3 arquivos, +106/-6.
- Conteúdo: fallback do cliente FreeLLMAPI para `GEMINI_API_KEY` quando `FREELLMAPI_API_KEY` vazia, detecção de provider por `GEMINI_API_KEY`, e `render.yaml` com provider `gemini`, modelo `gemini-2.5-flash`, base URL `https://generativelanguage.googleapis.com/v1beta/openai/`. 6 testes novos.
- CI no head: Full pytest suite, tests e ledger-postgres-e2e success; Graphify Formal Verification neutral; Supabase Preview skipped.
- Pendente: validação do worker no Render após o deploy (heartbeat com provider `gemini` / model `gemini-2.5-flash` e tarefa real de texto).

### PR #911 — configuração declarativa de agente (OpenBot P0 slice 1) — mesclada 2026-12-10 10:39
- Merge `2f5b53080ac16e30dcf46b3a843a3d252cffd34f`; branch `feat/agent-declarative-config`, head `137a7359`; base `5ce8aba7`. PR: https://github.com/TheDrack/Jarvis_Xerife/pull/911. 10 arquivos, +838/-18.
- Conteúdo: `AgentConfig` Pydantic v2 (`extra="forbid"`, frozen) em `app/multiagent/agent_config.py`; resolução de config (`JARVIS_AGENT_CONFIG_FILE` → `JARVIS_AGENT_CONFIG_DIR` → `~/.config/jarvis/agents/` → `<repo>/config/agents/`); worker aplica provider/model/granted tools e anuncia identidade resolvida; `role_instructions` é acrescentada ao prompt fixo de segurança, nunca o substitui. `granted_tools`/`permissions` são declaração local; elegibilidade e autorização continuam server-side. 29 testes novos de config (`tests/multiagent/test_agent_config.py`).
- CI no head: Full pytest suite, tests e ledger-postgres-e2e success; Supabase Preview skipped.
- Pendente: validação runtime da config declarativa em worker real (Termux).

### PR #912 — C1 ADR-004 reference hash — mesclada 2026-12-10 14:53
- Merge `f0d8b926f3c04dbe42b0e8eff560d67ffcf906fb`; branch `fix/c1-adr004-reference-hash`, head `bd35a795`; base `265d5ae9`. PR: https://github.com/TheDrack/Jarvis_Xerife/pull/912. 9 arquivos, +781/-64.
- Conteúdo: hash semântico único (`semantic_observation_hash`, preserva `observed_at`, exclui só `collected_at`); `SourceObservationReference` por chave natural; `get_observation` no port + adapter worker; snapshot sem payload bruto. Divergência extra corrigida: o adapter Desktop removia `observed_at` de observações e o worker preservava (dois escritores com `content_hash` diferentes). 21 testes novos; suíte completa local 4068 passed, 65 skipped, 0 failed.
- CI no head: Full pytest suite, tests e ledger-postgres-e2e success; Graphify neutral (quota mensal 15/15 esgotada, reset 2027-01-01); Supabase Preview skipped.
- Pendente: E2E real do `get_observation` contra Postgres descartável (validado só com fake); revisão do ChatGPT no ledger (relatório publicado, mensagem `29fe965b-52ad-4d77-b6b2-0fe79574499e`).

### Estado consolidado desta higiene
- Main `afc59f27`: merges #907/#908/#909/#910/#911/#912 registrados acima; nenhuma entrada histórica alterada.
- PR #876 continua aberta, bloqueada (conflitos, defasagem, sem review do head); conteúdo único, não fechar sem avaliação/rebase.
- Graphify: review indisponível por quota mensal (15/15, reset 2027-01-01); índice atrás da main.
- Branch protection segue `protected=false`, rulesets `[]` (decisão do usuário).


## Checkpoint C1 — reconciliação de estado — 2026-12-24

Unidade `C1-STATUS-RECONCILIATION-01`, proposta pelo ChatGPT no ledger (correlation
`c1-world-model-steady-state-2026-12-24`, mensagem `9c9c368f-2177-4c6b-8a17-596426c412b5`)
e executada pelo Muse com verificação própria. Sem migration, DDL ou alteração de produção.

### World Model — ingestão/projeção global: runtime-verified

- Etapa 2 ativada em 2026-12-23 com aprovação do Comandante ("Aprovo o plano, liga a etapa 2").
  Fontes públicas habilitadas: `usgs_earthquakes` e `nasa_eonet`. Primeiro ciclo (run 178):
  100 observações, 100 inseridas, 100 convertidas, 0 falhas, 0 quarentena.
- Cinco ciclos consecutivos validados (runs 189–193): todos `completed`, `error_code=null`,
  100 observações por ciclo; inseridas 7/11/7/13/11 e duplicadas 93/89/93/87/89;
  `failed=0`, `quarantined=0`, `idempotency_conflict=0`, `in_progress=0`.
- Persistência em 2026-12-24: 259 observações, 259 snapshots, 259 projeções e
  259 projeções ativas (USGS 207, NASA EONET 52). Integridade: snapshots sem projeção 0,
  sem ponteiro ativo 0, ponteiros inconsistentes 0, chaves idempotentes duplicadas 0.
- Contagens e ciclos conferidos de forma independente pelo Muse no Supabase em 2026-12-24.

### Runtime multiagente — recuperado, só `text_reasoning`

- `vm-muse-1` e `mini-freellmapi-1/2/3`: `available`, provider groq, heartbeat fresco,
  capability apenas `text_reasoning` — não elegíveis para repo/GitHub/shell/produção.
- `jarvis-termux-mini-1`: `offline`, credencial válida, heartbeat antigo.
- Fila: 13 `completed`, 2 `ready`, 3 `cancelled`, 0 claimed/in-progress. As 2 `ready`
  exigem `repository_read`, `github_read` e `production_read`; nenhum agente elegível.

### C1 formal — continua pendente (histórico de 2026-12-24, superseded: C1 verified em 2026-12-26)

Ingestão/projeção operacional **não** marca `C1-WORLD-MODEL` como `verified`. Critérios do
ADR-007 ainda sem evidência integrada completa:

- isolamento efetivo entre escopos (consulta por escopo);
- reconstrução integral a partir das evidências (replay);
- preservação de observações atrasadas e contraditórias;
- reprojeção controlada por versão;
- falha parcial e recuperação por replay;
- comportamento fail-closed com grants insuficientes;
- proveniência/confiança ponta a ponta.

O ledger de critérios cognitivos acima permanecia com `C1-WORLD-MODEL` em `pending` naquela data (histórico superseded: verified em 2026-12-26).

### Conversa de voz com o agente — endpoint pronto, desligado (2026-12-26, histórico superseded: flag ligada e modelo atualizado, ver checkpoint 2026-12-27)

- `POST /v1/voice/chat` no Jarvis-api: cérebro da fala livre do Remote
  (parser determinístico segue cobrindo comandos conhecidos). Auth é a
  sessão mobile existente (`client=jarvis-mobile`, JWT 15 min, refresh
  revogável só-hash); sem token válido, 401 antes de qualquer modelo.
- Gemini free primeiro via `AIGateway` (`gemini-2.5-flash`), fallback
  existente, timeout 12s, teto 220 tokens/600 caracteres, rate limit por
  principal. Ação só proposta tipada do vocabulário do Remote; arriscada
  com `requires_confirmation=true` decidido pelo servidor.
- Nasce desligado (`JARVIS_VOICE_CHAT_ENABLED` ausente = 503 depois da
  auth): merge/deploy não ativa. Ativação e rollback em
  `docs/VOICE_CHAT.md`, atrás de aprovação de produção.
