package com.thedrackjesus.jarvisremotehid;

/** Pure-JVM diagnostic formatting, unit tested in companion/tests. */
final class Diag {
    private Diag() {}

    static String summarize(String stage, Throwable t) {
        String name = t == null ? "erro desconhecido"
                : t.getClass().getSimpleName();
        String msg = t == null ? null : t.getMessage();
        StringBuilder sb = new StringBuilder();
        sb.append(stage == null || stage.length() == 0 ? "erro" : stage);
        sb.append(": ").append(name);
        if (msg != null && msg.trim().length() > 0) {
            String clean = msg.trim().replace('\n', ' ').replace('\r', ' ');
            if (clean.length() > 160) clean = clean.substring(0, 160) + "…";
            sb.append(" — ").append(clean);
        }
        return sb.toString();
    }

    /** Label that never needs a Bluetooth permission to render. */
    static String deviceLabel(String name, String address) {
        if (name != null && name.trim().length() > 0) return name.trim();
        if (address != null && address.trim().length() > 0) {
            return address.trim();
        }
        return "aparelho pareado";
    }
}
