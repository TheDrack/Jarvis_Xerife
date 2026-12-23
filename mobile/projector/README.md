# Jarvis no projetor HY320 — Launcher + Remote

Código-fonte do Jarvis que roda no projetor HY320 (Android 11) e do
controle no celular. Importado para o repositório em 21/12/2026
(Launcher 4.53 / Remote 4.2) para sair da VM e entrar no CI: a lógica
pura do Remote roda no pytest (`tests/projector/`).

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

- Sem acessibilidade: navegação por comandos internos/injeção direta.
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
- Snapshot defasado: este `launcher/` é a base 4.53; o pareamento
  (4.68+) e o gate por digest (4.73) vivem na fonte atual fora do
  snapshot, e `AgentAccess/PendingPairSession/DigestApproval` foram
  trazidos para cá para o CI guardar a lógica. A sincronização completa
  do Launcher atual para o snapshot é trabalho separado — até lá, o
  `LanServer` deste snapshot ainda não chama `AgentAccess`.

## Testes

```bash
pytest tests/projector -q
```

Compila e roda os testes JVM puros do Remote (fallback, fila HID,
touchpad híbrido, matemática do laser, diagnóstico, log de uso),
confere contratos do Launcher (dedupe, allowlist UDP, comparação de
token em tempo constante, standby sem `lockNow`) e garante que
nenhum binário/segredo entrou na árvore.
