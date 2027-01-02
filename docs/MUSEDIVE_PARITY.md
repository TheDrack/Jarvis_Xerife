# MuseDive → Jarvis: auditoria e paridade (30/12/2026)

Ordem do Comandante: identificar os pontos que o MuseDive conseguiu
fazer funcionar e implementar para o Jarvis funcionar tão bem quanto
ou melhor. Correção dele no mesmo dia: **sem acessibilidade não é
proibição** — se der para colocar, coloca; a lembrança dele é que a
build do projetor não tinha tela/serviço de acessibilidade disponível.

Fontes: repos públicos `notef-neighbor/musedive-android` e
`notef-neighbor/musedive-iphone` (Apache 2.0). Nenhum código deles foi
copiado; o desenho é próprio, nas regras do Jarvis. "Provado" abaixo é
o que o próprio repo documenta como construído/testado — não é
verificação independente em aparelho deles.

## Ponto a ponto

| Ponto | MuseDive (documentado) | Jarvis antes | Jarvis depois desta fatia |
|---|---|---|---|
| Gadget por dispositivo, comandos tipados | Android se registra como gadget, `phone.*` tipado com timeout, fila serial, erros de política tipados | Mobile: endpoint loopback tipado com token por instalação; projetor: pareamento por dispositivo, escopos por função, revogação única, digest para capture/power | Igual/melhor: erros tipados `paused_by_owner`/`blocked_by_owner`/`blocked_sensitive_app`/`kill_switch_app_foreground`/`confirmation_required` nos dois; projetor ganha ações tipadas `a11y_*` sob os escopos existentes |
| Avatar flutuante de voz | Android: avatar sobre apps, toque fala, segurar esconde; iPhone: sem avatar (AssistiveTouch) | DOT por wake word + tile Quick Settings; sem avatar | Avatar `J` por overlay de acessibilidade no Mobile (toque fala com o DOT, arrasta move, segurar esconde), opt-in no painel |
| Notificação Talk/Pause/Quit/Stop | Android: Talk/Pause/Quit/Stop; iPhone: só dentro do app, encerrar voz não para o agente | DOT: notificação só com "Pausar" que na prática encerrava o serviço | DOT: **Falar / Pausar / Retomar / Parar** distintos; Pausar mantém serviço sem ouvir, Parar encerra escuta e serviço |
| Details/log sem conteúdo | Details com últimos comandos (nome, resultado, duração), nunca texto de tela | Registro DOT três lados com consentimento; automação sem trace | Details no Mobile e `a11y_status` no projetor: trace comando+resultado+duração, nunca texto de tela, texto digitado, pacote ou coordenada |
| Apps proibidos | Android: lista manual do dono, revalidada por passo; iPhone: lista vazia registrada | Mobile: allowlist só para lançar app e ações por índice; tap/swipe/click/set_text sem restrição consistente | Lista do dono nos dois + heurística fail-safe (banco/pagamento/senha/autenticador) + próprio app bloqueado; todas as janelas visíveis conferidas (split-screen); home/back/recents sempre podem sair |
| Kill-switch por app sensível | PayPay desliga o serviço; prova só em janela simulada, pagamento real não confirmado | Não existia | Lista kill-switch do dono nos dois: app marcado desliga o próprio serviço ao aparecer, antes de qualquer leitura |
| Screenshot/OCR e retenção | Sem OCR no Android; screenshot sob demanda mas upload default e imagem retida até substituir, sem TTL | Mobile: snapshot/screenshot sob demanda, senha omitida; projetor: captura MediaProjection com consentimento | Screenshot só sob demanda e só devolvido na resposta (`retention: none_returned_only`), nada gravado; senha nunca lida; ler tela no projetor exige escopo `capture` (digest para IA pareada) |
| HID Bluetooth como mão | iPhone: ESP32 HID, ponteiro relativo impreciso, ponte local sem autenticação declarada | Remote: Bluetooth HID primário + fallback Wi-Fi, clique na posição exibida, helper shell autenticado | Já era melhor; nada importado |
| Pareamento QR | Android/iPhone: QR pede computador (Mac/Windows) uma vez; sem Mac não reproduzido | QR dinâmico de uma leitura no projetor, pareamento por dispositivo sem código caçável, reaproveitamento pelo Remote | Já era melhor; nada importado |
| Stop visível que realmente para | Android: Stop esvazia fila; iPhone: encerrar voz não para | DOT "Pausar" encerrava; automação só desligando nas configurações | Pausar/Retomar/Parar no DOT; automação com Pausar e **Parar (desliga o serviço)** no painel e `a11y_stop` no projetor |
| Confirmação antes de enviar/pagar/apagar | **Não existe nos dois** — declarado: não bloqueia enviar, pagar nem apagar | DOT: sensível exige confirmação falada fail-closed; projetor: digest por chamada para capture/power de IA pareada | Mobile: rótulo sensível exige confirmação do dono na notificação, digest do comando/alvo/app exato, uso único, 2 min. Projetor: rótulo sensível exige digest para IA pareada; dono já é a aprovação |

