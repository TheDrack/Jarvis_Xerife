# Jarvis no projetor HY320 — Launcher + Remote

Código-fonte do Jarvis que roda no projetor HY320 (Android 11) e do
controle no celular. Importado para o repositório em 21/12/2026
(Launcher 4.53 / Remote 4.2) para sair da VM e entrar no CI: a lógica
pura roda no pytest (`tests/projector/`). Snapshot sincronizado com a fonte que buildou o Launcher 4.76 (versionCode 81, embutindo o Remote 5.5) e o Remote 5.5 (versionCode 55) em 26/12/2026 — voz com roteamento exclusivo, volume absoluto percentual ("volume 40" = 40%), fallback de agente para fala livre (cérebro em POST /v1/voice/chat, sessão mobile só no celular), histórico de voz local no Remote (7 dias/500, só texto) e botão Laser rotulado. Build verde não é prova em aparelho: ver "prova física
pendente".

## Estrutura

| Pasta | O quê |
|---|---|
| `launcher/` | Jarvis Launcher: Home/Device Owner do projetor, servidor LAN autenticado por token, box de atalhos, captura/transmissão, pula-anúncios, keystone, standby blank. Pacote `com.thedrackjesus.jarvislauncher`. |
| `remote/` | Jarvis Remote no celular: D-pad/OK/cliques, touchpad híbrido, laser segurar-para-apontar, Bluetooth HID primário com fallback Wi-Fi/UDP. Pacote `com.thedrackjesus.jarvisremotehid`. Testes JVM puros em `remote/tests/`. |
| `helpers/pairhelper/` | Helper shell de injeção direta de input (sem processo `input` por tecla) e helper de pareamento. |
| `helpers/uhid/` | Helper UHID para ponteiro real do sistema. |
| `tools/` | Clientes Python de operação na LAN (`projector_agent.py`, `projector_fast.py`). Token só por variável de ambiente `JARVIS_PROJECTOR_TOKEN`, nunca em arquivo. |

## Build

Sem Gradle/AndroidX: `javac + aapt2 + d8 + zipalign + apksigner`
(toolchain leve fora do repo, ver cabeçalho de cada `build.sh`).

```bash
cd launcher && ./build.sh   # gera jarvis-launcher.apk
cd remote   && ./build.sh   # roda os testes JVM e gera jarvis-laser-hid.apk
```

## O que NÃO está no repositório (de propósito)

- **Chave de assinatura e senha**: vivem fora do repo
  (`$SIGNING_DIR`, padrão `~/workspace/.signing`, modo 600). Sem a
  mesma chave o APK não instala por cima preservando dados/pareamento.
- **APKs/JARs compilados** (`*.apk`, `*.jar`, `build/`): artefato de
  build, não fonte. O `assets/jarvis-input-helper.jar` embutido no
  Launcher é gerado de `helpers/pairhelper/JarvisInputHelper.java`
  (`build-input-helper.sh`).
- **`res/raw/laser_tls.p12`**: certificado autoassinado da página
  `/laser` em HTTPS na LAN. Gerar localmente e colocar em
  `launcher/res/raw/laser_tls.p12` antes do build; a senha esperada
  pelo código é a constante local em `LanServer.tlsServerSocket()`
  (não é segredo de conta — só habilita o contexto seguro na LAN,
  e o acesso continua atrás do token LAN).
- **Ícones** `res/drawable-xxxhdpi/ic_launcher.png`: binário fora do
  snapshot; copiar do aparelho/build anterior ou regenerar antes do
  build (o manifesto referencia `@drawable/ic_launcher`).
- **Token LAN do projetor**: gerado no aparelho, mostrado na tela
  dele, revogável na interface. Nunca commitar o valor.

## Regras que o código já segue (não regredir)

- Comandos internos/injeção direta são o canal principal. Acessibilidade não é proibição (correção do Comandante, 30/12/2026): o Launcher declara serviço próprio como canal adicional com gates do dono (app proibido/sensível nunca lido nem tocado, kill-switch, confirmação sensível por digest, trace sem conteúdo, Stop real), habilitado pelo helper shell com componente fixo e read-back — ver `docs/MUSEDIVE_PARITY.md`. Prova física pendente com o projetor ligado; se a build recusar, comandos internos seguem principais.
- Botão do Remote é datagrama UDP duplicado com dedupe `sid+seq` no
  Launcher (exactly-once); moves são latest-wins; clique usa a
  posição exibida do ponteiro, não estimativa do celular.
- Bluetooth HID é primário; desconectado há ≥250 ms, botão cai para
  Wi-Fi sem duplicar (`remote/.../FallbackRouter.java`).
- Standby é blank reversível (overlay preto + brilho 0); nunca
  `lockNow()` nem POWER injetado (dessincroniza a lâmpada do HY320).
