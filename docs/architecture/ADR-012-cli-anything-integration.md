# ADR-012 — Integração CLI-Anything: metodologia como skill, harness pinado atrás do gateway

**Status:** aceito em 14/12/2026 (decisão do operador); fatias 0–1 mescladas
(PR #937). Fatia 2 redefinida pelo operador em 14/12/2026: ferramenta
própria leve de documentos do Prospecto, sem harness externo (seção 6).
**Contexto:** o CLI-Anything (`HKUDS/CLI-Anything`, Apache-2.0) propõe tornar
software "agent-native" gerando uma CLI Click com `--json` e um `SKILL.md` por
software. O estudo de 14/12/2026 (clone lido arquivo a arquivo, nenhum código
executado) verificou: o "gerador" é um SOP em Markdown (`HARNESS.md`) executado
por um agente de código forte, não um programa determinístico; há dezenas de
harnesses comunitários e um CLI-Hub (`cli-anything-hub`) que instala a partir de
registry remoto **sem assinatura**, com `install_cmd` vindo do registry,
`shell=True` para installs tipo `curl | bash`, `pip install git+https` **sem pin
de commit** e telemetria PostHog por padrão. O formato de `SKILL.md` gerado é o
mesmo padrão que o Jarvis já usa em `skills/*/SKILL.md`.

## Decisões

### 1. Adotar a metodologia, não a dependência (opção B + A estreito)

- A metodologia vira skill do Jarvis (`skills/jarvis-cli-harness/SKILL.md`),
  adaptada às regras da casa, com atribuição Apache-2.0 à origem.
- Harness real só entra **um por vez, pinado por commit**, instalado em venv
  isolado fora do Termux, exposto por adapter subprocess contido + manifest
  `origin: third_party`, `trust_level: community` (ou `untrusted` até provar)
  em `config/tool_registry.json` + grant explícito por operação no
  `granted_tools` do agente que for usar. Sem grant curinga, nunca.
- Fork do monorepo e dependência direta do `cli-hub` estão **rejeitados**:
  passivo de manutenção e supply chain incompatível com o fail-closed (B1).

### 2. CLI-Hub é descoberta somente leitura, nunca instalador

- Nunca rodar `cli-hub install` (nem meta-skill que instala sozinho) em host
  do Jarvis, Termux incluído. Quem controla o registry controla código no host.
- Instalação de harness é ato revisado: pin de commit, leitura do código,
  checklist da seção 4 preenchido na PR que adiciona o manifest.
- Se o Hub for consultado para descoberta, `CLI_HUB_NO_ANALYTICS=1` sempre.
  O adapter força essa variável (e `DO_NOT_TRACK=1`) no ambiente do filho.

### 3. Adapter genérico de CLI é a única porta de execução

`app/adapters/infrastructure/cli_tool_adapter.py` (fatia 1): um executável
configurado por operação, argv montado só de campos allowlisted do input
validado, `shell=False`, executável absoluto fixo na spec (nunca vindo do
input), valor com cara de flag recusado, path confinado ao workdir com symlink
resolvido, cwd confinado, env mínimo sem segredos herdados, timeout que mata o
filho, teto de bytes de stdout/stderr, parse de `--json` como objeto, erro
estruturado. Dispatcher, gateway, auditoria e idempotência existentes valem
sem alteração: manifest não é grant, e sem `granted_tools` a chamada é negada.

### 4. Checklist de admissão de harness externo

Preencher na PR que propõe cada harness; item sem resposta = não admite.

- [ ] Commit pinado (hash completo) e URL do harness registrados.
- [ ] Código do harness lido por inteiro; `shell=True`, download em runtime,
      telemetria e escrita fora do workdir procurados ativamente.
- [ ] Licença do harness e do software alvo conferidas; `license`/`terms_uri`
      do manifest preenchidos.
- [ ] Software alvo e host declarados (desktop não entra no Termux).
- [ ] Operações candidatas listadas uma a uma, com `execution_mode` honesto;
      começar `read_only`.
- [ ] Cada operação tem spec de argv allowlisted; nenhum passthrough de flag.
- [ ] Credenciais só via `credential_refs` + env injetado pelo adapter;
      nenhum segredo em manifest, skill ou log.
- [ ] Saída tratada como dado não confiável; `output_schema` estrito.
- [ ] Grant só no agente que usa, operação por operação.
- [ ] Remoção do venv faz a ferramenta falhar limpa e auditável
      (`cli_executable_missing`), sem quebrar o resto.
- [ ] `SKILL.md` do harness revisado como código antes de referenciar no
      catálogo; skill não concede acesso.

### 5. Fora de escopo até decisão nova

- Cliente do Hub, snapshot de registry e descoberta automatizada (fatia 4).
- Piloto comercial sobre software de cliente (fatia 5): a limitação declarada
  do método exige código-fonte ou API; não prometer CLI sobre binário fechado.
- Qualquer harness no Termux/Android.

## Consequências

- Ganhamos a metodologia e a porta de execução contida sem importar supply
  chain nova; capacidade real chega harness a harness, com custo de revisão
  explícito por admissão.
- A fatia 1 não instala harness nenhum e não toca produção: manifests de
  exemplo vivem só em teste. O primeiro harness real (fatia 2) exige candidato
  nomeado pelo operador e o checklist acima preenchido.

## 6. Fatia 2 redefinida: ferramenta própria, não harness pesado

Decisão do operador (14/12/2026), princípio permanente: sem PC,
ferramenta pesada é inviável. O Jarvis prefere **criar as próprias
ferramentas**, baseadas e inspiradas no que já existe, construídas
dentro das regras da casa e integradas aos ambientes dele (Termux,
VM, Render, Supabase), em vez de adotar software ou harness externo
pesado. O candidato LibreOffice foi descartado por esse princípio.

A fatia 2 virou a ferramenta própria de documentos do Jarvis
Prospecto (`app/adapters/infrastructure/prospecting/documents.py` +
`document_adapter.py` + `scripts/prospecto_documents.py`): PDF de
amostra, planilha XLSX/CSV e PDF de proposta gerados **só com a
biblioteca padrão** (PDF e OOXML escritos à mão), sem rede, sem
telemetria, saída determinística, rodando igual na VM e no Termux.
Exposta como operações `prospecting.documents.*` no
`config/tool_registry.json` (origin `first_party`), atrás do
dispatcher e do gateway fail-closed, com escrita confinada ao
diretório de documentos configurado. A metodologia CLI-Anything
segue valendo como inspiração e skill; harness externo futuro
continua exigindo o checklist da seção 4 e decisão do operador.
