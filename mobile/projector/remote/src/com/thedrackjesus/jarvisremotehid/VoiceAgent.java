package com.thedrackjesus.jarvisremotehid;

import java.util.ArrayList;
import java.util.List;

/**
 * v5.5 agent fallback (pure JVM): free speech the deterministic
 * parser does not resolve goes to the Jarvis brain; commands
 * stay instant, offline and free.
 *
 * Server contract (PR #970, docs/VOICE_CHAT.md): POST
 * /v1/voice/chat on the Jarvis-api, authenticated by the
 * existing mobile session (login once in the Remote; refresh
 * token kept only on the phone, never on the projector),
 * in  {texto, historico:[{role, texto}] <= 12 itens,
 *      contexto:{aparelho}}
 * out {resposta, acao_proposta:{tipo, params,
 *      requires_confirmation} | null}
 * Errors carry erro.mensagem_falavel, spoken as-is.
 *
 * Safety: a proposed action only runs if it lands in the
 * deterministic vocabulary and passes the same parser/gates as
 * spoken commands. The LLM never gains shell or scope: unknown
 * action types are ignored and only the spoken reply remains.
 */
final class VoiceAgent {
    private VoiceAgent() {}

    static final String BASE =
            "https://jarvis-api-c47i.onrender.com";
    static final String ENDPOINT = BASE + "/v1/voice/chat";
    static final String LOGIN_ENDPOINT =
            BASE + "/v1/mobile/session/login";
    static final String REFRESH_ENDPOINT =
            BASE + "/v1/mobile/session/refresh";
    /**
     * Declared wait ceiling; the mic button cancels sooner.
     * Must stay above the server ceiling (12s for
     * /v1/voice/chat, including the Groq fallback): at 12000 the
     * Remote gave up at the same instant the server was still
     * finishing the fallback, and the user heard a failure for a
     * reply that was about to arrive (29/12/2026). The DOT on
     * the phone already waits 20s; mirror it here.
     */
    static final int TIMEOUT_MS = 20000;
    static final int MAX_CONTEXT_TURNS = 6;
    static final int MAX_REPLY_CHARS = 480;

    /**
     * Free conversation goes to the brain. A recognized command
     * never does; an ambiguous/malformed command keeps its
     * deterministic clarification (power, negation, two commands
     * at once, out-of-range percent) and never becomes an LLM
     * guess.
     */
    static boolean shouldAskAgent(VoiceCommandParser.Result parsed) {
        return parsed != null && !parsed.recognized
                && !parsed.ambiguous
                && parsed.kind == VoiceCommandParser.Kind.NONE
                && !parsed.heard.trim().isEmpty();
    }

    // ------------------------------------------------- context

    /** Session context: last <=6 turns, process memory only. */
    static final class Context {
        private final List<String[]> turns = new ArrayList<>();

        synchronized void add(String user, String jarvis) {
            if (user == null || user.trim().isEmpty()) return;
            turns.add(new String[]{user.trim(),
                    jarvis == null ? "" : jarvis.trim()});
            while (turns.size() > MAX_CONTEXT_TURNS) {
                turns.remove(0);
            }
        }

        synchronized List<String[]> snapshot() {
            List<String[]> copy = new ArrayList<>();
            for (String[] t : turns) copy.add(t.clone());
            return copy;
        }

        synchronized int size() { return turns.size(); }
        synchronized void clear() { turns.clear(); }
    }

