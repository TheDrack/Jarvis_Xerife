package com.thedrackjesus.jarvisremotehid;

public final class VoiceAgentTest {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        System.out.println("ok - " + name);
    }

    private static VoiceCommandParser.Result p(String s) {
        return VoiceCommandParser.parse(s);
    }

    public static void main(String[] args) {
        // Fallback routing: free speech yes, commands/malformed no.
        check(VoiceAgent.shouldAskAgent(
                p("qual é a previsão do tempo")),
                "pergunta livre vai ao cerebro");
        check(VoiceAgent.shouldAskAgent(p("e amanhã")),
                "follow-up curto vai ao cerebro");
        check(!VoiceAgent.shouldAskAgent(p("volume 40")),
                "comando deterministico nao vai ao cerebro");
        check(!VoiceAgent.shouldAskAgent(p("voltar")),
                "voltar nao vai ao cerebro");
        check(!VoiceAgent.shouldAskAgent(p("desliga o projetor")),
                "malformado/recusado nao vira chute do LLM");
        check(!VoiceAgent.shouldAskAgent(p("volume 150")),
                "percentual fora da faixa nao vai ao cerebro");
        check(!VoiceAgent.shouldAskAgent(p("")),
                "vazio nao vai ao cerebro");

        // Context: <=6 turns, oldest drops, payload shape.
        VoiceAgent.Context ctx = new VoiceAgent.Context();
        for (int i = 1; i <= 8; i++) {
            ctx.add("pergunta " + i, "resposta " + i);
        }
        check(ctx.size() == 6, "contexto teto 6 trocas");
        String payload = VoiceAgent.payload("e amanhã?", ctx);
        check(payload.contains("\"texto\":\"e amanhã?\""),
                "payload texto");
        check(payload.contains("pergunta 8")
                && !payload.contains("pergunta 2"),
                "payload historico recente");
        check(payload.contains("\"role\":\"user\"")
                && payload.contains("\"role\":\"assistant\""),
                "payload historico role/texto");

        // Response parse + action gate.
        VoiceAgent.Response r = VoiceAgent.parseResponse(
                "{\"resposta\":\"Amanhã faz sol.\","
                + "\"acao_proposta\":{\"tipo\":\"volume\","
                + "\"params\":{\"level\":40},"
                + "\"requires_confirmation\":true}");
        check(r.reply.equals("Amanhã faz sol."), "resposta falavel");
        check(r.requiresConfirmation, "requires_confirmation");
        VoiceCommandParser.Result action =
                VoiceAgent.validateAction(r.actionUtterance);
        check(action != null
                && action.kind
                        == VoiceCommandParser.Kind.VOLUME_SET
                && action.percent == 40,
                "acao tipada valida no vocabulario");
        VoiceAgent.Response shell = VoiceAgent.parseResponse(
                "{\"resposta\":\"ok\",\"acao_proposta\":"
                + "{\"tipo\":\"shell\",\"comando\":\"rm -rf /\"}}");
        check(VoiceAgent.validateAction(shell.actionUtterance)
                == null, "shell fora do vocabulario ignorado");
        check(VoiceAgent.validateAction("diga oi") == null,
                "ditado do LLM nao executa");
        check(VoiceAgent.validateAction("volume 150") == null,
                "acao fora da faixa nao executa");
        VoiceAgent.Response plain = VoiceAgent.parseResponse(
                "{\"resposta\":\"Voltando.\","
                + "\"acao_proposta\":\"voltar\"}");
        check(VoiceAgent.validateAction(plain.actionUtterance)
                .kind == VoiceCommandParser.Kind.BACK,
                "acao texto simples valida");

        // Confirmation hearing.
        check(VoiceAgent.isYes("sim"), "sim confirma");
        check(VoiceAgent.isYes("Pode!"), "pode confirma");
        check(VoiceAgent.isNo("não"), "nao cancela");
        check(!VoiceAgent.isYes("volume 40"),
                "comando nao e confirmacao");
        check(VoiceAgent.confirmationPrompt(action)
                .contains("40%"), "prompt declara a acao");

        // Client waits past the 12s server ceiling (fallback
        // included); equal ceilings made the Remote quit first.
        check(VoiceAgent.TIMEOUT_MS > 12000,
                "timeout do cliente acima do teto do servidor");
        check(VoiceAgent.TIMEOUT_MS == 20000,
                "timeout do cliente 20s igual ao DOT");

        // Honest failure.
        check(VoiceAgent.failureReply(401, "")
                .contains("sessão"), "401 pede entrar de novo");
        check(VoiceAgent.failureReply(0, "not_paired")
                .contains("conta"), "sem sessao pede entrar");
        check(VoiceAgent.failureReply(0, "timeout")
                .contains("demorou"), "timeout honesto");
        check(VoiceAgent.failureReply(0, "ConnectException")
                .contains("não consegui pensar")
                || VoiceAgent.failureReply(0, "ConnectException")
                        .contains("Não consegui pensar"),
                "sem rede honesto");

        check(VoiceAgent.serverFailureReply(
                "{\"erro\":{\"codigo\":\"modelo_timeout\","
                + "\"mensagem_falavel\":\"Não consegui pensar "
                + "agora.\"}}").contains("Não consegui pensar"),
                "mensagem_falavel do servidor");
        VoiceAgent.Response cast = VoiceAgent.parseResponse(
                "{\"resposta\":\"Posso transmitir.\","
                + "\"acao_proposta\":{\"tipo\":\"cast_screen\","
                + "\"params\":{},"
                + "\"requires_confirmation\":true}}");
        check(cast.requiresConfirmation
                && VoiceAgent.validateAction(cast.actionUtterance)
                        .kind == VoiceCommandParser.Kind
                                .TRANSMIT_SCREEN,
                "cast_screen com confirmacao");

        System.out.println("VoiceAgentTest: all checks passed");
    }
}
