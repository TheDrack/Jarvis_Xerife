package com.thedrackjesus.jarvislauncher;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Approval bound to the exact digest of (action + arguments), with
 * expiry. Pure logic, no Android: the same canonical JSON as the
 * repository primitive (app/domain/orchestration/action_controls.py,
 * DigestApproval), so a digest computed on either side matches for
 * common JSON types (string, integer, boolean, null, nested
 * object/array).
 *
 * A paired AI client holding a sensitive scope (capture/power) may
 * only run the exact call the owner approved: change any argument and
 * the digest changes, so the approval no longer applies and a new one
 * is required. Approvals are single-use and short-lived; only the
 * digest is stored, never the arguments.
 */
final class DigestApproval {
    /** Sensitive scopes that require a per-call digest approval. */
    static boolean isSensitiveScope(String scope) {
        return "capture".equals(scope) || "power".equals(scope);
    }

    /** Projector approvals are per-call and short: at most 5 minutes. */
    static final long MAX_TTL_MS = 5L * 60L * 1000L;

    private DigestApproval() {}

    static String argumentsDigest(String action, Map<String, Object> arguments) {
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("action", action);
        payload.put("arguments", arguments == null
                ? new LinkedHashMap<String, Object>() : arguments);
        return sha256Hex(canonicalJson(payload));
    }

    /** Canonical JSON: sorted keys, no spaces, raw non-ASCII. */
    static String canonicalJson(Object value) {
        StringBuilder out = new StringBuilder();
        writeCanonical(value, out);
        return out.toString();
    }

    private static void writeCanonical(Object value, StringBuilder out) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof Boolean) {
            out.append(((Boolean) value).booleanValue() ? "true" : "false");
        } else if (value instanceof Number) {
            out.append(canonicalNumber((Number) value));
        } else if (value instanceof String) {
            writeString((String) value, out);
        } else if (value instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) value;
            List<String> keys = new ArrayList<String>();
            for (Object k : map.keySet()) keys.add(String.valueOf(k));
            Collections.sort(keys);
            out.append('{');
            boolean first = true;
            for (String k : keys) {
                if (!first) out.append(',');
                first = false;
                writeString(k, out);
                out.append(':');
                writeCanonical(map.get(k), out);
            }
            out.append('}');
        } else if (value instanceof List) {
            out.append('[');
            boolean first = true;
            for (Object item : (List<?>) value) {
                if (!first) out.append(',');
                first = false;
                writeCanonical(item, out);
            }
            out.append(']');
        } else {
            // Unknown type: treat as its string form rather than
            // silently dropping it (dropping would let two different
            // calls share a digest).
            writeString(String.valueOf(value), out);
        }
    }

    private static String canonicalNumber(Number n) {
        if (n instanceof Double || n instanceof Float) {
            double d = n.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new IllegalArgumentException("non-finite number");
            }
            if (d == Math.floor(d) && Math.abs(d) < 1.0e15) {
                return Long.toString((long) d);
            }
            return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
        }
        return Long.toString(n.longValue());
    }

    private static void writeString(String s, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (ch < 0x20) {
                        out.append(String.format("\\u%04x", (int) ch));
                    } else {
                        out.append(ch);
                    }
            }
        }
        out.append('"');
    }

    static String sha256Hex(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (byte x : d) b.append(String.format("%02x", x & 255));
            return b.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** Constant-time equality for digests (no early exit per char). */
    static boolean digestEquals(String a, String b) {
        if (a == null || b == null) return false;
        byte[] x = a.getBytes(StandardCharsets.UTF_8);
        byte[] y = b.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(x, y);
    }

    /**
     * Verify one stored approval against the call about to run.
     * Returns "ok" or a stable denial reason. Consumption is the
     * caller's job and must happen only on "ok", atomically with
     * this check (AgentAccess holds its lock across both).
     */
    static String verify(String approvedAction, String approvedDigest,
            long approvedAtMs, long expiresAtMs, boolean consumed,
            String action, Map<String, Object> arguments, long nowMs) {
        if (approvedAction == null || approvedDigest == null) {
            return "approval_missing";
        }
        if (consumed) return "approval_consumed";
        if (!approvedAction.equals(action)) return "approval_action_mismatch";
        if (expiresAtMs - approvedAtMs > MAX_TTL_MS) {
            return "approval_window_too_long";
        }
        if (approvedAtMs > nowMs + 60_000L) return "approval_not_yet_valid";
        if (expiresAtMs <= nowMs) return "approval_expired";
        String expected = argumentsDigest(action, arguments);
        if (!digestEquals(approvedDigest, expected)) {
            return "approval_digest_mismatch";
        }
        return "ok";
    }
}
