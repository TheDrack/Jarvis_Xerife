# Remote dentro do Jarvis Mobile — desenho, fatias e aposentadoria (30/12/2026)

> **Atualização (02/01/2027):** o Remote separado foi descontinuado assim que
o controle interno do Mobile ficou pronto. O app separado não é mais aberto
pelo Mobile nem serve de reserva; este documento fica como histórico do
desenho e dos critérios.

Decisão do Comandante (30/12/2026), literal no sentido: o Remote só é app à
parte porque era tratado só como controle do projetor; como ferramenta de
controle remoto multiplataforma, deve ser acoplado dentro do Jarvis Mobile,
com interface igual à do Launcher só que com as ferramentas do Jarvis em vez
dos apps do aparelho (controle remoto entre elas). Assim a wake word funciona
para o controle e para todo o resto ao mesmo tempo. E: **"Aposenta quando
estiver 100% funcional interno no Mobile"** — o app Remote separado só
aposenta quando o módulo interno estiver 100% funcional.

Esta decisão supera as frases "Remote continua fechado no projetor / sem
fundir os apps" de `docs/DOT_DESIGN.md` e `docs/MOBILE_HUD_SHELL.md` (notas
de superação nesses arquivos). Não supera: pareamento por dispositivo, escopos
sem power/capture no DOT, voz em um aparelho por vez, comando direto sem
manter conexão, sucesso só com pós-condição, prova física dele antes de
declarar pronto.

## Padrão de launcher multiplataforma (princípio permanente)

Definido pelo Comandante em 30/12/2026: **independente da
plataforma, o Jarvis tem um launcher de tela inicial com um botão
para cada ferramenta.** Desktop, projetor, celular e tablet têm
design próprio conforme o tamanho da tela, mas o padrão é o
mesmo: tela inicial launcher com botão por ferramenta. A Home do
Mobile é a primeira aplicação do padrão fora do projetor; as
outras plataformas convergem para ele sem redesenhar o padrão.

Aplicação no Mobile (esta fatia):

- **Home = launcher:** todas as ferramentas à mostra em grade,
  inclusive o botão do controle remoto e a ferramenta exclusiva
  de conversa com o assistente (Conversa), DOT/voz, Modo Gamer e
  Mundo. O painel de atualização continua visível no topo da Home.
- **Barra de baixo = configurações:** botões de configuração por
  área, cada um mudando para uma tela de configuração específica
  — controle remoto (pareamento/projetor), conexão
  (agentes/presença), voz (DOT e registro/supervisão) e sessão
  (login, presença, âncora e avançado) — além do botão que volta
  ao launcher.
- **Página do controle remoto específica, sem redesenho:** mesmo
  padrão de botões, mesma posição e mesmo tamanho do app Jarvis
  Remote atual que o Comandante aprovou — cabeçalho
  conectar/status/⋮ (56dp, pesos 1.15/1.55/0.55), D-pad peso 3
  com cantos Power/Sleep/Anterior/Seguinte nos espaços vagos,
  volume/play peso 1, Home/Laser/Voltar, barra
  Teclado/Voz/Atalhos, touchpad quadrado com setas de 46dp nos
  oito pontos e barra de scroll de 52dp, cliques de 54dp, botão
  de 52dp com margens de 4dp, raio 16 e as cores do Remote.
  Touchpad, laser, cantos, teclado e atalhos aparecem na posição
  deles e declaram "em fatia" ao toque até a fatia de cada um;
  D-pad/OK/voltar/home/volume/play já executam por Wi-Fi direto
  com pós-condição. O lado do touchpad segue a fórmula adaptativa
  do Remote (quadrado que cabe sem rolar), com o orçamento de
  altura da página do Mobile.

## O que muda e o que não muda

- **Muda:** a Home do Mobile vira o launcher de ferramentas do Jarvis
  (padrão multiplataforma acima), a barra de baixo vira configurações
  por área e o controle remoto ganha página específica com o design
  exato do Remote atual.
  Wake word/DOT, conversa, mundo, gamer, atualização e controle são o mesmo
  app, a mesma identidade e o mesmo pareamento por dispositivo.
