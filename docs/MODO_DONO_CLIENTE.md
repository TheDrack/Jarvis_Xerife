# Modo dono × modo cliente

Decisão do Comandante em 31/12/2026: a chave-mestra (token
permanente no QR do projetor) é necessária para ele, não para
outros. Por enquanto fica no aparelho dele, porque precisamos de
terminal, arquivos, instalação e captura. Quando for divulgação
ou venda, entrega-se o cliente escopado.

## A solução

Um modo de produto persistido no aparelho (`product_mode`),
resolvido uma vez:

- **Aparelho existente** (já tinha token permanente antes desta
  versão, o do Comandante): nasce **dono**. Nada muda — QR com a
  chave-mestra atual, terminal, arquivos, instalação, captura.
- **Aparelho novo** (instalação fresca, entrega/divulgação):
  nasce **cliente**, o padrão de entrega. A resolução acontece
  antes de gerar token novo, para instalação fresca nunca nascer
  dona por acidente.

### Modo cliente: o que pode e o que não pode

Pode, com cliente escopado `remote` revogável por
cliente/dispositivo:

- Botões D-pad/OK/voltar/Home, volume, abrir app, atalhos,
  touchpad, laser, teclado, voz pré-pronta e DOT.
- Power/Sleep autorizados (confirmação na UI/voz, como hoje).
- Atualizar o próprio Remote pelo canal interno.

Não pode, em nenhuma rota:

- Terminal/shell (`/exec`, `/shell/*`): escopo `admin`, negado.
- Arquivos (`/files`, upload): `admin`, negado.
- Instalar/desinstalar app: `admin`, negado.
- Captura de tela/stream/viewer e snapshot de acessibilidade:
  escopo `capture`, que o cliente nunca recebe.
- Listar/revogar dispositivos, aprovar digest, configurar
  acessibilidade: `admin`, negado.
- Promover-se a dono: não existe rota LAN de transição.

A chave-mestra continua existindo no aparelho, mas **desligada
pela LAN** no modo cliente: nem o token permanente correto
autentica, nem aparece na tela (Home, Configurações, HID), nem
vai no QR. O QR de cliente carrega só o código de pareamento de
6 dígitos, uso único, 5 minutos, que o app troca por cliente
escopado via `/pair/claim`. Foto do QR depois do uso ou do
vencimento não vale nada. Digest/confirmação sensível continua
valendo para IA pareada e ações sensíveis, como hoje.

### Transição dono ↔ cliente

Só com prova física de presença na tela do projetor:
Configurações → "Modo do aparelho" mostra um código de 6
dígitos e um teclado numérico navegável por D-pad; digitar o
código mostrado, na própria tela, com o controle físico, dentro
de 5 minutos e 3 tentativas, uso único. Ao trocar, o token
permanente gira — a chave-mestra antiga morre na transição.
Nunca só pela LAN; cliente escopado nunca se promove sozinho.

## Primeiro uso sem controle físico

Deadlock apontado pelo Comandante em 31/12/2026: sem controle
remoto e sem app pareado, ninguém aperta o botão para abrir o
QR de pareamento.

- **Sem nenhum cliente pareado vivo** (primeiro boot, reset ou
  todos revogados), o projetor mostra sozinho a tela de conexão
  com QR grande e código grande, sem precisar de botão. O
  código vence em 5 minutos e **renova sozinho** na tela. Pareou
  (Remote ou DOT), a tela sai sozinha para a Home.
- **Com cliente pareado**, nada de QR automático: QR volta a
  ser só sob demanda, nunca fixo na Home, como hoje.
- **Recuperação sem controle depois de pareado** (controle
  quebrou/perdeu, celular novo): no app, "Sem controle? Pedir
  pareamento ao projetor" descobre o projetor na LAN e chama
  `POST /pair/show-connect`. O código aparece **só na tela do
  projetor** — tela de conexão cheia se o Jarvis está em frente,
  box do canto superior direito se outro app está em frente, sem
  tirar o vídeo da tela. A resposta da LAN nunca carrega código
  nem credencial. Quem digita o código no app ou lê o QR prova
  presença. Pedido limitado a 1 a cada 5 minutos: não vira popup
  permanente nem porta aberta.
