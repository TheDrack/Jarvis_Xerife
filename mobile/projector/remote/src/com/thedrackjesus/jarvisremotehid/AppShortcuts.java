package com.thedrackjesus.jarvisremotehid;

import java.util.ArrayList;
import java.util.List;
import java.text.Normalizer;
import java.util.Locale;

/** Pure logic for customizable projector-app shortcuts (v4.3). */
final class AppShortcuts {
    static final class Entry {
        final String label;
        final String packageName;
        Entry(String label, String packageName) {
            this.label = label == null ? "" : label.trim();
            this.packageName = packageName == null ? "" : packageName.trim();
        }
        boolean valid() { return !label.isEmpty() && !packageName.isEmpty(); }
    }

    private static final String[] DEFAULT_KEYS = {
            "youtube", "youcine", "cinegato", "netflix", "prime video",
            "amazon video", "disney", "globoplay", "hbo", "max",
            "spotify", "twitch", "plex", "kodi", "vlc", "chrome"};

    /** appPackage marker: ask on the projector ("Abrir com...").
     *  Android lists only apps whose intent filters claim the link;
     *  YouCine/Cinegato expose no VIEW filter, so they never appear
     *  in the chooser (probed live on the HY320, 21/12/2026). */
    static final String CHOOSER_PACKAGE = "__chooser__";

    static boolean isChooser(String appPackage) {
        return CHOOSER_PACKAGE.equals(appPackage == null ? ""
                : appPackage.trim());
    }

    /** User-created link shortcut: any name, emoji and http(s) link.
     *  "Musicas boas" is just one example of what fits here. */
    static final class LinkEntry {
        final String name;
        final String emoji;
        final String url;
        final String appPackage;
        final String query;
        LinkEntry(String name, String emoji, String url) {
            this(name, emoji, url, "", "");
        }
        LinkEntry(String name, String emoji, String url,
                  String appPackage, String query) {
            this.name = name == null ? "" : name.trim();
            this.emoji = emoji == null || emoji.trim().isEmpty()
                    ? "\uD83D\uDD17" : emoji.trim();
            this.url = normalizeCustomUrl(url);
            this.appPackage = appPackage == null ? ""
                    : appPackage.trim();
            this.query = query == null ? "" : query.trim();
        }
        boolean chooser() { return isChooser(appPackage); }
        boolean valid() {
            return !name.isEmpty()
                    && (chooser() ? !url.isEmpty()
                            : (!url.isEmpty() || !appPackage.isEmpty()));
        }
        String display() { return emoji + " " + name; }
    }

