package com.thedrack.jarvismobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Canal LAN DOT -> projetor: contrato puro (29/12/2026). */
class DotProjectorContractTest {
    private val hello =
        """{"ok":true,"app":"jarvis-launcher","device_id":"jarvis-abc","name":"Jarvis Projetor","port":18765}"""

    @Test
    fun discoveryParsesOnlyJarvisLauncher() {
        val candidate = DotProjectorContract.parseDiscovery("192.168.0.4", hello)
        assertEquals("jarvis-abc", candidate!!.deviceId)
        assertEquals(18765, candidate.port)
        assertNull(
            DotProjectorContract.parseDiscovery(
                "192.168.0.4", """{"app":"outro","device_id":"x"}"""
            )
        )
        // Identidade fora da LAN privada não conta.
        assertNull(DotProjectorContract.parseDiscovery("8.8.8.8", hello))
    }

    @Test
    fun chooseMatchesKnownDeviceIdAcrossIpChange() {
        val moved = DotProjectorContract.parseDiscovery("192.168.0.9", hello)!!
        val other = DotProjectorContract.Candidate("192.168.0.5", "jarvis-xyz", "Outro", 18765)
        assertEquals(
            "192.168.0.9",
            DotProjectorContract.choose(listOf(other, moved), "jarvis-abc")!!.ip
        )
        // Sem identidade conhecida e dois projetores: não chuta.
        assertNull(DotProjectorContract.choose(listOf(other, moved), null))
        assertEquals(moved, DotProjectorContract.choose(listOf(moved), null))
    }

    @Test
    fun pairingCodeFieldAcceptsOnlySixDigits() {
        // Campo de pareamento (30/12/2026): digitar, colar agrupado
        // da tela e passar do limite nunca apaga nem trava.
        assertEquals("", DotProjectorContract.sanitizePairingCode(""))
        assertEquals("123", DotProjectorContract.sanitizePairingCode("123"))
        assertEquals(
            "123456",
            DotProjectorContract.sanitizePairingCode("123 456")
        )
        assertEquals(
            "123456",
            DotProjectorContract.sanitizePairingCode("12a34b56c78")
        )
        assertEquals(
            "123456",
            DotProjectorContract.sanitizePairingCode("1234567")
        )
    }

    @Test
    fun pairButtonOnlyRespondsWithCompleteCode() {
        assertFalse(DotProjectorContract.isCompletePairingCode(""))
        assertFalse(DotProjectorContract.isCompletePairingCode("12345"))
        assertTrue(DotProjectorContract.isCompletePairingCode("123456"))
        assertFalse(DotProjectorContract.isCompletePairingCode("1234567"))
        assertFalse(DotProjectorContract.isCompletePairingCode("12345a"))
    }

    @Test
    fun pairClaimDeclaresDotFunctionUnderDevice() {
        val payload = org.json.JSONObject(DotProjectorContract.pairClaimPayload("123456"))
        assertEquals("dot", payload.getString("function"))
        assertEquals("Celular", payload.getString("device_name"))
    }

    @Test
    fun voicePayloadDeclaresDotAndDoesNotQueueSpeech() {
        val payload = org.json.JSONObject(
            DotProjectorContract.voiceCommandPayload("coloca desenho")
        )
        assertEquals("voice_command", payload.getString("action"))
        assertEquals("coloca desenho", payload.getString("text"))
        assertEquals("dot", payload.getString("source"))
        assertEquals(false, payload.getBoolean("speak_reply"))
    }

    @Test
    fun executedIsTheOnlySuccess() {
        val outcome = DotProjectorContract.judgeVoiceReply(
            200,
            """{"ok":true,"recognized":true,"executed":true,"command":"play_media","reply_text":"Colocando."}"""
        )
        assertTrue(outcome is DotProjectorContract.Outcome.Executed)
        assertEquals(
            "play_media",
            (outcome as DotProjectorContract.Outcome.Executed).command
        )
    }

    @Test
    fun notRecognizedFallsBackToBrain() {
        val outcome = DotProjectorContract.judgeVoiceReply(
            200, """{"ok":true,"recognized":false,"executed":false}"""
        )
        assertEquals(DotProjectorContract.Outcome.NotRecognized, outcome)
    }

    @Test
    fun scopeDeniedAndAuthFailHonestly() {
        val denied = DotProjectorContract.judgeVoiceReply(
            403, """{"ok":false,"executed":false,"error":"scope_denied:open"}"""
        )
        assertTrue(
            (denied as DotProjectorContract.Outcome.Failed).reason
                .contains("escopo open")
        )
        val auth = DotProjectorContract.judgeVoiceReply(403, "{}")
        assertTrue(
            (auth as DotProjectorContract.Outcome.Failed).reason
                .contains("pareie de novo")
        )
    }

    @Test
    fun recognizedButNotExecutedDeclaresProjectorReply() {
        val outcome = DotProjectorContract.judgeVoiceReply(
            200,
            """{"ok":false,"recognized":true,"executed":false,"reply_text":"Não achei o vídeo."}"""
        )
        assertEquals(
            "Não achei o vídeo.",
            (outcome as DotProjectorContract.Outcome.Failed).reason
        )
    }

    @Test
    fun mediaExecutedOnProjectorDeclaresSuccess() {
        // Pós-condição do projetor: mídia executada é ok, sem sufixo.
        val verdict = DotOutcome.judge(
            success = true, answer = "Colocando o desenho.",
            mediaRequested = true, actionType = "play_media",
            postcondition = "projetor executou play_media",
            mediaExecutedOnProjector = true
        )
        assertEquals("ok", verdict.outcome)
        assertEquals("Colocando o desenho.", verdict.answer)
    }

    @Test
    fun mediaFailureReasonIsSpecificNotGeneric() {
        val verdict = DotOutcome.judge(
            success = true, answer = "Colocando o desenho.",
            mediaRequested = true, actionType = "play_media",
            postcondition = null,
            mediaFailureReason = DotProjectorContract.NOT_PAIRED_REASON
        )
        assertEquals("falhou", verdict.outcome)
        assertTrue(verdict.answer.contains("não está pareado"))
    }

    @Test
    fun enrollPayloadCarriesFunctionAndDevice() {
        val dot = org.json.JSONObject(
            DotProjectorContract.enrollPayload("dot", "dev_1")
        )
        assertEquals("dot", dot.getString("function"))
        assertEquals("dev_1", dot.getString("paired_device_id"))
        assertEquals("Celular", dot.getString("device_name"))
        // Sem dispositivo conhecido, a chave nao vai vazia.
        val remote = org.json.JSONObject(
            DotProjectorContract.enrollPayload("remote")
        )
        assertEquals("remote", remote.getString("function"))
        assertFalse(remote.has("paired_device_id"))
    }

    @Test
    fun channelFailureNamesWhoAndCode() {
        assertNull(DotProjectorContract.channelFailureReason(200, "controle"))
        val denied = DotProjectorContract.channelFailureReason(403, "controle")!!
        assertTrue(denied.contains("controle"))
        assertTrue(denied.contains("403"))
        assertTrue(denied.contains("revogada"))
        val other = DotProjectorContract.channelFailureReason(500, "DOT")!!
        assertTrue(other.contains("500"))
    }
}
