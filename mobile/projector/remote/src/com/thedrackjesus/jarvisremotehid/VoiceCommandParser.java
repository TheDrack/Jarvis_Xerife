package com.thedrackjesus.jarvisremotehid;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * v5.3 deterministic Portuguese voice-command parser (pure JVM).
 *
 * No guessing: an utterance is either one clear command from the
 * vocabulary below, ambiguous (clarification is spoken back), or
 * not recognized (what was heard is spoken back). Two commands
 * in one utterance, a negation, or unknown extra words never
 * execute anything.
 *
 * Vocabulary: home/inicio, voltar, volume mais/menos (com
 * quantidade), mudo/desmuta, pausar, retomar/play, setas e OK,
 * abrir app pelo nome, musicas boas, transmitir/espelhar tela,
 * falar/diga &lt;texto&gt;, repetir (ultimo ou texto ditado).
 * Ligar/desligar o projetor por voz e recusado de proposito:
 * as rotas de power do HY320 dessincronizam a lampada.
 */
final class VoiceCommandParser {
    enum Kind {
        NONE, HOME, BACK, VOLUME_UP, VOLUME_DOWN, VOLUME_SET,
        MUTE, UNMUTE,
        PAUSE, PLAY, UP, DOWN, LEFT, RIGHT, OK,
        OPEN_APP, PLAY_MEDIA, MUSIC_GOOD, TRANSMIT_SCREEN, SPEAK, REPEAT_LAST,
        STOP_SPEAKING
    }

    static final class Result {
        final Kind kind;
        final boolean recognized;
        final boolean ambiguous;
        /** Original transcript, trimmed. */
        final String heard;
        /** Folded form actually matched (lowercase, no accents). */
        final String normalized;
        /** App name (folded) or dictated text; "" when none. */
        final String argument;
        /** Argument as spoken, for display/speech; "" when none. */
        final String argumentDisplay;
        /** Repetitions for volume steps, 1..10. */
        final int count;
        /** Spoken clarification when ambiguous; "" otherwise. */
        final String clarification;
        /** Absolute volume percent 0..100 (VOLUME_SET), else -1. */
        final int percent;

        Result(Kind kind, boolean recognized, boolean ambiguous,
               String heard, String normalized, String argument,
               String argumentDisplay, int count,
               String clarification) {
            this.kind = kind;
            this.recognized = recognized;
            this.ambiguous = ambiguous;
            this.heard = heard == null ? "" : heard;
            this.normalized = normalized == null ? "" : normalized;
            this.argument = argument == null ? "" : argument;
            this.argumentDisplay = argumentDisplay == null
                    ? "" : argumentDisplay;
            this.count = Math.max(1, Math.min(10, count));
            this.clarification = clarification == null
                    ? "" : clarification;
            this.percent = -1;
        }

        Result(Kind kind, boolean recognized, boolean ambiguous,
               String heard, String normalized, String argument,
               String argumentDisplay, int count,
               String clarification, int percent) {
            this.kind = kind;
            this.recognized = recognized;
            this.ambiguous = ambiguous;
            this.heard = heard == null ? "" : heard;
            this.normalized = normalized == null ? "" : normalized;
            this.argument = argument == null ? "" : argument;
            this.argumentDisplay = argumentDisplay == null
                    ? "" : argumentDisplay;
            this.count = Math.max(1, Math.min(10, count));
            this.clarification = clarification == null
                    ? "" : clarification;
            this.percent = percent;
        }

        /** Short pt-BR description of what will happen. */
        String describe() {
            switch (kind) {
                case HOME: return "ir para a Home";
                case BACK: return "voltar";
                case VOLUME_UP:
                    return count > 1
                            ? "aumentar o volume " + count + " vezes"
                            : "aumentar o volume";
                case VOLUME_DOWN:
                    return count > 1
                            ? "abaixar o volume " + count + " vezes"
                            : "abaixar o volume";
                case VOLUME_SET:
                    return "colocar o volume em " + percent + "%";
                case MUTE: return "deixar mudo";
                case UNMUTE: return "tirar o mudo";
                case PAUSE: return "pausar";
                case PLAY: return "retomar";
                case UP: return "seta para cima";
                case DOWN: return "seta para baixo";
                case LEFT: return "seta para a esquerda";
                case RIGHT: return "seta para a direita";
                case OK: return "confirmar (OK)";
                case OPEN_APP:
                    return "abrir " + (argumentDisplay.isEmpty()
                            ? argument : argumentDisplay);
                case PLAY_MEDIA:
                    return "tocar " + (argumentDisplay.isEmpty()
                            ? argument : argumentDisplay)
                            + " no YouTube (m\u00e9todo autom\u00e1tico)";
                case MUSIC_GOOD: return "abrir M\u00fasicas boas";
                case TRANSMIT_SCREEN: return "transmitir a tela";
                case SPEAK: return "falar: " + argumentDisplay;
                case REPEAT_LAST: return "repetir";
                case STOP_SPEAKING: return "parar de falar";
                default: return "nada";
            }
        }
    }