    static String payload(String text, Context context) {
        StringBuilder sb = new StringBuilder("{\"texto\":");
        sb.append(VoiceActions.jsonString(
                text == null ? "" : text.trim()));
        sb.append(",\"historico\":[");
        List<String[]> turns = context == null
                ? new ArrayList<String[]>() : context.snapshot();
        boolean first = true;
        for (String[] turn : turns) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"role\":\"user\",\"texto\":")
                    .append(VoiceActions.jsonString(turn[0]))
                    .append("},{\"role\":\"assistant\","
                            + "\"texto\":")
                    .append(VoiceActions.jsonString(turn[1]))
                    .append('}');
        }
        sb.append("],\"contexto\":{\"aparelho\":"
                + "\"projetor\"}}");
        return sb.toString();
    }

    // ------------------------------------------------ response

    static final class Response {
        String reply = "";
        /** Canonical utterance for the proposed action, or "". */
        String actionUtterance = "";
        boolean requiresConfirmation;
        String error = "";
    }

    /**
     * Tolerant parse of the brain reply. The proposed action may
     * be a plain command string or a typed object
     * ({tipo, ...}); either way it is re-expressed as a canonical
     * utterance and must survive validateAction() before running.
     */
    static Response parseResponse(String body) {
        Response r = new Response();
        if (body == null || body.trim().isEmpty()) {
            r.error = "empty_response";
            return r;
        }
        r.reply = firstNonEmpty(body, "resposta",
                "resposta_falavel", "reply_text", "reply", "texto");
        if (r.reply.length() > MAX_REPLY_CHARS) {
            r.reply = r.reply.substring(0, MAX_REPLY_CHARS).trim();
        }
        Boolean confirm = VoiceActions.boolField(body,
                "requires_confirmation");
        if (confirm == null) {
            confirm = VoiceActions.boolField(body,
                    "confirmacao_necessaria");
        }
        r.requiresConfirmation = confirm != null && confirm;
        r.error = VoiceActions.stringField(body, "error");
        r.actionUtterance = actionUtterance(body);
        return r;
    }

    private static String firstNonEmpty(String body,
                                        String... keys) {
        for (String key : keys) {
            String v = VoiceActions.stringField(body, key);
            if (!v.trim().isEmpty()) return v.trim();
        }
        return "";
    }

    /** Extract acao_proposta (string or typed object). */
    private static String actionUtterance(String body) {
        String asText = VoiceActions.stringField(body,
                "acao_proposta");
        if (!asText.trim().isEmpty()) return asText.trim();
        // Typed object: fields live inside it, but the tolerant
        // field reader finds them anywhere in the flat body.
        String type = firstNonEmpty(body, "tipo", "type", "acao",
                "action", "comando", "command");
        if (type.isEmpty()) return "";
        String norm = VoiceCommandParser.normalize(type)
                .replace(' ', '_');
        String arg = firstNonEmpty(body, "argumento", "argument",
                "nome", "app", "alvo");
        switch (norm) {
            case "home": case "inicio": return "home";
            case "back": case "voltar": return "voltar";
            case "ok": case "confirmar": return "ok";
            case "volume_up": case "aumentar_volume":
                return "volume mais";
            case "volume_down": case "abaixar_volume":
                return "volume menos";
            case "volume_mute": case "mudo": return "mudo";
            case "volume_unmute": case "desmutar":
                return "desmuta";
            case "pause": case "pausar": return "pausar";
            case "play": case "resume": case "retomar":
                return "retomar";
            case "nav_up": return "para cima";
            case "nav_down": return "para baixo";
            case "nav_left": return "para esquerda";
            case "nav_right": return "para direita";
            case "musicas_boas": case "music_good":
                return "musicas boas";
            case "transmit_screen": case "transmitir_tela":
                return "transmitir tela";
            case "cast_screen":
                return "transmitir tela";
            case "volume": {
                Integer level = intField(body, "level");
                if (level != null) return "volume " + level;
                String direction = VoiceActions.stringField(
                        body, "direction");
                if ("up".equals(direction)) return "volume mais";
                if ("down".equals(direction)) {
                    return "volume menos";
                }
                return "";
            }
            case "volume_set": {
                Integer percent = intField(body, "percent");
                if (percent == null) {
                    percent = intField(body, "percentual");
                }
                if (percent == null && !arg.isEmpty()) {
                    try {
                        percent = Integer.parseInt(arg.trim());
                    } catch (NumberFormatException ignored) {}
                }
                return percent == null ? ""
                        : "volume " + percent;
            }
            case "play_media": case "tocar_midia": case "midia": {
                String query = firstNonEmpty(body, "query",
                        "conteudo", "busca");
                if (query.isEmpty()) query = arg;
                return query.isEmpty() ? "" : "coloca " + query;
            }
            case "open_app": case "abrir_app": case "abrir":
                return arg.isEmpty() ? "" : "abre o " + arg;
            default:
                // Outside the vocabulary (shell, scope, anything
                // else): ignored, only the reply is spoken.
                return "";
        }
    }

    private static Integer intField(String body, String key) {
        String needle = "\"" + key + "\"";
        int at = body.indexOf(needle);
        if (at < 0) return null;
        int i = at + needle.length();
        while (i < body.length()
                && (Character.isWhitespace(body.charAt(i))
                        || body.charAt(i) == ':')) i++;
        int start = i;
        if (i < body.length() && body.charAt(i) == '-') i++;
        while (i < body.length()
                && Character.isDigit(body.charAt(i))) i++;
        if (i == start) return null;
        try {
            return Integer.parseInt(body.substring(start, i));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * The gate: a proposed action runs only as a recognized
     * deterministic command. Dictation/repeat are excluded (the
     * reply already is the speech); ambiguous never runs.
     */
    static VoiceCommandParser.Result validateAction(
            String utterance) {
        if (utterance == null || utterance.trim().isEmpty()) {
            return null;
        }
        VoiceCommandParser.Result parsed =
                VoiceCommandParser.parse(utterance);
        if (!parsed.recognized || parsed.ambiguous) return null;
        if (parsed.kind == VoiceCommandParser.Kind.SPEAK
                || parsed.kind
                        == VoiceCommandParser.Kind.REPEAT_LAST
                || parsed.kind
                        == VoiceCommandParser.Kind.STOP_SPEAKING) {
            return null;
        }
        return parsed;
    }

    // --------------------------------------------- confirmation

    static boolean isYes(String heard) {
        String n = VoiceCommandParser.normalize(heard);
        return n.equals("sim") || n.equals("pode")
                || n.equals("pode fazer") || n.equals("confirma")
                || n.equals("confirmo") || n.equals("isso")
                || n.equals("isso ai") || n.equals("manda")
                || n.equals("vai") || n.equals("ok")
                || n.equals("faz") || n.equals("faca")
                || n.equals("quero");
    }

    static boolean isNo(String heard) {
        String n = VoiceCommandParser.normalize(heard);
        return n.equals("nao") || n.equals("nao faz")
                || n.equals("cancela") || n.equals("cancelar")
                || n.equals("deixa") || n.equals("deixa pra la")
                || n.equals("esquece");
    }

    static String confirmationPrompt(
            VoiceCommandParser.Result action) {
        return "Quer que eu faça: " + action.describe()
                + "? Fala sim para confirmar, ou não para cancelar.";
    }

    // ------------------------------------------------- failure

    /** Server erro.mensagem_falavel, or "" when absent. */
    static String serverFailureReply(String body) {
        String message = VoiceActions.stringField(body,
                "mensagem_falavel");
        return message == null ? "" : message.trim();
    }

    /** Honest spoken failure; never a fake answer. */
    static String failureReply(int httpCode, String error) {
        if (httpCode == 401 || httpCode == 403) {
            return "Não consegui pensar agora: a sessão da voz "
                    + "não foi aceita. Entra de novo em "
                    + "Configurações, Voz do Jarvis.";
        }
        if ("not_paired".equals(error)) {
            return "Não consegui pensar agora: falta entrar "
                    + "com sua conta uma vez em Configurações, "
                    + "Voz do Jarvis, e aí eu converso.";
        }
        if ("timeout".equals(error)) {
            return "Não consegui pensar agora: demorou demais. "
                    + "Tenta de novo daqui a pouco.";
        }
        return "Não consegui pensar agora. Confere a internet "
                + "do celular e tenta de novo. Os comandos "
                + "continuam funcionando.";
    }
}
