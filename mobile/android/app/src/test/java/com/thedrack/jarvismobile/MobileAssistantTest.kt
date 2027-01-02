package com.thedrack.jarvismobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Assistente virtual movel (02/01/2027): logica pura. */
class MobileAssistantTest {

    @Test
    fun followUpStopsOnFailureAndChainCap() {
        assertTrue(VoiceFollowUp.shouldContinue(true, 0, "ok"))
        assertTrue(VoiceFollowUp.shouldContinue(true, VoiceFollowUp.MAX_CHAIN - 1, "ok"))
        assertFalse(VoiceFollowUp.shouldContinue(true, VoiceFollowUp.MAX_CHAIN, "ok"))
        assertFalse(VoiceFollowUp.shouldContinue(false, 0, "ok"))
        assertFalse(VoiceFollowUp.shouldContinue(true, 0, "falhou"))
        assertFalse(VoiceFollowUp.shouldContinue(true, 0, "recusado"))
        val shortDelay = VoiceFollowUp.delayFor("Feito.")
        val longDelay = VoiceFollowUp.delayFor("a".repeat(300))
        assertTrue(shortDelay >= 1_500L)
        assertTrue(longDelay <= 6_000L)
        assertTrue(longDelay > shortDelay)
    }

    @Test
    fun macrosMatchBuiltinsRecordAndRejectPower() {
        val filme = VoiceMacros.match("modo filme", emptyMap())
        assertNotNull(filme)
        assertEquals("modo filme", filme!!.name)
        assertEquals(listOf("home", "abre o youtube"), filme.steps)
        assertEquals("modo musicas", VoiceMacros.match("executa modo músicas", emptyMap())!!.name)
        assertNull(VoiceMacros.match("modo inexistente", emptyMap()))

        assertEquals("modo desenho", VoiceMacros.parseRecordStart("grava modo desenho"))
        assertTrue(VoiceMacros.parseRecordStop("fim da gravação"))
        assertTrue(VoiceMacros.parseRecordStop("salva o modo"))

        assertTrue(VoiceMacros.isSafeStep("home"))
        assertTrue(VoiceMacros.isSafeStep("abre o youtube"))
        assertFalse(VoiceMacros.isSafeStep("desliga no power"))
        assertFalse(VoiceMacros.isSafeStep("sleep"))
        assertFalse(VoiceMacros.isSafeStep("apaga a tela"))
        assertFalse(VoiceMacros.isSafeStep("   "))

        val saved = mapOf("modo desenho" to listOf("home", "coloca desenho"))
        val all = VoiceMacros.all(saved)
        assertTrue(all.any { it.name == "modo desenho" && it.steps.size == 2 })
    }

    @Test
    fun memoryTeachesAliasesAndAppliesWholeWords() {
        val teach = VoiceMemory.parseEdit("quando eu disser sala, faça coloca desenho")
        assertTrue(teach is VoiceMemoryEdit.Remember)
        teach as VoiceMemoryEdit.Remember
        assertEquals("sala", teach.alias)
        assertEquals("coloca desenho", teach.value)

        val remember = VoiceMemory.parseEdit("lembra que música é funk")
        assertTrue(remember is VoiceMemoryEdit.Remember)
        assertEquals("musica", (remember as VoiceMemoryEdit.Remember).alias)
        assertEquals("funk", remember.value)

        val forget = VoiceMemory.parseEdit("esquece sala")
        assertEquals("sala", (forget as VoiceMemoryEdit.Forget).alias)
        assertNull(VoiceMemory.parseEdit("coloca desenho"))

        val aliases = mapOf("sala" to "coloca desenho", "desenho" to "video")
        assertEquals(
            "coloca desenho",
            VoiceMemory.applyAliases("Coloca sala", aliases)
        )
        // Palavra inteira: "salada" nao vira "coloca desenho".
        assertEquals(
            "coloca salada",
            VoiceMemory.applyAliases("coloca salada", aliases)
        )
    }

    @Test
    fun unknownCommandsQueueDedupesCapsAndRemoves() {
        var list = emptyList<String>()
        list = VoiceLearning.add(list, "coloca desenho")
        list = VoiceLearning.add(list, "coloca desenho")
        assertEquals(1, list.size)
        for (i in 0 until 20) list = VoiceLearning.add(list, "comando $i")
        assertEquals(VoiceLearning.MAX_UNKNOWN, list.size)
        assertTrue(list.contains("comando 19"))
        val removed = VoiceLearning.remove(list, "comando 19")
        assertFalse(removed.contains("comando 19"))
    }

