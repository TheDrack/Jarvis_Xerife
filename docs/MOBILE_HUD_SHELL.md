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

## Roteiro de teste de tela do HUD (02/01/2027)

Roteiro manual no aparelho. Nenhum passo é automático.

1. **Tela pequena:** use o aparelho com a menor tela disponível ou com
   "Tamanho da tela" reduzido nas configurações do Android. Confira se a
   grade da Home, os painéis e os botões não cortam texto.
2. **Fonte grande:** coloque a fonte do sistema no maior tamanho
   (200%). Confira Home, Configuração do controle, Conversa e Controle.
   Texto não pode sumir nem sobrepor outro.
3. **Modo escuro:** ligue e desligue o modo escuro do sistema. O tema HUD
   deve ficar igual nos dois: fundo void, texto claro, destaque mint.
4. **Home:** conte os 5 botões de ferramenta. Não pode existir botão de
   "Remote separado" nem de reserva.
5. **Barra de baixo:** os botões de configuração abrem cada tela. O botão
   de voltar leva à Home.
6. **Configurações do controle:** confira os botões "Parear DOT pelo
   celular", "Autorizar Power/Sleep no celular", "Testar canal" e os
   campos de código. Botão desligado não pode parecer ligado.
7. **Controle remoto:** confira D-pad, OK, voltar, Home, volume, play,
   touchpad, laser, teclado, atalhos e o menu ⋮ (configurações e tutorial).
   Toque em cada botão e veja se ele responde.
8. **Legibilidade:** confira contraste do texto mint sobre void e cinza
   sobre painel. Texto apagado é só para dica, nunca para ação.
9. **Sem animação infinita:** deixe a tela parada e veja se nada pisca ou
   se move sozinho.
10. **Retrato:** gire o aparelho ou trave em retrato. A tela não pode
    quebrar nem perder o que já foi digitado.

## Assistente virtual móvel (02/01/2027)

O assistente do DOT ganhou recursos locais, sem servidor novo:

- **Continuar a conversa:** depois de uma resposta executada, o DOT ouve
  por alguns segundos sem repetir "Hey Jarvis". O teto é de 3 turnos e
  "para" ou "não" encerra. Fica ligado por padrão e tem chave na tela
  DOT · voz.
- **Macros:** "modo filme" e "modo músicas" já vêm prontos. Para gravar
  outro, diga "grava modo X", fale os passos e termine com "fim da
  gravação". Use com "modo X". Passo sensível ou de Power/Sleep é
  recusado e não entra na macro.
- **Memória local:** "lembra que sala é desenho" guarda um apelido;
  "esquece sala" apaga. "Quando eu disser X, faça Y" ensina um comando.
  Os apelidos valem antes do parser. Nada sai do aparelho.
- **Boletim rápido:** "status" responde pareamento do controle e do DOT
  e a prova de canal.
- **Resposta curta:** a fala usa a primeira frase (até 80 caracteres);
  o registro e a notificação guardam o texto completo.
- **Mãos livres na tela DOT:** a última conversa aparece em linhas
  curtas, atualizada a cada segundo, sem animação.
- **Aprendizado:** comando que o projetor não reconhece entra numa lista
  local na tela DOT; o usuário ensina com "quando eu disser X, faça Y"
  ou remove o item.
- **Confirmação:** Power/Sleep, pagamento, credencial e dispatch
  continuam exigindo "sim" falado; o botão Power da página do controle
  já pede confirmação antes de desligar. A notificação também mostra
  botões **Confirmar** e **Cancelar**.

### Segunda rodada do assistente (02/01/2027)

- **Confirmação por toque:** a notificação do DOT mostra Confirmar e
  Cancelar quando há ação sensível pendente, além da resposta falada.
- **Histórico navegável:** a tela DOT lista as últimas falas com botões
  Repetir e Salvar atalho.
- **Pausa em macro:** passo "espera 2 segundos" ou "pausa 2" (até 15 s
  por passo). Na tela, os passos usam ";" ou quebra de linha.
- **Edição pela tela DOT:** campos para salvar apelido, macro e rotina,
  e botão Remover em cada item.
- **Boletim completo:** "status" inclui o último app aberto e o recado
  da tela do projetor, quando o `/status?lite=1` devolve.
- **Rotina por horário:** salva hora HH:mm e macro. Só dispara com o DOT
  ligado e a notificação visível, uma vez por dia. Nada roda escondido.
- **Modo criança:** só volume, mídia, controle e status passam. Sensível,
  cérebro e mudança de memória ou macro são recusados com motivo curto.
- **Teste de voz no aparelho:** botão na tela DOT fala uma frase pelo TTS
  e ouve uma vez pelo microfone, mostrando o resultado ou a falha exata.
