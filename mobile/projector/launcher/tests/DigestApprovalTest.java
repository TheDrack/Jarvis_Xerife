package com.thedrackjesus.jarvislauncher;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

public class DigestApprovalTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    public static void main(String[] args) {
        long t0 = 1_700_000_000_000L;

        // Canonical vector shared with the repository Python primitive
        // (tests/domain/test_action_controls.py).
        String digest = DigestApproval.argumentsDigest(
                "standby", args("action", "standby", "delay_s", 0));
        check("5f5b56867cb8b929fb805d4ec2faf74e1258aff3749951b1614baa6ff8331cdc"
                .equals(digest), "canonical digest matches Python vector: " + digest);

        // Key order does not change the digest; values do.
        check(DigestApproval.argumentsDigest("capture_start",
                        args("quality", 80, "fps", 10))
                .equals(DigestApproval.argumentsDigest("capture_start",
                        args("fps", 10, "quality", 80))),
                "key order irrelevant");
        check(!DigestApproval.argumentsDigest("capture_start",
                        args("quality", 80))
                .equals(DigestApproval.argumentsDigest("capture_start",
                        args("quality", 81))),
                "changed argument changes digest");
        // Nested structures and lists are part of the digest.
        check(!DigestApproval.argumentsDigest("open_app",
                        args("opts", args("a", Arrays.asList(1, 2))))
                .equals(DigestApproval.argumentsDigest("open_app",
                        args("opts", args("a", Arrays.asList(1, 3))))),
                "nested change changes digest");

        Map<String, Object> call = args("action", "standby", "delay_s", 0);
        String ok = DigestApproval.verify("standby", digest, t0, t0 + 60_000L,
                false, "standby", call, t0 + 1000L);
        check("ok".equals(ok), "exact arguments accepted, got " + ok);

        String changed = DigestApproval.verify("standby", digest, t0,
                t0 + 60_000L, false, "standby",
                args("action", "standby", "delay_s", 30), t0 + 1000L);
        check("approval_digest_mismatch".equals(changed),
                "changed argument denied, got " + changed);

        String extra = DigestApproval.verify("standby", digest, t0,
                t0 + 60_000L, false, "standby",
                args("action", "standby", "delay_s", 0, "force", true),
                t0 + 1000L);
        check("approval_digest_mismatch".equals(extra),
                "extra argument denied, got " + extra);

        String otherAction = DigestApproval.verify("standby", digest, t0,
                t0 + 60_000L, false, "wake", call, t0 + 1000L);
        check("approval_action_mismatch".equals(otherAction),
                "other action denied, got " + otherAction);

        String expired = DigestApproval.verify("standby", digest, t0,
                t0 + 60_000L, false, "standby", call, t0 + 60_000L);
        check("approval_expired".equals(expired),
                "expired denied, got " + expired);

        String consumed = DigestApproval.verify("standby", digest, t0,
                t0 + 60_000L, true, "standby", call, t0 + 1000L);
        check("approval_consumed".equals(consumed),
                "single-use: reuse denied, got " + consumed);

        String tooLong = DigestApproval.verify("standby", digest, t0,
                t0 + DigestApproval.MAX_TTL_MS + 1, false, "standby", call,
                t0 + 1000L);
        check("approval_window_too_long".equals(tooLong),
                "window over 5 min denied, got " + tooLong);

        check(DigestApproval.isSensitiveScope("capture"), "capture sensitive");
        check(DigestApproval.isSensitiveScope("power"), "power sensitive");
        check(!DigestApproval.isSensitiveScope("navigate"), "navigate not sensitive");
        check(!DigestApproval.isSensitiveScope("status"), "status not sensitive");
        check(!DigestApproval.isSensitiveScope("remote"), "remote not sensitive");

        System.out.println("DigestApprovalTest OK");
    }
}
