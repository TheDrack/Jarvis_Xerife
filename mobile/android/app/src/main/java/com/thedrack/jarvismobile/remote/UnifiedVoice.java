package com.thedrack.jarvismobile.remote;

/**
 * Voz única: DOT/wake word e voz do Controle são o mesmo motor.
 * Quem decide se uma frase é comando pré-pronto é o parser
 * determinístico do Remote colado ({@link VoiceCommandParser}),
 * o mesmo que a página de controle usa. Comando reconhecido
 * executa local/LAN sem Render; só fala livre cai no cérebro,
 * e cérebro fora do ar declara indisponível sem derrubar o local.
 */
public final class UnifiedVoice {
    /** Uma notificação só para DOT e voz do Controle. */
    public static final String NOTIF_CHANNEL = "dot";
    public static final int NOTIF_ID = 18766;

    private static volatile String lastHeard = "";
    private static volatile String lastUnderstood = "";
    private static volatile String lastAnswer = "";

    private UnifiedVoice() {}

    /** Transcrição visível: o que ele falou, entendimento e resposta. */
    public static void noteTranscript(String heard, String understood,
                                      String answer) {
        if (heard != null && !heard.trim().isEmpty()) lastHeard = heard.trim();
        if (understood != null && !understood.trim().isEmpty()) {
            lastUnderstood = understood.trim();
        }
        if (answer != null && !answer.trim().isEmpty()) {
            lastAnswer = answer.trim();
        }
    }

    public static String transcriptText() {
        StringBuilder sb = new StringBuilder();
        if (!lastHeard.isEmpty()) sb.append("Você: ").append(lastHeard);
        if (!lastUnderstood.isEmpty()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append("Entendi: ").append(lastUnderstood);
        }
        if (!lastAnswer.isEmpty()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append("Jarvis: ").append(lastAnswer);
        }
        return sb.toString();
    }

    /** Frase que o controle executa sem nuvem. */
    public static boolean isPrebuiltCommand(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        return VoiceCommandParser.parse(text).recognized;
    }

    /** Descrição curta do comando, para registro três lados. */
    public static String describe(String text) {
        return VoiceCommandParser.parse(text == null ? "" : text).describe();
    }

    /**
     * Erro do cérebro vira fala honesta, nunca "HTTP 503" cru:
     * comando local continua funcionando com o Render fora.
     */
    public static String brainUnavailableReply(String rawError) {
        return "O cérebro está indisponível agora, mas os comandos "
                + "do controle continuam funcionando.";
    }

    /** 503/timeout/rede do cérebro = indisponível, não erro do comando. */
    public static boolean isBrainUnavailable(String rawError) {
        if (rawError == null) return false;
        String e = rawError.toLowerCase(java.util.Locale.ROOT);
        return e.contains("503") || e.contains("502")
                || e.contains("504") || e.contains("demorou demais")
                || e.contains("sem rede") || e.contains("indispon");
    }
}