    private VoiceCommandParser() {}

    /** Lowercase, strip accents/punctuation, collapse spaces. */
    static String normalize(String raw) {
        if (raw == null) return "";
        String folded = Normalizer.normalize(raw, Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9 ]+", " ")
                .replaceAll(" +", " ")
                .trim();
        return folded;
    }

    private static final Set<String> FILLER = new HashSet<>(
            Arrays.asList("o", "a", "os", "as", "um", "uma", "de",
                    "do", "da", "dos", "das", "no", "na", "em", "pra",
                    "para", "por", "favor", "agora", "ai", "meu",
                    "minha", "esse", "essa", "este", "esta", "isso",
                    "tv", "projetor", "jarvis", "vezes", "vez"));

    private static final String[][] PREFIXES = {
            {"jarvis"}, {"por", "favor"}, {"quero", "que", "voce"},
            {"voce", "pode"}, {"pode"}, {"consegue"}, {"quero"},
            {"queria"}, {"vai"}, {"me", "faz", "um", "favor"},
            {"faz", "um", "favor"}};

    private static final String[][] SUFFIXES = {
            {"por", "favor"}, {"pra", "mim"}, {"para", "mim"},
            {"agora"}, {"ai"}};

    static Result parse(String raw) {
        String heard = raw == null ? "" : raw.trim();
        List<String> orig = new ArrayList<>();
        List<String> norm = new ArrayList<>();
        if (!heard.isEmpty()) {
            for (String token : heard.split("\\s+")) {
                String n = normalize(token);
                if (n.isEmpty()) continue;
                // A token like "musicas-boas" folds to two words;
                // keep the lists parallel by splitting both.
                String[] parts = n.split(" ");
                String cleanOrig = token.replaceAll(
                        "^[^\\p{L}0-9]+|[^\\p{L}0-9]+$", "");
                for (int i = 0; i < parts.length; i++) {
                    norm.add(parts[i]);
                    orig.add(i == 0 ? cleanOrig : parts[i]);
                }
            }
        }
        stripAffixes(norm, orig);
        String joined = join(norm);
        if (joined.isEmpty()) {
            return new Result(Kind.NONE, false, false, heard, "",
                    "", "", 1, "");
        }

        // "para de falar" stops speech; it never pauses video.
        if (joined.equals("para de falar")
                || joined.equals("pare de falar")
                || joined.equals("cala a boca")
                || joined.equals("cale a boca")
                || joined.equals("fica quieto")
                || joined.equals("fique quieto")) {
            return recognized(Kind.STOP_SPEAKING, heard, joined,
                    "", "", 1);
        }

        // Dictation first: the argument may contain command words
        // ("fala que volta pra home") and must not be executed.
        Result spoken = parseSpeak(heard, joined, norm, orig);
        if (spoken != null) return spoken;

        // Power by voice is refused, never executed: the HY320
        // power routes desync the lamp (see projector notes).
        if (hasAny(norm, "desliga", "desligar", "liga", "ligar",
                "standby")
                && (norm.contains("projetor") || norm.size() <= 2)) {
            return ambiguous(heard, joined,
                    "Ligar ou desligar o projetor por voz eu n\u00e3o "
                    + "fa\u00e7o, porque pode dessincronizar a "
                    + "l\u00e2mpada. Posso pausar, voltar ou ir "
                    + "para a Home.");
        }

        if (norm.contains("nao")) {
            return ambiguous(heard, joined,
                    "Entendi uma nega\u00e7\u00e3o em \u201c" + heard
                    + "\u201d e n\u00e3o vou adivinhar. Fala o "
                    + "comando direto, por favor.");
        }

        // Absolute volume percent ("volume 40" = 40%): before the
        // family detection, so "abaixa pra 40" is not a step down
        // and never a guess. Out of 0..100 asks, never executes.
        Result volumeSet = parseVolumeSet(heard, joined, norm);
        if (volumeSet != null) return volumeSet;

        // Musicas boas wins over the generic open/play verbs that
        // naturally come with it ("abre/toca as musicas boas").
        if (joined.contains("musicas boas")
                || joined.contains("musica boa")) {
            List<String> rest = new ArrayList<>(norm);
            rest.remove("musicas"); rest.remove("musica");
            rest.remove("boas"); rest.remove("boa");
            rest.removeAll(FILLER);
            rest.removeAll(Arrays.asList("abre", "abrir", "abra",
                    "toca", "tocar", "poe", "coloca", "play"));
            if (rest.isEmpty()) {
                return recognized(Kind.MUSIC_GOOD, heard, joined,
                        "", "", 1);
            }
            return ambiguous(heard, joined,
                    "Entendi M\u00fasicas boas e mais alguma coisa. "
                    + "Fala um comando de cada vez, por favor.");
        }

        // "volta o som" / "volta pra home": the back verb is part
        // of another command, not a second command.
        if (joined.equals("volta o som")
                || joined.equals("volta som")) {
            return recognized(Kind.UNMUTE, heard, joined, "", "", 1);
        }
        if (hasAny(norm, "home", "inicio")
                && norm.contains("volta")
                && onlyFiller(norm, "volta", "home", "inicio",
                        "tela", "inicial")) {
            return recognized(Kind.HOME, heard, joined, "", "", 1);
        }

        Set<String> families = familiesOf(joined, norm);
        if (families.size() >= 2) {
            return ambiguous(heard, joined,
                    "Entendi mais de um comando de uma vez em "
                    + "\u201c" + heard + "\u201d. Fala um de cada "
                    + "vez, por favor.");
        }

        // Repetition counts only apply to volume steps; removing
        // number words elsewhere would eat app names ("canal 5").
        boolean volumeFamily = families.contains("vol_up")
                || families.contains("vol_down");
        int count = volumeFamily ? extractCount(norm) : 1;
        List<String> core = new ArrayList<>(norm);
        if (volumeFamily) removeCountWords(core);
        String coreJoined = join(core);

        // Media intent (ADR-015, caso real 26/12/2026): "coloca/
        // toca/poe X" is content to play on YouTube, never an app
        // named X. Mirror of the Launcher parser.
        int mediaAt = indexOfAny(core, "coloca", "colocar", "toca",
                "tocar", "poe", "bota", "botar");
        int mediaSkip = 1;
        // "quero/queria ouvir X": the prefix stripper already ate
        // "quero", so ouvir/assistir lands at position 0.
        if (mediaAt != 0 && core.size() >= 2
                && (core.get(0).equals("ouvir")
                        || core.get(0).equals("assistir"))) {
            mediaAt = 0;
        }
        if (mediaAt == 0 && core.size() > mediaSkip) {
            List<String> name = new ArrayList<>(
                    core.subList(mediaSkip, core.size()));
            List<String> nameOrig = new ArrayList<>(
                    orig.subList(Math.min(mediaSkip, orig.size()),
                            orig.size()));
            stripMediaEdges(name, nameOrig);
            // Vague reference ("toca aquela musica do filme") is
            // not identifiable content: never a crystallized
            // guess, it falls through to the brain with context.
            boolean vague = !name.isEmpty()
                    && (name.get(0).equals("aquela")
                            || name.get(0).equals("aquele")
                            || name.get(0).equals("essa")
                            || name.get(0).equals("esse")
                            || name.get(0).equals("isso")
                            || name.get(0).equals("aquilo"));
            if (!name.isEmpty() && !vague) {
                return recognized(Kind.PLAY_MEDIA, heard, joined,
                        join(name), join(nameOrig), 1);
            }
        }

        // Open app by name: everything after the verb is the name.
        int openAt = indexOfAny(core, "abre", "abrir", "abra",
                "inicia", "iniciar", "lanca", "lancar");
        if (openAt < 0 && core.size() >= 2
                && core.get(0).equals("entra")) {
            openAt = 0;
        }
        if (openAt >= 0) {
            List<String> name = new ArrayList<>(
                    core.subList(openAt + 1, core.size()));
            List<String> nameOrig = new ArrayList<>(
                    orig.subList(Math.min(openAt + 1, orig.size()),
                            orig.size()));
            while (!name.isEmpty() && (FILLER.contains(name.get(0))
                    || name.get(0).equals("aplicativo")
                    || name.get(0).equals("app"))) {
                name.remove(0);
                if (!nameOrig.isEmpty()) nameOrig.remove(0);
            }
            while (!name.isEmpty() && FILLER.contains(
                    name.get(name.size() - 1))) {
                name.remove(name.size() - 1);
                if (!nameOrig.isEmpty()) {
                    nameOrig.remove(nameOrig.size() - 1);
                }
            }
            if (name.isEmpty()
                    || (name.size() == 1
                            && (name.get(0).equals("aplicativo")
                                    || name.get(0).equals("app")))) {
                return ambiguous(heard, joined,
                        "Abrir qual aplicativo? Fala o nome dele, "
                        + "por exemplo: abre o YouTube.");
            }
            if (name.contains("e")) {
                return ambiguous(heard, joined,
                        "Entendi mais de um aplicativo em \u201c"
                        + heard + "\u201d. Fala um de cada vez, "
                        + "por favor.");
            }
            // "abrir X no YouTube" is media, not an app named
            // "X no youtube".
            int yt = name.size();
            if (yt >= 3 && name.get(yt - 2).equals("no")
                    && name.get(yt - 1).equals("youtube")) {
                List<String> media = new ArrayList<>(
                        name.subList(0, yt - 2));
                List<String> mediaOrig = new ArrayList<>(nameOrig
                        .subList(0, Math.min(yt - 2, nameOrig.size())));
                stripMediaEdges(media, mediaOrig);
                if (!media.isEmpty()) {
                    return recognized(Kind.PLAY_MEDIA, heard, joined,
                            join(media), join(mediaOrig), 1);
                }
            }
            return recognized(Kind.OPEN_APP, heard, joined,
                    join(name), join(nameOrig), 1);
        }

        Kind kind = matchSimple(core, coreJoined);
        if (kind != null) {
            boolean volume = kind == Kind.VOLUME_UP
                    || kind == Kind.VOLUME_DOWN;
            return recognized(kind, heard, joined, "", "",
                    volume ? count : 1);
        }

        String clarification = clarificationFor(coreJoined, core);
        if (clarification != null) {
            return ambiguous(heard, joined, clarification);
        }
        return new Result(Kind.NONE, false, false, heard, joined,
                "", "", 1, "");
    }