- **Não muda nesta etapa:** o app Remote separado continua instalado e
  funcional como reserva. Nada é desinstalado, aposentado ou quebrado. O
  Launcher do projetor (4.82) e o protocolo dele não mudam na fatia 1.

## Arquitetura do módulo interno

```text
Jarvis Mobile (um app, uma identidade, pareamento por dispositivo)
├─ DOT / wake word (openWakeWord) ── voice_command ──┐
├─ Home · launcher de ferramentas (grade estilo Launcher) │
│  └─ Página do controle (design do Remote) ─ remote_key ┤ POST /cmd LAN 18765
├─ Conversa / Mundo / Gamer / Atualização            │ escopo navigate
└─ Remote separado (reserva, até 100%) ──────────────┘
                                        HY320 Launcher (helper de entrada)
```

- **Protocolo reaproveitado, sem duplicar:** `POST /cmd`
  `{"action":"remote_key","key":"up|down|left|right|ok|back|home|vol_up|
  vol_down|play_pause"}` já existe no Launcher (`LanServer.remoteAction`),
  com escopo `navigate` — já coberto pelo pareamento por dispositivo do
  Mobile (função DOT: status/navigate/open/message). Nenhum pareamento novo,
  nenhum escopo novo, nenhum token novo na fatia 1.
- **Comando direto, sem manter conexão:** um aperto = uma requisição, fila
  serial no aparelho (ordem do toque = ordem no projetor), teto de leitura
  curto (3 s) para tecla. Falha de transporte no endereço guardado redescobre
  o projetor pelo `device_id` e só reexecuta se o IP mudou — timeout no mesmo
  endereço nunca duplica a tecla.
- **Sucesso só com pós-condição:** `ok=true` do projetor ecoando a tecla
  apertada. `key_injection_failed`, escopo negado, pareamento recusado e
  tecla desconhecida declaram o motivo exato na UI; "enviado" não é sucesso.

## Transporte e fallback (o defeito de 30/12 não se repete)

Em 30/12/2026 o D-pad do Remote separado foi relatado parado, provável
Bluetooth HID preso sem cair para o fallback. O módulo interno nasce com a
regra invertida para botão discreto:

