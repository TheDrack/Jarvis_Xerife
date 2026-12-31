package com.thedrackjesus.jarvislauncher;

public final class HelperHealthTest {
    private static void check(boolean cond, String name) {
        if (!cond) throw new AssertionError(name);
    }

    public static void main(String[] args) {
        check(HelperHealth.backoffMs(0) == 10000L, "base 10s");
        check(HelperHealth.backoffMs(1) == 20000L, "dobra");
        check(HelperHealth.backoffMs(2) == 40000L, "dobra de novo");
        check(HelperHealth.backoffMs(3) == 60000L, "teto 60s");
        check(HelperHealth.backoffMs(2884) == 60000L, "teto segura");
        check("helper".equals(
                HelperHealth.routeName(true, true, "adb_reserve")),
                "helper vence");
        check("adb_reserve".equals(
                HelperHealth.routeName(false, true, "adb_reserve")),
                "reserva nomeada");
        check("none".equals(
                HelperHealth.routeName(false, false, "adb_reserve")),
                "nenhuma rota");
        check(HelperHealth.honestInjectMs(true, 7L) == 7L,
                "inject do helper");
        check(HelperHealth.honestInjectMs(false, 7L) == -1L,
                "reserva nao finge inject");
        System.out.println("HelperHealthTest OK");
    }
}
