package com.thedrackjesus.jarvislauncher;

/** Detector do pula-anuncios: anuncio real detecta, desenho claro nao. */
public final class AdSkipDetectTest {
    private static int checks;
    private static void ok(boolean c, String name) {
        checks++;
        if (!c) throw new AssertionError(name);
    }
    private static int[] frame(int bg) {
        int[] px = new int[1024 * 600];
        java.util.Arrays.fill(px, bg);
        return px;
    }
    private static void rect(int[] px, int x0, int y0, int x1, int y1,
            int color) {
        for (int y = y0; y <= y1; y++)
            for (int x = x0; x <= x1; x++) px[y * 1024 + x] = color;
    }
    public static void main(String[] a) {
        int dark = 0xFF101018, yellow = 0xFFF5C518, white = 0xFFF8F8F8,
                black = 0xFF111111;
        // Barra amarela fina de anuncio (linha concentrada na borda).
        int[] px = frame(dark);
        rect(px, 0, 592, 500, 596, yellow);
        ok(AdSkipDetect.detectPixels(px, 1024, 600).adBar,
                "barra fina de anuncio detecta");
        // Amarelo espalhado do cenario (desenho) nao detecta.
        px = frame(dark);
        rect(px, 0, 565, 1023, 599, yellow);
        ok(!AdSkipDetect.detectPixels(px, 1024, 600).adBar,
                "amarelo espalhado nao detecta");
        px = frame(dark);
        rect(px, 100, 575, 220, 595, yellow);
        ok(!AdSkipDetect.detectPixels(px, 1024, 600).adBar,
                "mancha amarela curta nao detecta");
        // Pilula Pular real: branca com texto escuro dentro.
        px = frame(dark);
        rect(px, 800, 470, 980, 520, white);
        rect(px, 830, 488, 950, 502, black);
        AdSkipDetect.Detection d = AdSkipDetect.detectPixels(px, 1024, 600);
        ok(d.skipBox != null, "pilula com texto detecta");
        // Forma branca solida do desenho (sem texto) nao detecta.
        px = frame(dark);
        rect(px, 800, 470, 980, 520, white);
        ok(AdSkipDetect.detectPixels(px, 1024, 600).skipBox == null,
                "forma branca solida nao detecta");
        // Cena clara generica nao detecta nada.
        px = frame(0xFFBFE3F2);
        d = AdSkipDetect.detectPixels(px, 1024, 600);
        ok(d.skipBox == null && !d.adBar, "cena clara nao detecta");
        System.out.println("AdSkipDetectTest OK (" + checks + " checks)");
    }
}