- **Botão discreto (D-pad/OK/voltar/home/volume/play) é Wi-Fi direto
  primeiro e sempre** que houver pareamento. Não depende de Bluetooth, não
  espera reconexão, não enfileira em HID morto. Bluetooth desligado ou caído
  não muda o caminho do botão — esse é o fallback provado por desenho, e a
  UI declara o transporte vivo ("Wi-Fi direto (LAN), comando direto sem
  manter conexão. Botão não depende de Bluetooth.").
- **Ponteiro/laser contínuo** (fatia seguinte) pode usar Bluetooth HID como
  acelerador quando conectado, com Wi-Fi (`remote_move`/`remote_tap`/
  `laser_*`, já existentes no Launcher) como fallback declarado quando ele
  cair. Rota pura e testada em `RemoteTransportRouter`
  (`routeForKey` × `routeForPointer`).
- Sem pareamento e sem Bluetooth, a UI declara "sem transporte" e aponta o
  pareamento — nunca um "conectando" com botão morto.

## Grade de ferramentas (interface igual à do Launcher)

A Home mostra as ferramentas do Jarvis em grade, como o Launcher do
projetor mostra apps: controle remoto, conversa exclusiva, DOT/voz,
modo gamer e mundo, com atualização visível no topo. Touchpad e laser
ficam dentro da página do controle (sem botão duplicado na Home) e o
Remote separado segue como reserva fora da grade. Ferramenta que ainda
não está no Mobile declara o estado; nada finge pronto.
Modelo puro em `JarvisToolGrid`/`JarvisSettingsBar`, UI da Home em
`ControlScreen.kt` (`HomeLauncherGrid`). A página do controle mora em
`remote/RemotePageActivity.java`, no tema HUD. A cópia Compose antiga
(`RemotePage`) ficou sem uso e foi removida em 02/01/2027.

## Critérios objetivos de "100% funcional" (aposentadoria do app separado)

Só aposenta com **todos** provados. Implementado sem prova física não conta
como provado; o contador vive em `RemoteRetirement` e aparece na UI
(hoje 0/9 provados). Critérios:

1. **Paridade D-pad/OK/voltar/home/volume** (+ play/pause) dentro do Mobile,
   com pós-condição do projetor em cada aperto. *(fatia 1: implementado,
   sem prova física)*
2. **Fallback Wi-Fi provado:** botão discreto funciona com Bluetooth
   desligado/caído, transporte declarado na UI. *(fatia 1: implementado por
   desenho, sem prova física)*
3. **Wake word e controle no mesmo app:** "Hey Jarvis" e botão sem trocar de
   app, mesmo pareamento por dispositivo, nenhum código novo. *(fatia 1:
   implementado, sem prova física)*
4. **Touchpad** com setas (híbrido: arrastar move, bordas aceleram, sem OK
   dentro) e clique na posição exibida do ponteiro. *(implementado
   30/12/2026: arrasto `remote_move`, setas, scroll e cliques
   esquerdo/direito `remote_tap` na posição exibida; sem prova física)*
5. **Laser escrito:** botão "Laser" nomeado (nunca ponto vermelho ambíguo),
   mira sem clicar ao soltar. *(implementado 30/12/2026: giroscópio com a
   mesma `LaserMath` do Remote, pose ao ligar vira o centro,
   `laser_show/hide/move`; sem prova física)*
6. **Botões de canto:** Power com confirmação (distinto do sleep/blank
   reversível), sleep, anterior e seguinte. Exige decisão de escopo: power
   não entra no teto da função DOT; caminho é função `remote` sob o mesmo
   dispositivo autorizada com um toque e/ou digest de aprovação do Launcher,
   nunca escopo amplo silencioso. Anterior/seguinte implementados
   30/12/2026 (`remote_key` next/prev, keycodes 87/88 no Launcher).
   *(implementado 30/12/2026 com autorização dele "Autorizo
   Power/Sleep no Mobile com um toque": função `remote` sob o mesmo
   dispositivo ganha o escopo `power` no teto, DOT continua sem
   power/capture, autorização com um toque dentro do próprio Jarvis
   Mobile (02/01/2027, o Remote separado foi descontinuado) ou código
   da tela Conectar celular, revogação única por dispositivo, Power
   com confirmação explícita e aviso de botão físico, Sleep em
   blank reversível nunca `lockNow`, voz "desliga no Power" com
   frase distinta e aviso falado, "desliga" simples = blank,
   "desliga o som" = mudo; sem prova física)*
7. **Voz do controle** sem sair do Mobile: comandos determinísticos primeiro,
   histórico de três lados, um aparelho fala por vez. *(implementado
   30/12/2026: vocabulário pré-pronto do Remote roteado no parser do DOT
   para o canal LAN — navegação, abrir app, mídia, próximo/anterior,
   músicas boas com playlist do cliente, volume do projetor; botão Voz
   na página do controle; sem prova física)*
8. **Atualização interna** de um toque cobrindo o módulo de controle (build
   novo chega de dentro do Mobile, sem caçar link). *(já existe no Mobile,
   sem prova física do módulo novo)*
9. **Prova física do Comandante** no aparelho e no projetor, incluindo não
   interromper o desenho da filha e velocidade percebida do D-pad.
   *(pendente — só o toque/olho dele fecha)*

Aposentadoria, quando 9/9: desinstalar o Remote separado vira decisão dele
na hora, com o módulo interno provado; até lá ele é reserva declarada, não
duplicação escondida.

## Fatias ordenadas

1. **Esta fatia:** desenho + grade de ferramentas na aba Controle + módulo
   D-pad/OK/voltar/home/volume/play por Wi-Fi direto no canal e pareamento
   existentes, transporte/fallback declarado, cantos nomeados e desligados,
   testes unitários da lógica pura, build Android verde no CI. Sem release
   manual, sem instalar no aparelho dele.
2. ~~Touchpad + clique na posição exibida~~ feito 30/12/2026 (atualização
   completa pedida pelo Comandante), junto de laser por giroscópio,
   teclado (`remote_text`), atalhos (apps do projetor via `GET /apps` +
   músicas boas), voz pré-pronta e cantos anterior/seguinte.
3. ~~**Cantos Power/Sleep**~~ feito 30/12/2026 com autorização dele:
   função `remote` sob o mesmo dispositivo, um toque autoriza o
   escopo `power`, DOT sem power, sem escopo além do necessário.
   Digest de aprovação segue para IA pareada e capture; a função
   remote do próprio celular, confirmada na tela, é isenta só nas
   ações de power. Critérios seguem 0/9 provados até a prova física.
6. **Prova física guiada e aposentadoria:** roteiro curto de toques dele
   (D-pad com Bluetooth desligado, touchpad, laser, cantos, voz, desenho
   sem interrupção); critérios viram PROVADO um a um; 9/9 libera aposentar
   o app separado por decisão dele.

## Estado e evidência

- Implementado, testado (unitário) e buildado no CI são estados distintos de
  provado no aparelho. Esta fatia entrega os três primeiros; prova física é
  dele e está listada acima sem disfarce.
- Código: `RemoteControl.kt` (lógica pura), `ControlScreen.kt` (UI),
  `DotProjectorClient.sendRemoteKey` (canal), testes em
  `RemoteControlTest.kt`.

## Migração do que só existia no Remote (31/12/2026)

Ordem do Comandante: "A gente está aposentando o remote lembra, vc
tem que pegar o que estava funcionando do Remote e migrar pro
Mobile". **Regra permanente: função nova nasce no Mobile; o Remote
separado é só reserva até 9/9 provado, nenhuma função nova nasce
só nele.** Nada foi desinstalado; o Remote segue instalado como
reserva.

### Tabela função × Remote × Mobile

| Função | Remote separado | Mobile (módulo interno) |
|---|---|---|
| D-pad/OK/voltar/Home/volume/play | HID + fallback Wi-Fi UDP | ✅ Wi-Fi: canal rápido UDP (ACK medido) com credencial do controle; HTTP com pós-condição sem ela |
| Cantos Power/Sleep/anterior/seguinte | ✅ | ✅ (Power com confirmação, Sleep blank) |
| Touchpad + cliques + scroll | HID/Wi-Fi | ✅ UDP latest-wins / HTTP |
| Laser giroscópio escrito | ✅ | ✅ mesma LaserMath |
| Teclado | ✅ | ✅ remote_text |
| Atalhos apps + músicas boas | ✅ | ✅ GET /apps + playlist |
| Atalhos customizados link+nome | ✅ AppShortcuts | ✅ migrado 31/12 (open_link, editável, persiste no aparelho) |
| Voz pré-pronta + histórico três lados | ✅ | ✅ DOT + voz do controle; padrões corrigidos 31/12 (play/pause determinístico, perfil Kids/meu perfil, abrir X no YouTube = mídia, resposta curta, fallback com erro curto) |
| Pareamento código 6 dígitos / sem código reaproveitando Remote | ✅ | ✅ |
| Scanner QR no app (Camera2+ZXing) | ✅ QrScanner | ✅ migrado 31/12 (ZXing core 3.5.3, dono IP+token × cliente código uso único → claim escopado; câmera pedida na hora, negada declara motivo; token nunca em log/UI) |
| Recuperação "Sem controle? Pedir pareamento" | ✅ POST /pair/show-connect | ✅ migrado 31/12 (descoberta LAN, código só na tela do projetor, resposta sem credencial, rate limit 5 min declarado) |
| Diagnóstico companion_diagnostic | ✅ Diag/UsageLog | ✅ migrado 31/12 (histórico ≤5.000 chars, corpo <8 KiB antigos e <64 KiB novos, manual + automático em falha de canal, sem texto de tela/digitado) |
| Tutorial interativo | ✅ Tutorial.java | ✅ migrado 31/12 (destaca botão real, tarefa prática, confirma, mostra uma vez, fica em Configurações do controle › Tutorial) |
| Descoberta device_id / atualização um toque | ✅ | ✅ |
| Notificação DOT Falar/Pausar/Retomar/Parar, modo dono×cliente, primeiro uso sem controle | — | ✅ só Mobile |
| Trace comando+resultado+duração | parcial (histórico de voz sem pós-condição) | ✅ 31/12: cada botão/canto/touchpad/laser/teclado/atalho/voz grava trace sem conteúdo, latência medida, sync redigido pro ledger com o consentimento do registro DOT |
| Bluetooth HID (HidService) | ✅ | fora de escopo: só quando o Comandante pedir (31/12/2026) |

### Velocidade (observação do Comandante, 31/12/2026)

"O remote antigo é mais rápido em resposta do que o Mobile."
Causa confirmada no código: o Remote manda botão por HID ou por
**um datagrama UDP fire-and-forget** (duplicado, dedupe sid+seq,
ACK sem bloquear, lanes botão×movimento separadas); o Mobile
mandava **POST HTTP com conexão nova a cada tecla**
(`disconnect()` matava o keep-alive), esperava a pós-condição
inteira e enfileirava tecla atrás de touchpad/laser numa fila
serial única.

Migrado o caminho rápido: mesmo canal UDP do Remote (porta
18766, allowlist remote_/laser_ do Launcher, escopo `remote`),
IP cacheado com redescoberta só na falha de ACK (sem ACK no
mesmo endereço nunca duplica a tecla), lanes separadas,
keep-alive no HTTP restante. ACK do Launcher 4.88 é pós-execução (OK/ERR com erro), medido
em ms no chip — sucesso só com OK.
Sem credencial do controle (só DOT), HTTP com pós-condição
continua, declarado.

**Medição:** número no aparelho ainda pendente (passo nomeado
abaixo). Proxy na VM não mede: UDP é bloqueado na sandbox e
loopback HTTP não representa LAN/projetor — número inventado
não entra. O Mobile agora mede botão→ACK (UDP) e
botão→pós-condição (HTTP) por função, mostra no chip, grava no
trace e resume no diagnóstico; a comparação Remote × Mobile
nas mesmas condições sai da prova física dele com esses
registros. **Critério 1 inclui velocidade igual ou maior que a
do Remote antigo, medida.**

### Trace de execução (31/12/2026)

Não existia registro provando que o controle interno já
executou comando no projetor: botões não gravavam trace, o
registro DOT é privado e nunca sincronizou (zero registros
dot-mobile), e quem executava era o Remote antigo por Wi-Fi
fallback com Bluetooth caído. **Sem registro de execução, 9/9
nunca é provado, só declarado** — por isso o trace acima é
parte dos critérios: critério só vira PROVADO com trace/
latência correspondentes no aparelho/ledger, além do olho dele.

### Bluetooth: só quando o Comandante pedir

Correção dele em 31/12/2026: "Quando eu quiser usar o bluetooth
eu aviso, o q vc precisa é exclusivamente arrumar o mobile".
Bluetooth/HID sai do escopo e das pendências: nada de re-parear
Bluetooth nem fallback Bluetooth como solução, nenhum toque de
Bluetooth é pedido a ele. Foco exclusivo: controle interno do
Mobile funcionando de verdade no projetor, tudo por Wi-Fi
direto — pareamento, D-pad/OK/voltar/Home/volume executando
com pós-condição, histórico de tentativas com falhas, latência
igual ou melhor que o Remote antigo, voz pré-pronta.

### Dependência exata: Launcher 4.88

Causa raiz do D-pad morto provada: Launcher 4.82 sem helper de
injeção embutido, bootstrap morria calado, ACK UDP era só de
chegada e o erro de injeção era descartado (sucesso falso). A
correção (Launcher 4.88: histórico de tentativas de botão no
projetor, ACK UDP pós-execução OK/ERR com erro exato, falha
nomeia helper/bootstrap e religa o helper) **não estava na
main** — só buildada/branch local. Ela entra nesta mesma fatia
(cherry-pick do commit da correção), e o Mobile já fala o
protocolo novo: OK = executado, ERR = não executou com o erro
nomeado no chip e no trace. Sem o Launcher 4.88 instalado no
projetor, o D-pad pode continuar não executando — e agora isso
aparece como ERR/sem ACK declarado, nunca como sucesso.

### Estado dos 9 critérios

**0/9 provados** (inalterado): critérios 1–8 implementados sem
prova física — agora incluindo QR, recuperação, diagnóstico,
tutorial, atalhos customizados, canal rápido e trace — e o 9
pendente. Implementado/testado/buildado ≠ provado.

### Passo único do Comandante (prova física)

Com projetor ligado no botão físico, Launcher 4.88 e Mobile
atualizados pela atualização interna: abrir Configurações do controle, ler o QR
(ou "Sem controle?"), apertar D-pad/OK/voltar/Home/volume com
Bluetooth desligado comparando a velocidade com o Remote
antigo (sem toque de Bluetooth), touchpad, laser, cantos, voz ("aperte o play", "abre
no meu perfil") e conferir o trace/latência na tela de
configuração. Um roteiro só; o resto é leitura dos registros.

## Página colada do Remote (31/12/2026)

Correção do Comandante após testar o Remote antigo funcionando:
pegar todo o código do Remote e colar no Mobile dentro de uma
página específica, para não perder nada. Implementado assim:
as 29 classes de `mobile/projector/remote/` foram coladas em
`mobile/android/.../jarvismobile/remote/` (MainActivity vira
RemotePageActivity), mesmo desenho/posição/tamanho aprovados,
adaptando só pacote, manifesto, permissões e entrada. Nada
reescrito do zero onde o Remote já funciona. A única adaptação
de comportamento: atualizar dentro da página atualiza o Jarvis
Mobile inteiro (release mobile-build-*), não o Remote separado.
Os 20 testes do Remote antigo rodam contra as classes coladas
em `RemotePortedParityTest`. O Remote separado foi descontinuado; o
módulo interno é o único controle.

> Registro do incidente de 31/12/2026 (helper ausente, ADB fechado sem
> substituta, sucesso falso): `docs/PROJETOR_DOR_DE_CABECA_2026-12-31.md`.
> Remote só aposenta com Mobile 100% provado — ver regra 5 de lá.

## Pareamento pelo celular (02/01/2027)

Com o Remote separado descontinuado, os dois fluxos de pareamento rodam
dentro do próprio Jarvis Mobile, em Configurações › controle › Projetor.

### Parear DOT pelo celular (sem código)

1. Pré-requisito: o controle já está pareado com o projetor neste celular
   (QR Code ou código de 6 dígitos).
2. Toque em **Parear DOT pelo celular (sem código)**.
3. O app mostra a confirmação. Toque em **Autorizar**.
4. O app usa a credencial de controle guardada neste celular e envia
   `POST /pair/device/enroll` com `function=dot` e o `paired_device_id`.
   O projetor devolve um token novo só para o DOT. O token fica cifrado no
   Android Keystore, na chave `dot_proj_*`. Nenhum código é digitado.
5. Prova: "Hey Jarvis, coloca desenho".

### Autorizar Power/Sleep no celular

Mesmo fluxo, com `function=remote`. O token novo fica na chave
`remote_proj_*`. Reautorizar troca o token anterior: o projetor revoga o
cliente antigo da mesma função no mesmo dispositivo, e o app sobrescreve o
token guardado. Prova: botão Sleep na página do controle (blank reversível).

### Mensagens de falha

O diálogo agora separa os casos e mostra o código:

- Sem resposta a tempo: projetor desligado, outra rede Wi-Fi ou IP errado.
- Conexão recusada: IP errado ou página do controle desatualizada.
- 401/403: credencial recusada ou revogada. Pareie o controle de novo.
- 404: projetor sem autorização por dispositivo. Atualize o Launcher ou use
  o código de 6 dígitos.
- Outro erro: mostra o código e o motivo que o projetor mandou.

### Pareamento pelo QR Code

No modo cliente, o QR Code pareia o controle e, no mesmo toque, autoriza o
DOT pela credencial recém-criada, que já tem o dispositivo. Se o projetor
recusar o DOT, o controle fica pareado e o painel avisa para tocar em
**Parear DOT pelo celular**.

No modo dono, o QR Code só conecta o controle. O DOT entra depois pelo botão
**Parear DOT pelo celular**, que reutiliza o dispositivo do controle. Assim
não nasce um dispositivo novo a cada leitura. O código de 6 dígitos continua
como alternativa.

### Testar canal

O botão **Testar canal** testa primeiro a credencial do controle (a que o
D-pad e o Power/Sleep usam). Ele declara o que achou: projetor respondeu,
IP novo encontrado, credencial recusada (401/403) ou projetor não
encontrado. O teste no projetor real ainda é pendente e fica com o
Comandante.
