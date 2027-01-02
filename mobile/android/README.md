# Jarvis Mobile — Android nativo

App oficial do Jarvis no celular e **âncora de pareamento** (não o Remote):
é ele quem assina os grants de pareamento, com chave EC não exportável no
Android Keystore e confirmação de um toque do operador. O HUD como PWA está
aposentado; a página do HUD continua sendo servida pelo núcleo e aparece na
aba HUD deste app (e no desktop), sem instalação separada.

## Incluído

- Interface nativa Jetpack Compose.
- Âncora de pareamento (`PairingAnchorActivity`): assina grants da CLI do
  Termux após confirmação explícita; tela de enrollment com fingerprint e
  chave pública copiável (detalhes abaixo).
- Aba **HUD** com a mesma página do HUD do app desktop (`app/static/jarvis-desktop.html`) em um WebView: briefing, globo com zoom e dispositivos, câmeras e Universal Intelligence. O endereço do núcleo local (LAN ou Tailscale, porta 8777) é informado pelo operador, fica salvo no dispositivo e o pareamento acontece no próprio HUD com o código de seis dígitos. O token vive no `sessionStorage` do WebView, não no armazenamento do app.
- Login por HTTPS em POST /v1/mobile/session/login; a senha não é persistida.
- Access token de 15 minutos e refresh token rotativo/revogável, cifrados com AES-GCM via Android Keystore.
- TTS local em português do Brasil.
- Presença WebSocket iniciada explicitamente pelo usuário, com notificação persistente, reconexão progressiva e renovação de sessão.
- Fila persistente de eventos no Supabase para sincronização quando o WebSocket autenticado reconecta.
- Push transporta apenas um ID opaco; o conteúdo é buscado por HTTPS autenticado.
- Ações remotas limitadas a speak, com texto limitado a 1.000 caracteres.
- Logout limpa as credenciais locais e tenta revogar sessão e registro push no servidor.

## Âncora de pareamento

Desenho: a CLI no Termux gera o código de pareamento e manda ao Mobile só o
grant (hash do segredo, perfil, capacidades e prazos — nunca o segredo). O
Mobile valida, pede confirmação de um toque e assina. O shell/CLI não tem
capacidade de emitir grant assinado sem esse toque.

Contrato canônico (não mudar sem mudar a CLI junto):

- Grant JSON: `{"version":1,"session_id":str,"profile":str,"capabilities":[ordenadas],"secret_sha256":hex,"issued_at":ISO8601 UTC,"pairing_expires_at":ISO,"absolute_expires_at":ISO,"nonce":str}`.
- Bytes canônicos: JSON com chaves ordenadas, separadores `(",",":")`, UTF-8, sem espaços.
- Assinatura: ECDSA P-256 (`SHA256withECDSA`, DER), base64url sem padding.
- Chave pública: SubjectPublicKeyInfo DER, base64url sem padding. A chave é
  gerada no Android Keystore, alias `jarvis_pairing_anchor`, EC secp256r1,
  `PURPOSE_SIGN`, `DIGEST_SHA256`, não exportável e sem biometria por
  assinatura — o gate é o diálogo de confirmação.

