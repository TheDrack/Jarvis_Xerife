package com.thedrackjesus.jarvisremotehid;
public class DiagTest {
    static int checks;
    static void check(boolean ok, String name) {
        checks++;
        if (!ok) throw new AssertionError(name);
    }
    public static void main(String[] args) {
        check(Diag.summarize("abrir", new SecurityException("sem permissão"))
                .contains("SecurityException"), "summarize type");
        check(Diag.summarize(null, null).contains("erro"), "summarize null");
        StringBuilder longMsg = new StringBuilder();
        for (int i = 0; i < 300; i++) longMsg.append('x');
        check(Diag.summarize("x", new RuntimeException(longMsg.toString()))
                .length() < 220, "summarize truncates");
        check("HY320mini".equals(Diag.deviceLabel("HY320mini", null)), "label name");
        check("AA:BB".equals(Diag.deviceLabel(null, "AA:BB")), "label address");
        check("aparelho pareado".equals(Diag.deviceLabel(null, null)), "label fallback");
        check("aparelho pareado".equals(Diag.deviceLabel("  ", " ")), "label blank");
        System.out.println("DiagTest OK (" + checks + " checks)");
    }
}