    private static void stripMediaEdges(List<String> name,
                                        List<String> nameOrig) {
        while (!name.isEmpty() && FILLER.contains(name.get(0))) {
            name.remove(0);
            if (!nameOrig.isEmpty()) nameOrig.remove(0);
        }
        int yt = name.size();
        if (yt >= 3 && name.get(yt - 2).equals("no")
                && name.get(yt - 1).equals("youtube")) {
            name.subList(yt - 2, yt).clear();
            if (nameOrig.size() >= yt) {
                nameOrig.subList(yt - 2, yt).clear();
            }
        }
        while (!name.isEmpty()
                && FILLER.contains(name.get(name.size() - 1))) {
            name.remove(name.size() - 1);
            if (!nameOrig.isEmpty()) {
                nameOrig.remove(nameOrig.size() - 1);
            }
        }
    }

    private static Result parseSpeak(String heard, String joined,
                                     List<String> norm,
                                     List<String> orig) {
        if (joined.equals("o que voce disse")
                || joined.equals("o que voce falou")
                || joined.equals("o que voce entendeu")
                || joined.equals("repete o que voce disse")
                || joined.equals("repete o que eu disse")
                || joined.equals("repete o que eu falei")
                || joined.equals("fala de novo")
                || joined.equals("repete isso")
                || joined.equals("repete")) {
            return recognized(Kind.REPEAT_LAST, heard, joined,
                    "", "", 1);
        }
        if (norm.isEmpty()) return null;
        String verb = norm.get(0);
        boolean repeatVerb = verb.equals("repete")
                || verb.equals("repetir");
        boolean speakVerb = repeatVerb || verb.equals("fala")
                || verb.equals("falar") || verb.equals("diga")
                || verb.equals("diz") || verb.equals("dizer");
        if (!speakVerb) return null;
        int from = 1;
        if (from < norm.size() && norm.get(from).equals("que")) from++;
        if (from >= norm.size()) {
            if (repeatVerb) {
                return recognized(Kind.REPEAT_LAST, heard, joined,
                        "", "", 1);
            }
            return ambiguous(heard, joined,
                    "Falar o qu\u00ea? Fala por exemplo: diga "
                    + "boa noite.");
        }
        List<String> argNorm = norm.subList(from, norm.size());
        List<String> argOrig = orig.subList(
                Math.min(from, orig.size()), orig.size());
        return recognized(Kind.SPEAK, heard, joined, join(argNorm),
                join(argOrig), 1);
    }

