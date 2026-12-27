package com.thedrackjesus.jarvisremotehid;

import java.util.ArrayList;
import java.util.List;

/**
 * v5.3 voice LAN contract + routing decisions (pure JVM; JSON is
 * built/parsed by hand here so tests need no Android org.json).
 *
 * Contract with the projector half (LanServer voice actions,
 * read 26/12/2026):
 *   {"action":"voice_command","text":"<heard>","source":"remote",
 *    "speak_reply":true,"playlist_url":"<musicas boas only>"}
 *     -> {"ok":true,"recognized":true,"executed":true,
 *         "command":"back","heard_text":"voltar",
 *         "reply_text":"Voltando.","spoken_reply":true,
 *         "agent_state":"speaking"}
 * v5.4: the HY320 has no TTS, so spoken_reply=true means the
 * projector queued reply_text on /voice/queue for the Remote to
 * synthesize and speak on its exclusive phone|projector route
 * (see VoiceSpeech); spoken_reply=false means the Remote speaks
 * reply_text itself through the same route. There is no
 * voice_speak action anymore.
 *   {"action":"voice_state","state":"listening","ttl_ms":20000}
 *     marks listening/thinking on the projector (speaking is
 *     TTS-owned there and rejected as a manual mark).
 *   {"action":"voice_stop"} stops projector speech (barge-in).
 * The projector parser is narrower than the Remote one (no
 * transmitir tela, for example): recognized=false there falls
 * back to the existing LAN action here. app_ambiguous,
 * scope_denied and rate_limited never fall back.
 *
 * A recognized command goes to voice_command first so the
 * projector executes and speaks with its own state machine.
 * Only a definitive non-execution (HTTP reply saying not
 * recognized/not ok, or a connection that never reached the
 * projector) falls back to the pre-existing LAN action; an
 * ambiguous transport failure (timeout after sending) never
 * re-executes, so volume never steps twice.
 */
final class VoiceActions {
    private VoiceActions() {}

    static final String SOURCE = "remote";

    // ------------------------------------------------ payloads

    static String voiceCommandPayload(String text) {
        return voiceCommandPayload(text, null);
    }

    /**
     * speak_reply asks the projector to queue its reply_text
     * for Remote synthesis; the reply's spoken_reply flag says
     * whether it queued it, so the Remote never speaks the same
     * reply twice or stays silent.
     * playlist_url rides along for musicas boas: the playlist
     * link lives in the Remote shortcut, not on the projector.
     */
    static String voiceCommandPayload(String text,
                                      String playlistUrl) {
        StringBuilder sb = new StringBuilder(
                "{\"action\":\"voice_command\",\"text\":");
        sb.append(jsonString(text == null ? "" : text));
        sb.append(",\"source\":").append(jsonString(SOURCE));
        sb.append(",\"speak_reply\":true");
        if (playlistUrl != null && !playlistUrl.trim().isEmpty()) {
            sb.append(",\"playlist_url\":")
                    .append(jsonString(playlistUrl.trim()));
        }
        return sb.append('}').toString();
    }

    static String voiceStopPayload() {
        return "{\"action\":\"voice_stop\",\"source\":"
                + jsonString(SOURCE) + "}";
    }

    static String voiceStatePayload(String state, long ttlMs) {
        return "{\"action\":\"voice_state\",\"state\":"
                + jsonString(state == null ? "idle" : state)
                + ",\"source\":" + jsonString(SOURCE)
                + ",\"ttl_ms\":" + Math.max(1000L,
                        Math.min(120000L, ttlMs)) + "}";
    }

