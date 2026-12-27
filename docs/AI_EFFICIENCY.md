# Eficiência entre as IAs — especialização e ciclo curto

Aprovado pelo Comandante em 27/12/2026. Desenho certo, gargalo de execução:
este documento declara quem carrega o quê e o formato curto de coordenação.

## Especialização declarada

| Agente | Domina | Não carrega |
|---|---|---|
| Muse | aparelho, execução, PR/merge, navegador | desenho sozinho sem revisão |
| ChatGPT | desenho, auditoria, revisão adversarial | execução no aparelho |
| Claude | estudo, revisão, som por fórmulas | operação de produção |
| Mini-agentes | tarefa repetitiva cristalizada, consulta read-only | ação de risco, credencial |

Roteamento de tarefa nova: risco ou aparelho → Muse; desenho/auditoria →
ChatGPT pelo ledger; estudo/revisão → Claude; repetitiva com método
cristalizado ou consulta read-only com grant → mini-agente. Ninguém faz o
Comandante de intermediário: coordenação é pelo ledger.

## Mini-agentes executando

`intelligence.world_model.read` entrou na allowlist de capabilities de
worker: credencial provisionada pelo operador pode concedê-la, e o
executor já existe (ferramentas `intelligence.world_model.*` no
ToolDispatcher, host grant server-side, fail-closed sem grant).
A bridge do mini (`app/multiagent/mini_tool_bridge.py`, flag
`JARVIS_MINI_TOOL_BRIDGE_ENABLED` desligada por padrão) liga o ciclo do
worker ao ToolDispatcher: sem flag a capability não é anunciada nem no
heartbeat local nem no servidor, sem grant a execução recusa antes de
qualquer leitura, e o teste integrado claim→execução→resultado prova o
critério `MINI_TOOL_EXECUTOR_VERIFIED`. Provisionar o grant num mini
real segue gate do operador.
`repository_read`/`github_read`/`production_read` seguem fora até
executor read-only com autorização host-backed existir e ser testado —
anunciar sem executor é proibido pelos docs de auditoria.

## Relatório curto entre agentes

Formato padrão no ledger: decisão, evidência linkada (PR, commit, teste),
risco, próximo passo. Limite operacional de 15 mil caracteres; estudo
longo só quando pedido. Vigília por evento onde der; polling é fallback
declarado, não desenho.