    /** Command families present, for multi-command detection. */
    private static Set<String> familiesOf(String joined,
                                          List<String> norm) {
        Set<String> f = new HashSet<>();
        String pad = " " + joined + " ";
        if (hasAny(norm, "home", "inicio")
                || pad.contains(" tela inicial ")
                || pad.contains(" menu principal ")) f.add("home");
        if (hasAny(norm, "voltar", "volta", "retorna", "retornar")) {
            f.add("back");
        }
        if (pad.contains(" volume mais ")
                || pad.contains(" mais volume ")
                || hasAny(norm, "aumenta", "aumentar")
                || pad.contains(" mais alto ")
                || pad.contains(" volume alto ")) f.add("vol_up");
        if (pad.contains(" volume menos ")
                || pad.contains(" menos volume ")
                || hasAny(norm, "abaixa", "abaixar", "diminui",
                        "diminuir")
                || pad.contains(" mais baixo ")
                || pad.contains(" volume baixo ")) f.add("vol_down");
        if (hasAny(norm, "mudo", "silencia", "silenciar", "muta",
                "mutar", "desmuta", "desmutar")
                || pad.contains(" sem som ")
                || pad.contains(" desliga o som ")
                || pad.contains(" liga o som ")) f.add("mute");
        if (hasAny(norm, "pausa", "pausar", "congela", "stop")) {
            f.add("pause");
        }
        if (hasAny(norm, "play", "retoma", "retomar", "continua",
                "continuar", "reproduz", "despausa")) f.add("play");
        if (hasAny(norm, "abre", "abrir", "abra", "inicia",
                "iniciar", "lanca")) f.add("open");
        if (hasAny(norm, "transmitir", "transmite", "espelhar",
                "espelha", "compartilhar", "transmissao")
                && norm.contains("tela")) {
            f.add("transmit");
        }
        if (pad.contains(" para cima ") || pad.contains(" para baixo ")
                || pad.contains(" para esquerda ")
                || pad.contains(" para direita ")
                || hasAny(norm, "clica", "confirma", "seleciona")) {
            f.add("dpad");
        }
        return f;
    }