- No modo cliente, esse QR/código de primeiro uso e de
  recuperação entrega só cliente escopado. No modo dono, o QR
  continua o do dono (decisão dele), e voltar a dono a partir de
  cliente continua exigindo a presença reforçada acima.

## Espelho nas plataformas

- **Launcher (projetor)**: modo persistido, QR por modo, claim
  pendente por modo, chave-mestra desligada pela LAN no cliente,
  tela de primeiro uso automática, recuperação por presença,
  transição física, `product_mode` em `/health` e `/status`.
- **Remote**: aceita QR/deep link com código (`c=`) além do
  token (`t=`), troca o código por cliente escopado antes de
  salvar, e a ajuda de conexão tem o caminho sem controle
  (pedir pareamento + digitar o código da tela). Token escopado
  funciona nos mesmos canais HTTP/UDP de botão, porque o escopo
  `remote` já era aceito neles.
- **Mobile/DOT**: já pareava por código com escopos por função;
  continua igual nos dois modos, sem power para o DOT.

## Critérios de prova

Provado em código/teste (JVM + contrato):

1. Existente nasce dono; novo nasce cliente; gravado vence.
2. QR de cliente sem chave-mestra; claim pendente de cliente
   cunha escopado sem `capture`/`admin`.
3. Zero pareados → tela automática; um pareado → nunca.
4. Recuperação com rate limit; transição só com código da tela
   dentro da janela/tentativas.

Só prova com aparelho de cliente (físico, pendente):

1. Projetor ligado, **sem controle físico**, instalação nova em
   modo cliente: tela de QR aparece sozinha; celular pareia só
   lendo o QR da tela; botões funcionam; tela sai sozinha.
2. Com esse cliente escopado: `/exec`, `/files`, captura e
   instalação respondem negado; Power/Sleep autorizado funciona.
3. Controle "perdido": celular novo pede pareamento pelo app,
   código aparece na tela, digitar pareia sem tocar no projetor.
4. Transição cliente→dono e dono→cliente pelo código na tela,
   com a chave-mestra antiga morrendo na troca.
5. Aparelho do Comandante atualizado: continua dono, QR e
   botões exatamente como antes.

## Rota de dono pelo Termux, rota de usuário pelo app (31/12/2026)

Desenho do Comandante: manutenção mora no Termux, uso mora no app.

- **Rota de dono (Termux/Muse):** função `maintenance`, identidade
  própria, só hash armazenado, revogável por cliente/dispositivo.
  Conexão de dono é direta pelo token/IP mostrados na Home no modo
  dono (solicitação do Comandante, para conectar sem ficar clicando
  em botão): o dono digita o token no Termux/Mobile, sem código de
  6 dígitos — esse código fica só para cliente escopado/DOT na
  entrega. O token de dono autoriza o enroll `maintenance`
  (`mobile/projector/tools/owner_connect.py`); em modo cliente a
  Home mostra "modo cliente", sem chave-mestra na tela, e o QR
  carrega só código escopado. Escopos: `maintenance` + `status` —
  instalar/atualizar o Launcher (`/upload` + `update_jarvis`/
  `install_apk`), diagnóstico e status. Shell, arquivos, captura,
  desinstalar e listar/revogar dispositivos seguem `admin` (só a
  chave-mestra). Cada ação de manutenção grava trace com resultado e
  latência, sem argumentos nem token (`maintenance_trace_tail` no
  status).
- **Rota de usuário (app):** Mobile escopado `remote`/`dot`, controle
  e voz, sem terminal/instalação. Cliente de usuário nunca concede
  `maintenance`, nem para o próprio dispositivo; modo cliente nunca a
  recebe, nem com o código certo.
- **Guarda do bootstrap:** nunca fechar a última rota de dono sem
  substituta provada. Sem cliente `maintenance` vivo, o bootstrap
  mantém o ADB aberto (persist zerado) e declara
  `bootstrapped_adb_open_no_owner_route`, em vez de repetir o defeito
  de 31/12/2026 — projetor visível na rede, nada executando.

> Registro do incidente: causa, solução e o que não mexer de novo em
> `docs/PROJETOR_DOR_DE_CABECA_2026-12-31.md` (ordem do Comandante em
> 31/12/2026). Ler antes de mexer em pareamento, bootstrap ou atualização.
