package com.thedrackjesus.jarvislauncher;

/**
 * Logica pura da abertura automatica do YouTube (sem Android, testavel
 * em JVM). Nasceu do caso real de 22/12/2026: atalho de playlist com o
 * YouTube no perfil Kids abria tela preta e nao tocava; a recuperacao
 * (force-stop + trocar de perfil + reabrir) virou automacao.
 *
 * Classificacao de frame por amostragem de pixels:
 * - tela preta: quase todos os pixels escuros;
 * - perfil Kids: barra lateral esquerda roxa saturada (tema Kids),
 *   bem diferente da barra escura do YouTube normal;
 * - movimento: fracao de pixels que mudou entre dois frames
 *   (video tocando muda; pagina de playlist parada, nao).
 */
final class YoutubeAutoLogic {
    private YoutubeAutoLogic() {}

    static final int WAIT = 0;
    static final int PRESS_OK = 1;
    static final int RECOVER = 2;
    static final int DONE_PLAYING = 3;
    static final int FAIL = 4;

    static final double BLACK_RATIO = 0.93;
    static final double KIDS_PURPLE_RATIO = 0.45;
    static final double MOTION_RATIO = 0.02;
    static final long BLACK_TIMEOUT_MS = 6000L;
    static final long STATIC_OK_MS = 4000L;
    static final long ATTEMPT_TIMEOUT_MS = 20000L;
    static final int MAX_CYCLES = 2;

    /** Fracao de pixels escuros (luminancia < 18) na amostra. */
    static double blackRatio(int[] argb) {
        if (argb == null || argb.length == 0) return 1.0;
        int dark = 0;
        for (int p : argb) {
            int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
            if ((r * 3 + g * 6 + b) / 10 < 18) dark++;
        }
        return (double) dark / argb.length;
    }

    /** Fracao de pixels roxos saturados do tema Kids na amostra da
     *  barra lateral esquerda. */
    static double kidsPurpleRatio(int[] argb) {
        if (argb == null || argb.length == 0) return 0.0;
        int purple = 0;
        for (int p : argb) {
            int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
            if (b > 70 && b > r + 25 && g < 80 && r > 25) purple++;
        }
        return (double) purple / argb.length;
    }

    /** Fracao de pixels que mudou de forma visivel entre frames. */
    static double motionRatio(int[] a, int[] b) {
        if (a == null || b == null) return 0.0;
        int n = Math.min(a.length, b.length);
        if (n == 0) return 0.0;
        int changed = 0;
        for (int i = 0; i < n; i++) {
            int dr = Math.abs(((a[i] >> 16) & 0xff) - ((b[i] >> 16) & 0xff));
            int dg = Math.abs(((a[i] >> 8) & 0xff) - ((b[i] >> 8) & 0xff));
            int db = Math.abs((a[i] & 0xff) - (b[i] & 0xff));
            if (dr + dg + db > 60) changed++;
        }
        return (double) changed / n;
    }

    /**
     * Decisao de um tick do monitor.
     *
     * @param playing      audio tocando (isMusicActive/sessao)
     * @param black        blackRatio do frame atual
     * @param kids         kidsPurpleRatio da barra lateral
     * @param motion       motionRatio vs frame anterior
     * @param elapsedMs    tempo desde o dispatch desta tentativa
     * @param staticMs     tempo com conteudo visivel e parado
     * @param cycle        tentativa atual (0-based)
     * @param okPressed    ja apertou OK nesta tentativa
     */
    static int decide(boolean playing, double black, double kids,
                      double motion, long elapsedMs, long staticMs,
                      int cycle, boolean okPressed) {
        boolean content = black < BLACK_RATIO;
        if (playing && content) return DONE_PLAYING;
        if (content && motion > MOTION_RATIO && elapsedMs > 2500L) {
            // Video/anuncio em movimento: tocando.
            return DONE_PLAYING;
        }
        boolean canRecover = cycle + 1 < MAX_CYCLES;
        if (kids > KIDS_PURPLE_RATIO && elapsedMs > 2500L) {
            return canRecover ? RECOVER : FAIL;
        }
        if (!content && elapsedMs > BLACK_TIMEOUT_MS) {
            return canRecover ? RECOVER : FAIL;
        }
        if (content && !okPressed && staticMs > STATIC_OK_MS
                && kids <= KIDS_PURPLE_RATIO) {
            // Pagina da playlist carregada e parada: OK no primeiro
            // video/botao tocar.
            return PRESS_OK;
        }
        if (elapsedMs > ATTEMPT_TIMEOUT_MS) {
            return canRecover ? RECOVER : FAIL;
        }
        return WAIT;
    }
}
