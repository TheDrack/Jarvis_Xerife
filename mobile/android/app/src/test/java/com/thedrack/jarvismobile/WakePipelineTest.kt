package com.thedrack.jarvismobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakePipelineTest {
    /** Grafos falsos determinísticos: mel ecoa, embedding constante,
     *  classificador devolve [score] configurável. */
    private class FakeGraphs(var score: Float) {
        val mel = WakeGraph { input ->
            FloatArray(WakePipeline.NEW_MEL_FRAMES * WakePipeline.MEL_BINS) {
                input[it % input.size] / 1000f
            }
        }
        val embedding = WakeGraph { FloatArray(WakePipeline.EMBEDDING_DIM) { 0.1f } }
        val classifier = WakeGraph { floatArrayOf(score) }
    }

    private fun pipeline(
        graphs: FakeGraphs,
        clock: () -> Long = { 0L }
    ) = WakePipeline(graphs.mel, graphs.embedding, graphs.classifier, nowMs = clock)

    private fun feedChunks(p: WakePipeline, n: Int): Float? {
        var result: Float? = null
        repeat(n) { result = p.feed(ShortArray(WakePipeline.CHUNK) { 100 }) ?: result }
        return result
    }

    @Test
    fun warmupSuppressesEarlyDetection() {
        val graphs = FakeGraphs(score = 0.99f)
        val p = pipeline(graphs)
        // Primeiros 16 chunks nunca disparam, mesmo com score alto.
        assertNull(feedChunks(p, WakePipeline.WARMUP_CHUNKS))
    }

    @Test
    fun firesAboveThresholdAfterWarmup() {
        val graphs = FakeGraphs(score = 0.9f)
        val p = pipeline(graphs)
        feedChunks(p, WakePipeline.WARMUP_CHUNKS)
        assertNotNull(p.feed(ShortArray(WakePipeline.CHUNK)))
    }

    @Test
    fun belowThresholdNeverFires() {
        val graphs = FakeGraphs(score = 0.49f)
        val p = pipeline(graphs)
        assertNull(feedChunks(p, 60))
    }

    @Test
    fun cooldownBlocksRetrigger() {
        val graphs = FakeGraphs(score = 0.95f)
        var now = 10_000L
        val p = pipeline(graphs) { now }
        feedChunks(p, WakePipeline.WARMUP_CHUNKS)
        assertNotNull(p.feed(ShortArray(WakePipeline.CHUNK)))
        // Dentro do cooldown: não redispara.
        now += 500
        assertNull(p.feed(ShortArray(WakePipeline.CHUNK)))
        // Depois do cooldown: dispara de novo.
        now += WakePipeline.COOLDOWN_MS
        assertNotNull(p.feed(ShortArray(WakePipeline.CHUNK)))
    }

    @Test
    fun resetRestoresWarmup() {
        val graphs = FakeGraphs(score = 0.95f)
        val p = pipeline(graphs) { 100_000L }
        feedChunks(p, WakePipeline.WARMUP_CHUNKS + 1)
        p.reset()
        assertNull(feedChunks(p, WakePipeline.WARMUP_CHUNKS))
    }
}

class DotParserTest {
    @Test
    fun volumePercentDigitsAndWords() {
        assertEquals(
            DotIntent.Volume(null, 30),
            DotParser.parse("coloca o volume em 30 por cento")
        )
        assertEquals(
            DotIntent.Volume(null, 50),
            DotParser.parse("volume em cinquenta por cento")
        )
    }

    @Test
    fun volumeUpDownAndMute() {
        assertEquals(DotIntent.Volume(-2, null), DotParser.parse("abaixa o volume"))
        assertEquals(DotIntent.Volume(2, null), DotParser.parse("aumenta o volume"))
        assertEquals(DotIntent.Mute, DotParser.parse("desliga o som"))
    }

    @Test
    fun mediaGoesToAgentWithText() {
        val intent = DotParser.parse("coloca Galinha Pintadinha")
        assertTrue(intent is DotIntent.Media)
    }

