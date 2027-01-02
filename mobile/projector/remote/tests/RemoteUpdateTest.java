package com.thedrackjesus.jarvisremotehid;

public class RemoteUpdateTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static RemoteUpdate.Offer offer(int code, String name,
            String sha, long bytes) {
        RemoteUpdate.Offer o = new RemoteUpdate.Offer();
        o.versionCode = code;
        o.versionName = name;
        o.sha256 = sha;
        o.bytes = bytes;
        return o;
    }

    public static void main(String[] args) {
        String sha = "0123456789abcdef0123456789abcdef"
                + "0123456789abcdef0123456789abcdef";
        RemoteUpdate.Offer newer = offer(48, "4.8", sha, 80000);
        check(RemoteUpdate.isValidOffer(newer), "valid offer");
        check(RemoteUpdate.isNewer(newer, 47), "newer than 47");
        check(!RemoteUpdate.isNewer(newer, 48), "same is not newer");
        check(!RemoteUpdate.isNewer(newer, 49), "older is not newer");
        check(!RemoteUpdate.isValidOffer(offer(48, "4.8", "xyz", 80000)),
                "bad sha refused");
        check(!RemoteUpdate.isValidOffer(offer(48, "4.8", sha, 10)),
                "tiny apk refused");
        check(!RemoteUpdate.isValidOffer(offer(0, "4.8", sha, 80000)),
                "zero version refused");
        check(!RemoteUpdate.isValidOffer(null), "null refused");
        check("jarvis-remote-v4.8.apk".equals(
                RemoteUpdate.fileName(newer)), "file name");
        check(RemoteUpdate.label(newer, 47).contains("4.8"),
                "label names version");
        System.out.println("RemoteUpdateTest OK");
    }
}