## Acessibilidade no HY320: o que foi implementado e o que falta provar

- O Launcher 4.85 declara `JarvisAccessibilityService` com os mesmos
  gates do Mobile (`AccessibilityGuard` espelhado).
- Habilitar não depende de tela de configurações da build: o helper
  shell autenticado ganhou `A11Y_ENABLE`/`A11Y_DISABLE`/`A11Y_STATUS`
  com componente **fixo no código** (nunca vindo do chamador),
  preservando qualquer serviço já habilitado, escrevendo
  `enabled_accessibility_services`/`accessibility_enabled` e lendo de
  volta — OK só com a pós-condição provada. Desabilitar remove só o
  Jarvis e só desliga a flag se a lista ficar vazia.
- Device Owner sozinho não habilita acessibilidade
  (`setSecureSetting` tem whitelist sem
  `enabled_accessibility_services`); por isso a rota é o helper shell,
  que já roda como shell no aparelho.
- **Prova física pendente (projetor desligado em 30/12/2026):** ligar
  o projetor no botão físico e avisar. Aí: instalar Launcher 4.85,
  `a11y_enable` com read-back, `a11y_status` com
  `a11y_connected=true`, snapshot de app permitido, recusa em app
  proibido, kill-switch, confirmação sensível e Stop. Se a build
  recusar, o erro declara o estado real e os comandos internos seguem
  o canal principal — limite provado, não proibição.

## Fatia 2 — freio global e lacunas das auditorias internas

As auditorias do Mobile e do Launcher/Remote apontaram lacunas além
do MuseDive; as fecháveis sem gate novo entraram na fatia seguinte:

- **Freio global do projetor:** estado persistido `agent_paused`
  consultado antes de input/captura/fala/abrir app (HTTP e UDP);
  `agent_pause`/`agent_stop` derrubam captura, fala e acessibilidade;
  `agent_resume` explícito religa. Botão Parar/Retomar na notificação
  do Launcher e dentro da box do canto superior direito, com estado
  do agente renderizado na box. O serviço continua vivo obedecendo ao
  estado — parar não depende de matar processo que ressuscita.
- **TTL de captura:** sessão MediaProjection consentida expira em 2h
  e exige novo consentimento; `capture_session_expires_ts` no status.
- **Apagar/instalar com confirmação:** `cleanup_approved` e
  `install_session` exigem `confirm=true` além das travas existentes
  (nomes/extensões e hash obrigatório por arquivo).
- **UHID autenticado:** helper órfão de ponteiro real agora exige o
  mesmo segredo local do helper de input e recusa iniciar sem ele.
- **Mobile:** rotação do segredo de acessibilidade (antigo invalida
  na hora), segredo oculto até revelar, requisição não autenticada
  não cria segredo; atualização interna recusa release sem digest
  SHA-256; Details do DOT mostra os últimos registros três lados.

## Modo dono × modo cliente (decisão do Comandante, 31/12/2026)

O Remote pareado por QR recebe hoje o token permanente do dono
(decisão dele de 22/12/2026), o que anula escopos/digest para esse
cliente. Isso **não é defeito a corrigir no aparelho dele**: é o
modo dono. Nas palavras dele: "isso é necessário pra mim, não para
outros. Por enquanto tem porque precisamos, mas quando for fazer a
divulgação, venda, etc... a gente entrega o escopado".

- **Modo dono (aparelho do Comandante, uso interno):** chave-mestra
  permanente no Remote/Mobile dele — terminal, arquivos, instalação,
  captura e controle sem fricção, porque a manutenção e o
  desenvolvimento do Jarvis dependem disso. Não trocar por cliente
  escopado neste aparelho sem nova decisão dele.
- **Modo cliente (divulgação, venda e entrega):** quem recebe o
  produto pareia como cliente escopado `remote` — só controle
  (navigate/open/status/message, power com digest), sem
  shell/exec/arquivos/admin. O QR de entrega nunca carrega a
  chave-mestra; escopos, digest de ação sensível, apps proibidos,
  kill-switch e freio global valem inteiros.
- A troca de modo é decisão de produto na entrega, não migração do
  aparelho do dono: o mesmo código serve os dois, e o que muda é a
  credencial emitida no pareamento.

## Limites honestos

- Tap/swipe por coordenada não conhece o rótulo do alvo: a proteção é
  o app em primeiro plano (proibido/sensível nunca tocado) e a
  pós-condição relida (`confirmed:false`, `reread_snapshot`). Sucesso
  de gesto despachado não é prova de efeito no app.
- A heurística de pacote sensível é fail-safe: falso positivo só
  recusa automação; a lista do dono é a trava exata.
- Avatar flutuante exige acessibilidade ativa no celular; sem ela, o
  tile do DOT e a notificação Falar/Pausar/Parar continuam valendo.
- O Remote separado foi descontinuado em 02/01/2027; nada aqui muda o Wi-Fi.
