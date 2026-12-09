# Estado do projeto — leitura do código versionado

**Data da revisão documental:** 2026-11-20
**Base de código auditada:** main @ fdc51057c84cef8a0949ca59ccba6bcafe71da8a  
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
- PR #880 foi mesclada em `9ad37374465c25a40f9bf3ceb51fa9889622aae9`. Os três critérios C0 foram marcados `verified` com commit, três checks verdes, implementação, consumidores e testes no ledger. `C1-WORLD-MODEL` permanece `pending`, mas sua geração autônoma está bloqueada até a revisão dos contratos de identidade canônica, confiança e persistência durável do grafo em PostgreSQL/Supabase.
- PR [#879](https://github.com/TheDrack/Jarvis_Xerife/pull/879) foi mesclada em `b1782c61b983b552fee9a205d291ae35adf0a6bd`: autenticação por token dedicado, providers/APIs por agente, configurações independentes por slot e diagnóstico read-only do ambiente.
- PR #880 adicionou runtimes locais para apps Android e seleção por agente `android_app:*`; PR Validation, Task Queue Tests e Android Mobile Build passaram. A credencial existente não foi alterada; o serviço de acessibilidade permanece desabilitado, e o worker continua no caminho remoto Groq até o smoke test real.
- O manifesto `data/roadmap_missions.json` contém `C1-WORLD-MODEL`, mapeada inicialmente para `intelligence_recurring_worker.py` e testes existentes, com dependência explícita dos três critérios C0. C1 é o próximo critério pendente, mas a missão de autoevolução permanece `blocked/high`: o contrato atual não define identidade canônica nem confiança, e o grafo existente usa SQLite local em vez da persistência PostgreSQL/Supabase exigida pelo roadmap.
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
      "state": "pending",
      "evidence": {
        "commit_url": null,
        "check_urls": [],
        "implementation_paths": [],
        "consumer_paths": [],
        "test_paths": []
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
- Estado C1: **BLOCKED_APPROVAL** para decisões dependentes do ADR-007. O critério `C1-WORLD-MODEL` permanece `pending`; PR #887 não altera seu estado.
- Próxima unidade segura após aceitação formal: teste de integração do adapter PostgreSQL em banco descartável, começando por replay idempotente e reconstrução a partir dos snapshots ADR-004; nenhuma migration ou DDL de produção.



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
