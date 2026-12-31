# Comandos e automações como dados versionados

Pedido do Comandante (31/12/2026): ajustar comandos/automações sem
atualizar o app toda vez.

## Desenho
- Fonte: tabela `public.jarvis_command_packs` no Supabase (migration
  preparada, DDL em produção é gate dele — não aplicada).
- Cada linha é um pack imutável: `pack_id`, `version` monotônica,
  `payload` JSON, `payload_sha256`, `created_by`, `created_at`.
  Correção = versão nova; rollback = apontar `active_version` para
  versão anterior (tabela `jarvis_command_pack_active`, 1 linha).
- Payload é dado declarativo validado, nunca código: lista de comandos
  `{id, frases[], acao, parametros}` onde `acao` é enum fechado
  (remote_key com tecla da allowlist, volume_set, open_app por pacote
  conhecido, speak_texto_curto, automation_steps com passos do mesmo
  enum, máx. 8 passos). Sem shell, sem URL arbitrária, sem eval.
- Validação de esquema nos dois lados: `app/communication/command_packs.py`
  (referência) e o Mobile/Launcher rejeitam pack fora do esquema,
  hash divergente ou versão menor que a cacheada (anti-rollback
  silencioso; rollback legítimo vem com `rollback_to` assinado no
  registro ativo).
- Escopo dono: escrita só service_role/dono; leitura anon revogada,
  cliente lê com credencial escopada `commands.read`. Pack não concede
  escopo: ação sensível (power) continua exigindo confirmação local.
- Cliente: busca na abertura e a cada 6h, guarda cache local da última
  versão válida; offline usa cache; sem cache usa comandos embutidos.
  Falha de validação mantém versão anterior e declara no diagnóstico.
- Primeiro ajuste por dados: `pause`/`play` -> `remote_key play_pause`
  (tecla de mídia), substituindo o OK/clique — mesmo conteúdo da
  correção em código da PR #1035, como pack v1 de exemplo no seed.

## Gate
Aplicar a migration em produção exige aprovação explícita do
Comandante. Até lá, nada muda no banco e o app segue com embutidos.
