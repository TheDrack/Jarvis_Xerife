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
        VOLUME_SET("volume_set"),
        VOLUME_MUTE("volume_mute"), VOLUME_UNMUTE("volume_unmute"),
        PAUSE("pause"), RESUME("resume"),
        NEXT("next"), PREV("prev"),
        OPEN_APP("open_app"), PLAY_MEDIA("play_media"),
        MUSICAS_BOAS("musicas_boas"),
        STOP_SPEAKING("stop_speaking"),
        PROFILE_ADULT("profile_adult"),
        PROFILE_KIDS("profile_kids"),
        PROFILE_PICKER("profile_picker"),
        SCREEN_BLANK("screen_blank"), SCREEN_WAKE("screen_wake"),
        POWER_OFF("power_off");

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
        final int percent;        // volume absoluto 0..100, ou -1
        // Forma de volume absoluto fora de 0..100: nao executa,
        // quem chama recusa falando (nunca chute).
        final boolean percentOutOfRange;

        Parsed(Kind kind, String arg, int repeat, String normalized) {
            this(kind, arg, repeat, normalized, -1, false);
        }

        Parsed(Kind kind, String arg, int repeat, String normalized,
               int percent, boolean percentOutOfRange) {
            this.kind = kind;
            this.arg = arg;
            this.repeat = repeat;
            this.normalized = normalized;
            this.percent = percent;
            this.percentOutOfRange = percentOutOfRange;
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

        // Power/Sleep (Comandante, 30/12/2026): "desliga" simples e
        // blank reversivel; Power verdadeiro so com frase distinta
        // ("desliga no power"), confirmada por quem chamou. "Desliga
        // o som" e mudo, nunca power. Escopo power no LanServer:
        // DOT sem power recebe scope_denied declarado.
        if (oneOf(n, "desliga o som", "desligar o som")) {
            return new Parsed(Kind.VOLUME_MUTE, "", 1, n);
        }
        if (oneOf(n, "desliga no power", "desligar no power",
                "desliga pelo power", "desligar pelo power",
                "desliga o projetor no power",
                "desligar o projetor no power",
                "aperta o power", "apertar o power")) {
            return new Parsed(Kind.POWER_OFF, "", 1, n);
        }
        if (oneOf(n, "desliga", "desligar", "desliga o projetor",
                "desligar o projetor", "apaga a tela",
                "apagar a tela", "desliga a tela")) {
            return new Parsed(Kind.SCREEN_BLANK, "", 1, n);
        }
        if (oneOf(n, "liga o projetor", "ligar o projetor",
                "liga a tela", "acorda o projetor", "acorda")) {
            return new Parsed(Kind.SCREEN_WAKE, "", 1, n);
        }

        // Perfil do YouTube (historico do Remote, 26-30/12/2026):
        // "abre no meu perfil sai do YouTube Kids" virou tocar isso
        // no YouTube e "troca pro perfil kids" nao existia aqui.
        // Perfil e comando de perfil, antes de midia/abrir app.
        if (n.contains("sai do youtube kids")
                || n.contains("sair do youtube kids")
                || n.contains("meu perfil")) {
            return new Parsed(Kind.PROFILE_ADULT, "", 1, n);
        }
        if (n.contains("perfil kids")) {
            return new Parsed(Kind.PROFILE_KIDS, "", 1, n);
        }
        if (oneOf(n, "quem esta assistindo", "troca de perfil",
                "muda de perfil", "troca o perfil",
                "mudar de perfil", "trocar de perfil")) {
            return new Parsed(Kind.PROFILE_PICKER, "", 1, n);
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

        // Volume absoluto percentual ("volume 40" = 40%, numero
        // por extenso ate cem), espelho do parser do Remote.
        Parsed volumeSet = parseVolumeSet(n);
        if (volumeSet != null) return volumeSet;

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
                "tira o som", "sem som")) {
            return new Parsed(Kind.VOLUME_MUTE, "", 1, n);
        }
        if (oneOf(n, "desmutar", "volta o som", "com som",
                "tira o mudo", "desliga o mudo")) {
            return new Parsed(Kind.VOLUME_UNMUTE, "", 1, n);
        }

        if (oneOf(n, "pausa", "pausar", "pausa o video",
                "pausar o video", "para o video", "parar o video",
                "pausa ai", "espera ai", "pause",
                "aperte o pause", "aperta o pause",
                "aperte pause", "aperta pause")) {
            return new Parsed(Kind.PAUSE, "", 1, n);
        }
        if (oneOf(n, "proximo", "proximo video", "seguinte",
                "video seguinte", "proxima", "passa o video",
                "pula o video", "avanca o video")) {
            return new Parsed(Kind.NEXT, "", 1, n);
        }
        if (oneOf(n, "anterior", "video anterior", "volta o video anterior",
                "video de antes")) {
            return new Parsed(Kind.PREV, "", 1, n);
        }
        // "aperte o play" caiu em fala livre no historico do
        // Remote: play/pause e sempre comando deterministico.
        if (oneOf(n, "continua", "continuar", "retoma", "retomar",
                "play", "toca", "tocar", "reproduz", "reproduzir",
                "continua o video", "volta o video", "despausa",
                "aperte o play", "aperta o play", "aperte play",
                "aperta play", "da play", "solta o play",
                "toca o play", "aperte o botao play")) {
            return new Parsed(Kind.RESUME, "", 1, n);
        }

        // Midia: "coloca/toca/poe X" e "abrir X no YouTube" e
        // conteudo, nao aplicativo (caso real 26/12/2026: "coloca a
        // Galinha Pintadinha" virou busca de app e falhou). Busca e
        // toca no YouTube do projetor; metodo cristalizado
        // parametrizado "tocar <conteudo> no YouTube" (ADR-015).
        String[] mediaVerbs = {"coloca ", "colocar ", "toca ",
                "tocar ", "poe ", "bota ", "botar ",
                "quero ouvir ", "quero assistir "};
        for (String verb : mediaVerbs) {
            if (n.startsWith(verb)) {
                String arg = stripArticle(
                        n.substring(verb.length()).trim());
                arg = stripYoutubeSuffix(arg);
                // Referencia vaga ("toca aquela musica do filme")
                // nao e conteudo identificavel: nao vira chute
                // cristalizado, cai para o cerebro com contexto.
                if (startsWithAny(arg, "aquela ", "aquele ",
                        "essa ", "esse ", "isso", "aquilo")) {
                    return new Parsed(Kind.NONE, "", 1, n);
                }
                if (!arg.isEmpty() && arg.length() <= 80) {
                    return new Parsed(Kind.PLAY_MEDIA, arg, 1, n);
                }
                return new Parsed(Kind.NONE, "", 1, n);
            }
        }

        // Abrir app por nome: verbo + nome falado (resto da frase).
        // "abrir X no YouTube" e midia, nao app chamado "X no youtube".
        String[] openVerbs = {"abre ", "abrir ", "abra ", "lanca ",
                "inicia ", "iniciar ", "entra no ", "entra na ",
                "entra em ", "vai pro ", "vai para o ", "vai pra ",
                "vai para a "};
        for (String verb : openVerbs) {
            if (n.startsWith(verb)) {
                String arg = stripArticle(n.substring(verb.length()).trim());
                String media = stripYoutubeSuffix(arg);
                if (!media.equals(arg) && !media.isEmpty()
                        && media.length() <= 80) {
                    return new Parsed(Kind.PLAY_MEDIA, media, 1, n);
                }
                if (!arg.isEmpty() && arg.length() <= 60) {
                    return new Parsed(Kind.OPEN_APP, arg, 1, n);
                }
                return new Parsed(Kind.NONE, "", 1, n);
            }
        }

        return new Parsed(Kind.NONE, "", 1, n);
    }

    static String stripYoutubeSuffix(String arg) {
        String[] suffixes = {" no youtube tv", " no youtube",
                " pelo youtube", " no yt"};
        for (String suffix : suffixes) {
            if (arg.endsWith(suffix)) {
                return stripArticle(arg.substring(
                        0, arg.length() - suffix.length()).trim());
            }
        }
        return arg;
    }

    // ---- volume absoluto percentual (espelho do Remote) ----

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
     * dez por cento" -> VOLUME_SET. Null se nao e essa forma;
     * NONE com percentOutOfRange se e a forma mas fora de 0..100.
     */
    private static Parsed parseVolumeSet(String n) {
        java.util.List<String> t = new java.util.ArrayList<>(
                java.util.Arrays.asList(n.split(" ")));
        boolean verb = false;
        if (!t.isEmpty() && oneOf(t.get(0), "coloca", "colocar",
                "poe", "bota", "botar", "deixa", "deixar", "ajusta",
                "ajustar", "muda", "mudar", "define", "definir",
                "abaixa", "abaixar", "baixa", "baixar", "diminui",
                "diminuir", "aumenta", "aumentar", "sobe", "subir")) {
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
        if (!named && (t.isEmpty() || !oneOf(t.get(0), "pra",
                "para", "em"))) {
            return null;
        }
        if (!t.isEmpty() && oneOf(t.get(0), "pra", "para", "em",
                "no", "na")) {
            t.remove(0);
        }
        if (!t.isEmpty() && t.get(0).equals("o")) t.remove(0);
        if (t.size() >= 2 && t.get(t.size() - 2).equals("por")
                && t.get(t.size() - 1).equals("cento")) {
            t = new java.util.ArrayList<>(
                    t.subList(0, t.size() - 2));
        }
        if (t.isEmpty()) return null;
        Integer value = parsePercentNumber(t);
        if (value == null) return null;
        if (value < 0 || value > 100) {
            return new Parsed(Kind.NONE, "", 1, n, value, true);
        }
        return new Parsed(Kind.VOLUME_SET, "", 1, n, value, false);
    }

    /** Digitos ou extenso ate cem; "cento e X" passa de 100. */
    static Integer parsePercentNumber(java.util.List<String> t) {
        if (t == null || t.isEmpty()) return null;
        if (t.size() == 1 && t.get(0).matches("[0-9]+")) {
            try {
                return Integer.parseInt(t.get(0));
            } catch (NumberFormatException e) {
                return 101;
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

    /** Percentual -> nivel da faixa real (max lido do aparelho). */
    static int percentToLevel(int percent, int maxLevel) {
        if (maxLevel <= 0) return 0;
        int p = Math.max(0, Math.min(100, percent));
        return (int) Math.round(p * (double) maxLevel / 100.0);
    }

    /** Nivel aplicado -> percentual inteiro p/ declarar. */
    static int levelToPercent(int level, int maxLevel) {
        if (maxLevel <= 0) return 0;
        int l = Math.max(0, Math.min(maxLevel, level));
        return (int) Math.round(l * 100.0 / maxLevel);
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
