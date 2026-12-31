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

    /**
     * Modo cliente (31/12/2026): o QR nunca carrega a
     * chave-mestra. Carrega o codigo de pareamento de 6 digitos
     * de uso unico (5 min), que o app troca por cliente
     * escopado remote via /pair/claim. Foto do QR depois do uso
     * ou do vencimento nao vale nada.
     */
    static String buildClient(String ip, int port, String pairCode) {
        return "http://" + ip + ":" + port + "/remote/setup?c="
                + encode(pairCode == null ? "" : pairCode);
    }

    static String deepLinkClient(String ip, int port, String pairCode) {
        return "jarvisremote://connect?ip=" + ip + "&port=" + port
                + "&c=" + encode(pairCode == null ? "" : pairCode);
    }

    /**
     * Jarvis Mobile (app oficial): mesmo conteudo do deep link do
     * Remote, esquema proprio. A pagina de setup oferece os dois;
     * o Mobile tambem registra jarvisremote, entao o redirect
     * automatico ja pode cair nele pelo seletor do Android.
     */
    static String deepLinkMobile(String ip, int port, String token) {
        return "jarvismobile://connect?ip=" + ip + "&port=" + port
                + "&t=" + encode(token == null ? "" : token);
    }

    static String deepLinkMobileClient(
            String ip, int port, String pairCode) {
        return "jarvismobile://connect?ip=" + ip + "&port=" + port
                + "&c=" + encode(pairCode == null ? "" : pairCode);
    }

    private static String encode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return s;
        }
    }
}
