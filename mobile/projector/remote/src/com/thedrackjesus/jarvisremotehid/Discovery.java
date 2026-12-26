package com.thedrackjesus.jarvisremotehid;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure logic for finding the projector again when its DHCP IP
 * changes (v5.1). The phone remembers the projector's device_id
 * from pairing; discovery replies (UDP, identity only, no token)
 * are matched against it, so the user never retypes an IP.
 * No Android imports so JVM tests cover parsing and matching.
 */
final class Discovery {
    static final class Candidate {
        String ip = "";
        String deviceId = "";
        String name = "";
        int port = 18765;
        String versionName = "";
    }

    private Discovery() {}

    static boolean isPrivateIpv4(String ip) {
        int[] o = parseIpv4(ip);
        if (o == null) return false;
        if (o[0] == 10) return true;
        if (o[0] == 172 && o[1] >= 16 && o[1] <= 31) return true;
        if (o[0] == 192 && o[1] == 168) return true;
        return o[0] == 127;
    }

    static int[] parseIpv4(String ip) {
        if (ip == null) return null;
        String[] parts = ip.trim().split("\\.");
        if (parts.length != 4) return null;
        int[] out = new int[4];
        for (int i = 0; i < 4; i++) {
            if (parts[i].isEmpty() || parts[i].length() > 3) return null;
            for (int j = 0; j < parts[i].length(); j++) {
                if (!Character.isDigit(parts[i].charAt(j))) return null;
            }
            out[i] = Integer.parseInt(parts[i]);
            if (out[i] > 255) return null;
        }
        return out;
    }

    /** /24 broadcast for the saved IP, or null when unparseable. */
    static String subnetBroadcast(String ip) {
        int[] o = parseIpv4(ip);
        if (o == null) return null;
        return o[0] + "." + o[1] + "." + o[2] + ".255";
    }

    /**
     * Unicast probe targets in the saved /24 (broadcast is blocked
     * on some routers). Excludes network/broadcast and the saved
     * address itself, which was already tried.
     */
    static List<String> subnetHosts(String ip) {
        List<String> out = new ArrayList<>();
        int[] o = parseIpv4(ip);
        if (o == null) return out;
        String base = o[0] + "." + o[1] + "." + o[2] + ".";
        for (int i = 1; i <= 254; i++) {
            if (i == o[3]) continue;
            out.add(base + i);
        }
        return out;
    }

    private static final Pattern DEVICE_ID =
            Pattern.compile("\"device_id\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern APP =
            Pattern.compile("\"app\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern NAME =
            Pattern.compile("\"name\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern PORT =
            Pattern.compile("\"port\"\\s*:\\s*(\\d+)");
    private static final Pattern VERSION_NAME =
            Pattern.compile("\"version_name\"\\s*:\\s*\"([^\"]*)\"");

    /** Parses a discovery reply; null unless it is a Jarvis. */
    static Candidate parseReply(String fromIp, String json) {
        if (json == null || !isPrivateIpv4(fromIp)) return null;
        Matcher app = APP.matcher(json);
        if (!app.find() || !"jarvis-launcher".equals(app.group(1))) {
            return null;
        }
        Matcher id = DEVICE_ID.matcher(json);
        if (!id.find() || id.group(1).isEmpty()) return null;
        Candidate c = new Candidate();
        c.ip = fromIp;
        c.deviceId = id.group(1);
        Matcher name = NAME.matcher(json);
        if (name.find()) c.name = name.group(1);
        Matcher port = PORT.matcher(json);
        if (port.find()) {
            try {
                int p = Integer.parseInt(port.group(1));
                if (p >= 1024 && p <= 65535) c.port = p;
            } catch (NumberFormatException ignored) {
            }
        }
        Matcher ver = VERSION_NAME.matcher(json);
        if (ver.find()) c.versionName = ver.group(1);
        return c;
    }

    /**
     * First open without saved configuration: the app must look
     * for the projector and claim the pending pairing left by
     * the single QR scan, instead of asking for IP/token.
     */
    static boolean shouldAutoClaimPending(String savedToken) {
        return savedToken == null || savedToken.trim().isEmpty();
    }

    /**
     * Picks the candidate that is the same physical projector.
     * With a known device_id only an exact match counts. Without
     * one (legacy install), a single candidate may be adopted
     * only after the caller validates the saved token against it.
     */
    static Candidate choose(List<Candidate> candidates,
                            String knownDeviceId) {
        if (candidates == null || candidates.isEmpty()) return null;
        if (knownDeviceId != null && !knownDeviceId.trim().isEmpty()) {
            for (Candidate c : candidates) {
                if (knownDeviceId.trim().equals(c.deviceId)) return c;
            }
            return null;
        }
        // Dedupe by device_id before deciding "only one".
        Candidate only = null;
        for (Candidate c : candidates) {
            if (only == null) {
                only = c;
            } else if (!only.deviceId.equals(c.deviceId)) {
                return null;
            }
        }
        return only;
    }
}
