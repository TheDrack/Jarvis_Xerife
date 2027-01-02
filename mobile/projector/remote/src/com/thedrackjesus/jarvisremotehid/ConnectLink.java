package com.thedrackjesus.jarvisremotehid;

import java.util.HashMap;
import java.util.Map;

/**
 * Pure parsing/validation for the projector QR deep link
 * (v5.1): jarvisremote://connect?ip=<lan-ip>&port=18765&t=<token>.
 * The QR is dynamic (current IP + current permanent token,
 * generated on demand on the projector screen, owner decision
 * 22/12/2026), so one scan configures IP+token at once and
 * nobody types anything. No Android imports so JVM tests cover
 * hostile/malformed links.
 */
final class ConnectLink {
    static final String SCHEME = "jarvisremote";
    static final String HOST = "connect";

    static final class Target {
        String ip = "";
        int port = 18765;
        String token = "";
        // Modo cliente (31/12/2026): QR carrega codigo de
        // pareamento de uso unico em vez da chave-mestra; o app
        // troca o codigo por cliente escopado remote.
        String pairCode = "";
    }

    private ConnectLink() {}

    /** Returns null for anything that is not a sane connect link. */
    static Target parse(String uri) {
        if (uri == null) return null;
        String prefix = SCHEME + "://" + HOST;
        if (!uri.startsWith(prefix)) return null;
        String rest = uri.substring(prefix.length());
        if (!rest.startsWith("?")) return null;
        Map<String, String> q = parseQuery(rest.substring(1));
        Target t = new Target();
        t.ip = q.getOrDefault("ip", "").trim();
        t.token = q.getOrDefault("t", "").trim();
        t.pairCode = q.getOrDefault("c", "").trim();
        try {
            t.port = Integer.parseInt(q.getOrDefault("port", "18765"));
        } catch (NumberFormatException e) {
            return null;
        }
        if (!Discovery.isPrivateIpv4(t.ip)) return null;
        if (t.port < 1024 || t.port > 65535) return null;
        boolean tokenOk = t.token.matches("[A-Za-z0-9_-]{8,64}");
        boolean codeOk = t.pairCode.matches("[0-9]{6}");
        if (!tokenOk && !codeOk) return null;
        if (!codeOk) t.pairCode = "";
        return t;
    }

    static Map<String, String> parseQuery(String query) {
        Map<String, String> out = new HashMap<>();
        if (query == null || query.isEmpty()) return out;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            try {
                out.put(java.net.URLDecoder.decode(
                                pair.substring(0, eq), "UTF-8"),
                        java.net.URLDecoder.decode(
                                pair.substring(eq + 1), "UTF-8"));
            } catch (Exception ignored) {
            }
        }
        return out;
    }
}
