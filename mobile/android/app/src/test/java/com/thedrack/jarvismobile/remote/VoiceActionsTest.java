package com.thedrack.jarvismobile.remote;

import java.util.Arrays;
import java.util.List;

public final class VoiceActionsTest {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        System.out.println("ok - " + name);
    }

    private static VoiceCommandParser.Result p(String s) {
        return VoiceCommandParser.parse(s);
    }

    public static void main(String[] args) {
        // Contract payloads, with JSON escaping.
        check(VoiceActions.voiceCommandPayload("voltar").equals(
                "{\"action\":\"voice_command\",\"text\":\"voltar\","
                        + "\"source\":\"remote\","
                        + "\"speak_reply\":true}"),
                "voice_command payload");
        check(VoiceActions.voiceCommandPayload("musicas boas",
                "https://www.youtube.com/playlist?list=abc")
                .contains("\"playlist_url\":"
                        + "\"https://www.youtube.com/playlist"
                        + "?list=abc\""),
                "voice_command carries playlist_url");
        check(VoiceActions.voiceStopPayload().contains(
                "\"action\":\"voice_stop\""), "voice_stop payload");
        check(VoiceActions.voiceStatePayload("listening", 20000)
                .equals("{\"action\":\"voice_state\","
                        + "\"state\":\"listening\","
                        + "\"source\":\"remote\",\"ttl_ms\":20000}"),
                "voice_state payload");
        check(VoiceActions.voiceCommandPayload(
                "diga \"oi\"\n")
                .contains("diga \\\"oi\\\"\\n"),
                "payload escapes quotes/newline");

        // Existing-LAN equivalents.
        check(VoiceActions.existingActionPayload(p("voltar"),
                null, null).equals(
                "{\"action\":\"remote_key\",\"key\":\"back\"}"),
                "back -> remote_key back");
        check(VoiceActions.existingActionPayload(p("home"),
                null, null).contains("\"key\":\"home\""),
                "home -> remote_key home");
        check(VoiceActions.existingActionPayload(p("volume mais"),
                null, null).contains("\"key\":\"vol_up\""),
                "volume up -> vol_up");
        check(VoiceActions.existingActionPayload(p("pausa"),
                null, null).contains("\"key\":\"play_pause\""),
                "pause -> media key play_pause, never screen OK");
        check(VoiceActions.existingActionPayload(p("continua"),
                null, null).contains("\"key\":\"play_pause\""),
                "play -> media key play_pause, never screen OK");
        check(VoiceActions.existingActionPayload(
                p("transmitir tela"), null, null).equals(
                "{\"action\":\"capture_request\"}"),
                "transmit -> capture_request");
        check(VoiceActions.existingActionPayload(
                p("abre o youtube"), "com.example.yt", null)
                .equals("{\"action\":\"open_app\",\"package\":"
                        + "\"com.example.yt\"}"),
                "open app with known package");
        check(VoiceActions.existingActionPayload(
                p("abre o youtube"), null, null) == null,
                "open app without package has no fallback");
        check(VoiceActions.existingActionPayload(
                p("m\u00fasicas boas"), null,
                "https://www.youtube.com/playlist?list=abc")
                .contains("open_youtube_playlist"),
                "musicas boas with playlist");
        check(VoiceActions.existingActionPayload(
                p("m\u00fasicas boas"), null, "") == null,
                "musicas boas without playlist has no fallback");
        check(VoiceActions.existingActionPayload(p("mudo"),
                null, null) == null,
                "mute only via voice_command");
        check(VoiceActions.existingActionPayload(p("diga oi"),
                null, null) == null,
                "speak is spoken by VoiceService, not a LAN key");
        check(VoiceActions.existingActionPayload(p("volume"),
                null, null) == null,
                "ambiguous has no action");

        // Reply parsing, tolerant to field presence.
        VoiceActions.Reply r = VoiceActions.parseReply(
                "{\"ok\":true,\"recognized\":true,"
                        + "\"executed\":true,\"command\":\"back\","
                        + "\"heard_text\":\"voltar\","
                        + "\"reply_text\":\"Voltando.\","
                        + "\"spoken_reply\":true,"
                        + "\"agent_state\":\"speaking\"}");
        check(r.ok && r.recognized && r.executed && r.spokenReply
                && r.understood.equals("voltar")
                && r.replyText.equals("Voltando.")
                && r.state.equals("speaking"),
                "projector reply parsed (real field names)");
        VoiceActions.Reply esc = VoiceActions.parseReply(
                "{\"ok\":false,\"error\":\"action_not_allowlisted\","
                        + "\"message\":\"n\\u00e3o\"}");
        check(esc.hasOk && !esc.ok
                && esc.error.equals("action_not_allowlisted")
                && esc.replyText.equals("n\u00e3o"),
                "error reply + unicode escape parsed");
        check(!VoiceActions.parseReply("").hasOk,
                "empty body has no ok");
        check(!VoiceActions.parseReply(null).hasRecognized,
                "null body tolerated");

        // Routing: only definitive non-execution falls back.
        check(VoiceActions.decide(200,
                "{\"ok\":true,\"recognized\":true}", "")
                == VoiceActions.Outcome.EXECUTED,
                "recognized+ok executed");
        check(VoiceActions.decide(200, "{\"ok\":true}", "")
                == VoiceActions.Outcome.EXECUTED,
                "ok without recognized executed");
        check(VoiceActions.decide(200,
                "{\"ok\":true,\"recognized\":false}", "")
                == VoiceActions.Outcome.FALLBACK_SAFE,
                "not recognized there -> fallback");
        check(VoiceActions.decide(200,
                "{\"ok\":false,\"error\":"
                        + "\"action_not_allowlisted\"}", "")
                == VoiceActions.Outcome.FALLBACK_SAFE,
                "older projector build -> fallback");
        check(VoiceActions.decide(404, "{}", "")
                == VoiceActions.Outcome.FALLBACK_SAFE,
                "HTTP error reply -> fallback");
        check(VoiceActions.decide(0, "",
                "ConnectException: Connection refused")
                == VoiceActions.Outcome.FALLBACK_SAFE,
                "never reached projector -> fallback");
        check(VoiceActions.decide(0, "",
                "SocketTimeoutException: Read timed out")
                == VoiceActions.Outcome.AMBIGUOUS,
                "read timeout never re-executes");
        check(VoiceActions.decide(0, "", "")
                == VoiceActions.Outcome.AMBIGUOUS,
                "unknown transport failure is ambiguous");
        check(VoiceActions.decide(200,
                "{\"ok\":true,\"recognized\":true,"
                        + "\"executed\":false,"
                        + "\"error\":\"app_ambiguous\"}", "")
                == VoiceActions.Outcome.REJECTED,
                "ambiguous app never falls back");
        check(VoiceActions.decide(200,
                "{\"ok\":false,\"executed\":false,"
                        + "\"error\":\"scope_denied:open\"}", "")
                == VoiceActions.Outcome.REJECTED,
                "scope denied never bypassed");
        check(VoiceActions.decide(200,
                "{\"ok\":false,\"executed\":false,"
                        + "\"error\":\"rate_limited\"}", "")
                == VoiceActions.Outcome.REJECTED,
                "rate limit never bypassed");
        check(VoiceActions.decide(200,
                "{\"ok\":true,\"recognized\":false,"
                        + "\"executed\":false,"
                        + "\"error\":\"command_not_recognized\"}", "")
                == VoiceActions.Outcome.FALLBACK_SAFE,
                "narrower projector parser -> Remote fallback");
        check(VoiceActions.existingActionPayload(
                p("para de falar"), null, null)
                .contains("voice_stop"),
                "stop speaking -> voice_stop fallback");

        // Spoken app matching.
        List<String> labels = Arrays.asList(
                "YouTube", "YouCine", "Netflix", "Prime Video");
        check(VoiceActions.matchApp("youtube", labels).index == 0,
                "exact app match");
        check(VoiceActions.matchApp("netf", labels).index == 2,
                "unique prefix app match");
        check(VoiceActions.matchApp("you", labels).ambiguous,
                "two prefix matches ambiguous");
        check(VoiceActions.matchApp("spotify", labels).index == -1
                && !VoiceActions.matchApp("spotify", labels)
                        .ambiguous,
                "unknown app no match");
        check(VoiceActions.matchApp("prime video", labels).index == 3,
                "multi-word exact match");

        // Transcript alternatives: first wins unless exactly one
        // alternative is a clear command.
        check(VoiceActions.chooseTranscript(
                Arrays.asList("voltar", "volume mais")).index == 0,
                "first clear transcript wins");
        VoiceActions.TranscriptChoice alt =
                VoiceActions.chooseTranscript(
                        Arrays.asList("voltarr", "voltar"));
        check(alt.index == 1 && alt.parsed.recognized,
                "single clear alternative used");
        check(VoiceActions.chooseTranscript(
                Arrays.asList("xyz", "voltar", "home")).index == 0,
                "two clear alternatives: no guessing");
        check(!VoiceActions.chooseTranscript(
                Arrays.asList("xyz", "abc")).parsed.recognized,
                "no clear alternative stays unrecognized");

        // Spoken replies and recognizer errors.
        check(VoiceActions.notUnderstoodReply("conta uma piada")
                .contains("conta uma piada"),
                "not-understood reply says what was heard");
        check(VoiceActions.executionFailedReply(p("voltar"))
                .contains("voltar"),
                "failure reply says what was heard");
        check(VoiceActions.recognizerErrorMessage(7)
                .contains("N\u00e3o entendi"), "no-match message");
        check(VoiceActions.recognizerErrorMessage(6)
                .contains("N\u00e3o ouvi"), "speech timeout message");
        check(VoiceActions.recognizerErrorMessage(9)
                .contains("microfone"), "permission message");
        check(VoiceActions.speechEstimateMs("") >= 1500
                && VoiceActions.speechEstimateMs(
                        new String(new char[1000])) <= 12000,
                "speech estimate clamped");

        System.out.println("VoiceActionsTest: all checks passed");
    }
}