    /** Only http(s) links with a host and no embedded credentials. */
    static String normalizeCustomUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() > 2048 || s.contains(" ")
                || s.contains("\n") || s.contains("\t")) return "";
        String lower = s.toLowerCase(Locale.ROOT);
        int schemeEnd = lower.indexOf("://");
        if (schemeEnd < 0) return "";
        String scheme = lower.substring(0, schemeEnd);
        // Deep links of streaming apps are welcome; dangerous
        // schemes that reach local files/intents are not.
        if (!scheme.matches("[a-z][a-z0-9+.-]{1,30}")
                || scheme.equals("intent") || scheme.equals("file")
                || scheme.equals("content")
                || scheme.equals("javascript")
                || scheme.equals("data")) return "";
        String rest = s.substring(schemeEnd + 3);
        int slash = rest.indexOf('/');
        int query = rest.indexOf('?');
        int end = rest.length();
        if (slash >= 0) end = Math.min(end, slash);
        if (query >= 0) end = Math.min(end, query);
        String host = rest.substring(0, end);
        if (host.isEmpty() || host.contains("@")) return "";
        if ((scheme.equals("https") || scheme.equals("http"))
                && !host.contains(".")) return "";
        return s;
    }

    static String encodeLinks(List<LinkEntry> list) {
        StringBuilder sb = new StringBuilder();
        if (list != null) {
            for (LinkEntry e : list) {
                if (!e.valid()) continue;
                if (sb.length() > 0) sb.append('\n');
                sb.append(escape(e.name)).append('\t')
                        .append(escape(e.emoji)).append('\t')
                        .append(escape(e.url)).append('\t')
                        .append(escape(e.appPackage)).append('\t')
                        .append(escape(e.query));
            }
        }
        return sb.toString();
    }

    static List<LinkEntry> decodeLinks(String raw) {
        List<LinkEntry> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\n")) {
            String[] parts = line.split("\t", -1);
            if (parts.length != 3 && parts.length != 5) continue;
            LinkEntry e = new LinkEntry(unescape(parts[0]),
                    unescape(parts[1]), unescape(parts[2]),
                    parts.length == 5 ? unescape(parts[3]) : "",
                    parts.length == 5 ? unescape(parts[4]) : "");
            if (e.valid()) out.add(e);
        }
        return out;
    }

    private AppShortcuts() {}

    /** Canonical playlist URL from a YouTube share link, or "".
     *  Only youtube hosts with a list= id are accepted; the id is
     *  never invented — it comes from the user's own share link. */
    static String normalizeYoutubePlaylistUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        String lower = s.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) {
            return "";
        }
        String host = lower.substring(lower.indexOf("://") + 3);
        int slash = host.indexOf('/');
        host = slash >= 0 ? host.substring(0, slash) : host;
        if (!host.equals("youtube.com") && !host.equals("www.youtube.com")
                && !host.equals("m.youtube.com")
                && !host.equals("music.youtube.com")
                && !host.equals("youtu.be")) {
            return "";
        }
        int q = s.indexOf('?');
        if (q < 0) return "";
        for (String part : s.substring(q + 1).split("&")) {
            if (part.startsWith("list=")) {
                String id = part.substring(5).trim();
                if (id.matches("[A-Za-z0-9_-]{10,64}")) {
                    return "https://www.youtube.com/playlist?list=" + id;
                }
                return "";
            }
        }
        return "";
    }

    static List<Entry> defaultsFrom(List<Entry> known) {
        List<Entry> out = new ArrayList<>();
        if (known != null) {
            for (String key : DEFAULT_KEYS) {
                for (Entry e : known) {
                    if (!e.valid() || contains(out, e.packageName)) continue;
                    String hay = (e.label + " " + e.packageName)
                            .toLowerCase(Locale.ROOT);
                    if (hay.contains(key)) { out.add(e); break; }
                }
                if (out.size() >= 8) break;
            }
        }
        if (out.isEmpty()) {
            out.add(new Entry("YouTube", "com.google.android.youtube.tv"));
        }
        return out;
    }

    static String fold(String s) {
        if (s == null) return "";
        return Normalizer.normalize(s, Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT).trim();
    }

    static boolean matches(Entry entry, String filter) {
        String needle = fold(filter);
        if (needle.isEmpty()) return true;
        return fold(entry.label + " " + entry.packageName)
                .contains(needle);
    }

    static boolean contains(List<Entry> list, String packageName) {
        if (list == null || packageName == null) return false;
        for (Entry e : list) {
            if (e.packageName.equals(packageName)) return true;
        }
        return false;
    }

    /** Returns true when the entry was added, false when removed. */
    static boolean toggle(List<Entry> list, Entry entry) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).packageName.equals(entry.packageName)) {
                list.remove(i);
                return false;
            }
        }
        list.add(entry);
        return true;
    }

    static String encode(List<Entry> list) {
        StringBuilder sb = new StringBuilder();
        if (list != null) {
            for (Entry e : list) {
                if (!e.valid()) continue;
                if (sb.length() > 0) sb.append('\n');
                sb.append(escape(e.label)).append('\t')
                        .append(escape(e.packageName));
            }
        }
        return sb.toString();
    }

    static List<Entry> decode(String raw) {
        List<Entry> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\n")) {
            int tab = line.indexOf('\t');
            if (tab <= 0) continue;
            Entry e = new Entry(unescape(line.substring(0, tab)),
                    unescape(line.substring(tab + 1)));
            if (e.valid() && !contains(out, e.packageName)) out.add(e);
        }
        return out;
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\t", "\\t")
                .replace("\n", "\\n");
    }

    private static String unescape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                sb.append(n == 't' ? '\t' : n == 'n' ? '\n' : n);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
