package com.thedrack.jarvismobile.remote;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * v5.5 local voice history (pure JVM): every voice exchange as a
 * readable conversation record -- what the user said, what
 * Jarvis understood, what Jarvis answered -- kept only on the
 * phone, text only, never audio, never cloud, never projector.
 *
 * Retention: 7 days or 500 records, whichever comes first,
 * pruned on load/save. Storage (private app file) and the
 * on/off switch live in RemotePageActivity; this class owns the
 * record shape, encoding, pruning and rendering so all of it
 * is unit-testable.
 */
final class VoiceHistory {
    private VoiceHistory() {}

    static final long MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L;
    static final int MAX_RECORDS = 500;
    static final String RETENTION_LABEL =
            "Histórico local neste celular: apaga sozinho após "
            + "7 dias ou 500 conversas. Só texto, sem áudio, "
            + "nunca sai do aparelho.";

    static final class Record {
        long ts;
        List<String> alternatives = new ArrayList<>();
        String chosen = "";
        String normalized = "";
        /** "comando: ..." / "fallback de agente" / motivo. */
        String understood = "";
        String action = "";
        String reply = "";
        /** celular | projetor | "" */
        String route = "";
        long sttMs = -1;
        long parserMs = -1;
        long brainMs = -1;
        long speechMs = -1;
    }

    // -------------------------------------------------- prune

    /** Drop expired, then oldest beyond the cap. In place. */
    static void prune(List<Record> records, long nowMs) {
        if (records == null) return;
        long cutoff = nowMs - MAX_AGE_MS;
        for (int i = records.size() - 1; i >= 0; i--) {
            if (records.get(i).ts < cutoff) records.remove(i);
        }
        while (records.size() > MAX_RECORDS) {
            records.remove(0); // oldest first in storage order
        }
    }

    /** Append + prune; disabled records nothing at all. */
    static boolean append(List<Record> records, Record record,
                          boolean enabled, long nowMs) {
        if (!enabled || records == null || record == null) {
            return false;
        }
        records.add(record);
        prune(records, nowMs);
        return true;
    }

    // ------------------------------------------------- encode

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\t", "\\t")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\u0001", "\\u0001");
    }

    private static String unesc(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case 't': sb.append('\t'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 'u':
                        if (s.startsWith("0001", i + 1)) {
                            sb.append('\u0001');
                            i += 4;
                        } else {
                            sb.append('u');
                        }
                        break;
                    default: sb.append(n); break;
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    static String encode(Record r) {
        StringBuilder alts = new StringBuilder();
        for (int i = 0; i < r.alternatives.size(); i++) {
            if (i > 0) alts.append('\u0001');
            alts.append(esc(r.alternatives.get(i)));
        }
        String[] fields = {
                String.valueOf(r.ts), alts.toString(),
                esc(r.chosen), esc(r.normalized), esc(r.understood),
                esc(r.action), esc(r.reply), esc(r.route),
                String.valueOf(r.sttMs), String.valueOf(r.parserMs),
                String.valueOf(r.brainMs),
                String.valueOf(r.speechMs)};
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) sb.append('\t');
            sb.append(fields[i]);
        }
        return sb.toString();
    }

    static Record decode(String line) {
        if (line == null || line.trim().isEmpty()) return null;
        String[] f = line.split("\t", -1);
        if (f.length < 12) return null;
        try {
            Record r = new Record();
            r.ts = Long.parseLong(f[0]);
            if (!f[1].isEmpty()) {
                for (String alt : f[1].split("\u0001", -1)) {
                    r.alternatives.add(unesc(alt));
                }
            }
            r.chosen = unesc(f[2]);
            r.normalized = unesc(f[3]);
            r.understood = unesc(f[4]);
            r.action = unesc(f[5]);
            r.reply = unesc(f[6]);
            r.route = unesc(f[7]);
            r.sttMs = Long.parseLong(f[8]);
            r.parserMs = Long.parseLong(f[9]);
            r.brainMs = Long.parseLong(f[10]);
            r.speechMs = Long.parseLong(f[11]);
            return r;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static String encodeAll(List<Record> records) {
        StringBuilder sb = new StringBuilder();
        for (Record r : records) {
            sb.append(encode(r)).append('\n');
        }
        return sb.toString();
    }

    static List<Record> decodeAll(String content) {
        List<Record> out = new ArrayList<>();
        if (content == null) return out;
        for (String line : content.split("\n")) {
            Record r = decode(line);
            if (r != null) out.add(r);
        }
        return out;
    }

    // ------------------------------------------------- render

    private static String when(long ts) {
        return new SimpleDateFormat("dd/MM HH:mm:ss",
                new Locale("pt", "BR")).format(new Date(ts));
    }

    /**
     * Conversation layout, newest first: você falou / Jarvis
     * entendeu / Jarvis respondeu. Technical detail (normalized
     * text, latencies) only in the export form.
     */
    static String render(List<Record> records, boolean technical) {
        if (records == null || records.isEmpty()) {
            return "Nenhuma conversa de voz registrada ainda.\n"
                    + RETENTION_LABEL;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(RETENTION_LABEL).append("\n");
        for (int i = records.size() - 1; i >= 0; i--) {
            Record r = records.get(i);
            sb.append("\n— ").append(when(r.ts)).append(" —\n");
            sb.append("Você falou: “").append(r.chosen)
                    .append("”\n");
            List<String> others = new ArrayList<>();
            for (String alt : r.alternatives) {
                if (!alt.equals(r.chosen)) others.add(alt);
            }
            if (!others.isEmpty()) {
                sb.append("  (também ouviu: ");
                for (int j = 0; j < others.size(); j++) {
                    if (j > 0) sb.append(" · ");
                    sb.append("“").append(others.get(j))
                            .append("”");
                }
                sb.append(")\n");
            }
            sb.append("Jarvis entendeu: ").append(r.understood)
                    .append("\n");
            sb.append("Jarvis respondeu: ");
            if (r.reply.isEmpty()) {
                sb.append("(sem resposta falada)");
            } else {
                sb.append("“").append(r.reply).append("”");
            }
            if (!r.route.isEmpty()) {
                sb.append(" · falou no ").append(r.route);
            }
            sb.append("\n");
            if (!r.action.isEmpty()) {
                sb.append("Ação: ").append(r.action).append("\n");
            }
            if (technical) {
                sb.append("  [normalizado: ").append(r.normalized)
                        .append(" · latências ms STT=")
                        .append(lat(r.sttMs))
                        .append(" parser=").append(lat(r.parserMs))
                        .append(" cérebro=").append(lat(r.brainMs))
                        .append(" fala=").append(lat(r.speechMs))
                        .append("]\n");
            }
        }
        return sb.toString();
    }

    private static String lat(long ms) {
        return ms < 0 ? "-" : String.valueOf(ms);
    }
}
