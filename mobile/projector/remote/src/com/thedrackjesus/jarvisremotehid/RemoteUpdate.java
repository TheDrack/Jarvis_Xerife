package com.thedrackjesus.jarvisremotehid;

/**
 * Pure decision logic for Remote self-update (v4.7). The projector
 * launcher serves the newest Remote APK on the authenticated LAN
 * channel; this class only decides whether what it offers is a
 * valid, newer build worth downloading. No Android imports so the
 * JVM tests cover it.
 */
final class RemoteUpdate {
    static final class Offer {
        int versionCode;
        String versionName = "";
        String sha256 = "";
        long bytes;
    }

    private RemoteUpdate() {}

    static boolean isSha256(String s) {
        if (s == null || s.length() != 64) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (!ok) return false;
        }
        return true;
    }

    /** A sane APK offer: positive version, plausible size, real hash. */
    static boolean isValidOffer(Offer o) {
        return o != null
                && o.versionCode > 0
                && o.bytes > 10000
                && o.bytes < 50L * 1024 * 1024
                && isSha256(o.sha256);
    }

    static boolean isNewer(Offer o, int currentVersionCode) {
        return isValidOffer(o) && o.versionCode > currentVersionCode;
    }

    static String fileName(Offer o) {
        String name = o == null ? "" : o.versionName.trim();
        if (name.isEmpty()) name = String.valueOf(
                o == null ? 0 : o.versionCode);
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        return "jarvis-remote-v" + name + ".apk";
    }

    static String label(Offer o, int currentVersionCode) {
        if (!isValidOffer(o)) return "Atualização indisponível";
        if (o.versionCode > currentVersionCode) {
            return "⬆ Atualizar Remote para v" + o.versionName;
        }
        return "Remote v" + o.versionName + " já é o mais novo";
    }
}
