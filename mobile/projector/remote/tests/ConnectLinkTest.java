package com.thedrackjesus.jarvisremotehid;

public class ConnectLinkTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        ConnectLink.Target t = ConnectLink.parse(
                "jarvisremote://connect?ip=192.168.0.4&port=18765"
                        + "&t=TOKENATUAL1");
        check(t != null, "valid link parses");
        check("192.168.0.4".equals(t.ip) && t.port == 18765
                && "TOKENATUAL1".equals(t.token), "fields parsed");

        check(ConnectLink.parse(null) == null, "null rejected");
        check(ConnectLink.parse("") == null, "empty rejected");
        check(ConnectLink.parse("https://example.com/?t=TOKENATUAL1")
                == null, "foreign scheme rejected");
        check(ConnectLink.parse("jarvisremote://connect?ip=8.8.8.8"
                + "&t=TOKENATUAL1") == null, "public IP rejected");
        check(ConnectLink.parse("jarvisremote://connect?ip=192.168.0.4"
                + "&t=curto") == null, "short token rejected");
        check(ConnectLink.parse("jarvisremote://connect?ip=192.168.0.4"
                + "&t=TOKEN COM ESPACO") == null,
                "token with spaces rejected");
        check(ConnectLink.parse("jarvisremote://connect?ip=192.168.0.4")
                == null, "missing token rejected");
        check(ConnectLink.parse("jarvisremote://connect?ip=192.168.0.4"
                + "&port=80&t=TOKENATUAL1") == null,
                "privileged port rejected");
        check(ConnectLink.parse("jarvisremote://connect?ip=999.1.1.1"
                + "&t=TOKENATUAL1") == null, "bad IP rejected");
        check(ConnectLink.parse("jarvisremote://outro?ip=192.168.0.4"
                + "&t=TOKENATUAL1") == null, "wrong host rejected");
        // Default port when omitted.
        ConnectLink.Target d = ConnectLink.parse(
                "jarvisremote://connect?ip=10.0.0.5&t=TOKENATUAL1");
        check(d != null && d.port == 18765, "default port");
        System.out.println("ConnectLinkTest OK");
    }
}
