package com.thedrackjesus.jarvislauncher;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;

/**
 * Parser deterministico dos comandos de voz INSTANTANEOS locais do
 * projetor (puro, sem Android, testavel em JVM). O parser completo
 * fica no Remote; aqui so o vocabulario que o projetor executa na
 * hora, reusando os caminhos de acao existentes do LanServer.
 *
 * Regra de ouro: comando nao reconhecido NUNCA vira chute. Retorna
 * kind=NONE e o LanServer devolve o texto entendido para o Remote
 * falar/resolver. Nome de app ambiguo idem (matchApp devolve os
 * candidatos, quem chama pergunta).
 *
 * Vocabulario (wire names do campo "command" na resposta):
 *   home, back, ok, nav_up, nav_down, nav_left, nav_right,
 *   volume_up, volume_down, volume_mute, volume_unmute,
 *   pause, resume, open_app (arg = nome falado), musicas_boas,
 *   stop_speaking, none
 *
 * Nao ha parser de comandos no Jarvis_Xerife desktop para espelhar
 * (o endpoint de voz de la e STT -> orquestrador, sem vocabulario
 * deterministico); este e o vocabulario minimo definido aqui.
 */
final class VoiceCommand {
    private VoiceCommand() {}

    enum Kind {
        NONE("none"), HOME("home"), BACK("back"), OK("ok"),
        NAV_UP("nav_up"), NAV_DOWN("nav_down"),
        NAV_LEFT("nav_left"), NAV_RIGHT("nav_right"),
        VOLUME_UP("volume_up"), VOLUME_DOWN("volume_down"),
        VOLUME_MUTE("volume_mute"), VOLUME_UNMUTE("volume_unmute"),
        PAUSE("pause"), RESUME("resume"),
        OPEN_APP("open_app"), MUSICAS_BOAS("musicas_boas"),
        STOP_SPEAKING("stop_speaking");

        final String wire;

        Kind(String wire) {
            this.wire = wire;
        }
    }

    static final class Parsed {
        final Kind kind;
        final String arg;         // nome do app (open_app) ou ""
        final int repeat;         // passos de volume (1..5)
        final String normalized;  // texto normalizado que casou

        Parsed(Kind kind, String arg, int repeat, String normalized) {
            this.kind = kind;
            this.arg = arg;
            this.repeat = repeat;
            this.normalized = normalized;
        }

        boolean recognized() {
            return kind != Kind.NONE;
        }
    }

