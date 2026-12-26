package com.thedrackjesus.jarvislauncher;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;

/**
 * Dynamic QR payload for "Conectar celular" (v4.70, owner
 * decision 22/12/2026): generated when the screen opens, with
 * the projector's CURRENT LAN IP and CURRENT permanent token,
 * so an IP change or token rotation is reflected in the next
 * QR. Never printed/fixed, never logged. Pure logic for tests.
 */
final class ConnectQrPayload {
    private ConnectQrPayload() {}

    static String build(String ip, int port, String token) {
        return "http://" + ip + ":" + port + "/remote/setup?t="
                + encode(token == null ? "" : token);
    }

    static String deepLink(String ip, int port, String token) {
        return "jarvisremote://connect?ip=" + ip + "&port=" + port
                + "&t=" + encode(token == null ? "" : token);
    }

    private static String encode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return s;
        }
    }
}
