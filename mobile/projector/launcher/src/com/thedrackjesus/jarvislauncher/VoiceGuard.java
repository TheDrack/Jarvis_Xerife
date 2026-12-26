package com.thedrackjesus.jarvislauncher;

/**
 * Validacao pura das acoes de voz (sem Android, testavel em JVM):
 * limite e sanitizacao do texto falado/comando, fonte declarada e
 * rate limit simples por janela deslizante.
 *
 * Texto acima do limite e REJEITADO, nunca truncado em silencio:
 * quem pediu para falar precisa saber que nao falou tudo.
 */
final class VoiceGuard {
    private VoiceGuard() {}

    /** Teto de uma fala (utterance). ~500 chars ja e ~40s falando. */
    static final int MAX_SPEAK_CHARS = 500;
    /** Teto de um comando de voz transcrito. */
    static final int MAX_COMMAND_CHARS = 200;
    /** Fila de falas pendentes + a atual. */
    static final int MAX_SPEAK_QUEUE = 4;
    /** Rate limits globais (LAN domestica, um projetor). */
    static final int SPEAK_PER_MIN = 12;
    static final int COMMAND_PER_MIN = 30;
    static final long RATE_WINDOW_MS = 60000L;

    static final class TextResult {
        final boolean ok;
        final String clean;   // texto sanitizado ("" se invalido)
        final String error;   // null se ok

        TextResult(boolean ok, String clean, String error) {
            this.ok = ok;
            this.clean = clean;
            this.error = error;
        }
    }

    /**
     * Sanitiza: remove controles (incl. bidi/zero-width que o TTS
     * leria como lixo), colapsa espacos, apara as pontas. Mantem
     * acentos e pontuacao do pt-BR. Rejeita vazio e acima do teto
     * (o teto vale para o texto ja sanitizado).
     */
    static TextResult validate(String raw, int maxChars) {
        if (raw == null) return new TextResult(false, "", "text_empty");
        StringBuilder b = new StringBuilder(raw.length());
        boolean lastSpace = true; // tambem apara o inicio
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (isStripped(c)) continue;
            if (Character.isWhitespace(c)) {
                if (!lastSpace) b.append(' ');
                lastSpace = true;
            } else {
                b.append(c);
                lastSpace = false;
            }
        }
        String clean = b.toString().trim();
        if (clean.isEmpty()) return new TextResult(false, "", "text_empty");
        if (clean.length() > maxChars) {
            return new TextResult(false, "", "text_too_long");
        }
        return new TextResult(true, clean, null);
    }

    private static boolean isStripped(char c) {
        if (c < 0x20 || c == 0x7f) return true;          // controles C0/DEL
        if (c >= 0x80 && c <= 0x9f) return true;          // controles C1
        if (c == 0x200b || c == 0x200c || c == 0x200d) return true; // zero-width
        if (c == 0xfeff) return true;                     // BOM
        if (c >= 0x202a && c <= 0x202e) return true;      // bidi embedding
        if (c >= 0x2066 && c <= 0x2069) return true;      // bidi isolate
        return false;
    }

    /**
     * Fonte declarada da chamada (remote, paired_ai, owner, desktop).
     * So rotulo de auditoria: [a-z0-9_]{1,32}; qualquer outra coisa
     * vira o padrao, nunca entra crua no log.
     */
    static String sanitizeSource(String raw, String fallback) {
        if (raw == null) return fallback;
        String s = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (s.isEmpty() || s.length() > 32) return fallback;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-';
            if (!ok) return fallback;
        }
        return s;
    }

    /** Janela deslizante simples; o relogio entra por parametro. */
    static final class RateLimiter {
        private final int limit;
        private final long windowMs;
        private final java.util.ArrayDeque<Long> hits =
                new java.util.ArrayDeque<Long>();

        RateLimiter(int limit, long windowMs) {
            this.limit = limit;
            this.windowMs = windowMs;
        }

        /** true e registra se ainda cabe; false sem registrar. */
        synchronized boolean tryAcquire(long nowMs) {
            while (!hits.isEmpty() && nowMs - hits.peekFirst() >= windowMs) {
                hits.pollFirst();
            }
            if (hits.size() >= limit) return false;
            hits.addLast(nowMs);
            return true;
        }

        synchronized int used(long nowMs) {
            while (!hits.isEmpty() && nowMs - hits.peekFirst() >= windowMs) {
                hits.pollFirst();
            }
            return hits.size();
        }
    }
}
