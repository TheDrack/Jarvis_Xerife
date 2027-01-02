package com.thedrackjesus.jarvislauncher;

public class ConnectQrPayloadTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        String a = ConnectQrPayload.build("192.168.0.4", 18765,
                "TOKENATUAL1");
        check(a.equals("http://192.168.0.4:18765/remote/setup"
                + "?t=TOKENATUAL1"), "payload carries IP+token: " + a);
        // Dynamic: IP change and token rotation change the QR.
        String b = ConnectQrPayload.build("192.168.0.9", 18765,
                "TOKENATUAL1");
        check(!a.equals(b) && b.contains("192.168.0.9"),
                "IP change changes QR");
        String c = ConnectQrPayload.build("192.168.0.4", 18765,
                "TOKENNOVO22");
        check(!a.equals(c) && c.contains("TOKENNOVO22"),
                "token rotation changes QR");
        String d = ConnectQrPayload.deepLink("192.168.0.4", 18765,
                "TOKENATUAL1");
        check(d.equals("jarvisremote://connect?ip=192.168.0.4"
                + "&port=18765&t=TOKENATUAL1"), "deep link: " + d);
        // Modo cliente: QR so com codigo de uso unico, sem token.
        String e = ConnectQrPayload.buildClient("192.168.0.4",
                18765, "123456");
        check(e.equals("http://192.168.0.4:18765/remote/setup"
                + "?c=123456"), "client payload carries code: " + e);
        check(!e.contains("t="), "client payload sem chave-mestra");
        String f = ConnectQrPayload.deepLinkClient("192.168.0.4",
                18765, "123456");
        check(f.equals("jarvisremote://connect?ip=192.168.0.4"
                + "&port=18765&c=123456"), "client deep link: " + f);
        System.out.println("ConnectQrPayloadTest OK");
    }
}