    @Test
    fun compoundMediaAndVolumeKeepsBoth() {
        val intent = DotParser.parse("coloca desenho e abaixa o volume")
        assertTrue(intent is DotIntent.MediaAndVolume)
        assertEquals(-2, (intent as DotIntent.MediaAndVolume).volume.deltaSteps)
        assertTrue(
            DotParser.parse("coloca Galinha Pintadinha e abaixa o volume")
                is DotIntent.MediaAndVolume
        )
    }

    @Test
    fun sensitiveNeverExecutesDirect() {
        val power = DotParser.parse("desliga o projetor no power")
        assertTrue(power is DotIntent.Sensitive)
        assertEquals("power", (power as DotIntent.Sensitive).scope)
        assertTrue(DotParser.parse("faz um pix pra ele") is DotIntent.Sensitive)
    }

    @Test
    fun projectorVocabularyGoesToLanNotAgent() {
        // Vocabulário pré-pronto do Remote executa no projetor
        // pelo canal LAN, sem cair no cérebro/Render.
        for (cmd in listOf(
            "voltar", "home", "pra cima", "ok", "abre o YouTube",
            "proximo video", "video anterior", "musicas boas",
            "para de falar", "quem esta assistindo"
        )) {
            assertTrue(cmd, DotParser.parse(cmd) is DotIntent.Projector)
        }
        // Volume do projetor é do controle; sem destino é local.
        assertTrue(
            DotParser.parse("abaixa o volume do projetor")
                is DotIntent.Projector
        )
        assertEquals(
            DotIntent.Volume(-2, null), DotParser.parse("abaixa o volume")
        )
    }

    @Test
    fun realHistoryPhrasesAreDeterministicProjectorCommands() {
        // Historico de voz do Remote (26-30/12/2026): play caiu em
        // fala livre, perfil virou tocar no YouTube, abrir X no
        // YouTube procurou aplicativo. Tudo deterministico no LAN.
        for (cmd in listOf(
            "aperte o play", "aperta o play", "play",
            "aperte o pause", "pausa", "continua",
            "abre no meu perfil sai do YouTube Kids",
            "sai do YouTube Kids", "troca pro perfil kids",
            "coloca no meu perfil", "quem esta assistindo",
            "Abrir Galinha Pintadinha no YouTube",
            "desligar no power"
        )) {
            val intent = DotParser.parse(cmd)
            assertTrue(
                cmd + " -> " + intent,
                intent is DotIntent.Projector ||
                    intent is DotIntent.Sensitive
            )
        }
        // Power continua sensivel com confirmacao, nunca direto.
        assertTrue(
            DotParser.parse("desligar no power") is DotIntent.Sensitive
        )
    }

    @Test
    fun executedReplyIsShortForTts() {
        assertEquals("Pausado.", DotOutcome.shortReply("Pausado."))
        val long = "Tocando Galinha Pintadinha no YouTube. " +
            "Aproveite o desenho com a familia toda reunida na sala " +
            "e me chama se precisar de qualquer outra coisa depois."
        val short = DotOutcome.shortReply(long)
        assertTrue(short.length <= 81)
        assertTrue(short.startsWith("Tocando Galinha"))
    }

    @Test
    fun unknownFallsToAgent() {
        assertTrue(DotParser.parse("explica o projeto Jarvis") is DotIntent.Agent)
    }

    @Test
    fun confirmationIsExplicit() {
        assertTrue(DotParser.isConfirmation("sim"))
        assertTrue(DotParser.isConfirmation("confirma"))
        assertTrue(!DotParser.isConfirmation("talvez"))
        assertTrue(DotParser.isRefusal("não"))
        assertTrue(DotParser.isRefusal("cancela"))
        // Wake word transcrita junto não pode poluir o comando.
        assertEquals(
            DotIntent.Volume(-2, null),
            DotParser.parse("Hey Jarvis, abaixa o volume")
        )
        assertEquals("abaixa o volume", DotParser.stripWakePrefix("ei jarvis abaixa o volume"))
        assertEquals("", DotParser.stripWakePrefix("jarvis"))
        // STT sem acento casa igual.
        assertTrue(DotParser.parse("poe uma musica") is DotIntent.Media)
        assertTrue(DotParser.parse("desliga o projetor") is DotIntent.Sensitive)
        assertTrue(DotParser.isRefusal("nao"))
    }
}
