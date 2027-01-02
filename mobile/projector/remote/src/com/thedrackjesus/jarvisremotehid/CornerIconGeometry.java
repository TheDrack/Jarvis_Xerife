package com.thedrackjesus.jarvisremotehid;

/**
 * Geometria pura dos simbolos universais dos cantos superiores
 * do D-pad. Coordenadas normalizadas em [0,1], sem fonte,
 * emoji ou glifo: o desenho e feito em canvas a partir daqui.
 */
final class CornerIconGeometry {
    private CornerIconGeometry() {}

    // Power: arco aberto no topo + traco vertical central.
    // Angulos Android: 0 = leste, sentido horario. O arco vai
    // de -55 a 235 graus; a abertura de 70 graus fica centrada
    // no topo (-90/270), onde entra o traco.
    static final float POWER_ARC_LEFT = 0.18f;
    static final float POWER_ARC_TOP = 0.20f;
    static final float POWER_ARC_RIGHT = 0.82f;
    static final float POWER_ARC_BOTTOM = 0.84f;
    static final float POWER_ARC_START_DEGREES = -55f;
    static final float POWER_ARC_SWEEP_DEGREES = 290f;
    static final float POWER_STEM_X = 0.50f;
    static final float POWER_STEM_TOP = 0.10f;
    static final float POWER_STEM_BOTTOM = 0.47f;
    static final float POWER_STROKE = 0.095f;

    // Sleep: lua crescente como caminho fechado. Comeca na
    // ponta superior, contorna o lado externo esquerdo/inferior
    // ate a ponta inferior e volta pela curva interna.
    // Cada linha: x1,y1,x2,y2,x3,y3 de um cubicTo.
    static final float SLEEP_START_X = 0.68f;
    static final float SLEEP_START_Y = 0.10f;
    static final float[][] SLEEP_CUBICS = {
            {0.34f, 0.13f, 0.13f, 0.34f, 0.13f, 0.56f},
            {0.13f, 0.80f, 0.33f, 0.94f, 0.62f, 0.92f},
            {0.43f, 0.80f, 0.34f, 0.65f, 0.36f, 0.47f},
            {0.38f, 0.29f, 0.50f, 0.16f,
                    SLEEP_START_X, SLEEP_START_Y},
    };
}
