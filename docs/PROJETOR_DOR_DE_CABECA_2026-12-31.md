# Projetor — a dor de cabeça de 31/12/2026: causa, solução e o que não mexer de novo

Ordem do Comandante em 31/12/2026 às 12:43, depois de horas com o
projetor visível na rede e nada executando: *"Vamos documentar a causa
da dor de cabeça, a solução, e o que não podemos mexer denovo para não
se repetir"*. Este documento é o registro. Nenhum valor de token,
código ou credencial aparece aqui — só existência e desenho.

Estado no fechamento desta sequência: projetor em Launcher
**4.90/versionCode 95**, modo dono, health respondendo; acesso de
dono pelo Termux provado pelo Comandante rodando
`owner_connect.py` (status de dono, enroll `maintenance` com escopos
`maintenance`+`status`, diagnóstico e `remote_key` respondendo).
Sinal amarelo declarado na mesma prova: `input_helper_alive=False` e
`inject_ms=-1` — botão aceito não é botão executado até a
pós-condição provar. Ver regra 4.

## A causa — não foi um defeito, foi uma cadeia

1. **Launcher 4.82 sem o helper de injeção.** O APK instalado foi
   buildado sem `assets/jarvis-input-helper.jar`. Sem o jar, o
   bootstrap morria, o helper nunca subia e D-pad/OK/voltar recebiam
   o comando e não executavam. Home, volume e Sleep tinham rota
   reserva e funcionavam, o que mascarou a causa por horas.
2. **Bootstrap fechando o ADB sem rota substituta provada.** As
   versões anteriores entravam via ADB do Termux; o bootstrap fechou
   o ADB (e zerou o persist) depois de subir o helper, sem deixar
   nenhum canal autenticado que executasse. Resultado: enxergávamos o
   projetor na rede, health respondia, e não havia como instalar,
   diagnosticar nem comandar. É a recorrência do incidente de
   21/12/2026, quando fechar o ADB derrubou os botões.
3. **Chave-mestra só no Remote antigo, Mobile só escopado.** O token
   de dono vivia dentro do app Remote separado. O Mobile pareado por
   código tinha só escopos de uso (`remote`/`dot`), que por desenho
   não instalam Launcher. Quem tinha a chave não era quem precisava
   dela, e não havia rota de dono no Termux.
4. **Código de seis dígitos virando frescura no uso de dono.** O
   código nasceu para cliente escopado/DOT na entrega — parear sem
   entregar a chave-mestra. No uso do próprio dono ele virou
   burocracia: janela, contagem, campo que o teclado cobria, código
   caçável. Correção do Comandante: dono conecta direto pelo token/IP
   da Home, sem código; código só para cliente escopado/DOT.
5. **QR redirecionando para o Remote antigo.** A página de setup do
   projetor redirecionava sozinha para o esquema que só o Remote
   registrava; o Mobile ficava de fora mesmo com o leitor do Google
   lendo o QR inclinado que o scanner interno não lia. O caminho que
   funcionava (leitor do Google) caía no app que estamos aposentando.
6. **Botão de atualização lendo arquivo velho em silêncio.** O botão
   procurava o APK primeiro numa pasta interna do Launcher e só
   depois no Download público; um arquivo velho ali vencia o download
   novo sem declarar nada, e o instalador respondia "O app não foi
   instalado" sem motivo. Assinatura, versão e arquivo servido
   estavam certos — o defeito era a ordem de leitura silenciosa.
7. **ACK antes de executar e sucesso falso.** O canal rápido
   confirmava na chegada, antes de executar; o app marcava sucesso no
   envio; botão não gravava tentativa. Botão morto não deixava
   rastro, e "recebeu" foi lido como "executou" mais de uma vez.
   Somou-se o diagnóstico rejeitado por tamanho (413): justamente o
   relatório dos botões mortos era o que não chegava.

## A solução — o que entrou

- **Launcher 4.90 com helper dentro do APK**, conferido no arquivo
  antes de instalar; diagnóstico com limite de corpo que comporta o
  relatório real, sem o 413.
