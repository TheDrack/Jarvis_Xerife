package com.thedrack.jarvismobile.remote;

/**
 * Voz única: DOT/wake word usa o parser do Controle. Comando
 * pré-pronto reconhecido aqui executa local/LAN sem Render;
 * fala livre não é comando e cai no cérebro, que fora do ar
 * declara indisponível em vez de "HTTP 503".
 */
public final class UnifiedVoiceTest {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        System.out.println("ok - " + name);
    }

    public static void main(String[] args) {
        // Comandos que a voz do Controle executa: DOT também.
        check(UnifiedVoice.isPrebuiltCommand("pausa"),
                "pausa e comando pre-pronto");
        check(UnifiedVoice.isPrebuiltCommand("aumenta o volume"),
                "volume e comando pre-pronto");
        check(UnifiedVoice.isPrebuiltCommand("abre o youtube"),
                "abrir app e comando pre-pronto");
        check(UnifiedVoice.isPrebuiltCommand("musicas boas"),
                "musicas boas e comando pre-pronto");
        check(UnifiedVoice.isPrebuiltCommand("pra baixo"),
                "seta e comando pre-pronto");

        // Fala livre nao vira comando: cerebro e o fallback.
        check(!UnifiedVoice.isPrebuiltCommand(
                "me conta uma historia sobre o mar"),
                "fala livre nao e comando");
        check(!UnifiedVoice.isPrebuiltCommand(""),
                "vazio nao e comando");
        check(!UnifiedVoice.isPrebuiltCommand(null),
                "null nao e comando");

        // Render fora: declaracao honesta, sem codigo cru.
        check(UnifiedVoice.isBrainUnavailable(
                "Erro do servidor (HTTP 503)."),
                "503 e cerebro indisponivel");
        check(UnifiedVoice.brainUnavailableReply("HTTP 503")
                .contains("indispon"),
                "resposta declara indisponivel");
        check(!UnifiedVoice.brainUnavailableReply("HTTP 503")
                .contains("503"),
                "resposta nao fala 503 cru");
        check(!UnifiedVoice.isBrainUnavailable("Sessao expirada."),
                "sessao expirada nao e indisponivel");

        // Notificacao unica com transcricao visivel.
        UnifiedVoice.noteTranscript("pausa o video",
                "comando: pausar", "Pausado.");
        String transcript = UnifiedVoice.transcriptText();
        check(transcript.contains("pausa o video"),
                "transcricao mostra o que ele falou");
        check(transcript.contains("pausar"),
                "transcricao mostra entendimento");
        check(transcript.contains("Pausado."),
                "transcricao mostra resposta");
        check(UnifiedVoice.NOTIF_ID == 18766
                && "dot".equals(UnifiedVoice.NOTIF_CHANNEL),
                "canal e id unicos da notificacao");
    }
}