Transporte: a CLI lança a intent
`com.thedrack.jarvismobile.PAIRING_ANCHOR_REQUEST` para a
`PairingAnchorActivity` (exportada) com o extra `grant_json`. A activity
mostra diálogo com perfil, capacidades, prazo de pareamento e teto absoluto
(data/hora local), mais um prefixo curto do hash do segredo (nunca o hash
inteiro, e o segredo em si nunca passa pelo app), com botões
**Confirmar**/**Recusar**:

- **Confirmar**: revalida o grant no instante da assinatura, assina os bytes
  canônicos e grava via MediaStore em `Download/jarvis-pairing-grant.json`:
  `{"grant":{...},"signature":b64url,"public_key":b64url}`.
- **Recusar**: grava `{"error":"recusado","nonce":...}` no mesmo arquivo,
  para a CLI detectar a recusa sem esperar timeout. Nada é assinado.
- **Grant inválido** (malformado, `version != 1`, campos fora do contrato,
  capacidades fora de ordem/duplicadas, hash inválido, prazos incoerentes,
  `pairing_expires_at` vencido ou teto absoluto além de `issued_at + 7 dias`):
  não assina nem grava arquivo; a tela mostra o motivo.

Sem o extra `grant_json` (botão **Âncora de pareamento** na tela principal),
a activity mostra a tela da âncora/enrollment: fingerprint SHA-256 da chave
pública e a chave pública copiável (botão copiar), para enrollment/pin no
repositório. Abrir a tela gera a chave no Keystore se ela ainda não existir;
confira o fingerprint ao registrar o pin. Reinstalação do app ou troca de
aparelho gera nova chave e exige novo enrollment — a chave antiga não é
exportável nem restaurável por desenho.

Limites conhecidos:

- A activity é exportada (a CLI é outro app): qualquer app local pode
  *pedir* uma assinatura. A proteção é a confirmação explícita — confira
  perfil/capacidades e só confirme o que você acabou de gerar no Termux.
- A resposta em `Download/` é legível por quem tem acesso ao armazenamento
  compartilhado. Ela contém grant + assinatura + chave pública, sem segredo
  (só o SHA-256 do código), mas trate o arquivo como dado de sessão.
- A sobrescrita da resposta anterior cobre arquivos do próprio app. Se um
  `jarvis-pairing-grant.json` de outra instalação/app bloquear o nome, o
  Android pode criar cópia numerada (`jarvis-pairing-grant (1).json`).
- Android 8–9 (API 26–28): gravar em `Download/` via MediaStore exige a
  permissão `WRITE_EXTERNAL_STORAGE` (declarada só até a API 28 e pedida em
  runtime). Android 10+ usa a coleção Downloads sem permissão.
- **Validação física pendente**: fluxo completo CLI → diálogo → assinatura →
  leitura do arquivo pela CLI, enrollment/pin e comportamento de
  sobrescrita ainda precisam ser provados em telefone físico com o APK
  instalado. Até lá, isto é código + testes JVM, não prova de aparelho.

## Entrega de eventos

O APK não usa serviços de push externos. Quando o telefone está conectado, o Jarvis entrega notificações e fala pelo WebSocket autenticado. Quando está desconectado, o backend guarda o evento com TTL no Supabase; o aplicativo consulta a fila após reconectar e envia ACK após processar o evento.

A fila é entrega eventual, não notificação instantânea: se o Android encerrar ou restringir o serviço de presença, o evento aguarda até o app voltar a conectar. Não há tokens de provedor externo nem credenciais de push no build.

## Limites de presença

- WebSocket é o canal principal apenas enquanto a conexão estiver ativa.
- Se a conexão cair, o status diz que o canal do Jarvis está indisponível; isso não prova que o telefone perdeu internet.
- A fila é contingência persistente, não uma conexão contínua nem garantia de fala imediata.
- A fala em segundo plano depende de permissão de notificação, prioridade efetiva da mensagem e das regras do Android. Se o sistema negar a execução, o app preserva a notificação em vez de contornar as restrições.
- O evento é efêmero (expiração de dez minutos). O texto é armazenado somente no banco privado e entregue por API autenticada.

## HUD no WebView e cleartext

O núcleo Jarvis Desktop não expõe listener TLS: o HUD é servido em HTTP simples
na LAN/Tailscale. Por isso o manifesto declara
`android:networkSecurityConfig="@xml/network_security_config"` com
`cleartextTrafficPermitted="true"` e `usesCleartextTraffic="true"`. Essa
configuração apenas libera HTTP; as âncoras de confiança continuam sendo as do
sistema e nenhuma validação de certificado é desativada. Se o núcleo for
publicado atrás de um reverse proxy TLS, volte `usesCleartextTraffic` para
`false` e remova o arquivo.

O HUD é a mesma página do desktop, portanto não há segunda implementação de
globo, briefing ou Universal Intelligence para manter em sincronia. O WebView
depende de `javaScriptEnabled` e `domStorageEnabled` (token de sessão); não há
ponte JavaScript exposta ao conteúdo remoto.

A mesma página também lista as câmeras públicas próximas (TfL em Londres e os
registros oficiais do Datumfeed nos EUA/Canadá), sempre com a atribuição de cada
fonte, e desenha no globo o raio estimado de cada sismo recente. Câmeras do
registro local continuam vindo de `cameras.json`.

A página pede `navigator.geolocation` para ancorar clima e manchetes regionais
nas coordenadas do telefone. O WebView habilita a API via
`WebSettings.setGeolocationEnabled(true)`, mas concede permissão apenas quando
`onGeolocationPermissionsShowPrompt` recebe esquema, host e porta efetiva
exatamente iguais aos da origem configurada do HUD. A comparação não usa
prefixos. A aba também pede a permissão Android ao abrir; se você negar, o HUD
cai para a região configurada no núcleo e informa isso na tela.

## Testes Android

`HudTargetTest` cobre a normalização do endereço do HUD (esquema ausente, HTTPS,
caminho/consulta descartados, esquemas não suportados e comparação exata de origem usada pela permissão de geolocalização. `PairingGrantTest` cobre a
âncora em JVM puro (sem Android framework): canonicalização exata do grant,
escape JSON, assinatura/verificação ECDSA P-256 sobre os bytes canônicos,
rejeição de grant malformado/versão errada/campos fora do contrato/
capacidades fora de ordem/hash inválido/prazos incoerentes/teto além de
7 dias, formato das respostas de sucesso e recusa, base64url sem padding e
fingerprint. Keystore, diálogo e MediaStore só se provam no aparelho
(validação física pendente, acima). A compilação e a execução desses testes
exigem Gradle e o Android SDK, que não estão disponíveis neste ambiente de
trabalho; o workflow de CI roda os testes e compila o APK de debug.

## Build

Requisitos: JDK 17, Android SDK Platform 35, Build Tools 35 e Gradle 8.13.

    gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug

O workflow Android Mobile Build roda esse comando em CI (testes unitários +
APK de debug) em PR/push que toca `mobile/android/**`. A validação final
ainda requer APK instalado em telefone físico e testes de tela bloqueada,
suspensão do processo, troca de rede, expiração de sessão, logout e o fluxo
completo da âncora de pareamento.
