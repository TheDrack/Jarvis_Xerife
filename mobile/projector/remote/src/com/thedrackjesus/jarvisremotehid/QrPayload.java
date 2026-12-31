package com.thedrackjesus.jarvisremotehid;

import java.util.Map;

/**
 * Pure parsing of a scanned projector QR (v5.1). The dynamic QR
 * on the projector screen encodes the setup URL
 * http://<ip>:18765/remote/setup?t=<token>; the deep-link form
 * jarvisremote://connect?ip=..&port=..&t=.. is also accepted.
 * Anything else (another device's QR, a website, Wi-Fi QR...)
 * returns null so the app can say so in plain language and keep
 * the previous good configuration untouched.
 */
final class QrPayload {
    private QrPayload() {}

    static ConnectLink.Target parse(String text) {
        if (text == null) return null;
        String s = text.trim();
        if (s.startsWith(ConnectLink.SCHEME + "://")) {
            return ConnectLink.parse(s);
        }
        // http://<private-ip>:<port>/remote/setup?t=<token>
        if (!s.startsWith("http://")) return null;
        String rest = s.substring("http://".length());
        int slash = rest.indexOf('/');
        if (slash <= 0) return null;
        String authority = rest.substring(0, slash);
        String pathAndQuery = rest.substring(slash);
        int q = pathAndQuery.indexOf('?');
        if (q < 0) return null;
        if (!"/remote/setup".equals(pathAndQuery.substring(0, q))) {
            return null;
        }
        String ip = authority;
        int port = 18765;
        int colon = authority.lastIndexOf(':');
        if (colon > 0) {
            ip = authority.substring(0, colon);
            try {
                port = Integer.parseInt(authority.substring(colon + 1));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        Map<String, String> query =
                ConnectLink.parseQuery(pathAndQuery.substring(q + 1));
        String token = query.getOrDefault("t", "").trim();
        String code = query.getOrDefault("c", "").trim();
        if (!Discovery.isPrivateIpv4(ip)) return null;
        if (port < 1024 || port > 65535) return null;
        boolean tokenOk = token.matches("[A-Za-z0-9_-]{8,64}");
        boolean codeOk = code.matches("[0-9]{6}");
        if (!tokenOk && !codeOk) return null;
        ConnectLink.Target t = new ConnectLink.Target();
        t.ip = ip;
        t.port = port;
        t.token = tokenOk ? token : "";
        t.pairCode = codeOk ? code : "";
        return t;
    }
}
