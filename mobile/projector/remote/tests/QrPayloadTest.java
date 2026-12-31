package com.thedrackjesus.jarvisremotehid;

public class QrPayloadTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        ConnectLink.Target t = QrPayload.parse(
                "http://192.168.0.4:18765/remote/setup?t=TOKENATUAL1");
        check(t != null && "192.168.0.4".equals(t.ip)
                && t.port == 18765
                && "TOKENATUAL1".equals(t.token), "setup URL parsed");
        ConnectLink.Target d = QrPayload.parse(
                "jarvisremote://connect?ip=10.0.0.5&port=18765"
                        + "&t=TOKENATUAL1");
        check(d != null && "10.0.0.5".equals(d.ip), "deep link parsed");
        check(QrPayload.parse(null) == null, "null rejected");
        check(QrPayload.parse("") == null, "empty rejected");
        check(QrPayload.parse("https://example.com/") == null,
                "website QR rejected");
        check(QrPayload.parse("WIFI:T:WPA;S:Casa;P:senha;;") == null,
                "wifi QR rejected");
        check(QrPayload.parse(
                "http://8.8.8.8:18765/remote/setup?t=TOKENATUAL1")
                == null, "public IP rejected");
        check(QrPayload.parse(
                "http://192.168.0.4:18765/outra?t=TOKENATUAL1")
                == null, "wrong path rejected");
        check(QrPayload.parse(
                "http://192.168.0.4:18765/remote/setup?t=curto")
                == null, "short token rejected");
        check(QrPayload.parse(
                "http://192.168.0.4:80/remote/setup?t=TOKENATUAL1")
                == null, "privileged port rejected");
        check(QrPayload.parse("jarvis://pair?device=x&code=123456")
                == null, "AI pairing QR rejected");
        ConnectLink.Target c = QrPayload.parse(
                "http://192.168.0.4:18765/remote/setup?c=123456");
        check(c != null && "123456".equals(c.pairCode)
                && c.token.isEmpty(), "client setup QR parsed");
        check(QrPayload.parse(
                "http://192.168.0.4:18765/remote/setup?c=123")
                == null, "short client code rejected");
        System.out.println("QrPayloadTest OK");
    }
}
