package com.thedrackjesus.jarvisremotehid;

public final class VoiceCommandParserTest {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        System.out.println("ok - " + name);
    }

    private static VoiceCommandParser.Result p(String s) {
        return VoiceCommandParser.parse(s);
    }

    private static void kind(String utterance,
                             VoiceCommandParser.Kind expected) {
        VoiceCommandParser.Result r = p(utterance);
        check(r.recognized && !r.ambiguous && r.kind == expected,
                "\"" + utterance + "\" -> " + expected
                        + " (got " + r.kind + " rec=" + r.recognized
                        + " amb=" + r.ambiguous + ")");
    }

    private static void ambiguous(String utterance) {
        VoiceCommandParser.Result r = p(utterance);
        check(!r.recognized && r.ambiguous
                        && !r.clarification.isEmpty(),
                "\"" + utterance + "\" ambiguous with clarification");
    }

    private static void unknown(String utterance) {
        VoiceCommandParser.Result r = p(utterance);
        check(!r.recognized && !r.ambiguous
                        && r.kind == VoiceCommandParser.Kind.NONE,
                "\"" + utterance + "\" not recognized, no guess");
    }

    public static void main(String[] args) {
        // Normalization: case, accents, punctuation, affixes.
        check(VoiceCommandParser.normalize("  M\u00daSiCas   Boas! ")
                .equals("musicas boas"), "normalize folds accents/case");
        kind("VOLTAR!", VoiceCommandParser.Kind.BACK);
        kind("Jarvis, volta por favor", VoiceCommandParser.Kind.BACK);
        kind("quero voltar", VoiceCommandParser.Kind.BACK);
        kind("in\u00edcio", VoiceCommandParser.Kind.HOME);
        kind("home", VoiceCommandParser.Kind.HOME);
        kind("tela inicial", VoiceCommandParser.Kind.HOME);
        kind("volta pra home", VoiceCommandParser.Kind.HOME);
        kind("retorna", VoiceCommandParser.Kind.BACK);

        // Volume, with counts.
        kind("volume mais", VoiceCommandParser.Kind.VOLUME_UP);
        kind("aumenta o volume", VoiceCommandParser.Kind.VOLUME_UP);
        kind("mais alto", VoiceCommandParser.Kind.VOLUME_UP);
        kind("sobe o som", VoiceCommandParser.Kind.VOLUME_UP);
        kind("volume menos", VoiceCommandParser.Kind.VOLUME_DOWN);
        kind("abaixa o volume", VoiceCommandParser.Kind.VOLUME_DOWN);
        kind("diminui o som", VoiceCommandParser.Kind.VOLUME_DOWN);
        check(p("volume mais 3").count == 3, "digit count");
        check(p("aumenta o volume duas vezes").count == 2,
                "number-word count");
        check(p("abaixa muito o volume").count == 3,
                "muito means 3 steps");
        check(p("volume mais 99").count == 10, "count clamps to 10");
        kind("mudo", VoiceCommandParser.Kind.MUTE);
        kind("sem som", VoiceCommandParser.Kind.MUTE);
        kind("desliga o som", VoiceCommandParser.Kind.MUTE);
        kind("desmuta", VoiceCommandParser.Kind.UNMUTE);
        kind("tira o mudo", VoiceCommandParser.Kind.UNMUTE);
        kind("volta o som", VoiceCommandParser.Kind.UNMUTE);

        // Playback and D-pad.
        kind("pausa", VoiceCommandParser.Kind.PAUSE);
        kind("para o v\u00eddeo", VoiceCommandParser.Kind.PAUSE);
        kind("retoma", VoiceCommandParser.Kind.PLAY);
        kind("play", VoiceCommandParser.Kind.PLAY);
        kind("continua", VoiceCommandParser.Kind.PLAY);
        kind("para cima", VoiceCommandParser.Kind.UP);
        kind("para baixo", VoiceCommandParser.Kind.DOWN);
        kind("seta para a esquerda", VoiceCommandParser.Kind.LEFT);
        kind("para direita", VoiceCommandParser.Kind.RIGHT);
        kind("ok", VoiceCommandParser.Kind.OK);
        kind("confirma", VoiceCommandParser.Kind.OK);

        // Open app by name, musicas boas, transmit.
        VoiceCommandParser.Result open = p("abre o YouTube");
        check(open.kind == VoiceCommandParser.Kind.OPEN_APP
                && open.argument.equals("youtube")
                && open.argumentDisplay.equals("YouTube"),
                "open app keeps spoken name");
        check(p("quero abrir o prime video").argument
                .equals("prime video"), "open multi-word app");
        check(p("abre o aplicativo Netflix").argument
                .equals("netflix"), "open strips aplicativo");
        check(p("entra no YouCine").argument.equals("youcine"),
                "entra no <app>");
        kind("m\u00fasicas boas", VoiceCommandParser.Kind.MUSIC_GOOD);
        kind("toca as m\u00fasicas boas",
                VoiceCommandParser.Kind.MUSIC_GOOD);
        kind("abre m\u00fasicas boas",
                VoiceCommandParser.Kind.MUSIC_GOOD);
        kind("transmitir tela",
                VoiceCommandParser.Kind.TRANSMIT_SCREEN);
        kind("espelhar a tela",
                VoiceCommandParser.Kind.TRANSMIT_SCREEN);

        // Speak / repeat: argument is dictated, never executed.
        VoiceCommandParser.Result speak = p("diga boa noite");
        check(speak.kind == VoiceCommandParser.Kind.SPEAK
                && speak.argumentDisplay.equals("boa noite"),
                "diga <texto>");
        check(p("fala que volta pra home").kind
                == VoiceCommandParser.Kind.SPEAK,
                "dictated command words are speech, not execution");
        check(p("fala que n\u00e3o vou").argumentDisplay
                .equals("n\u00e3o vou"),
                "dictated negation is speech");
        check(p("repete boa noite").kind
                == VoiceCommandParser.Kind.SPEAK,
                "repete <texto> speaks the text");
        kind("repete", VoiceCommandParser.Kind.REPEAT_LAST);
        kind("repete isso", VoiceCommandParser.Kind.REPEAT_LAST);
        kind("fala de novo", VoiceCommandParser.Kind.REPEAT_LAST);
        kind("o que voc\u00ea disse",
                VoiceCommandParser.Kind.REPEAT_LAST);
        kind("para de falar",
                VoiceCommandParser.Kind.STOP_SPEAKING);
        kind("cala a boca", VoiceCommandParser.Kind.STOP_SPEAKING);

        // Ambiguous: clarification spoken, nothing executed.
        ambiguous("volume");
        ambiguous("m\u00fasica");
        ambiguous("toca");
        ambiguous("sair");
        ambiguous("tela");
        ambiguous("sobe");
        ambiguous("abre");
        ambiguous("abre o aplicativo");
        ambiguous("fala");
        ambiguous("volta o v\u00eddeo");
        ambiguous("volta e aumenta o volume");
        ambiguous("aumenta e abaixa o volume");
        ambiguous("pausa e volta");
        ambiguous("abre o youtube e o netflix");
        ambiguous("n\u00e3o pausa");
        ambiguous("desliga o projetor");
        ambiguous("liga o projetor");
        ambiguous("desliga");

        // Not recognized: heard text is reported back, no guess.
        unknown("");
        unknown("qual \u00e9 a previs\u00e3o do tempo");
        unknown("conta uma piada");
        unknown("volta para o youtube amanh\u00e3 cedo");
        check(p("conta uma piada").heard.equals("conta uma piada"),
                "heard text preserved for the spoken reply");

        // v5.5 absolute volume percent: digits, words, forms.
        check(p("volume 40").kind
                == VoiceCommandParser.Kind.VOLUME_SET
                && p("volume 40").percent == 40, "volume 40 = 40%");
        check(p("volume 10").percent == 10, "volume 10 = 10%");
        check(p("coloca o volume em 40").percent == 40,
                "coloca o volume em N");
        check(p("abaixa pra 40").percent == 40, "abaixa pra N");
        check(p("volume quarenta").percent == 40,
                "volume quarenta (extenso)");
        check(p("volume dez por cento").percent == 10,
                "volume dez por cento");
        check(p("volume quarenta e cinco").percent == 45,
                "extenso composto");
        check(p("volume cem").percent == 100, "volume cem");
        check(p("volume zero").percent == 0, "volume zero");
        check(p("volume 40").describe().contains("40%"),
                "describe declares percent");
        ambiguous("volume 150");
        ambiguous("volume cento e vinte");
        // Case/punctuation normalization never regresses.
        check(p("Volume 40").percent == 40, "Volume 40 maiuscula");
        check(p("VOLUME 10").percent == 10, "VOLUME 10 caixa alta");
        check(p("Volume quarenta.").percent == 40,
                "Volume quarenta. pontuacao");
        kind("VOLTAR", VoiceCommandParser.Kind.BACK);
        kind("M\u00fasicas Boas!", VoiceCommandParser.Kind.MUSIC_GOOD);
        // Regression: steps and mute unchanged.
        kind("volume mais", VoiceCommandParser.Kind.VOLUME_UP);
        kind("abaixa o volume", VoiceCommandParser.Kind.VOLUME_DOWN);
        kind("mudo", VoiceCommandParser.Kind.MUTE);

        // Midia cristalizada (ADR-015, caso real 26/12/2026).
        kind("coloca a Galinha Pintadinha",
                VoiceCommandParser.Kind.PLAY_MEDIA);
        check("galinha pintadinha".equals(
                p("coloca a Galinha Pintadinha").argument),
                "media arg");
        kind("Abrir Galinha Pintadinha no YouTube",
                VoiceCommandParser.Kind.PLAY_MEDIA);
        kind("abre o YouTube", VoiceCommandParser.Kind.OPEN_APP);
        kind("quero ouvir Galinha Pintadinha",
                VoiceCommandParser.Kind.PLAY_MEDIA);
        check("galinha pintadinha".equals(
                p("quero ouvir Galinha Pintadinha").argument),
                "media quero arg");
        unknown("toca aquela musica do filme");

        System.out.println("VoiceCommandParserTest: all checks passed");
    }
}
