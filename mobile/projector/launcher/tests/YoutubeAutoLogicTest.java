package com.thedrackjesus.jarvislauncher;

/** JVM puro: maquina de estados da abertura automatica do YouTube. */
public final class YoutubeAutoLogicTest {
    private static int checks;
    private static void eq(int want, int got, String name) {
        checks++;
        if (want != got) throw new AssertionError(
                name + " want=" + want + " got=" + got);
    }
    private static void near(double want, double got, String name) {
        checks++;
        if (Math.abs(want - got) > 0.01) throw new AssertionError(
                name + " want=" + want + " got=" + got);
    }

    public static void main(String[] args) {
        int black = 0xff000000, white = 0xffffffff;
        int purple = 0xff3d0a73; // roxo da barra Kids
        near(1.0, YoutubeAutoLogic.blackRatio(
                new int[]{black, black, black}), "preto total");
        near(0.0, YoutubeAutoLogic.blackRatio(
                new int[]{white, white}), "branco");
        near(1.0, YoutubeAutoLogic.kidsPurpleRatio(
                new int[]{purple, purple}), "roxo kids");
        near(0.0, YoutubeAutoLogic.kidsPurpleRatio(
                new int[]{0xff141414, 0xff1f1f1f}), "barra normal");
        near(0.5, YoutubeAutoLogic.motionRatio(
                new int[]{black, white}, new int[]{white, white}),
                "movimento metade");

        // Tocando: audio + conteudo.
        eq(YoutubeAutoLogic.DONE_PLAYING, YoutubeAutoLogic.decide(
                true, 0.2, 0.0, 0.0, 3000, 0, 0, false), "tocando");
        // Video em movimento sem sinal de audio.
        eq(YoutubeAutoLogic.DONE_PLAYING, YoutubeAutoLogic.decide(
                false, 0.2, 0.0, 0.10, 4000, 0, 0, false), "movimento");
        // Carregando: preto no comeco espera.
        eq(YoutubeAutoLogic.WAIT, YoutubeAutoLogic.decide(
                false, 0.99, 0.0, 0.0, 2000, 0, 0, false), "carregando");
        // Tela preta persistente (caso Kids 22/12): recupera.
        eq(YoutubeAutoLogic.RECOVER, YoutubeAutoLogic.decide(
                false, 0.99, 0.0, 0.0, 7000, 0, 0, false), "preto recupera");
        // Perfil Kids visivel: recupera (troca de perfil).
        eq(YoutubeAutoLogic.RECOVER, YoutubeAutoLogic.decide(
                false, 0.3, 0.8, 0.0, 4000, 0, 0, false), "kids recupera");
        // Pagina da playlist parada: OK uma vez.
        eq(YoutubeAutoLogic.PRESS_OK, YoutubeAutoLogic.decide(
                false, 0.3, 0.0, 0.0, 6000, 5000, 0, false), "ok playlist");
        eq(YoutubeAutoLogic.WAIT, YoutubeAutoLogic.decide(
                false, 0.3, 0.0, 0.0, 7000, 6000, 0, true), "ok uma vez so");
        // Segunda tentativa tambem preta: para e reporta, sem loop.
        eq(YoutubeAutoLogic.FAIL, YoutubeAutoLogic.decide(
                false, 0.99, 0.0, 0.0, 7000, 0, 1, false), "falha apos 2");
        eq(YoutubeAutoLogic.FAIL, YoutubeAutoLogic.decide(
                false, 0.3, 0.8, 0.0, 4000, 0, 1, false), "kids falha apos 2");
        // Timeout da tentativa recupera uma vez.
        eq(YoutubeAutoLogic.RECOVER, YoutubeAutoLogic.decide(
                false, 0.5, 0.0, 0.0, 21000, 0, 0, true), "timeout recupera");
        System.out.println("YoutubeAutoLogicTest OK (" + checks + " checks)");
    }
}
