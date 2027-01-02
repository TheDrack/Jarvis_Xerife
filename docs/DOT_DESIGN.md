# DOT do Jarvis no celular — desenho e estado (29/12/2026)
> **Superação parcial (30/12/2026):** o controle remoto deixou de ser app fechado à parte por decisão do Comandante — vira módulo dentro do Jarvis Mobile. O Remote separado foi descontinuado em 02/01/2027 assim que o controle interno ficou pronto. Ver `docs/REMOTE_NO_MOBILE.md`. O restante deste desenho segue valendo.


Pedido do Comandante: celular como DOT, nó de controle rápido do projetor e
dos agentes, comunicação entre dispositivos na rede local, canais internos
exclusivos. Sem gate novo executado: nada instalado, nada pareado, desenho
da filha intacto.

## O que o DOT é

Não é app novo nem substitui o Remote. É um serviço dentro do **Jarvis
Mobile oficial** (identidade, presença, HUD, âncora): o celular vira o nó
de borda da casa — descobre os pares na LAN, mantém presença, roteia
intenções tipadas e confirma o que é irreversível. Remote continua fechado
no projetor; DOT é a camada de rede/identidade por baixo dele e dos agentes.

```text
                 ┌─ UDP assinado 18766 ─► HY320 (botões/touch/laser)
Jarvis Mobile    ├─ HTTP/WS 18765 ──────► HY320 (mídia, estado, ACK)
  DOT service ───┼─ LAN tipado ─────────► Termux/agentes (intenções, sem shell)
                 └─ nuvem (só sync) ────► ledger/Render (auditoria, fila offline)
```

## Canais internos exclusivos (lógicos, não VLAN do roteador)

Exclusividade por identidade+escopo, não por rede do roteador da Claro:
cada par tem chave própria, pin de fingerprint e escopos
`presence|navigate|media|power|agent.read|agent.dispatch`. Tópicos:
`control.projector`, `agent.task`, `presence`, `voice` (um aparelho fala
por vez, regra vigente). Quem não está pareado não entra; descoberta só
revela identidade, nunca token (já é assim no Remote).

## Transporte em tiers (latência)

1. **UDP assinado** (porta 18766 existente): botão, seta, touchpad, laser.
   Fire-and-forget com `seq`; perda se corrige no próximo toque.
2. **TCP/WebSocket persistente** (18765 existente): mídia, estado, ACK,
   eventos de agente. Reconexão com backoff.
3. **HTTP** atual como fallback e pareamento.
4. **Nuvem só para sync**: ledger/auditoria e fila offline com TTL.
   Comando local nunca espera Render/Supabase.

Latência esperada com o Wi-Fi corrigido (ping médio medido 4,5 ms):
rede 2–5 ms por salto UDP; botão→efeito tipicamente 10–30 ms fim a fim.
É estimativa a provar com telemetria p50/p95 na fatia 1, não fato medido.

## Descoberta automática

mDNS/NSD `_jarvis-dot._tcp` no Mobile + probe UDP /24 já existente no
Remote como fallback (roteador pode bloquear broadcast). Cache do último
IP; IP mudou → redescobre e só confia após validar a identidade do par
(pin), nunca pelo IP. Sem digitar IP/token (regra vigente do QR).

## Identidade, envelope e revogação

