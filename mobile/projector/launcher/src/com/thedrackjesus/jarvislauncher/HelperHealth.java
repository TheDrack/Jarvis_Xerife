package com.thedrackjesus.jarvislauncher;

/**
 * Politica pura do helper de injecao (31/12/2026).
 *
 * O bootstrap martelou 2.884 tentativas com gate fixo de 10s e a
 * resposta do remote_key escondia a rota real (helper morto, ok da
 * reserva ADB lenta, inject_ms=-1). Aqui ficam as regras testaveis
 * sem Android: backoff entre tentativas e nome honesto da rota.
 */
final class HelperHealth {
    private HelperHealth() {}

    static final long BACKOFF_BASE_MS = 10000L;
    static final long BACKOFF_CAP_MS = 60000L;

    /** Gate antes da proxima tentativa: dobra a cada falha
     *  consecutiva, teto de 60s. Zero falhas = base. */
    static long backoffMs(int consecutiveFailures) {
        long gate = BACKOFF_BASE_MS;
        for (int i = 0; i < consecutiveFailures
                && gate < BACKOFF_CAP_MS; i++) {
            gate = Math.min(BACKOFF_CAP_MS, gate * 2L);
        }
        return gate;
    }

    /** Rota que executou de verdade, para resposta e trace. */
    static String routeName(boolean helperOk, boolean reserveOk,
                            String reserveName) {
        if (helperOk) return "helper";
        if (reserveOk) return reserveName == null || reserveName.isEmpty()
                ? "reserve" : reserveName;
        return "none";
    }

    /** inject_ms so existe quando o helper injetou e deu ACK. */
    static long honestInjectMs(boolean helperOk, long helperInjectMs) {
        return helperOk ? helperInjectMs : -1L;
    }
}
