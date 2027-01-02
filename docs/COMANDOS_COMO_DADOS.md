# Comandos e automações como dados versionados

Pedido do Comandante (31/12/2026): ajustar comandos/automações sem
atualizar o app toda vez.

## Por que não precisa do Render

A primeira versão colocou um endpoint no Render (`GET
/v1/command-packs/{id}`) só para o Mobile não carregar chave do
Supabase: o servidor lia com `service_role` e devolvia o pack.
Isso foi desenho nosso, não necessidade — e amarrou a busca ao
Render suspenso. Correção (31/12/2026): **o projetor serve o pack
na LAN** e o Mobile lê pelo canal já pareado. Sem servidor no
meio, sem chave no app, funciona com Render fora do ar.

## Desenho

- Fonte/autoria: tabela `public.jarvis_command_packs` no Supabase
  (migration aplicada com aprovação do Comandante em 31/12/2026).
  Cada linha é um pack imutável: `pack_id`, `version` monotônica,
  `payload` JSON, `payload_sha256`, `created_by`, `created_at`.
  Correção = versão nova; rollback = apontar `active_version` para
  versão anterior (tabela `jarvis_command_pack_active`, 1 linha).
- Escrita só do dono: `service_role` direto no Supabase; leitura
  anon/authenticated revogada, RLS sem policy. Nenhuma chave vai
  para o app.
- Entrega ao projetor: o Launcher confere o pack ativo público da
  API (`GET /v1/command-packs/default`) ao ligar e a cada ~15 min,
  valida esquema + hash e só aceita versão maior, guardando em
  `command-pack.json`; falha ou API fora mantém o pack atual.
  `mobile/projector/tools/push_command_pack.py` continua como
  caminho manual de reserva pela rota `maintenance` do Termux
  (ação `command_pack_update`). Sem pack novo, serve o embutido v1.
- Leitura do Mobile: `GET /command-pack` no projetor pela LAN com
  a credencial pareada que já existe (controle preferida, DOT de
  reserva; escopo `status`), redescoberta por `device_id` se o IP
  mudou. Cliente valida esquema + hash, aceita só versão maior
  que a cacheada, guarda cache local offline; fora da rede usa
  cache, sem cache usa embutidos. Falha declara o motivo.
- Payload é dado declarativo validado, nunca código: lista de
  comandos `{id, frases[], acao, parametros}` onde `acao` é enum
  fechado (remote_key com tecla da allowlist, volume_set, speak,
  automation com passos do mesmo enum, máx. 8 passos). Sem shell,
  sem URL arbitrária, sem eval, power fora da allowlist. Pack não
  concede escopo: ação sensível continua exigindo confirmação
  local.
- Validação nos três lados: `app/communication/command_packs.py`
  (referência), `CommandPackStore.java` (projetor) e
  `CommandPack.kt` (Mobile), mesmo JSON canônico e mesmo hash.
- Primeiro ajuste por dados: `pause`/`play` -> `remote_key
  play_pause` (tecla de mídia), pack v1 no seed e no embutido.

O endpoint do Render pode continuar existindo como leitura
opcional, mas nenhum cliente depende dele.

## Integração com macros do DOT (02/01/2027)

- O Mobile lê o pack ativo (`GET /command-pack`) e usa os comandos
  declarados antes do parser fixo, nas quatro ações do enum:
  `remote_key`, `volume_set`, `speak` e `automation`.
- Comandos `automation` do pack viram macros: as frases são os
  gatilhos falados (com ou sem prefixo "modo") e `passos` é o
  roteiro executado em ordem, parando no primeiro erro.
- Macros locais (gravadas por voz ou pela tela DOT) expandem
  apelidos e também usam o pack em cada passo antes de mandar o
  texto cru ao projetor.
- Precedência: macro local do usuário vence pack e embutido; pack
  vence o embutido. Pack não traz power/shell/URL; `automation`
  aninhada é recusada. Cada passo de `automation` passa pela mesma
  validação de campos da ação: tecla na allowlist, percent 0..100 e
  texto 1..200, nos três validadores (Python, projetor e Mobile).
- Supabase (02/01/2027): `default` v2 ativo com `pause`/`play` e
  quatro automações (`modo_cinema`, `modo_noite`, `modo_silencioso`,
  `modo_apresentacao`), usando `remote_key`, `volume_set` e `speak`.
  O arquivo para empurrar ao projetor fica em
  `mobile/projector/tools/packs/default-v2.json`; no Termux:
  `python3 mobile/projector/tools/push_command_pack.py
  mobile/projector/tools/packs/default-v2.json`.
- A tela DOT mostra as macros do pack sem botão de remover; só as
  locais podem ser removidas.
