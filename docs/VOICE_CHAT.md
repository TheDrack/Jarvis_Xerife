# Conversa de voz com o agente — `POST /v1/voice/chat`

Frente servidor da correção de voz-agente aprovada em 26/12/2026: STT/TTS
do Remote funcionam e o parser determinístico cobre comandos conhecidos;
fala livre precisa do cérebro do agente. O projetor HY320 é nó não
confiável e nunca guarda chave — quem chama este endpoint é o celular.

## Contrato

Requisição (JSON):

```json
{
  "texto": "Jarvis, o que você achou do jogo ontem?",
  "historico": [{"role": "user", "texto": "oi"}, {"role": "assistant", "texto": "Oi, Comandante."}],
  "contexto": {"aparelho": "projetor"}
}
```

- `texto`: obrigatório, até 500 caracteres.
- `historico`: opcional, até 12 itens (6 trocas), `role` `user|assistant`,
  cada item até 500 caracteres (`texto` ou `content`).
- `contexto`: opcional, até 8 chaves curtas com valores de até 200
  caracteres. É dado para o modelo, não instrução.

Resposta 200:

```json
{
  "resposta": "Texto curto falável, sem markdown, até 600 caracteres.",
  "acao_proposta": {"tipo": "cast_screen", "params": {}, "requires_confirmation": true}
}
```

`acao_proposta` é `null` em conversa comum. O modelo só **propõe** uma
ação do vocabulário determinístico do Remote (`home`, `back`, `volume`,
`pause`, `open_app`, `musicas_boas`, `cast_screen`); nunca executa e
nunca shell. Ação fora do vocabulário é descartada pelo servidor.
`cast_screen` sai sempre com `requires_confirmation=true` (confirmar é só
para risco real; tocar mídia e abrir app conhecido não pedem confirmação),
decidido pelo servidor.

Erro é sempre estruturado, pronto para o Remote falar
`mensagem_falavel`, sem stack trace nem segredo:

```json
{"erro": {"codigo": "modelo_timeout", "mensagem_falavel": "Não consegui pensar agora. Tenta de novo em instantes.", "retryable": true}}
```

Códigos: `nao_autenticado` (401), `escopo_insuficiente` (403),
`limite_de_conversa` (429), `voice_chat_desativado` (503),
`modelo_indisponivel` (503), `modelo_falhou`/`modelo_sem_resposta` (502),
`modelo_timeout` (504).

## Autenticação (reuso, sem auth nova)

Sessão mobile existente: `POST /v1/mobile/session/login` e
`/v1/mobile/session/refresh` emitem access token JWT de 15 minutos
(claim `client=jarvis-mobile`, com `device_id` e `sid`); o refresh é
rotativo, revogável e guardado só como hash. Este endpoint exige esse
token em `Authorization: Bearer …`; qualquer outro token (ou nenhum)
recebe 401 **antes** de flag, rate limit ou chamada de modelo. Se o
token carregar claim de escopo (`scope`/`scopes`), ela precisa conter
`voice_chat`, senão 403.

## Cérebro, limites e falha honesta

- Rota gratuita existente via `AIGateway`: Gemini free primeiro
  (`gemini-3.5-flash-lite`, salvo `JARVIS_VOICE_CHAT_MODEL`/`GEMINI_MODEL`;
  o `gemini-2.5-flash` foi aposentado para usuários novos em 26/12/2026),
  com fallback Groq em qualquer falha do provedor primário (erro,
  timeout ou resposta vazia), dentro do teto de timeout. Chave lida das envs já usadas pelo gateway
  (`GOOGLE_API_KEY`/`GEMINI_API_KEY`, `GROQ_API_KEY`); nenhuma chave no
  celular nem no projetor.
- Timeout declarado: `JARVIS_VOICE_CHAT_TIMEOUT_SECONDS` (padrão 12s).
- Teto de saída: 220 tokens, resposta truncada em 600 caracteres.
- Rate limit por principal (usuário+aparelho):
  `JARVIS_VOICE_CHAT_RATE_PER_MINUTE` (padrão 20/min, em processo).
- Auto-repair do gateway desligado neste caminho: conversa de voz não
  abre issue nem PR. Log sem conteúdo da conversa (principal só como
  hash curto, provedor/modelo/latência/tamanho/tipo de ação).

## Ativação em produção (gate separado do merge)

Estado em 27/12/2026: **ativado** com aprovação do Comandante
(`JARVIS_VOICE_CHAT_ENABLED` ligada no Render, deploy live, cérebro
provado no uso real). O desenho original nasce desligado: sem a flag, responde 503
`voice_chat_desativado` depois da auth e antes do modelo. Merge na
`main` faz deploy automático no Render, mas não ativa a conversa.

Para ativar, depois de aprovação explícita:

1. Confirmar presença (só nomes) de `GOOGLE_API_KEY` (ou
   `GEMINI_API_KEY`) e `GROQ_API_KEY` no serviço `Jarvis-api`.
2. Setar `JARVIS_VOICE_CHAT_ENABLED=true` (variável única; setar env
   pela API do Render não dispara deploy sozinha — disparar o deploy e
   confirmar `/health` no commit esperado).
3. Prova real com o celular autenticado: fala livre responde falável;
   sem token continua 401; comando de ação propõe ação tipada e pede
   confirmação quando arriscada.
4. Rollback: `JARVIS_VOICE_CHAT_ENABLED=false` + deploy; o parser
   determinístico do Remote segue funcionando sem este endpoint.