    /** Whole-utterance simple commands; null when not one. */
    private static Kind matchSimple(List<String> core,
                                    String joined) {
        // Volume with direction words.
        if (isVolumeUp(core, joined)) return Kind.VOLUME_UP;
        if (isVolumeDown(core, joined)) return Kind.VOLUME_DOWN;
        if (onlyFiller(core, "mudo", "silencia", "silenciar",
                "muta", "mutar", "som", "sem", "desliga")
                && (core.contains("mudo") || core.contains("silencia")
                        || core.contains("silenciar")
                        || core.contains("muta")
                        || joined.contains("sem som")
                        || joined.contains("desliga o som"))) {
            return Kind.MUTE;
        }
        if (onlyFiller(core, "desmuta", "desmutar", "mudo", "tira",
                "som", "com", "liga")
                && (core.contains("desmuta")
                        || core.contains("desmutar")
                        || joined.contains("tira o mudo")
                        || joined.contains("com som")
                        || joined.contains("liga o som"))) {
            return Kind.UNMUTE;
        }
        if (onlyFiller(core, "home", "inicio", "tela", "inicial",
                "menu", "principal")
                && hasAny(core, "home", "inicio", "inicial",
                        "principal")) {
            return Kind.HOME;
        }
        if (onlyFiller(core, "voltar", "volta", "retorna",
                "retornar", "anterior")
                && hasAny(core, "voltar", "volta", "retorna",
                        "retornar")) {
            return Kind.BACK;
        }
        if (onlyFiller(core, "pausa", "pausar", "para", "parar",
                "congela", "stop", "video", "filme")
                && hasAny(core, "pausa", "pausar", "para", "parar",
                        "congela", "stop")) {
            return Kind.PAUSE;
        }
        if (onlyFiller(core, "play", "retoma", "retomar",
                "continua", "continuar", "reproduz", "reproduzir",
                "despausa", "video", "filme")
                && hasAny(core, "play", "retoma", "retomar",
                        "continua", "continuar", "reproduz",
                        "reproduzir", "despausa")) {
            return Kind.PLAY;
        }
        if (hasAny(core, "transmitir", "transmite", "espelhar",
                "espelha", "compartilhar", "transmissao")
                && onlyFiller(core, "transmitir", "transmite",
                        "espelhar", "espelha", "compartilhar",
                        "transmissao", "tela")) {
            return Kind.TRANSMIT_SCREEN;
        }
        if (onlyFiller(core, "seta", "para", "cima")
                && core.contains("cima")) return Kind.UP;
        if (onlyFiller(core, "seta", "para", "baixo")
                && core.contains("baixo")) return Kind.DOWN;
        if (onlyFiller(core, "seta", "para", "esquerda")
                && core.contains("esquerda")) return Kind.LEFT;
        if (onlyFiller(core, "seta", "para", "direita")
                && core.contains("direita")) return Kind.RIGHT;
        if (onlyFiller(core, "ok", "clica", "clicar", "confirma",
                "confirmar", "seleciona", "selecionar", "enter")
                && hasAny(core, "ok", "clica", "clicar", "confirma",
                        "confirmar", "seleciona", "selecionar",
                        "enter")) {
            return Kind.OK;
        }
        return null;
    }