    /** Minusculas, sem acento, sem pontuacao, espacos colapsados. */
    static String normalize(String raw) {
        if (raw == null) return "";
        String s = Normalizer.normalize(raw, Normalizer.Form.NFD)
                .replaceAll("\\p{Mn}+", "")
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9 ]+", " ")
                .replaceAll(" +", " ")
                .trim();
        return s;
    }

    /** Tira wake word e cortesias das pontas ("ei jarvis, ... por favor"). */
    private static String stripFraming(String n) {
        String s = n;
        String[] prefixes = {"ei jarvis ", "oi jarvis ", "ok jarvis ",
                "jarvis ", "por favor "};
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String p : prefixes) {
                if (s.startsWith(p)) {
                    s = s.substring(p.length()).trim();
                    changed = true;
                }
            }
            if (s.endsWith(" por favor")) {
                s = s.substring(0, s.length() - " por favor".length()).trim();
                changed = true;
            }
        }
        return s;
    }

    static Parsed parse(String rawText) {
        String n = stripFraming(normalize(rawText));
        if (n.isEmpty()) return new Parsed(Kind.NONE, "", 1, n);

        // Musicas boas antes de open_app/resume: "toca musicas boas"
        // e "abre musicas boas" sao a playlist, nao um app.
        if (n.equals("musicas boas")
                || n.endsWith(" musicas boas")
                        && startsWithAny(n, "toca ", "tocar ", "abre ",
                                "abrir ", "coloca ", "poe ", "bota ",
                                "quero ouvir ", "quero ")) {
            return new Parsed(Kind.MUSICAS_BOAS, "", 1, n);
        }

        // Parar de falar antes de pause: "para de falar" nao pausa video.
        if (oneOf(n, "para de falar", "pare de falar", "cala a boca",
                "cale a boca", "fica quieto", "fique quieto",
                "para de falar jarvis")) {
            return new Parsed(Kind.STOP_SPEAKING, "", 1, n);
        }

        if (oneOf(n, "home", "inicio", "tela inicial", "menu principal",
                "vai pra home", "vai para home", "ir pra home",
                "ir para home", "volta pra home", "volta para home",
                "voltar pra home", "voltar para home",
                "vai pro inicio", "vai para o inicio",
                "volta pro inicio", "volta para o inicio")) {
            return new Parsed(Kind.HOME, "", 1, n);
        }
        if (oneOf(n, "voltar", "volta", "retornar", "retorna",
                "volta atras", "voltar atras")) {
            return new Parsed(Kind.BACK, "", 1, n);
        }
        if (oneOf(n, "ok", "confirma", "confirmar", "clica", "clicar",
                "seleciona", "selecionar", "enter", "aperta ok")) {
            return new Parsed(Kind.OK, "", 1, n);
        }
        if (oneOf(n, "pra cima", "para cima", "cima", "sobe",
                "vai pra cima", "vai para cima")) {
            return new Parsed(Kind.NAV_UP, "", 1, n);
        }
        if (oneOf(n, "pra baixo", "para baixo", "baixo", "desce",
                "vai pra baixo", "vai para baixo")) {
            return new Parsed(Kind.NAV_DOWN, "", 1, n);
        }
        if (oneOf(n, "pra esquerda", "para esquerda", "esquerda",
                "vai pra esquerda", "vai para esquerda")) {
            return new Parsed(Kind.NAV_LEFT, "", 1, n);
        }
        if (oneOf(n, "pra direita", "para direita", "direita",
                "vai pra direita", "vai para direita")) {
            return new Parsed(Kind.NAV_RIGHT, "", 1, n);
        }

        // Volume com repeticao opcional ("aumenta o volume 3 vezes").
        int repeat = repeatCount(n);
        String base = stripRepeat(n);
        if (oneOf(base, "aumenta o volume", "aumentar o volume",
                "aumenta volume", "sobe o volume", "subir o volume",
                "mais volume", "volume mais", "volume pra cima",
                "volume para cima", "aumenta o som", "mais som")) {
            return new Parsed(Kind.VOLUME_UP, "", repeat, n);
        }
        if (oneOf(base, "abaixa o volume", "abaixar o volume",
                "diminui o volume", "diminuir o volume",
                "baixa o volume", "menos volume", "volume menos",
                "volume pra baixo", "volume para baixo",
                "abaixa o som", "menos som")) {
            return new Parsed(Kind.VOLUME_DOWN, "", repeat, n);
        }
        if (oneOf(n, "mudo", "mutar", "silencia", "silenciar",
                "tira o som", "sem som", "volume zero")) {
            return new Parsed(Kind.VOLUME_MUTE, "", 1, n);
        }
        if (oneOf(n, "desmutar", "volta o som", "com som",
                "tira o mudo", "desliga o mudo")) {
            return new Parsed(Kind.VOLUME_UNMUTE, "", 1, n);
        }

        if (oneOf(n, "pausa", "pausar", "pausa o video",
                "pausar o video", "para o video", "parar o video",
                "pausa ai", "espera ai")) {
            return new Parsed(Kind.PAUSE, "", 1, n);
        }
        if (oneOf(n, "continua", "continuar", "retoma", "retomar",
                "play", "toca", "tocar", "reproduz", "reproduzir",
                "continua o video", "volta o video", "despausa")) {
            return new Parsed(Kind.RESUME, "", 1, n);
        }

        // Abrir app por nome: verbo + nome falado (resto da frase).
        String[] openVerbs = {"abre ", "abrir ", "abra ", "lanca ",
                "inicia ", "iniciar ", "entra no ", "entra na ",
                "entra em ", "vai pro ", "vai para o ", "vai pra ",
                "vai para a "};
        for (String verb : openVerbs) {
            if (n.startsWith(verb)) {
                String arg = stripArticle(n.substring(verb.length()).trim());
                if (!arg.isEmpty() && arg.length() <= 60) {
                    return new Parsed(Kind.OPEN_APP, arg, 1, n);
                }
                return new Parsed(Kind.NONE, "", 1, n);
            }
        }

        return new Parsed(Kind.NONE, "", 1, n);
    }

    private static String stripArticle(String s) {
        String[] articles = {"o ", "a ", "os ", "as ", "um ", "uma "};
        for (String a : articles) {
            if (s.startsWith(a)) return s.substring(a.length()).trim();
        }
        return s;
    }

    private static boolean oneOf(String n, String... options) {
        for (String o : options) {
            if (n.equals(o)) return true;
        }
        return false;
    }

    private static boolean startsWithAny(String n, String... prefixes) {
        for (String p : prefixes) {
            if (n.startsWith(p)) return true;
        }
        return false;
    }

    /** "3 vezes" / "tres vezes" no fim; padrao 1, teto 5. */
    private static int repeatCount(String n) {
        String[] words = {"uma", "duas", "tres", "quatro", "cinco"};
        for (int i = 0; i < words.length; i++) {
            if (n.endsWith(" " + words[i] + " vezes")
                    || n.endsWith(" " + words[i] + " vez")) {
                return i + 1;
            }
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile(" ([1-9]) vezes?$").matcher(n);
        if (m.find()) {
            return Math.min(5, Integer.parseInt(m.group(1)));
        }
        return 1;
    }

    private static String stripRepeat(String n) {
        return n.replaceAll(
                " (uma|duas|tres|quatro|cinco|[1-9]) vezes?$", "").trim();
    }

    /**
     * Casa o nome falado com os rotulos dos apps lancaveis.
     * Retorna: indice do app; -1 nenhum; -2 ambiguo (candidates
     * recebe os rotulos empatados). Nunca chuta entre dois apps.
     * Pontuacao: exato > comeca-com > contem > todos os tokens.
     */
    static int matchApp(String spokenArg, List<String> labels,
                        List<String> candidatesOut) {
        String arg = normalize(spokenArg);
        if (arg.isEmpty() || labels == null) return -1;
        int bestScore = 0;
        int bestIndex = -1;
        boolean tie = false;
        for (int i = 0; i < labels.size(); i++) {
            String label = normalize(labels.get(i));
            if (label.isEmpty()) continue;
            int score = 0;
            if (label.equals(arg)) score = 100;
            else if (label.startsWith(arg + " ")) score = 80;
            else if (label.contains(arg)) score = 60;
            else if (allTokensIn(arg, label)) score = 40;
            if (score == 0) continue;
            if (score > bestScore) {
                bestScore = score;
                bestIndex = i;
                tie = false;
                if (candidatesOut != null) {
                    candidatesOut.clear();
                    candidatesOut.add(labels.get(i));
                }
            } else if (score == bestScore) {
                tie = true;
                if (candidatesOut != null
                        && !candidatesOut.contains(labels.get(i))) {
                    candidatesOut.add(labels.get(i));
                }
            }
        }
        if (bestIndex < 0) return -1;
        return tie ? -2 : bestIndex;
    }

    private static boolean allTokensIn(String arg, String label) {
        for (String token : arg.split(" ")) {
            if (token.length() >= 2 && !label.contains(token)) return false;
        }
        return true;
    }
}
