# Jarvis Mobile — shell com design do Strategic HUD (29/12/2026)

> **Superação parcial (30/12/2026):** o controle remoto deixou de ser app fechado à parte por decisão do Comandante — vira módulo dentro do Jarvis Mobile. O Remote separado foi descontinuado em 02/01/2027 assim que o controle interno ficou pronto. Ver `docs/REMOTE_NO_MOBILE.md`. O restante deste desenho segue valendo.

Desenho aprovado pelo Comandante: aproveitar interface e funcionalidades
do Strategic HUD no Mobile oficial, quanto mais sem bagunçar, melhor.
Remote segue fechado no projetor, sem fundir.

## Fatias

- **0 Tema + ícone**: tokens do HUD (`--void`, `--mint`, raio 2px, mono)
  em `JarvisTheme.kt`, aplicados a login, âncora e conversa; ícone
  adaptativo próprio (orbe ciano) no manifesto.
- **1 Shell + Início**: navegação inferior Início, Conversa, Controle,
  Mundo, Mais. Início com orbe e status real (sessão, presença), cards
  DOT, Modo Gamer, projetor e agentes.
- **2 DOT/Gamer fiados**: Modo Gamer real (WifiLock baixa latência,
  WakeLock de sessão, Não Perturbe com snapshot/restauração, tile QS,
  ação sem grant pulada e declarada). DOT com consentimento e registro
  local redigido; motor de wake word openWakeWord ainda não embutido —
  declarado na UI, escuta não é fingida. Núcleo testado em
  `app/communication/dot/` (PR #998).
- **3 Mundo filtrado + descoberta**: aba Mundo carrega a página servida
  com `?view=mobile` (briefing, clima, eventos, fontes; telemetria,
  rede, orbital e dispositivos fora do primeiro nível) e descobre o
  núcleo por mDNS (`_jarvis._tcp`/`_http._tcp:8777`), com campo manual
  como fallback declarado.
- **4 Limpeza**: VPN, inspeção, estatísticas e acessibilidade fora do
  primeiro nível (aba Mais); âncora em Mais; sem duplicar API nem
  reescrever painéis do HUD em Kotlin.

## Gates do Comandante

Instalar build, consentimentos de um toque (microfone, Não Perturbe,
bateria/autostart), DDL do registro DOT e prova física falando sem
tocar em nada e jogando com o Modo Gamer antes/depois.
