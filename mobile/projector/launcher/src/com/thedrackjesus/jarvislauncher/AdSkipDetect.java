package com.thedrackjesus.jarvislauncher;

/**
 * Deteccao visual pura do pula-anuncios (sem Android, testavel na JVM).
 *
 * Endurecida em 22/12/2026 apos falso positivo ao vivo: desenho
 * animado claro (Bluey ao vivo) disparava duck de volume 15->1 por
 * 3-17s a cada 1-2 min, sem anuncio nenhum ("som some e volta").
 * Causas: barra amarela contava amarelo espalhado do cenario na
 * faixa inferior e a pilula clara casava com forma branca solida
 * do desenho. Guardas:
 * - Barra de anuncio: linha fina e concentrada na borda inferior
 *   (melhor linha >= 18% da largura amarela e poucas linhas com
 *   amarelo), nao amarelo espalhado pela cena.
 * - Pilula Pular: preenchimento claro entre 45% e 92% da caixa
 *   (botao real tem texto escuro dentro; forma branca solida do
 *   desenho passa de 92%) e pelo menos 2% de pixels escuros
 *   internos (o texto "Pular anuncio").
 */
final class AdSkipDetect {
    static final class Detection {
        int[] skipBox; // x0,y0,x1,y1 em pixels da tela 1024x600
        boolean adBar;
    }

    private AdSkipDetect() {}

    static Detection detectPixels(int[] px, int w, int h) {
        Detection d = new Detection();
        // Barra amarela inferior: linha fina concentrada.
        int y0 = (int) (h * 0.94), y1 = (int) (h * 0.995);
        int bestRow = 0, yellowRows = 0;
        for (int y = y0; y < y1; y++) {
            int row = y * w, yellow = 0;
            for (int x = 0; x < w; x++) {
                int c = px[row + x];
                int r = (c >> 16) & 0xff, g = (c >> 8) & 0xff, b = c & 0xff;
                if (r > 190 && g > 150 && b < 110) yellow++;
            }
            if (yellow > bestRow) bestRow = yellow;
            if (yellow > w * 0.05) yellowRows++;
        }
        int stripRows = Math.max(1, y1 - y0);
        d.adBar = bestRow >= w * 0.18
                && yellowRows <= Math.max(2, stripRows / 3);

        // Pilula clara do Pular na ROI inferior direita.
        int rx0 = (int) (w * 0.62), rx1 = (int) (w * 0.995);
        int ry0 = (int) (h * 0.62), ry1 = (int) (h * 0.93);
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE;
        int maxX = -1, maxY = -1, light = 0;
        for (int y = ry0; y < ry1; y++) {
            int row = y * w;
            for (int x = rx0; x < rx1; x++) {
                int c = px[row + x];
                int r = (c >> 16) & 0xff, g = (c >> 8) & 0xff, b = c & 0xff;
                if (r > 205 && g > 205 && b > 205
                        && Math.abs(r - g) < 28 && Math.abs(g - b) < 28) {
                    light++;
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }
        if (maxX >= 0) {
            double sx = 1024.0 / w, sy = 600.0 / h;
            int bw = (int) ((maxX - minX + 1) * sx);
            int bh = (int) ((maxY - minY + 1) * sy);
            int boxArea = (maxX - minX + 1) * (maxY - minY + 1);
            double fill = light / (double) boxArea;
            if (bw >= 70 && bw <= 340 && bh >= 22 && bh <= 90
                    && fill >= 0.45 && fill <= 0.92) {
                // Texto escuro dentro da pilula.
                int dark = 0;
                for (int y = minY; y <= maxY; y++) {
                    int row = y * w;
                    for (int x = minX; x <= maxX; x++) {
                        int c = px[row + x];
                        int r = (c >> 16) & 0xff, g = (c >> 8) & 0xff,
                                b = c & 0xff;
                        if (r < 90 && g < 90 && b < 90) dark++;
                    }
                }
                if (dark >= boxArea * 0.02) {
                    d.skipBox = new int[] {
                            (int) (minX * sx), (int) (minY * sy),
                            (int) (maxX * sx), (int) (maxY * sy)};
                }
            }
        }
        return d;
    }
}
