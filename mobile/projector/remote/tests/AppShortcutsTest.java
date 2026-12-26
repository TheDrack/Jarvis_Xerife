package com.thedrackjesus.jarvisremotehid;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class AppShortcutsTest {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        System.out.println("ok - " + name);
    }

    public static void main(String[] args) {
        List<AppShortcuts.Entry> known = Arrays.asList(
                new AppShortcuts.Entry("Netflix", "com.netflix.ninja"),
                new AppShortcuts.Entry("YouTube TV", "com.google.android.youtube.tv"),
                new AppShortcuts.Entry("YouCine", "com.example.youcine"),
                new AppShortcuts.Entry("Calculadora", "com.example.calc"));
        List<AppShortcuts.Entry> defaults = AppShortcuts.defaultsFrom(known);
        check(defaults.size() == 3, "defaults keep known streaming apps");
        check("YouTube TV".equals(defaults.get(0).label),
                "youtube first in defaults");
        check(AppShortcuts.defaultsFrom(new ArrayList<AppShortcuts.Entry>())
                .size() == 1, "fallback default without catalog");

        List<AppShortcuts.Entry> list = new ArrayList<>(defaults);
        check(!AppShortcuts.toggle(list, known.get(0)), "toggle removes");
        check(list.size() == 2, "removed from list");
        check(AppShortcuts.toggle(list, known.get(3)), "toggle adds custom");
        check(AppShortcuts.contains(list, "com.example.calc"),
                "custom app present");

        String encoded = AppShortcuts.encode(list);
        List<AppShortcuts.Entry> decoded = AppShortcuts.decode(encoded);
        check(decoded.size() == list.size(), "encode/decode round trip size");
        check(decoded.get(0).packageName.equals(list.get(0).packageName),
                "encode/decode round trip package");
        check(AppShortcuts.decode("").isEmpty(), "empty decode");
        check(AppShortcuts.decode("lixo sem tab").isEmpty(),
                "invalid line ignored");
        check("https://www.youtube.com/playlist?list=PLabcDEF123_-xyz"
                .equals(AppShortcuts.normalizeYoutubePlaylistUrl(
                        "https://youtu.be/video123?list=PLabcDEF123_-xyz&si=x")),
                "playlist share link canonicalized");
        check(AppShortcuts.normalizeYoutubePlaylistUrl(
                "https://example.com/playlist?list=PLabcDEF123_-xyz").isEmpty(),
                "non-youtube host rejected");
        check(AppShortcuts.normalizeYoutubePlaylistUrl(
                "https://www.youtube.com/watch?v=abc").isEmpty(),
                "video without list rejected");
        check(AppShortcuts.matches(
                new AppShortcuts.Entry("M\u00fasica", "com.example.musica"),
                "musica"), "search ignores accents");
        check(!AppShortcuts.matches(known.get(0), "youtube"),
                "search rejects non-match");
        AppShortcuts.LinkEntry link = new AppShortcuts.LinkEntry(
                "Musiquinhas da filha", "\uD83C\uDFB6",
                "https://www.youtube.com/playlist?list=PLabcDEF123_-xyz");
        check(link.valid(), "custom link valid");
        check(link.display().contains("Musiquinhas"),
                "custom link display name");
        check(AppShortcuts.normalizeCustomUrl(
                "javascript:alert(1)").isEmpty(),
                "non-http link rejected");
        check(AppShortcuts.normalizeCustomUrl(
                "https://user:pass@example.com/x").isEmpty(),
                "credential link rejected");
        List<AppShortcuts.LinkEntry> links =
                AppShortcuts.decodeLinks(AppShortcuts.encodeLinks(
                        Arrays.asList(link)));
        check(links.size() == 1
                && links.get(0).url.equals(link.url),
                "link encode/decode round trip");
        check(!AppShortcuts.normalizeCustomUrl(
                "youcine://series/123").isEmpty(),
                "app deep link scheme accepted");
        check(AppShortcuts.normalizeCustomUrl(
                "intent://x#Intent;end").isEmpty(),
                "intent scheme rejected");
        AppShortcuts.LinkEntry series = new AppShortcuts.LinkEntry(
                "Serie X", "\uD83C\uDFAC", "",
                "com.world.youcinetv", "Serie X");
        check(series.valid(), "app+search shortcut without link valid");
        check(AppShortcuts.decodeLinks(AppShortcuts.encodeLinks(
                Arrays.asList(series))).get(0).query.equals("Serie X"),
                "app+search encode/decode");
        AppShortcuts.LinkEntry pick = new AppShortcuts.LinkEntry(
                "Escolher app", "\uD83C\uDFAC",
                "https://www.youtube.com/watch?v=abc123",
                AppShortcuts.CHOOSER_PACKAGE, "");
        check(pick.valid() && pick.chooser(), "chooser link valid");
        check(AppShortcuts.decodeLinks(AppShortcuts.encodeLinks(
                Arrays.asList(pick))).get(0).chooser(),
                "chooser encode/decode round trip");
        check(!new AppShortcuts.LinkEntry("Sem link", "",
                "", AppShortcuts.CHOOSER_PACKAGE, "").valid(),
                "chooser without link rejected");
        System.out.println("AppShortcutsTest: all checks passed");
    }
}
