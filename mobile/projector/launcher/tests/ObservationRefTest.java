package com.thedrackjesus.jarvislauncher;

/** JVM puro: ObservationRef anti-TOCTOU (id + hash). */
public final class ObservationRefTest {
    private static int checks;
    private static void ok(boolean cond, String name) {
        checks++;
        if (!cond) throw new AssertionError(name);
    }

    public static void main(String[] args) {
        ObservationRef planned = ObservationRef.of(
                "youtube-auto-press-ok", "frame-a", "key_ok");
        ObservationRef same = ObservationRef.of(
                "youtube-auto-press-ok", "frame-a", "key_ok");
        ObservationRef changed = ObservationRef.of(
                "youtube-auto-press-ok", "frame-b", "key_ok");
        ObservationRef otherId = ObservationRef.of(
                "outro-passo", "frame-a", "key_ok");
        ObservationRef otherKind = ObservationRef.of(
                "youtube-auto-press-ok", "frame-a", "tap");

        ok(ObservationRef.stillValid(planned, same),
                "mesma observacao continua valida");
        ok(!ObservationRef.stillValid(planned, changed),
                "frame mudou: reobservar, nao agir");
        ok(!ObservationRef.stillValid(planned, otherId),
                "id diferente nao valida");
        ok(!ObservationRef.stillValid(planned, otherKind),
                "acao diferente nao valida");
        ok(!ObservationRef.stillValid(planned, null),
                "sem captura nao valida (degradar com registro)");
        ok(!ObservationRef.stillValid(null, same),
                "sem plano nao valida");
        ok(planned.contentHash.length() == 64, "hash sha256 hex");
        ok(planned.shortHash().length() == 12, "prefixo de log");
        ok(ObservationRef.sha256Hex(new byte[0]).length() == 64,
                "fingerprint de frame vazio nao quebra");
        System.out.println("ObservationRefTest OK (" + checks + " checks)");
    }
}
