package com.thedrackjesus.jarvislauncher;

public class PendingPairSessionTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        long t0 = 1_000_000L;
        PendingPairSession p = new PendingPairSession();
        check(!p.active(t0), "no session before scan");
        check(!p.claim("192.168.0.5", t0), "claim without scan denied");

        // Session is born from the QR scan (setup page open).
        p.begin("192.168.0.5", t0);
        check(p.active(t0 + 1000), "pending after scan");
        check(p.expiresAtMs() == t0 + PendingPairSession.TTL_MS,
                "10 min window");
        check(p.validFor("192.168.0.5", t0 + 1000), "same IP valid");
        check(!p.validFor("192.168.0.9", t0 + 1000),
                "other IP invalid");

        // Wrong IP denied and does not consume the session.
        check(!p.claim("192.168.0.9", t0 + 2000),
                "claim from other IP denied");
        check(p.claim("192.168.0.5", t0 + 3000),
                "claim from scanning IP ok");
        check(p.lastClaimAtMs() == t0 + 3000, "claim time recorded");
        check(!p.claim("192.168.0.5", t0 + 4000),
                "reuse denied (single use)");
        check(!p.active(t0 + 4000), "consumed session inactive");

        // Expiry.
        p.begin("192.168.0.5", t0);
        check(!p.validFor("192.168.0.5",
                t0 + PendingPairSession.TTL_MS + 1), "expired invalid");
        check(!p.claim("192.168.0.5",
                t0 + PendingPairSession.TTL_MS + 1),
                "expired claim denied");

        // A fresh scan replaces the previous session.
        p.begin("192.168.0.5", t0);
        p.begin("192.168.0.7", t0 + 1000);
        check(!p.claim("192.168.0.5", t0 + 2000),
                "old scanner replaced");
        check(p.claim("192.168.0.7", t0 + 2000),
                "new scanner claims");

        // clearIf only clears its own address.
        p.begin("192.168.0.5", t0);
        p.clearIf("192.168.0.9");
        check(p.active(t0 + 1000), "clearIf other IP keeps session");
        p.clearIf("192.168.0.5");
        check(!p.active(t0 + 1000), "clearIf own IP clears");
        System.out.println("PendingPairSessionTest OK");
    }
}