    private static boolean isVolumeUp(List<String> core,
                                      String joined) {
        boolean cue = joined.contains("volume mais")
                || joined.contains("mais volume")
                || joined.contains("mais alto")
                || joined.contains("volume alto")
                || hasAny(core, "aumenta", "aumentar")
                || (hasAny(core, "sobe", "subir", "levanta",
                        "levantar")
                        && hasAny(core, "volume", "som"));
        return cue && onlyFiller(core, "volume", "som", "mais",
                "alto", "aumenta", "aumentar", "sobe", "subir",
                "levanta", "levantar", "muito", "pouco");
    }

    private static boolean isVolumeDown(List<String> core,
                                        String joined) {
        boolean cue = joined.contains("volume menos")
                || joined.contains("menos volume")
                || joined.contains("mais baixo")
                || joined.contains("volume baixo")
                || hasAny(core, "abaixa", "abaixar", "diminui",
                        "diminuir", "baixa", "baixar")
                || (hasAny(core, "desce", "descer")
                        && hasAny(core, "volume", "som"));
        // "para baixo" is the D-pad, never volume.
        if (joined.contains("para baixo")
                && !core.contains("volume")
                && !core.contains("som")) {
            return false;
        }
        return cue && onlyFiller(core, "volume", "som", "menos",
                "mais", "baixo", "abaixa", "abaixar", "diminui",
                "diminuir", "baixa", "baixar", "desce", "descer",
                "muito", "pouco");
    }

    /** Clarification for known-but-incomplete utterances. */
    private static String clarificationFor(String joined,
                                           List<String> core) {
        if (joined.equals("volume") || joined.equals("som")) {
            return "Volume para mais ou para menos? Fala por "
                    + "exemplo: volume mais.";
        }
        if (joined.equals("musica") || joined.equals("musicas")
                || joined.equals("toca") || joined.equals("tocar")) {
            return "Quer as M\u00fasicas boas ou retomar o que "
                    + "estava tocando? Fala \u201cm\u00fasicas "
                    + "boas\u201d ou \u201cretoma\u201d.";
        }
        if (joined.equals("sair") || joined.equals("sai")
                || joined.equals("fecha") || joined.equals("fechar")) {
            return "Sair eu n\u00e3o executo sem saber de onde. "
                    + "Quer voltar ou ir para a Home?";
        }
        if (joined.equals("tela")) {
            return "Tela inicial ou transmitir a tela? Fala "
                    + "\u201chome\u201d ou \u201ctransmitir "
                    + "tela\u201d.";
        }
        if (joined.equals("sobe") || joined.equals("subir")
                || joined.equals("desce") || joined.equals("descer")) {
            return "Subir o volume ou a seta? Fala \u201cvolume "
                    + "mais\u201d ou \u201cpara cima\u201d.";
        }
        if (hasAny(core, "volta", "voltar")
                && hasAny(core, "video", "filme")) {
            return "Voltar de tela ou voltar o v\u00eddeo? Para "
                    + "voltar de tela, fala s\u00f3 \u201cvoltar"
                    + "\u201d.";
        }
        return null;
    }