- Captura de tela pede consentimento oficial uma vez por sessão;
  atalho "Transmitir tela" abre o diálogo direto, sem injetar aceite.
- Receitas/automação com captura consentida usam `ObservationRef`
  (id + hash do frame, anti-TOCTOU): frame antes/depois por passo;
  observação mudou = reobservar, não agir sobre a tela antiga (tap
  por coordenada aborta se a tela não estabilizar). Sem captura,
  degrada com registro e segue — botão do Remote nunca espera frame
  (`LanServer` não referencia `observationRef`; contrato em
  `tests/projector/`).
- Projetor é nó não confiável: só LAN, sem credenciais de conta.
- Pareamento de outras IAs (`AgentAccess.java`): código de 6 dígitos
  por 5 min, token por IA guardado só como hash, escopos default
  `status/navigate/open/message`; `capture/power` só quando concedidos
  no pareamento; `shell/admin` nunca. Chamada de IA pareada com escopo
  sensível (`capture/power`) exige aprovação de uso único ligada ao
  digest exato de ação+argumentos (`DigestApproval.java`, mesmo JSON
  canônico de `app/domain/orchestration/action_controls.py`): o dono
  emite via `POST /pair/approve` (só token do dono) com
  `{client_id, action, arguments, ttl_seconds<=300}` e a IA apresenta
  `approval_id` (corpo do `/cmd` ou header `X-Jarvis-Approval`) com os
  argumentos idênticos. Mudou argumento, expirou ou reusou: 403
  `digest_approval_required:<motivo>`. Para rotas de captura a ação é
  `"GET /capture.jpg"` (método+path) e os argumentos são
  `{method, path}`. Token do dono e Remote do celular
  (navigate/open/status/message) não precisam de aprovação.
- Snapshot sincronizado em 26/12/2026 com a fonte completa do Launcher
  4.74 / Remote 5.3 (pareamento, gate por digest, QR de conexão,
  tutorial, automação do YouTube e voz). APKs, chave de assinatura,
  token e certificado continuam fora, como acima.

## Testes

```bash
pytest tests/projector -q
```

Compila e roda os testes JVM puros do Remote (fallback, fila HID,
touchpad híbrido, matemática do laser, diagnóstico, log de uso e voz)
e do Launcher (voz/estado do agente), confere contratos do Launcher
(dedupe, allowlist UDP, comparação de token em tempo constante,
standby sem `lockNow`, ações/escopos de voz) e garante que nenhum
binário/segredo entrou na árvore.

## Voz — fatia (a) projetor + celular (26/12/2026)

Frente de voz aprovada pelo Comandante (opção C). Fatia (a)
implementada e buildada; **não instalada em aparelho** — a tentativa
de 26/12/2026 não alcançou o Termux (conexão fechada pelo outro lado).

- **Launcher 4.74** (versionCode 79): TTS do sistema em pt-BR,
  preguiçoso, sem duck/audio focus, `STREAM_MUSIC` no volume atual.
  Ações LAN `voice_speak`/`voice_stop`/`voice_state` (escopo
  `message`), `voice_status` (escopo `status`) e `voice_command`
  (escopo `navigate` + escopo do comando). Nenhum escopo novo de
  pareamento. Rate limit: fala 12/min, comando 30/min; texto de fala
  ≤500 chars, comando ≤200 (`VoiceGuard.java`).
- **Remote 5.3** (versionCode 53): botão 🎤 Voz na barra
  Teclado|Voz|Atalhos; STT `SpeechRecognizer` pt-BR por toque, com
  `RECORD_AUDIO` pedida só no toque. Parser determinístico em
  português (`VoiceCommandParser.java`): home, voltar, volume, mudo,
  pausar/retomar, setas, OK, abrir app, "músicas boas" (com
  `playlist_url`), transmitir tela, ditado ("diga/fala …") e "para de
  falar". Ambíguo ou não reconhecido nunca executa chute — responde
  falando. Power por voz é recusado (dessincroniza a lâmpada do
  HY320). Fallback de TTS local no celular.
- **Contrato de estados** compartilhado e espelhado nos dois apps:
  `idle/listening/thinking/executing/speaking`, com transições e TTL
  (`AgentState.java` no Launcher, `VoiceState.java` no Remote).
- **Builds (26/12/2026, fora do repo):** Launcher
  `jarvis-launcher-v4.74.apk` sha256
  `c0e139b8fbc635ce11fb6af7c3cc29674923a96f3e1abeeee95183e4d644d74a`
  (embute o Remote 5.3); Remote `jarvis-remote-v5.3.apk` sha256
  `533861cb95e86e332f6c95cb467bc2b5b2a7c73a6106f8ff9b04c477f39ca477`.
  Testes JVM novos verdes no build: Launcher AgentState (43 checks),
  VoiceGuard (26), VoiceCommand (43); Remote 13 existentes + 3 novos.
