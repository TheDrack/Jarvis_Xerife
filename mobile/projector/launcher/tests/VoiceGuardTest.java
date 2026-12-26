package com.thedrackjesus.jarvislauncher;

/** JVM puro: validacao/limites/rate limit das acoes de voz. */
public final class VoiceGuardTest {
    private static int checks;
    private static void ok(boolean cond, String name) {
        checks++;
        if (!cond) throw new AssertionError(name);
    }
    private static void eq(Object want, Object got, String name) {
        checks++;
        if (want == null ? got != null : !want.equals(got)) {
            throw new AssertionError(
                    name + " want=" + want + " got=" + got);
        }
    }

    public static void main(String[] args) {
        // Texto normal com acento passa intacto.
        VoiceGuard.TextResult r = VoiceGuard.validate(
                "Olá, Comandante. São três horas.",
                VoiceGuard.MAX_SPEAK_CHARS);
        ok(r.ok, "texto normal ok");
        eq("Olá, Comandante. São três horas.", r.clean, "acento mantido");

        // Sanitizacao: controles somem, espacos colapsam, pontas aparam.
        r = VoiceGuard.validate("  oi\u0007\n\t mundo \u202e fim  ",
                VoiceGuard.MAX_SPEAK_CHARS);
        ok(r.ok, "sanitizado ok");
        eq("oi mundo fim", r.clean, "controles fora, espaco colapsado");

        // Vazio/nulo/so-controle rejeita.
        eq("text_empty", VoiceGuard.validate(null, 500).error, "null");
        eq("text_empty", VoiceGuard.validate("", 500).error, "vazio");
        eq("text_empty", VoiceGuard.validate("   \n\t ", 500).error,
                "so espaco");
        eq("text_empty", VoiceGuard.validate("\u0001\u0002", 500).error,
                "so controle");

        // Limite: no teto passa, um acima rejeita (sem truncar).
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < VoiceGuard.MAX_SPEAK_CHARS; i++) b.append('a');
        ok(VoiceGuard.validate(b.toString(),
                VoiceGuard.MAX_SPEAK_CHARS).ok, "no teto passa");
        VoiceGuard.TextResult over = VoiceGuard.validate(
                b.toString() + "a", VoiceGuard.MAX_SPEAK_CHARS);
        ok(!over.ok, "acima do teto rejeita");
        eq("text_too_long", over.error, "erro text_too_long");
        eq("", over.clean, "rejeitado nao devolve truncado");
        // Comando tem teto menor que fala.
        ok(VoiceGuard.MAX_COMMAND_CHARS < VoiceGuard.MAX_SPEAK_CHARS,
                "teto comando menor");

        // Fonte: rotulo seguro ou padrao, nunca crua.
        eq("remote", VoiceGuard.sanitizeSource("remote", "x"), "fonte ok");
        eq("paired_ai", VoiceGuard.sanitizeSource("Paired_AI", "x"),
                "fonte caixa baixa");
        eq("padrao", VoiceGuard.sanitizeSource("a b; rm -rf", "padrao"),
                "fonte suja vira padrao");
        eq("padrao", VoiceGuard.sanitizeSource(null, "padrao"),
                "fonte null vira padrao");
        eq("padrao", VoiceGuard.sanitizeSource("", "padrao"),
                "fonte vazia vira padrao");

        // Rate limit: janela deslizante com relogio injetado.
        VoiceGuard.RateLimiter limiter =
                new VoiceGuard.RateLimiter(3, 60000L);
        ok(limiter.tryAcquire(0L), "1o dentro");
        ok(limiter.tryAcquire(1000L), "2o dentro");
        ok(limiter.tryAcquire(2000L), "3o dentro");
        ok(!limiter.tryAcquire(3000L), "4o barrado");
        ok(!limiter.tryAcquire(59999L), "ainda barrado na janela");
        ok(limiter.tryAcquire(60000L), "janela deslizou, libera");
        eq(3, limiter.used(60000L), "used apos deslizar");
        eq(0, limiter.used(200000L), "used zera apos janela toda");

        System.out.println("VoiceGuardTest OK (" + checks + " checks)");
    }
}