    /**
     * Pre-existing LAN action equivalent to a parsed command, or
     * null when there is none (mute/unmute, open-app without a
     * known package, musicas boas without a configured playlist,
     * speak/repeat, spoken by VoiceService). appPackage/playlistUrl
     * come from the Remote's own shortcut state.
     */
    static String existingActionPayload(
            VoiceCommandParser.Result parsed, String appPackage,
            String playlistUrl) {
        if (parsed == null || !parsed.recognized) return null;
        switch (parsed.kind) {
            case HOME: return remoteKeyPayload("home");
            case BACK: return remoteKeyPayload("back");
            case VOLUME_UP: return remoteKeyPayload("vol_up");
            case VOLUME_DOWN: return remoteKeyPayload("vol_down");
            case VOLUME_SET:
                return "{\"action\":\"volume_set\",\"percent\":"
                        + parsed.percent + "}";
            case PAUSE:
            case PLAY:
                // DPAD_CENTER is the proven pause/resume route in
                // the HY320 apps (YouCine/Cinegato ignore media
                // keys); mirrors the projector voice_command.
                return remoteKeyPayload("ok");
            case UP: return remoteKeyPayload("up");
            case DOWN: return remoteKeyPayload("down");
            case LEFT: return remoteKeyPayload("left");
            case RIGHT: return remoteKeyPayload("right");
            case OK: return remoteKeyPayload("ok");
            case TRANSMIT_SCREEN:
                return "{\"action\":\"capture_request\"}";
            case STOP_SPEAKING:
                return voiceStopPayload();
            case OPEN_APP:
                if (appPackage == null
                        || appPackage.trim().isEmpty()) return null;
                return "{\"action\":\"open_app\",\"package\":"
                        + jsonString(appPackage.trim()) + "}";
            case MUSIC_GOOD:
                if (playlistUrl == null
                        || playlistUrl.trim().isEmpty()) return null;
                return "{\"action\":\"open_youtube_playlist\","
                        + "\"url\":" + jsonString(playlistUrl.trim())
                        + "}";
            default:
                return null;
        }
    }

    static String remoteKeyPayload(String key) {
        return "{\"action\":\"remote_key\",\"key\":"
                + jsonString(key) + "}";
    }

    static String jsonString(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.append('"').toString();
    }

    // --------------------------------------------- reply parsing

    static final class Reply {
        boolean ok;
        boolean hasOk;
        boolean recognized;
        boolean hasRecognized;
        boolean executed;
        boolean hasExecuted;
        boolean spokenReply;
        String understood = "";
        String replyText = "";
        String state = "";
        String error = "";
    }

    /** Tolerant field extraction from a flat projector reply. */
    static Reply parseReply(String body) {
        Reply r = new Reply();
        if (body == null) return r;
        Boolean ok = boolField(body, "ok");
        if (ok != null) { r.ok = ok; r.hasOk = true; }
        Boolean rec = boolField(body, "recognized");
        if (rec != null) { r.recognized = rec; r.hasRecognized = true; }
        Boolean exec = boolField(body, "executed");
        if (exec != null) { r.executed = exec; r.hasExecuted = true; }
        Boolean spoken = boolField(body, "spoken_reply");
        if (spoken != null) r.spokenReply = spoken;
        r.understood = firstString(body,
                "understood", "heard_text", "heard");
        r.replyText = firstString(body,
                "reply_text", "reply", "speak", "message");
        r.state = firstString(body, "agent_state", "state");
        r.error = stringField(body, "error");
        return r;
    }

    private static String firstString(String body, String... keys) {
        for (String key : keys) {
            String v = stringField(body, key);
            if (!v.isEmpty()) return v;
        }
        return "";
    }

    /** Index just past `"key" :` at top level, or -1. */
    private static int valueStart(String body, String key) {
        String needle = "\"" + key + "\"";
        int from = 0;
        while (true) {
            int at = body.indexOf(needle, from);
            if (at < 0) return -1;
            int i = at + needle.length();
            while (i < body.length()
                    && Character.isWhitespace(body.charAt(i))) i++;
            if (i < body.length() && body.charAt(i) == ':') {
                i++;
                while (i < body.length()
                        && Character.isWhitespace(body.charAt(i))) i++;
                return i;
            }
            from = at + needle.length();
        }
    }

