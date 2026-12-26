package com.thedrackjesus.jarvisremotehid;

import java.util.ArrayList;
import java.util.List;

public class DiscoveryTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        check(Discovery.isPrivateIpv4("192.168.0.4"), "192.168 private");
        check(Discovery.isPrivateIpv4("10.1.2.3"), "10 private");
        check(Discovery.isPrivateIpv4("172.16.0.9"), "172.16 private");
        check(!Discovery.isPrivateIpv4("172.32.0.9"), "172.32 public");
        check(!Discovery.isPrivateIpv4("8.8.8.8"), "public rejected");
        check(!Discovery.isPrivateIpv4("192.168.0"), "short rejected");
        check(!Discovery.isPrivateIpv4("192.168.0.999"), "range rejected");
        check(!Discovery.isPrivateIpv4("abc"), "garbage rejected");

        check("192.168.0.255".equals(
                Discovery.subnetBroadcast("192.168.0.4")), "broadcast");
        List<String> hosts = Discovery.subnetHosts("192.168.0.4");
        check(hosts.size() == 253, "253 unicast targets");
        check(!hosts.contains("192.168.0.4"), "saved IP excluded");
        check(hosts.contains("192.168.0.1"), "gateway included");

        String reply = "{\"ok\":true,\"app\":\"jarvis-launcher\","
                + "\"device_id\":\"jarvis-abc\",\"name\":\"Jarvis Projetor\","
                + "\"version\":75,\"version_name\":\"4.70\",\"port\":18765}";
        Discovery.Candidate c = Discovery.parseReply("192.168.0.9", reply);
        check(c != null && "jarvis-abc".equals(c.deviceId)
                && "192.168.0.9".equals(c.ip) && c.port == 18765,
                "reply parsed");
        check(Discovery.parseReply("192.168.0.9",
                "{\"app\":\"outro\",\"device_id\":\"x\"}") == null,
                "foreign app rejected");
        check(Discovery.parseReply("8.8.8.8", reply) == null,
                "public source rejected");
        check(Discovery.parseReply("192.168.0.9", "lixo") == null,
                "garbage reply rejected");

        List<Discovery.Candidate> list = new ArrayList<>();
        Discovery.Candidate other = Discovery.parseReply("192.168.0.10",
                reply.replace("jarvis-abc", "jarvis-xyz"));
        list.add(other);
        list.add(c);
        check(Discovery.choose(list, "jarvis-abc") == c,
                "exact device_id wins");
        check(Discovery.choose(list, "jarvis-nao-existe") == null,
                "unknown device_id adopts nothing");
        check(Discovery.choose(list, "") == null,
                "legacy with two projectors adopts nothing");
        List<Discovery.Candidate> single = new ArrayList<>();
        single.add(c);
        single.add(c);
        check(Discovery.choose(single, "") == c,
                "legacy single projector candidate");
        check(Discovery.choose(new ArrayList<Discovery.Candidate>(),
                "jarvis-abc") == null, "empty finds nothing");
        // First open without config must discover + claim pending.
        check(Discovery.shouldAutoClaimPending(null),
                "no token: auto claim");
        check(Discovery.shouldAutoClaimPending(""),
                "empty token: auto claim");
        check(Discovery.shouldAutoClaimPending("  "),
                "blank token: auto claim");
        check(!Discovery.shouldAutoClaimPending("TOKENATUAL1"),
                "configured: no auto claim");
        System.out.println("DiscoveryTest OK");
    }
}