- **Rota `maintenance` pelo Termux** (desenho do Comandante: rota de
  dono pelo Termux, rota de usuário pelo app): identidade própria,
  só hash armazenado, revogável; instala/atualiza o Launcher,
  diagnóstico e status. Shell, arquivos, captura e revogação seguem
  só da chave-mestra. Cliente de usuário nunca concede
  `maintenance`; modo cliente nunca a recebe.
- **Dono direto pelo token/IP da Home, sem código.** Token e IP
  visíveis na Home no modo dono são solicitação do Comandante, para
  conectar da forma mais fácil sem ficar clicando em botão. No modo
  cliente a Home mostra "modo cliente", sem chave-mestra na tela, e
  o QR carrega só código escopado. O dono digita o token oculto no
  Termux/Mobile; valor nunca passa pelo chat, log ou documento.
- **Descoberta automática, sem digitar IP.** O `owner_connect.py`
  acha o projetor sozinho na LAN (broadcast de descoberta, varredura
  como reserva), mostra o IP achado e pede só o token. Se já sabe o
  IP, não pergunta.
- **Atualização automática com verificação**: um OK na Home verifica,
  baixa, confere digest, pacote, versão maior e mesma assinatura
  antes de instalar; guarda o APK anterior e oferece voltar se a
  versão nova não provar health. Sem URL nem arquivo na mão.
- **Trace de tentativas**: botão e manutenção gravam comando, canal,
  resultado, erro exato e latência. Falha declara o motivo; silêncio
  não é sucesso.
- **Guarda de não fechar a última rota**: sem cliente `maintenance`
  vivo, o bootstrap mantém o ADB aberto e declara o estado, em vez
  de fechar em silêncio. Nunca fechar rota antes de substituta
  provada executando, com teste de contrato.
- **QR no app certo**: o Mobile registra o esquema de conexão e
  consome o link do QR no mesmo fluxo seguro do scanner, declarando
  dono ou cliente; o redirecionamento automático não pode escolher
  o Remote antigo por cima do Mobile.

## O que não podemos mexer de novo

1. **Token/IP na Home no modo dono é desenho do Comandante.** Não
   remover, não esconder, não tratar como vazamento. Chave-mestra
   fora da tela é regra do modo cliente/entrega, não do uso dele.
2. **Código de seis dígitos só para cliente escopado/DOT.** Dono
   nunca depende de código, janela ou contagem para conectar,
   instalar ou manter. Frescura no caminho do dono é defeito.
3. **Nunca fechar ADB nem rota nenhuma antes de substituta provada
   executando** — provada com comando real e pós-condição no
   aparelho, não com health, heartbeat ou código mesclado. Fechar a
   última rota de dono em silêncio está proibido por desenho e por
   teste.
4. **Nunca ACK nem sucesso antes da pós-condição.** Recebeu não é
   executou; enviou não é funcionou. Toda tentativa grava resultado,
   erro e latência; falha nomeia o motivo. Declarar "funcionando"
   exige a prova no aparelho.
5. **Remote separado só aposenta com o Mobile 100% funcional
   provado** nos critérios de `docs/REMOTE_NO_MOBILE.md`. Implementado
   sem prova física não conta, e função nova não nasce só no Remote.
6. **Bluetooth só quando ele pedir.** Botão é Wi-Fi direto primeiro e
   nunca depende de Bluetooth; não propor re-parear HID como solução
   de controle.
7. **Wi-Fi não reverter.** A rede foi corrigida e medida (5 GHz canal
   36); diante de falha, identificar a causa e corrigir — nunca
   voltar a configuração como antes por chute.
8. **Nunca fazer o Comandante de ponte, instalador ou digitador.**
   Se o agente já sabe o IP, não pergunta; se dá para descobrir,
   descobre; toque dele só o inevitável, agrupado e com o porquê.
   Token nunca é pedido, repetido ou guardado em chat, log, commit
   ou documento — confirma-se existência, digita-se no ambiente
   certo.

## Referências

- `docs/MODO_DONO_CLIENTE.md` — modo dono × cliente e rota de dono
  pelo Termux.
- `docs/REMOTE_NO_MOBILE.md` — critérios de aposentadoria do Remote.
- `docs/MUSEDIVE_PARITY.md` — acessibilidade guardada e gates.