    // -------------------------------------- absolute volume %

    private static final String[] UNITS = {
            "zero", "um", "dois", "tres", "quatro", "cinco",
            "seis", "sete", "oito", "nove", "dez", "onze", "doze",
            "treze", "catorze", "quinze", "dezesseis", "dezessete",
            "dezoito", "dezenove"};
    private static final String[] TENS = {
            "", "", "vinte", "trinta", "quarenta", "cinquenta",
            "sessenta", "setenta", "oitenta", "noventa"};

    /**
     * "volume 40" / "coloca o volume em quarenta" / "abaixa pra
     * dez por cento" -> VOLUME_SET percent. Null when the
     * utterance is not this shape at all; ambiguous (spoken
     * refusal, no execution) when it is this shape but the
     * percent is outside 0..100.
     */
    private static Result parseVolumeSet(String heard, String joined,
                                         List<String> norm) {
        List<String> t = new ArrayList<>(norm);
        boolean verb = false;
        if (!t.isEmpty() && hasAny(t.subList(0, 1), "coloca",
                "colocar", "poe", "bota", "botar", "deixa",
                "deixar", "ajusta", "ajustar", "muda", "mudar",
                "define", "definir", "abaixa", "abaixar", "baixa",
                "baixar", "diminui", "diminuir", "aumenta",
                "aumentar", "sobe", "subir")) {
            verb = true;
            t.remove(0);
        }
        if (!t.isEmpty() && t.get(0).equals("o")) t.remove(0);
        boolean named = false;
        if (!t.isEmpty() && (t.get(0).equals("volume")
                || t.get(0).equals("som"))) {
            named = true;
            t.remove(0);
        }
        if (!named && !verb) return null;
        if (!named) {
            // Verb-only form needs the target marker: "abaixa pra
            // 40". Without it ("abaixa") it is the step command.
            if (t.isEmpty() || !hasAny(t.subList(0, 1), "pra",
                    "para", "em")) return null;
        }
        if (!t.isEmpty() && hasAny(t.subList(0, 1), "pra", "para",
                "em", "no", "na")) {
            t.remove(0);
        }
        if (!t.isEmpty() && t.get(0).equals("o")) t.remove(0);
        if (t.size() >= 2 && t.get(t.size() - 2).equals("por")
                && t.get(t.size() - 1).equals("cento")) {
            t = new ArrayList<>(t.subList(0, t.size() - 2));
        }
        if (t.isEmpty()) return null;
        Integer value = parsePercentNumber(t);
        if (value == null) return null;
        if (value < 0 || value > 100) {
            return ambiguous(heard, joined,
                    "Volume vai de zero a cem por cento. Fala por "
                    + "exemplo: volume quarenta.");
        }
        return new Result(Kind.VOLUME_SET, true, false, heard,
                joined, "", "", 1, "", value);
    }

    /**
     * Whole-token-list number: digits, or Portuguese words up to
     * cem ("quarenta e cinco"). "cento e X" parses above 100 so
     * the caller refuses it out loud. Null when not a number.
     */
    static Integer parsePercentNumber(List<String> t) {
        if (t == null || t.isEmpty()) return null;
        if (t.size() == 1 && t.get(0).matches("[0-9]+")) {
            try {
                return Integer.parseInt(t.get(0));
            } catch (NumberFormatException e) {
                return 101; // huge digit string: out of range
            }
        }
        if (t.size() == 1 && t.get(0).equals("cem")) return 100;
        int total = 0;
        int i = 0;
        if (t.get(0).equals("cento")) {
            total = 100;
            i = 1;
            if (i < t.size() && t.get(i).equals("e")) i++;
            if (i >= t.size()) return null;
        }
        for (int d = 2; d < TENS.length; d++) {
            if (t.get(i).equals(TENS[d])) {
                total += d * 10;
                i++;
                if (i == t.size()) return total;
                if (t.get(i).equals("e")) i++;
                if (i >= t.size()) return null;
                Integer unit = unitValue(t.get(i));
                if (unit == null || unit == 0 || unit > 9) {
                    return null;
                }
                total += unit;
                i++;
                return i == t.size() ? total : null;
            }
        }
        Integer unit = unitValue(t.get(i));
        if (unit == null) return null;
        total += unit;
        i++;
        return i == t.size() ? total : null;
    }