- Chave EC P-256 não exportável no Keystore do Mobile (a âncora de
  pareamento da PR #995 é essa chave); par guarda só a pública/pin.
- Envelope assinado: `v,src,dst,seq,ts,nonce,type,payload,sig`.
  Receptor fail-closed: par desconhecido/revogado, escopo, janela de
  5 min, replay por `seq`+`nonce`, assinatura — nessa ordem de negação.
- Power e dispatch de agente exigem confirmação além da assinatura
  (digest/confirmação explícita, como já é no Power do Remote).
- Revogação: lista assinada pela âncora com `epoch` crescente; par
  revogado morre na hora em todos os nós que sincronizarem. Sessão do
  Termux mantém teto de 7 dias — DOT não renova nada sozinho.
- DOT nunca guarda credencial de shell/agente: roteia intenção tipada;
  quem executa continua exigindo o grant próprio. Projetor segue nó não
  confiável, só LAN, sem credencial de conta.

## O que já existe × lacuna real

Existe: descoberta UDP + QR de uma leitura e HTTP 18765/UDP 18766 no
Remote; pareamento de IAs no projetor (código 6 dígitos, token só hash,
escopos, shell negado); Mobile com presença/HUD/TTS/fila e âncora EC;
Termux MCP com identidade própria; ledger append-only; projetor no 5 GHz
canal 36 com ping 4,5 ms.

Lacuna: (1) Mobile não fala LAN com o projetor — quem fala é o Remote;
(2) UDP atual carrega token em claro na LAN — trocar por envelope
assinado; (3) sem mDNS nem registro único de pares/revogação entre
Mobile, projetor e Termux; (4) agente só via nuvem/Tailscale, sem rota
LAN tipada; (5) sem telemetria de latência/bateria do caminho local.

## Adiantado sem gate (esta unidade)

Contrato do envelope + guarda fail-closed como modelo de referência
testável em `dot_envelope.py`, 3 testes verdes (`test_dot_envelope.py`):
ok+replay bloqueado, adulteração/escopo/stale negados, power exige
confirmação e revogação vence. Assinante injetável: no Android é a chave
EC do Keystore; o modelo não guarda segredo nem abre rede. Repo da VM
está defasado frente à main do Termux, então nada foi commitado aqui —
portar para o repo real é a fatia 0.

## Fatias seguintes

0. Portar contrato+testes ao repo real (PR verde, revisão adversarial).
1. `DotService` no Mobile: descoberta+presença somente leitura,
   telemetria p50/p95 e bateria; notificação visível, pausa manual.
2. Projetor verifica envelope assinado no UDP (aceitação dupla temporária
   do token atual, depois só assinado).
3. Aba DOT no Mobile reaproveitando o controle do Remote (sem fundir apps).
4. Endpoint LAN tipado no Termux para intenções de agente (sem shell).
5. Registro de pares + revogação por epoch, resumo de auditoria no ledger.
6. Prova física: latência, IP mudando, revogação, reboot, bateria.

Gates do Comandante: instalar build nova, toque de pareamento/enrollment
da âncora (já pendente), prova física de Power/voz. Nenhum gasto, nenhuma
credencial nova no chat.

## Correção do Comandante (29/12/2026 15:17) — definições certas

As interpretações anteriores de Modo Gamer como modo de controle do
projetor e de DOT como só camada de rede estão **superadas**:

- **Modo Gamer** é para quando ELE joga no celular: sem travar com
  processo desnecessário, sem lag. Contrato em `gamer_mode.py`.
- **DOT** é falar com o agente (Muse ou quem estiver disponível) sem
  abrir tela, por **wake word**, com **registro de comandos e respostas
  acessível ao Muse** para corrigir e auxiliar. A camada LAN/envelope
  acima vira transporte; a função primária é voz. Contrato em
  `dot_voice_log.py`. Testes: `test_gamer_and_dot_voice.py` (10 verdes
  com os do envelope).

## Estado da portagem (29/12/2026)

Núcleo Python em `app/communication/dot/`, testes em
`tests/communication/test_dot_*.py` e
`test_gamer_and_dot_voice.py`, Android de referência (não compilado,
não fiado) em `mobile/android/dot-reference/` e migration do registro
como arquivo em `supabase/migrations/20261229180000_dot_voice_log.sql`
— **não aplicada**; DDL segue gate do Comandante. Wake word real,
consentimento do registro, gates de um toque do Modo Gamer e prova
física seguem pendentes do toque dele.

## Supervisão do Muse (29/12/2026, noite)

Cobrança do Comandante: acompanhar cada solicitação do DOT -- o que o
agente ouviu, entendeu, respondeu e fez -- conferir contra o pedido e
corrigir ou melhorar o que estiver errado, ajudando em tempo real
quando o agente não funcionar. Causa do "sem conexão" daquele dia:
timeout de leitura de 8s e caminho /v1/message; cérebro lento virava a
mesma frase genérica.

Implementado sem DDL novo (a tabela dot_voice_records segue arquivo):

- DOT usa POST /v1/voice/chat primeiro (20s de leitura), fallback
  declarado para /v1/message só em 503; erros distintos por classe
  (timeout, rede, sessão, endereço) em vez de "sem conexão" para tudo.
- Cada solicitação ganha client_record_id e registro três lados com
  agente declarado, outcome, latência, ação proposta e pós-condição.
- Com o consentimento "registro acessível ao Muse" ligado, o celular
  sincroniza texto redigido para POST /v1/dot/supervision/records
  (sessão mobile, mesma flag do cérebro de voz); o servidor redige de
  novo, calcula veredito determinístico
  (app/communication/dot/supervision.py) e grava no ledger existente
  como TASK de dot-mobile para muse, correlation
  dot-supervision-<client_record_id>, idempotente, append-only.
  "isso não sobe" nunca sincroniza; revogar apaga a fila local.
- GET /v1/dot/supervision/signal é público e sem conteúdo (contagem
  limitada + instante/hash do mais novo): a vigia do Muse acorda só
  quando entra solicitação nova e confere cada interação, não só
  falhas.
- Correção é RESULT novo do Muse na mesma correlation, com
  evidence.speak_text; o celular consulta de forma espaçada e fala a
  correção uma vez, declarando a origem. Se o agente falhou, o Muse
  responde de volta; fila é declarada fila, sem fingir tempo real.
  Correção repetida vira candidato a método cristalizado, que só
  entra com teste e pós-condição.
- Relatório ao Comandante só quando houver correção, fallback ou
  conserto de código; interação correta fica registrada sem spam.
