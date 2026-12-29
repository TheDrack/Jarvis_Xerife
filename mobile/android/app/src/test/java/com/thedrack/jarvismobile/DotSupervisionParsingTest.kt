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