    @Test
    fun briefDeclaresPairingAndChannel() {
        val unpaired = VoiceBrief.status(false, false, false, "sem pareamento")
        assertTrue(unpaired.contains("sem pareamento"))
        assertFalse(VoiceBrief.channelProven("sem pareamento"))

        val ok = VoiceBrief.status(
            true, true, true,
            "Canal com o projetor provado: ele respondeu à credencial de controle."
        )
        assertTrue(ok.contains("controle e DOT pareados"))
        assertTrue(ok.contains("canal com o projetor ok"))
        assertTrue(VoiceBrief.channelProven("Canal com o projetor provado: ok"))

        val dotOnly = VoiceBrief.status(
            true, true, false,
            "Canal com o projetor provado: ele respondeu à credencial de DOT."
        )
        assertTrue(dotOnly.contains("DOT pareado; controle ainda não"))
    }

    @Test
    fun macroStepsAcceptWaitAndUiParsing() {
        assertEquals(2_000L, VoiceMacros.parseWaitMs("espera 2 segundos"))
        assertEquals(1_000L, VoiceMacros.parseWaitMs("pausa 1"))
        assertEquals(60_000L, VoiceMacros.parseWaitMs("aguarda 1 minuto"))
        assertNull(VoiceMacros.parseWaitMs("home"))
        assertTrue(VoiceMacros.isSafeStep("espera 2 segundos"))
        assertEquals(
            listOf("home", "espera 2", "abre o youtube"),
            VoiceMacros.parseSteps("home; espera 2\nabre o youtube")
        )
    }

    @Test
    fun childModeAllowsOnlySafeIntents() {
        assertTrue(VoiceChildMode.isAllowed(DotIntent.Volume(null, 30)))
        assertTrue(VoiceChildMode.isAllowed(DotIntent.Mute))
        assertTrue(VoiceChildMode.isAllowed(DotIntent.Media("coloca desenho")))
        assertTrue(VoiceChildMode.isAllowed(DotIntent.Projector("home")))
        assertTrue(VoiceChildMode.isAllowed(DotIntent.Status))
        assertFalse(VoiceChildMode.isAllowed(DotIntent.Agent("qual a capital")))
        assertFalse(VoiceChildMode.isAllowed(DotIntent.Sensitive("desliga no power", "power")))
        assertTrue(VoiceChildMode.BLOCKED_REASON.startsWith("Modo criança"))
    }

    @Test
    fun routinesValidateTimeAndFireOncePerDay() {
        assertEquals("08:05", VoiceRoutines.validTime("8:05"))
        assertEquals("23:59", VoiceRoutines.validTime("23:59"))
        assertNull(VoiceRoutines.validTime("24:00"))
        assertNull(VoiceRoutines.validTime("08:60"))
        assertNull(VoiceRoutines.validTime("texto"))
        assertTrue(VoiceRoutines.isDue("08:00", "08:00", true, "", "2027-01-02"))
        assertFalse(VoiceRoutines.isDue("08:00", "08:01", true, "", "2027-01-02"))
        assertFalse(VoiceRoutines.isDue("08:00", "08:00", false, "", "2027-01-02"))
        assertFalse(VoiceRoutines.isDue("08:00", "08:00", true, "2027-01-02", "2027-01-02"))
        assertTrue(VoiceRoutines.isDue("08:00", "08:00", true, "2027-01-01", "2027-01-02"))
    }

    @Test
    fun briefAddsLastAppAndMessage() {
        val answer = VoiceBrief.status(
            true, true, true,
            "Canal com o projetor provado: ok",
            lastOpenApp = "YouTube",
            lastMessage = "Tudo certo"
        )
        assertTrue(answer.contains("último app aberto: YouTube"))
        assertTrue(answer.contains("recado do projetor: Tudo certo"))
    }

    @Test
    fun selfTestMessageIsHonest() {
        assertTrue(VoiceSelfTest.resultMessage("teste", null).startsWith("Teste de voz ok"))
        assertTrue(VoiceSelfTest.resultMessage("", "Sem rede").contains("Sem rede"))
        assertTrue(VoiceSelfTest.resultMessage("  ", null).contains("não ouvi nada"))
    }

    @Test
    fun parserRecognizesStatusAndSleepAsSensitive() {
        assertTrue(DotParser.parse("status do projetor") is DotIntent.Status)
        assertTrue(DotParser.parse("boletim") is DotIntent.Status)
        val sleep = DotParser.parse("sleep no projetor")
        assertTrue(sleep is DotIntent.Sensitive)
        assertEquals("power", (sleep as DotIntent.Sensitive).scope)
        // Resposta falada e curta; registro guarda o texto completo.
        val longAnswer = "Primeira frase curta. " +
            "Segunda frase que nao precisa ser falada agora. ".repeat(3)
        assertEquals("Primeira frase curta.", DotOutcome.shortReply(longAnswer))
    }
}
