package com.thedrackjesus.jarvisremotehid;

public class CornerIconGeometryTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static boolean near(float a, float b) {
        return Math.abs(a - b) < 0.001f;
    }

    public static void main(String[] args) {
        // Power: abertura centrada no topo (270 graus), traco
        // vertical no centro atravessando a abertura.
        float start = CornerIconGeometry.POWER_ARC_START_DEGREES;
        float sweep = CornerIconGeometry.POWER_ARC_SWEEP_DEGREES;
        float gap = 360f - sweep;
        float gapCenter = start + sweep + gap / 2f;
        check(near(gapCenter, 270f), "power gap centered at top");
        check(gap >= 50f && gap <= 90f, "power gap readable");
        check(near(CornerIconGeometry.POWER_STEM_X, 0.50f),
                "power stem centered");
        check(CornerIconGeometry.POWER_STEM_TOP
                        < CornerIconGeometry.POWER_ARC_TOP,
                "power stem starts above arc");
        check(CornerIconGeometry.POWER_STEM_BOTTOM > 0.40f
                        && CornerIconGeometry.POWER_STEM_BOTTOM < 0.55f,
                "power stem reaches into circle");
        check(near(CornerIconGeometry.POWER_ARC_LEFT
                        + CornerIconGeometry.POWER_ARC_RIGHT, 1.0f),
                "power arc horizontally centered");

        // Sleep: caminho fechado, pontas a direita, corpo a
        // esquerda, tudo dentro da caixa normalizada.
        float[][] cubics = CornerIconGeometry.SLEEP_CUBICS;
        check(cubics.length == 4, "sleep has four curves");
        float[] last = cubics[cubics.length - 1];
        check(near(last[4], CornerIconGeometry.SLEEP_START_X)
                        && near(last[5], CornerIconGeometry.SLEEP_START_Y),
                "sleep path closes at start");
        float minX = CornerIconGeometry.SLEEP_START_X;
        float maxX = minX;
        float minY = CornerIconGeometry.SLEEP_START_Y;
        float maxY = minY;
        for (float[] c : cubics) {
            check(c.length == 6, "cubic has three points");
            for (int i = 0; i < 6; i += 2) {
                check(c[i] >= 0f && c[i] <= 1f, "sleep x in box");
                check(c[i + 1] >= 0f && c[i + 1] <= 1f,
                        "sleep y in box");
                minX = Math.min(minX, c[i]);
                maxX = Math.max(maxX, c[i]);
                minY = Math.min(minY, c[i + 1]);
                maxY = Math.max(maxY, c[i + 1]);
            }
        }
        check(minX < 0.20f, "sleep body reaches left");
        check(maxX > 0.60f, "sleep tips reach right");
        check(maxY - minY > 0.75f, "sleep tall enough to read");
        System.out.println("CornerIconGeometryTest OK");
    }
}