- **Prova física pendente** (passo exato, com o aparelho livre):
  1. Instalar o Launcher 4.74 no HY320 pela atualização silenciosa e
     o Remote 5.3 no Redmi 12; conferir versão instalada nos dois.
  2. Motor TTS do HY320: `voice_speak` com texto curto e ouvir a fala
     em pt-BR no volume atual, sem abaixar o conteúdo (sem duck).
  3. STT no Redmi 12: tocar 🎤 Voz, conceder `RECORD_AUDIO` no toque,
     dizer um comando de cada família (home, volume, pausar, abrir
     app, "músicas boas", ditado, "para de falar") e um ambíguo —
     ambíguo tem que responder falando, sem executar.
  4. Ponta a ponta: comando falado no celular executando no projetor
     e estados `listening→thinking→executing→speaking→idle` coerentes
     nos dois apps (`voice_status`).
  5. Regressão de botões após a atualização silenciosa (D-pad, OK,
     touchpad, laser) antes de declarar a fatia funcionando.
- **Próximas fatias** (não implementadas): wake word local leve,
  Voice ID fail-closed e loop Pilot.

## Atualização automática do Launcher (31/12/2026)

Requisito do Comandante: *"o launcher precisa do botão de
atualização automática, se vc não consegue acessar diretamente"*.
Baixar APK na mão no projetor não é caminho.

- **Botão visível na Home** do Launcher ("Atualização automática",
  no cabeçalho, alcançável com D-pad + OK do controle físico) e em
  Ferramentas. Um OK verifica; havendo versão nova, baixa, confere
  e instala. Sem digitar URL.
- **Fonte assinada/verificável**, igual ao canal do Mobile:
  releases `launcher-build-<versionCode>` de
  `TheDrack/Jarvis_Xerife` com `jarvis-launcher.apk` +
  `jarvis-launcher-update.json` (manifesto: package, versionCode,
  versionName, sha256, url canônica). O digest sha256 da API do
  GitHub, o manifesto e o arquivo baixado têm que bater; pacote,
  versionCode maior que o instalado e mesma assinatura do
  instalado são conferidos antes de instalar. Downgrade, hash
  errado, assinatura diferente, draft/prerelease e URL fora do
  padrão são recusados com o motivo exato no banner da Home.
- **Ao ligar** (boot, troca de pacote ou desbloqueio), verifica
  imediatamente, sem a janela de 6h. Enquanto ligado, o job
  periódico do agente confere de novo a cada ~15 min, para pegar
  release nova sem toque do dono. Só avisa no banner da Home —
  nunca traz a Home pra frente nem tira vídeo da tela. Instala
  sozinha só em modo dono ou com credencial maintenance viva **e**
  como Device Owner (silencioso); sem Device Owner o Android pediria
  confirmação na tela, então só avisa. Cliente confirma com um OK no
  botão (mais a confirmação oficial do Android quando não é Device
  Owner).
- **Pack de comandos também se atualiza sozinho**: ao ligar e a cada
  ~15 min o projetor lê o pack ativo público da API
  (`GET /v1/command-packs/default`), valida esquema/hash e aplica só
  se a versão for maior (`CommandPackStore.update`). Falha ou API
  fora mantém o pack atual; o `push_command_pack.py` continua como
  caminho manual de reserva.
- **Rollback**: antes de instalar, guarda cópia do APK instalado
  (`files/updates/jarvis-launcher-previous-<build>.apk`). A versão
  nova tem 10 min para provar health (Home de pé + serviço LAN);
  provou, confirma no banner; não provou ou o instalador recusou,
  declara o erro exato e oferece "Voltar ao Launcher anterior" em
  Ferramentas. Downgrade sem Device Owner pode ser recusado pelo
  Android — nesse caso a volta é pela rota de dono
  (maintenance/Termux, `pm install -d`), que a atualização nunca
  fecha (não toca token, clientes, modo dono/cliente).
- **Espelho no Mobile**: com credencial de dono neste celular
  (token do QR em modo dono), a Home do Mobile mostra
  "Atualização do projetor" (instalar/verificar/voltar). As ações
  LAN `launcher_update_check/install/rollback` exigem escopo
  maintenance no Launcher; cliente escopado remote é recusado.
- **Publicar** uma versão nova: `build.sh` (assina com a chave fora
  do repo) e `mobile/projector/tools/publish-launcher-release.sh`
  (gera o manifesto e cria a release via `gh` autenticado onde a
  chave vive). CI não publica: APK com outra chave seria recusado
  pelo Launcher instalado, por desenho. Republicar a mesma tag é
  recusado pelo script — sobe-se o versionCode.
- Lógica pura em `LauncherUpdate.java` (teste JVM
  `LauncherUpdateTest`, roda no `build.sh` e no pytest de
  contrato); rede/disco/instalador em `LauncherUpdater.java`.
