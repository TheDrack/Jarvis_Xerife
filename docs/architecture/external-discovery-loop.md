# Loop de auto-evolução com garantia (interno CAP + externo)

Decisão do usuário (14/12/2026): o processo "descobrir uma melhoria externa,
comparar com o Jarvis, implementar a melhor integração" (exemplo manual:
CLI-Anything) e o avanço da lista de capacidades CAP devem ocorrer
automaticamente, com garantia verificável — não depender de o usuário apontar.

## Auditoria do que existia (14/12/2026, main de49ca94)

| Peça | Estado real | Onde quebrava |
|---|---|---|
| `auto_evolution_triggerV2.yml` (horário, `EVOLUTION_ENABLED=true`) | Roda, gate aberto | Seletor idle: `data/roadmap_missions.json` só tem `C1-WORLD-MODEL` (blocked/high). Sem missão elegível, nada acontece — para sempre, em silêncio. |
| `hourly_curiosity_audit.yml` + `scripts/hourly_curiosity_audit.py` | Roda de hora em hora | Só olha para dentro (roadmap, marcadores, testes) e só gera relatório em artefato. Nenhuma descoberta externa, nenhuma decisão, nenhum progresso. |
| `CuriosityEngine` / `CuriosityIntake` / `assistant_curiosity` | Código existe | Observacional por desenho ("nunca dispara auto-evolução"); sem agendamento próprio nem fonte externa. |
| `CognitiveLoop` observe (PR #931) | Primeira fatia | Só observa; não descobre, não propõe, não implementa. |
| `capability_gap_reporter` | Código existe | Relatório de gaps sem loop de avanço nem missões geradas. |
| `homeostase.yml` | Roda em falha de workflow | Auto-cura reativa, não evolução. |
| Catálogo CAP (`data/capabilities.json`) | 102 capacidades: 68 unverified (claimed complete), 21 pending, 13 partial | Ninguém verifica as 68 contra evidência nem gera missões das pending/partial; a única missão blocked trava o seletor. |

Resumo: havia agendamento e peças de observação, mas **nenhum loop fechado**
descoberta → avaliação → decisão registrada → missão/proposta, e o idle era
silencioso.

## O loop implementado (fatia 1)

Workflow diário `external_discovery_loop.yml` (12:17 UTC + dispatch manual),
permissões mínimas (`contents: read`, `issues: write`), executando
`scripts/external_discovery_loop.py`:

1. **Descoberta externa** — GitHub Search API (somente leitura) com queries
   temáticas do Jarvis (ai-agents, mcp-server, multi-agent, agent-memory,
   llm-tools). Teto de 5 candidatos novos avaliados por ciclo.
2. **Avaliação estruturada determinística** (`external_discovery.evaluate`):
   relevância temática, maturidade (stars), atividade recente, licença
   (permissiva/copyleft/ausente), stack Python e red flags de metadados
   (arquivado, fork, `curl | bash`, telemetria, sem push há 1 ano).
   Decisão registrada: `propor` (score ≥ 70), `observar` (≥ 45), `ignorar`.
   A análise profunda (código, registry, shell, pin de commit — como no
   estudo do CLI-Anything) continua sendo etapa do estudo aprovado, não do
   ciclo automático.
3. **Roadmap interno CAP** (`capability_progress`): progresso mensurável
   (complete/unverified/partial/pending/blocked), missões elegíveis geradas
   das pending/partial com dependências satisfeitas (prioridade, critérios
   de aceite, flag de gate do usuário para itens econômicos/credencial) e
   fila de verificação das unverified ordenada pela evidência mais fraca
   (módulo `cap_XXX.py`, referência em teste). A missão blocked/high
   (C1-WORLD-MODEL/CAP-029) é excluída e **não trava o resto**.
4. **Registro persistente** — issue única de registro com relatório legível
   + bloco JSON de estado (dedup entre ciclos, histórico de progresso CAP
   de até 90 ciclos). Dados fora do repo, sem segredo novo (token do
   próprio Actions). Catálogos (`capabilities.json`,
   `roadmap_missions.json`) seguem no repo, padrão existente.
5. **Garantia de execução**:
   - agendamento real diário no Actions;
   - zero candidatos na descoberta = **falha do workflow** (queries são
     amplas; zero significa loop quebrado, não "nada novo");
   - falha abre issue de alerta automaticamente;
   - ciclo anterior atrasado (> 8 dias) é sinalizado no registro;
   - resumo do ciclo no step summary + artefato (90 dias);
   - dedup: repo já avaliado só reentra se mudou materialmente
     (push ≥ 30 dias mais novo que o da avaliação).
6. **Gates preservados**: o loop propõe e registra; não instala, não executa
   código externo, não abre PR de integração, não gasta, não toca credencial
   nem DDL. Implementação segue branch + PR + CI verde + revisão adversarial,
   com aprovação do usuário em uma palavra para cada proposta forte.

## Como o usuário verifica

- Issue "[Jarvis] Descoberta externa — registro do loop de auto-evolução":
  última execução, ciclos, candidatos avaliados, propostas, progresso CAP,
  missões elegíveis e fila de verificação.
- Actions → "🔭 JARVIS External Discovery Loop": runs diários e resumos.
- Se quebrar: issue de alerta "[Jarvis] Loop de descoberta externa quebrou".

## Próximas fatias

1. Verificação em massa das 68 unverified: executar evidência real por CAP
   (comando + resultado) e corrigir `claimed_status` sem sustentação,
   respeitando ADR-006 (complete só com evidência registrada).
2. Estudo profundo automático do candidato proposto (clone somente leitura,
   checklist de riscos do CLI-Anything) gerando plano de integração em fatias.
3. Execução da missão CAP elegível pelo mecanismo de evolução existente,
   atrás dos mesmos gates.
