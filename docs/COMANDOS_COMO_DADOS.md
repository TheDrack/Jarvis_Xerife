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
- Entrega ao projetor: `mobile/projector/tools/push_command_pack.py`
  empurra o pack publicado pela rota `maintenance` do Termux
  (ação `command_pack_update`); o Launcher valida esquema + hash,
  só aceita versão maior e guarda em `command-pack.json`. Sem
  pack empurrado, serve o embutido v1.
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
