package com.thedrackjesus.jarvislauncher;

import java.util.HashSet;
import java.util.Set;

/** JVM puro: politica de acessibilidade espelhada do Mobile. */
public final class AccessibilityGuardTest {
    private static int checks;

    private static void ok(boolean cond, String name) {
        checks++;
        if (!cond) throw new AssertionError(name);
    }

    private static void eq(int want, int got, String name) {
        checks++;
        if (want != got) {
            throw new AssertionError(name + " want=" + want + " got=" + got);
        }
    }

    public static void main(String[] args) {
        String own = "com.thedrackjesus.jarvislauncher";
        Set<String> blocked = AccessibilityGuard.parsePackageList(
                "com.exemplo.banco, lixo-sem-ponto");
        Set<String> kill = AccessibilityGuard.parsePackageList(
                "com.exemplo.pagamento");
        ok(blocked.size() == 1, "lista tipada");
        eq(AccessibilityGuard.BLOCKED_BY_OWNER,
                AccessibilityGuard.decide("com.exemplo.banco", own,
                        blocked, kill, false, false),
                "proibido nunca lido");
        eq(AccessibilityGuard.BLOCKED_BY_OWNER,
                AccessibilityGuard.decide(own, own, blocked, kill, false, false),
                "proprio app bloqueado");
        eq(AccessibilityGuard.BLOCKED_SENSITIVE,
                AccessibilityGuard.decide("com.exemplo.wallet", own,
                        blocked, kill, false, false),
                "sensivel por heuristica");
        eq(AccessibilityGuard.BLOCKED_SENSITIVE,
                AccessibilityGuard.decide(null, own, blocked, kill, false, false),
                "sem janela nao le");
        eq(AccessibilityGuard.KILL_SWITCH,
                AccessibilityGuard.decide("com.exemplo.pagamento", own,
                        blocked, kill, false, false),
                "kill-switch");
        eq(AccessibilityGuard.PAUSED,
                AccessibilityGuard.decide("com.google.android.youtube.tv", own,
                        blocked, kill, true, false),
                "pausado");
        eq(AccessibilityGuard.ALLOW,
                AccessibilityGuard.decide("com.exemplo.banco", own,
                        blocked, kill, true, true),
                "fuga sempre pode");
        ok(AccessibilityGuard.isSensitiveLabel("Enviar"), "enviar sensivel");
        ok(AccessibilityGuard.isSensitiveLabel("Confirmar compra"),
                "confirmar compra sensivel");
        ok(AccessibilityGuard.isSensitiveLabel("Pagar agora"),
                "pagar sensivel");
        ok(!AccessibilityGuard.isSensitiveLabel("Reproduzir"),
                "reproduzir livre");
        String line = AccessibilityGuard.traceLine(
                123L, "a11y_action", "confirmation_required", 7L);
        ok("123|a11y_action|confirmation_required|7".equals(line),
                "trace sem conteudo");
        ok(AccessibilityGuard.traceLine(1L, "x y;segredo", "ok", -5L)
                        .equals("1|xysegredo|ok|0"),
                "trace sanitizado");
        System.out.println("AccessibilityGuardTest ok " + checks + " checks");
    }
}
