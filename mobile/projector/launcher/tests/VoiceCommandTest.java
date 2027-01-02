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

        // v5.5 volume absoluto percentual, espelho do Remote.
        eq(VoiceCommand.Kind.VOLUME_SET,
                VoiceCommand.parse("volume 40").kind, "volume 40");
        eq(40, VoiceCommand.parse("volume 40").percent, "40%");
        eq(10, VoiceCommand.parse("volume 10").percent, "10%");
        eq(40, VoiceCommand.parse("coloca o volume em 40").percent,
                "coloca em N");
        eq(40, VoiceCommand.parse("abaixa pra 40").percent,
                "abaixa pra N");
        eq(40, VoiceCommand.parse("volume quarenta").percent,
                "extenso");
        eq(10, VoiceCommand.parse("volume dez por cento").percent,
                "dez por cento");
        eq(45, VoiceCommand.parse("volume quarenta e cinco").percent,
                "composto");
        eq(100, VoiceCommand.parse("volume cem").percent, "cem");
        eq(0, VoiceCommand.parse("volume zero").percent, "zero");
        eq(true, VoiceCommand.parse("volume 150").percentOutOfRange,
                "150 fora da faixa, nao executa");
        eq(false, VoiceCommand.parse("volume 150").recognized(),
                "150 nao reconhecido");
        // Caixa/pontuacao: normalizacao travada por teste.
        eq(40, VoiceCommand.parse("Volume 40").percent, "Volume 40");
        eq(10, VoiceCommand.parse("VOLUME 10").percent, "VOLUME 10");
        eq(40, VoiceCommand.parse("Volume quarenta.").percent,
                "Volume quarenta.");
        kind(VoiceCommand.Kind.BACK, "VOLTAR");
        kind(VoiceCommand.Kind.MUSICAS_BOAS, "Músicas Boas!");
        // Regressao passos/mudo.
        kind(VoiceCommand.Kind.VOLUME_UP, "volume mais");
        kind(VoiceCommand.Kind.VOLUME_DOWN, "abaixa o volume");
        kind(VoiceCommand.Kind.VOLUME_MUTE, "mudo");
        // Mapeamento percentual <-> faixa real (max lido, nao fixo).
        eq(6, VoiceCommand.percentToLevel(40, 15), "40% de 15 = 6");
        eq(2, VoiceCommand.percentToLevel(10, 15), "10% de 15 = 2");
        eq(15, VoiceCommand.percentToLevel(100, 15), "100% = max");
        eq(0, VoiceCommand.percentToLevel(0, 15), "0% = 0");
        eq(25, VoiceCommand.percentToLevel(50, 50), "50% de 50");
        eq(40, VoiceCommand.levelToPercent(6, 15), "6/15 = 40%");
        // Duck: volume_set do usuario vira alvo de restauracao.
        VolumeSet.DuckState duck = new VolumeSet.DuckState();
        eq(1, duck.onDuckTick(9, 1), "duck aplica piso");
        eq(true, duck.onUserSet(6), "set durante duck declarado");
        eq(6, duck.onRestore(6), "restaura p/ pedido do usuario");
        VolumeSet.DuckState duck2 = new VolumeSet.DuckState();
        eq(1, duck2.onDuckTick(9, 1), "duck2 piso");
        eq(9, duck2.onRestore(1), "sem set restaura anterior");
        VolumeSet.DuckState duck3 = new VolumeSet.DuckState();
        eq(false, duck3.onUserSet(6), "sem duck, set comum");
        eq(-1, duck3.onRestore(6), "sem duck nada restaura");

        // Midia cristalizada (ADR-015, caso real 26/12/2026).
        kind(VoiceCommand.Kind.PLAY_MEDIA, "coloca a Galinha Pintadinha");
        eq("galinha pintadinha",
                VoiceCommand.parse("coloca a Galinha Pintadinha").arg,
                "media arg");
        kind(VoiceCommand.Kind.PLAY_MEDIA,
                "Abrir Galinha Pintadinha no YouTube");
        eq("galinha pintadinha", VoiceCommand.parse(
                "Abrir Galinha Pintadinha no YouTube").arg,
                "media youtube arg");
        kind(VoiceCommand.Kind.OPEN_APP, "abre o YouTube");
        kind(VoiceCommand.Kind.MUSICAS_BOAS, "toca musicas boas");
        kind(VoiceCommand.Kind.PLAY_MEDIA,
                "quero ouvir Galinha Pintadinha");
        kind(VoiceCommand.Kind.NEXT, "proximo video");
        kind(VoiceCommand.Kind.NEXT, "seguinte");
        kind(VoiceCommand.Kind.PREV, "video anterior");
        kind(VoiceCommand.Kind.PREV, "anterior");
        kind(VoiceCommand.Kind.NONE, "por favor");

        // Power/Sleep: frase distinta, blank reversivel, mudo intacto.
        kind(VoiceCommand.Kind.POWER_OFF, "desliga no power");
        kind(VoiceCommand.Kind.POWER_OFF, "desliga pelo power");
        kind(VoiceCommand.Kind.POWER_OFF, "desliga o projetor no power");
        kind(VoiceCommand.Kind.POWER_OFF, "aperta o power");
        kind(VoiceCommand.Kind.SCREEN_BLANK, "desliga");
        kind(VoiceCommand.Kind.SCREEN_BLANK, "desliga o projetor");
        kind(VoiceCommand.Kind.SCREEN_BLANK, "apaga a tela");
        kind(VoiceCommand.Kind.SCREEN_WAKE, "liga o projetor");
        kind(VoiceCommand.Kind.SCREEN_WAKE, "liga a tela");
        kind(VoiceCommand.Kind.VOLUME_MUTE, "desliga o som");

        // Historico de voz do Remote (26-30/12/2026).
        kind(VoiceCommand.Kind.RESUME, "aperte o play");
        kind(VoiceCommand.Kind.RESUME, "aperta o play");
        kind(VoiceCommand.Kind.PAUSE, "aperte o pause");
        kind(VoiceCommand.Kind.PROFILE_ADULT,
                "abre no meu perfil sai do YouTube Kids");
        kind(VoiceCommand.Kind.PROFILE_ADULT, "sai do YouTube Kids");
        kind(VoiceCommand.Kind.PROFILE_ADULT, "coloca no meu perfil");
        kind(VoiceCommand.Kind.PROFILE_KIDS, "troca pro perfil kids");
        kind(VoiceCommand.Kind.PROFILE_PICKER, "quem esta assistindo");
        kind(VoiceCommand.Kind.PLAY_MEDIA,
                "Abrir Galinha Pintadinha no YouTube");
        kind(VoiceCommand.Kind.POWER_OFF, "desligar no power");

        System.out.println("VoiceCommandTest OK (" + checks + " checks)");
    }
}