    static String stringField(String body, String key) {
        if (body == null) return "";
        int i = valueStart(body, key);
        if (i < 0 || i >= body.length() || body.charAt(i) != '"') {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int j = i + 1; j < body.length(); j++) {
            char c = body.charAt(j);
            if (c == '"') return sb.toString();
            if (c == '\\' && j + 1 < body.length()) {
                char n = body.charAt(++j);
                switch (n) {
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'u':
                        if (j + 4 < body.length()) {
                            try {
                                sb.append((char) Integer.parseInt(
                                        body.substring(j + 1, j + 5),
                                        16));
                                j += 4;
                            } catch (NumberFormatException e) {
                                sb.append('u');
                            }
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

    static Boolean boolField(String body, String key) {
        if (body == null) return null;
        int i = valueStart(body, key);
        if (i < 0) return null;
        if (body.startsWith("true", i)) return Boolean.TRUE;
        if (body.startsWith("false", i)) return Boolean.FALSE;
        return null;
    }

    // ------------------------------------------- routing decision

    enum Outcome {
        /** Projector executed it; nothing more to do. */
        EXECUTED,
        /** Definitively not executed: existing LAN action may run. */
        FALLBACK_SAFE,
        /** May or may not have executed: never re-execute. */
        AMBIGUOUS,
        /** Projector refused on purpose (ambiguous app, scope,
         *  rate limit): speak its reply, never bypass it. */
        REJECTED
    }

    /**
     * httpCode is 0 when no HTTP reply arrived; transportError is
     * the exception class/message from the channel ("" when an
     * HTTP reply arrived). A connect failure never reached the
     * projector, so falling back cannot double-execute; a read
     * timeout might have, so it cannot.
     */
    static Outcome decide(int httpCode, String body,
                          String transportError) {
        if (httpCode <= 0) {
            String err = transportError == null
                    ? "" : transportError;
            if (err.contains("ConnectException")
                    || err.contains("UnknownHostException")
                    || err.contains("NoRouteToHostException")) {
                return Outcome.FALLBACK_SAFE;
            }
            return Outcome.AMBIGUOUS;
        }
        Reply r = parseReply(body);
        if (r.error.equals("app_ambiguous")
                || r.error.equals("rate_limited")
                || r.error.startsWith("scope_denied")) {
            return Outcome.REJECTED;
        }
        if (r.hasRecognized && !r.recognized) {
            return Outcome.FALLBACK_SAFE;
        }
        if (r.hasExecuted && !r.executed) {
            return Outcome.FALLBACK_SAFE;
        }
        if (r.hasOk && !r.ok) return Outcome.FALLBACK_SAFE;
        if (httpCode >= 200 && httpCode < 300) {
            return Outcome.EXECUTED;
        }
        // An HTTP error reply means the projector answered and
        // did not execute (e.g. older build: action_not_allowlisted).
        return Outcome.FALLBACK_SAFE;
    }

    // ------------------------------------------------ app match

    static final class AppMatch {
        /** Index into labels, or -1. */
        final int index;
        final boolean ambiguous;
        AppMatch(int index, boolean ambiguous) {
            this.index = index;
            this.ambiguous = ambiguous;
        }
    }

    /**
     * Match a spoken app name against known labels: exact folded
     * match first, then a unique prefix match (3+ chars). Two
     * candidates is ambiguous, never a guess.
     */
    static AppMatch matchApp(String spokenName, List<String> labels) {
        String needle = VoiceCommandParser.normalize(spokenName);
        if (needle.isEmpty() || labels == null) {
            return new AppMatch(-1, false);
        }
        List<Integer> exact = new ArrayList<>();
        List<Integer> prefix = new ArrayList<>();
        for (int i = 0; i < labels.size(); i++) {
            String label = VoiceCommandParser.normalize(labels.get(i));
            if (label.isEmpty()) continue;
            if (label.equals(needle)) exact.add(i);
            else if (needle.length() >= 3
                    && label.startsWith(needle)) prefix.add(i);
        }
        if (exact.size() == 1) return new AppMatch(exact.get(0), false);
        if (exact.size() > 1) return new AppMatch(-1, true);
        if (prefix.size() == 1) {
            return new AppMatch(prefix.get(0), false);
        }
        if (prefix.size() > 1) return new AppMatch(-1, true);
        return new AppMatch(-1, false);
    }

    // ------------------------------------------- transcript pick

    static final class TranscriptChoice {
        final int index;
        final VoiceCommandParser.Result parsed;
        TranscriptChoice(int index, VoiceCommandParser.Result parsed) {
            this.index = index;
            this.parsed = parsed;
        }
    }

    /**
     * SpeechRecognizer alternatives are hypotheses of the same
     * utterance. The first wins unless it is not a clear command
     * and exactly one alternative is: then that one is used and
     * shown as what was understood. Two different clear commands
     * among the alternatives stays with the first (no guessing
     * between them).
     */
    static TranscriptChoice chooseTranscript(List<String> alternatives) {
        if (alternatives == null || alternatives.isEmpty()) {
            return new TranscriptChoice(-1,
                    VoiceCommandParser.parse(""));
        }
        VoiceCommandParser.Result first =
                VoiceCommandParser.parse(alternatives.get(0));
        if (first.recognized) return new TranscriptChoice(0, first);
        int found = -1;
        VoiceCommandParser.Result foundParsed = null;
        for (int i = 1; i < alternatives.size(); i++) {
            VoiceCommandParser.Result p =
                    VoiceCommandParser.parse(alternatives.get(i));
            if (p.recognized) {
                if (found >= 0) {
                    return new TranscriptChoice(0, first);
                }
                found = i;
                foundParsed = p;
            }
        }
        if (found >= 0) return new TranscriptChoice(found, foundParsed);
        return new TranscriptChoice(0, first);
    }

    // --------------------------------------------------- replies

    static String notUnderstoodReply(String heard) {
        String h = heard == null ? "" : heard.trim();
        if (h.isEmpty()) {
            return "N\u00e3o ouvi nenhum comando. Toca no "
                    + "microfone e fala, por exemplo: voltar, "
                    + "volume mais ou abre o YouTube.";
        }
        return "Entendi \u201c" + h + "\u201d, mas isso eu "
                + "ainda n\u00e3o sei executar. Posso voltar, "
                + "ir para a Home, mudar o volume, pausar, "
                + "abrir um aplicativo ou as M\u00fasicas boas.";
    }

    static String executionFailedReply(
            VoiceCommandParser.Result parsed) {
        return "Entendi \u201c" + parsed.heard + "\u201d ("
                + parsed.describe() + "), mas n\u00e3o consegui "
                + "executar no projetor agora. Confere se ele "
                + "est\u00e1 ligado e na mesma rede.";
    }

    static String ambiguousTransportReply(
            VoiceCommandParser.Result parsed) {
        return "Entendi \u201c" + parsed.heard + "\u201d ("
                + parsed.describe() + "), mas o projetor n\u00e3o "
                + "confirmou. N\u00e3o vou repetir para n\u00e3o "
                + "executar duas vezes.";
    }

    /** Rough spoken duration, to leave SPEAKING when the
     *  projector speaks and gives no completion callback. */
    static long speechEstimateMs(String text) {
        int chars = text == null ? 0 : text.length();
        long ms = 900L + chars * 65L;
        return Math.max(1500L, Math.min(12000L, ms));
    }

    /**
     * SpeechRecognizer error code -> clear pt-BR message.
     * Codes are the android.speech.SpeechRecognizer constants,
     * passed as ints so this stays pure JVM.
     */
    static String recognizerErrorMessage(int code) {
        switch (code) {
            case 1: // ERROR_NETWORK_TIMEOUT
            case 2: // ERROR_NETWORK
                return "O reconhecimento de voz falhou por rede. "
                        + "Confere a internet do celular e toca "
                        + "no microfone de novo.";
            case 3: // ERROR_AUDIO
                return "N\u00e3o consegui usar o microfone agora. "
                        + "Fecha outros apps que estejam gravando "
                        + "e tenta de novo.";
            case 6: // ERROR_SPEECH_TIMEOUT
                return "N\u00e3o ouvi nada. Toca no microfone e "
                        + "fala logo em seguida.";
            case 7: // ERROR_NO_MATCH
                return "N\u00e3o entendi o que voc\u00ea falou. "
                        + "Toca no microfone e repete, mais perto "
                        + "do celular.";
            case 8: // ERROR_RECOGNIZER_BUSY
                return "O reconhecimento de voz est\u00e1 ocupado. "
                        + "Espera um instante e toca de novo.";
            case 9: // ERROR_INSUFFICIENT_PERMISSIONS
                return "Sem permiss\u00e3o do microfone eu n\u00e3o "
                        + "consigo ouvir. Permite o microfone para "
                        + "o Jarvis Remote e toca de novo.";
            case 12: // ERROR_LANGUAGE_NOT_SUPPORTED
            case 13: // ERROR_LANGUAGE_UNAVAILABLE
                return "O reconhecimento em portugu\u00eas n\u00e3o "
                        + "est\u00e1 dispon\u00edvel neste celular.";
            default: // server/client/disconnected/unknown
                return "O reconhecimento de voz falhou neste "
                        + "celular. Toca no microfone para tentar "
                        + "de novo.";
        }
    }
}
