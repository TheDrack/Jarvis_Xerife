package com.thedrackjesus.jarvislauncher;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** JVM puro: parser deterministico de comandos locais de voz. */
public final class VoiceCommandTest {
    private static int checks;
    private static void eq(Object want, Object got, String name) {
        checks++;
        if (want == null ? got != null : !want.equals(got)) {
            throw new AssertionError(
                    name + " want=" + want + " got=" + got);
        }
    }
    private static void kind(VoiceCommand.Kind want, String spoken) {
        eq(want, VoiceCommand.parse(spoken).kind, "parse: " + spoken);
    }

    public static void main(String[] args) {
        // Normalizacao: acento, caixa, pontuacao, wake word, cortesia.
        eq("abre o youtube", VoiceCommand.normalize("Ábre o YouTube!"),
                "normalize");
        kind(VoiceCommand.Kind.HOME, "Jarvis, vai pra home");
        kind(VoiceCommand.Kind.HOME, "ei jarvis tela inicial por favor");
        kind(VoiceCommand.Kind.BACK, "voltar");
        kind(VoiceCommand.Kind.BACK, "volta atrás");
        kind(VoiceCommand.Kind.OK, "confirma");
        kind(VoiceCommand.Kind.NAV_UP, "pra cima");
        kind(VoiceCommand.Kind.NAV_DOWN, "para baixo");
        kind(VoiceCommand.Kind.NAV_LEFT, "esquerda");
        kind(VoiceCommand.Kind.NAV_RIGHT, "vai pra direita");

        // Volume, com repeticao por palavra e por digito, teto 5.
        kind(VoiceCommand.Kind.VOLUME_UP, "aumenta o volume");
        kind(VoiceCommand.Kind.VOLUME_DOWN, "abaixa o som");
        eq(3, VoiceCommand.parse("aumenta o volume três vezes").repeat,
                "repeat palavra");
        eq(2, VoiceCommand.parse("diminui o volume 2 vezes").repeat,
                "repeat digito");
        eq(5, VoiceCommand.parse("mais volume 9 vezes").repeat,
                "repeat teto 5");
        eq(1, VoiceCommand.parse("mais volume").repeat, "repeat padrao");
        kind(VoiceCommand.Kind.VOLUME_MUTE, "mudo");
        kind(VoiceCommand.Kind.VOLUME_UNMUTE, "volta o som");

        // Pausa/retoma; "para de falar" nao pausa video.
        kind(VoiceCommand.Kind.PAUSE, "pausa o vídeo");
        kind(VoiceCommand.Kind.RESUME, "continua");
        kind(VoiceCommand.Kind.STOP_SPEAKING, "para de falar");
        kind(VoiceCommand.Kind.STOP_SPEAKING, "Jarvis, fica quieto");

        // Musicas boas ganha de open_app e de resume.
        kind(VoiceCommand.Kind.MUSICAS_BOAS, "toca músicas boas");
        kind(VoiceCommand.Kind.MUSICAS_BOAS, "abre musicas boas");
        kind(VoiceCommand.Kind.MUSICAS_BOAS, "músicas boas");

        // Abrir app por nome: arg sem artigo.
        VoiceCommand.Parsed p = VoiceCommand.parse("abre o YouTube");
        eq(VoiceCommand.Kind.OPEN_APP, p.kind, "open youtube kind");
        eq("youtube", p.arg, "open youtube arg");
        p = VoiceCommand.parse("Jarvis, abre a Netflix por favor");
        eq("netflix", p.arg, "open netflix arg");
        p = VoiceCommand.parse("entra no Cinegato");
        eq("cinegato", p.arg, "entra no arg");

        // Nao reconhecido nunca vira chute.
        kind(VoiceCommand.Kind.NONE, "qual a previsão do tempo amanhã");
        kind(VoiceCommand.Kind.NONE, "toca aquela música do filme");
        kind(VoiceCommand.Kind.NONE, "silêncio");
        kind(VoiceCommand.Kind.NONE, "");
        kind(VoiceCommand.Kind.NONE, "jarvis");
        eq(false, VoiceCommand.parse("conta uma piada").recognized(),
                "piada nao reconhecida");

        // Casamento de app: exato > comeca > contem; empate pergunta.
        List<String> labels = Arrays.asList(
                "YouTube", "YouTube Kids", "Netflix", "Cinegato",
                "Media Center");
        List<String> candidates = new ArrayList<String>();
        eq(0, VoiceCommand.matchApp("youtube", labels, candidates),
                "exato ganha do comeca-com");
        eq(2, VoiceCommand.matchApp("netflix", labels, candidates),
                "exato netflix");
        eq(4, VoiceCommand.matchApp("media", labels, candidates),
                "comeca-com media");
        eq(3, VoiceCommand.matchApp("cine", labels, candidates),
                "contem cine");
        eq(-1, VoiceCommand.matchApp("spotify", labels, candidates),
                "nao achou");
        List<String> twins = Arrays.asList("Player Um", "Player Dois");
        eq(-2, VoiceCommand.matchApp("player", twins, candidates),
                "ambiguo nao chuta");
        eq(2, candidates.size(), "candidatos do ambiguo");
        eq(-1, VoiceCommand.matchApp("", labels, candidates),
                "arg vazio");

        System.out.println("VoiceCommandTest OK (" + checks + " checks)");
    }
}