    private static Integer unitValue(String token) {
        for (int i = 0; i < UNITS.length; i++) {
            if (UNITS[i].equals(token)) return i;
        }
        if (token.equals("uma")) return 1;
        if (token.equals("duas")) return 2;
        if (token.equals("quatorze")) return 14;
        if (token.equals("dezasseis")) return 16;
        if (token.equals("dezassete")) return 17;
        return null;
    }

    private static final String[] NUMBER_WORDS = {
            "zero", "um", "dois", "tres", "quatro", "cinco",
            "seis", "sete", "oito", "nove", "dez"};

    private static int extractCount(List<String> norm) {
        for (String token : norm) {
            if (token.matches("[0-9]+")) {
                try {
                    return Math.max(1, Math.min(10,
                            Integer.parseInt(token)));
                } catch (NumberFormatException ignored) {}
            }
            for (int i = 2; i < NUMBER_WORDS.length; i++) {
                if (token.equals(NUMBER_WORDS[i])) return i;
            }
            if (token.equals("duas")) return 2;
        }
        if (norm.contains("muito")) return 3;
        return 1;
    }

    private static void removeCountWords(List<String> core) {
        core.removeAll(Arrays.asList(NUMBER_WORDS));
        core.remove("duas");
        for (int i = core.size() - 1; i >= 0; i--) {
            if (core.get(i).matches("[0-9]+")) core.remove(i);
        }
    }

    private static void stripAffixes(List<String> norm,
                                     List<String> orig) {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String[] prefix : PREFIXES) {
                if (startsWith(norm, prefix)
                        && norm.size() > prefix.length) {
                    for (int i = 0; i < prefix.length; i++) {
                        norm.remove(0);
                        if (!orig.isEmpty()) orig.remove(0);
                    }
                    changed = true;
                    break;
                }
            }
            for (String[] suffix : SUFFIXES) {
                if (endsWith(norm, suffix)
                        && norm.size() > suffix.length) {
                    for (int i = 0; i < suffix.length; i++) {
                        norm.remove(norm.size() - 1);
                        if (!orig.isEmpty()) {
                            orig.remove(orig.size() - 1);
                        }
                    }
                    changed = true;
                    break;
                }
            }
        }
    }

    private static boolean startsWith(List<String> list,
                                      String[] prefix) {
        if (list.size() < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (!list.get(i).equals(prefix[i])) return false;
        }
        return true;
    }

    private static boolean endsWith(List<String> list,
                                    String[] suffix) {
        if (list.size() < suffix.length) return false;
        int at = list.size() - suffix.length;
        for (int i = 0; i < suffix.length; i++) {
            if (!list.get(at + i).equals(suffix[i])) return false;
        }
        return true;
    }

    /** Every token is filler or one of the allowed words. */
    private static boolean onlyFiller(List<String> core,
                                      String... allowed) {
        Set<String> ok = new HashSet<>(Arrays.asList(allowed));
        for (String token : core) {
            if (!FILLER.contains(token) && !ok.contains(token)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasAny(List<String> list,
                                  String... words) {
        for (String w : words) if (list.contains(w)) return true;
        return false;
    }

    private static int indexOfAny(List<String> list,
                                  String... words) {
        for (int i = 0; i < list.size(); i++) {
            for (String w : words) {
                if (list.get(i).equals(w)) return i;
            }
        }
        return -1;
    }

    private static String join(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p == null || p.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(p);
        }
        return sb.toString();
    }

    private static Result recognized(Kind kind, String heard,
                                     String joined, String argument,
                                     String argumentDisplay,
                                     int count) {
        return new Result(kind, true, false, heard, joined,
                argument, argumentDisplay, count, "");
    }

    private static Result ambiguous(String heard, String joined,
                                    String clarification) {
        return new Result(Kind.NONE, false, true, heard, joined,
                "", "", 1, clarification);
    }
}
