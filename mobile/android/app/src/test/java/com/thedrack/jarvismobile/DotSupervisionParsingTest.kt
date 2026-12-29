package com.thedrack.jarvismobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Supervisão do DOT: erros distintos e correção do Muse (29/12/2026). */
class DotSupervisionParsingTest {
    @Test
    fun voiceReplyKeepsAnswerActionAndAgent() {
        val reply = JarvisParsing.parseVoiceReply(
            200,
            """{"resposta":"Colocando o desenho.","acao_proposta":{"tipo":"play_media","params":{"query":"desenho"}}}""",
            null
        )
        assertTrue(reply.success)
        assertEquals("Colocando o desenho.", reply.text)
        assertEquals("cérebro de voz", reply.agent)
        assertTrue(reply.actionJson!!.contains("play_media"))
    }

    @Test
    fun timeoutIsNotNoConnection() {
        val reply = JarvisParsing.parseVoiceReply(0, "", "timeout")
        assertFalse(reply.success)
        assertTrue(reply.error!!.contains("demorou"))
        assertFalse(reply.error!!.contains("Sem conexão"))
    }

    @Test
    fun networkAndSessionAreDistinct() {
        assertTrue(
            JarvisParsing.parseVoiceReply(0, "", "rede").error!!.contains("Sem rede")
        )
        assertTrue(
            JarvisParsing.parseVoiceReply(0, "", "sem_sessao").error!!.contains("Sessão expirada")
        )
        assertTrue(
            JarvisParsing.parseVoiceReply(401, "{}", null).error!!.contains("Sessão expirada")
        )
    }

    @Test
    fun serverSpeakableErrorIsUsed() {
        val reply = JarvisParsing.parseVoiceReply(
            504,
            """{"erro":{"codigo":"modelo_timeout","mensagem_falavel":"Não consegui pensar agora: demorei demais.","retryable":true}}""",
            null
        )
        assertFalse(reply.success)
        assertTrue(reply.error!!.contains("demorei demais"))
    }

    @Test
    fun voicePayloadDeclaresDotDevice() {
        val payload = org.json.JSONObject(JarvisParsing.voicePayload("coloca desenho"))
        assertEquals("coloca desenho", payload.getString("texto"))
        assertEquals(
            "celular-dot",
            payload.getJSONObject("contexto").getString("aparelho")
        )
    }

    @Test
    fun mediaWithoutExecutableActionDoesNotDeclareSuccess() {
        // Cérebro respondeu e propôs play_media: o DOT não tem canal
        // com o projetor, então não aconteceu.
        val verdict = DotOutcome.judge(
            success = true, answer = "Colocando o desenho.",
            mediaRequested = true, actionType = "play_media",
            postcondition = null
        )
        assertEquals("falhou", verdict.outcome)
        assertTrue(verdict.answer.contains("canal com o projetor"))
        // Mídia sem ação proposta nenhuma: idem.
        val noAction = DotOutcome.judge(
            success = true, answer = "Pronto.",
            mediaRequested = true, actionType = null,
            postcondition = null
        )
        assertEquals("falhou", noAction.outcome)
        // Composto mídia+volume: volume local não salva a mídia.
        val compound = DotOutcome.judge(
            success = true, answer = "Colocando e abaixando.",
            mediaRequested = true, actionType = "volume",
            postcondition = "Volume em 30 por cento."
        )
        assertEquals("falhou", compound.outcome)
    }

    @Test
    fun nonVolumeActionAndUnappliedVolumeFailHonestly() {
        val cast = DotOutcome.judge(
            success = true, answer = "Transmitindo.",
            mediaRequested = false, actionType = "cast_screen",
            postcondition = null
        )
        assertEquals("falhou", cast.outcome)
        assertTrue(cast.answer.contains("canal com o projetor"))
        val volume = DotOutcome.judge(
            success = true, answer = "Volume ajustado.",
            mediaRequested = false, actionType = "volume",
            postcondition = null
        )
        assertEquals("falhou", volume.outcome)
        assertTrue(volume.answer.contains("não consegui aplicar o volume"))
    }

    @Test
    fun executedVolumeAndPlainConversationStayOk() {
        val volume = DotOutcome.judge(
            success = true, answer = "Volume em 40 por cento.",
            mediaRequested = false, actionType = "volume",
            postcondition = "Volume em 40 por cento."
        )
        assertEquals("ok", volume.outcome)
        assertEquals("Volume em 40 por cento.", volume.answer)
        val chat = DotOutcome.judge(
            success = true, answer = "Amanhã faz sol.",
            mediaRequested = false, actionType = null,
            postcondition = null
        )
        assertEquals("ok", chat.outcome)
        val failed = DotOutcome.judge(
            success = false, answer = "Sem rede para falar com o Jarvis agora.",
            mediaRequested = true, actionType = null,
            postcondition = null
        )
        assertEquals("falhou", failed.outcome)
        assertFalse(failed.answer.contains("canal com o projetor"))
    }

    @Test
    fun pendingQueueCapsDedupesAndRemovesOnlyById() {
        var queue = emptyList<String>()
        for (i in 1..(DotPendingQueue.MAX_PENDING + 5)) {
            queue = DotPendingQueue.enqueue(
                queue, """{"client_record_id":"rec-$i"}"""
            )
        }
        assertEquals(DotPendingQueue.MAX_PENDING, queue.size)
        // Mais antigos caem; o mais novo fica.
        assertFalse(queue.any { it.contains("rec-1\"") })
        assertTrue(queue.last().contains("rec-${DotPendingQueue.MAX_PENDING + 5}"))
        // Mesmo id não duplica (retry do mesmo registro).
        val again = DotPendingQueue.enqueue(queue, queue.last())
        assertEquals(queue.size, again.size)
        // Remoção só pelo id aceito.
        val removed = DotPendingQueue.remove(
            again, "rec-${DotPendingQueue.MAX_PENDING + 5}"
        )
        assertEquals(queue.size - 1, removed.size)
        assertFalse(
            removed.any {
                DotPendingQueue.recordId(it) ==
                    "rec-${DotPendingQueue.MAX_PENDING + 5}"
            }
        )
    }

    @Test
    fun correctionSpeakTextOnlyWhenCorrected() {
        assertEquals(
            "Era lentidão, já corrigi.",
            JarvisParsing.parseDotCorrection(
                """{"status":"corrected","speak_text":"Era lentidão, já corrigi."}"""
            )
        )
        assertNull(JarvisParsing.parseDotCorrection("""{"status":"pending","speak_text":null}"""))
        assertNull(JarvisParsing.parseDotCorrection("{quebrado"))
    }
}
