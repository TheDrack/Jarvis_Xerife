# Remote dentro do Jarvis Mobile — desenho, fatias e aposentadoria (30/12/2026)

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
  de conversa com o assistente (Conversa), DOT/voz, Modo Gamer,
  Mundo, Touchpad/Laser (em fatia) e Remote separado (reserva).
  O painel de atualização continua visível no topo da Home.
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
modo gamer, mundo, touchpad e laser (declarado "em fatia") e o Remote
separado (declarado "reserva"), com atualização visível no topo.
Ferramenta que ainda não está no Mobile declara o estado; nada finge pronto.
Modelo puro em `JarvisToolGrid`/`JarvisSettingsBar`, UI em
`ControlScreen.kt` (`HomeLauncherGrid` + `RemotePage`).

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
   power/capture, autorização com um toque no Remote ou código da
   tela Conectar celular, revogação única por dispositivo, Power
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
