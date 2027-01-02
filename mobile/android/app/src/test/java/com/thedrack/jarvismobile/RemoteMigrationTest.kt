package com.thedrack.jarvismobile

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Migração Remote -> Mobile (31/12/2026): parse do QR dono/cliente,
 * recuperação show-connect, teto do diagnóstico, estado do
 * tutorial, atalhos customizados, canal rápido/latência e trace
 * de execução sem conteúdo.
 */
class RemoteMigrationTest {

    // ---- QR dono x cliente ----

    @Test
    fun qrOwnerModeParsesIpAndToken() {
        val target = QrConnect.parse(
            "http://192.168.0.6:18765/remote/setup?t=AbC_123-xyz9"
        )!!
        assertEquals("192.168.0.6", target.ip)
        assertEquals(18765, target.port)
        assertEquals("AbC_123-xyz9", target.token)
        assertEquals("", target.pairCode)
        assertEquals(QrConnect.Mode.OWNER, target.mode)
    }

    @Test
    fun qrClientModeParsesSingleUseCodeOnly() {
        val target = QrConnect.parse(
            "http://192.168.0.6:18765/remote/setup?c=123456"
        )!!
        assertEquals("123456", target.pairCode)
        assertEquals("", target.token)
        assertEquals(QrConnect.Mode.CLIENT, target.mode)
    }

    @Test
    fun qrDeepLinkBothModes() {
        val owner = QrConnect.parse(
            "jarvisremote://connect?ip=10.0.0.5&port=18765&t=Token_1234"
        )!!
        assertEquals(QrConnect.Mode.OWNER, owner.mode)
        val client = QrConnect.parse(
            "jarvisremote://connect?ip=10.0.0.5&port=18765&c=654321"
        )!!
        assertEquals(QrConnect.Mode.CLIENT, client.mode)
        assertEquals("654321", client.pairCode)
        // Esquema proprio do Mobile, mesmo conteudo.
        val mobile = QrConnect.parse(
            "jarvismobile://connect?ip=10.0.0.5&port=18765&t=Token_1234"
        )!!
        assertEquals(QrConnect.Mode.OWNER, mobile.mode)
        assertEquals("10.0.0.5", mobile.ip)
    }

    @Test
    fun qrRejectsForeignAndHostilePayloads() {
        assertNull(QrConnect.parse(null))
        assertNull(QrConnect.parse("https://example.com/remote/setup?t=AbC_123-xyz9"))
        assertNull(QrConnect.parse("http://8.8.8.8:18765/remote/setup?t=AbC_123-xyz9"))
        assertNull(QrConnect.parse("http://192.168.0.6:18765/outro?t=AbC_123-xyz9"))
        assertNull(QrConnect.parse("http://192.168.0.6:80/remote/setup?t=AbC_123-xyz9"))
        assertNull(QrConnect.parse("http://192.168.0.6:18765/remote/setup?t=curto"))
        assertNull(QrConnect.parse("http://192.168.0.6:18765/remote/setup?c=12345"))
        assertNull(QrConnect.parse("WIFI:S:casa;T:WPA;P:senha;;"))
        assertNull(QrConnect.parse("jarvisremote://connect?ip=192.168.0.6"))
    }

    @Test
    fun qrInvalidTokenNeverKeptBesideValidCode() {
        val target = QrConnect.parse(
            "jarvisremote://connect?ip=192.168.0.6&port=18765&t=!!&c=123456"
        )!!
        assertEquals("", target.token)
        assertEquals(QrConnect.Mode.CLIENT, target.mode)
    }

    // ---- Recuperação sem controle ----

    @Test
    fun showConnectPayloadCarriesNoCredential() {
        assertEquals("{}", ShowConnect.payload())
    }

    @Test
    fun showConnectJudgeShownAndRateLimited() {
        val shown = ShowConnect.judge(
            200,
            """{"ok":true,"shown_on_projector":true,"product_mode":"cliente"}"""
        )
        assertTrue(shown is ShowConnect.Outcome.Shown)
        assertTrue(
            ShowConnect.message(shown).contains("tela do projetor")
        )
        val limited = ShowConnect.judge(429, """{"error":"rate_limited"}""")
        assertEquals(ShowConnect.Outcome.RateLimited, limited)
        assertTrue(ShowConnect.message(limited).contains("5 minutos"))
    }

    @Test
    fun showConnectMessageNeverLeaksCodeOrToken() {
        // Mesmo se um Launcher futuro mandar credencial na resposta,
        // o julgamento ignora e a mensagem nunca a carrega.
        val outcome = ShowConnect.judge(
            200,
            """{"ok":true,"shown_on_projector":true,"pairing_code":"999888","token":"segredo123"}"""
        )
        val message = ShowConnect.message(outcome)
        assertFalse(message.contains("999888"))
        assertFalse(message.contains("segredo123"))
    }

    // ---- Diagnóstico enxugado ----

    @Test
    fun diagnosticHistoryCappedAndBodyFitsOldCeiling() {
        val hugeHistory = "\"\\\\\n".repeat(20_000)
        val body = MobileDiagnostic.build(
            appVersion = "0.2.0",
            status = "s".repeat(5_000),
            usage = "u".repeat(5_000),
            history = hugeHistory,
            auto = true
        )
        val root = JSONObject(body)
        assertEquals("companion_diagnostic", root.getString("action"))
        assertTrue(
            root.getString("history").length <=
                MobileDiagnostic.HISTORY_MAX_CHARS
        )
        assertTrue(
            body.toByteArray(Charsets.UTF_8).size <=
                MobileDiagnostic.BODY_MAX_BYTES
        )
        assertTrue(
            root.getString("app_version").contains("auto-channel-failure")
        )
    }

    @Test
    fun usageLogSnapshotHasNoContent() {
        val log = MobileUsageLog()
        log.note("remote_key.up", true, 1_000)
        log.note("remote_key.up", false, 2_000)
        val snapshot = log.snapshot(3_000)
        assertTrue(snapshot.contains("remote_key.up:2"))
        assertTrue(snapshot.contains("failures=1"))
        assertTrue(log.historyText().contains("remote_key.up ok"))
    }

    // ---- Tutorial ----

    @Test
    fun tutorialPracticeAdvancesExactlyOneStep() {
        val state = MobileTutorial.State()
        assertTrue(state.shouldAutoShow())
        // Avança até o primeiro passo de prática (volume).
        while (state.step().action == MobileTutorial.Action.NONE) {
            state.next()
        }
        assertEquals(MobileTutorial.Action.VOLUME, state.step().action)
        val before = state.index
        assertFalse(state.onAction(MobileTutorial.Action.HOME))
        assertEquals(before, state.index)
        assertTrue(state.onAction(MobileTutorial.Action.VOLUME))
        assertEquals(before + 1, state.index)
    }

    @Test
    fun tutorialSkipResumeAndComplete() {
        val state = MobileTutorial.State()
        state.next(); state.next()
        state.skipTutorial()
        assertFalse(state.shouldAutoShow())
        assertTrue(state.inProgress())
        state.prev()
        assertEquals(1, state.index)
        val restored = MobileTutorial.State(
            index = state.index, seen = state.seen, done = state.done
        )
        assertEquals(1, restored.index)
        while (!restored.isLast()) restored.next()
        restored.next()
        assertTrue(restored.done)
        assertEquals(100, restored.progressPercent())
        restored.restart()
        assertEquals(0, restored.index)
        assertFalse(restored.done)
    }

    // ---- Atalhos customizados ----

    @Test
    fun customShortcutNormalizeAddEncodeDecode() {
        assertEquals(
            "https://www.youtube.com/playlist?list=PL123",
            CustomShortcuts.normalizeUrl(
                " https://www.youtube.com/playlist?list=PL123 "
            )
        )
        assertEquals("", CustomShortcuts.normalizeUrl("javascript://x.y/1"))
        assertEquals("", CustomShortcuts.normalizeUrl("https://user:pass@x.y/"))
        assertEquals("", CustomShortcuts.normalizeUrl("https://sem-dominio/"))
        var list = CustomShortcuts.add(
            emptyList(), "Desenhos", "https://www.youtube.com/@canal"
        )!!
        assertEquals(1, list.size)
        // Duplicado pelo link não entra de novo.
        assertNull(
            CustomShortcuts.add(list, "Outro", "https://www.youtube.com/@canal")
        )
        list = CustomShortcuts.add(list, "Filme", "https://exemplo.com/f")!!
        val roundTrip = CustomShortcuts.decode(CustomShortcuts.encode(list))
        assertEquals(list, roundTrip)
        val payload = JSONObject(CustomShortcuts.openLinkPayload(list[0]))
        assertEquals("open_link", payload.getString("action"))
        assertEquals("Desenhos", payload.getString("label"))
    }

    // ---- Canal rápido e latência ----

    @Test
    fun fastChannelDatagramAndAckParse() {
        assertTrue(FastChannel.isUdpAction("remote_key"))
        assertTrue(FastChannel.isUdpAction("laser_move"))
        assertFalse(FastChannel.isUdpAction("power_off"))
        assertFalse(FastChannel.isUdpAction("open_link"))
        assertTrue(FastChannel.isMoveAction("remote_move"))
        val datagram = JSONObject(
            FastChannel.buildDatagram(
                """{"action":"remote_key","key":"up"}""",
                "token-de-teste", "sid1", 42
            )
        )
        assertEquals("remote_key", datagram.getString("action"))
        assertEquals("up", datagram.getString("key"))
        assertEquals(42L, datagram.getLong("seq"))
        assertEquals(42L, FastChannel.parseAck("OK 42"))
        assertNull(FastChannel.parseAck("OK"))
        assertNull(FastChannel.parseAck("qualquer"))
        // ACK pos-execucao do Launcher 4.88: ERR nomeia a falha.
        val err = FastChannel.parseResult("ERR 42 key_injection_failed")!!
        assertFalse(err.ok)
        assertEquals("key_injection_failed", err.error)
        assertTrue(FastChannel.parseResult("OK 42")!!.ok)
        assertNull(FastChannel.parseAck("ERR 42 agent_paused"))
    }

    @Test
    fun latencyStatsMedianAndSummary() {
        val stats = LatencyStats()
        listOf(10L, 20L, 30L, 40L, 100L).forEach {
            stats.record(LatencyStats.UDP_ACK, it)
        }
        assertEquals(30L, stats.medianMs(LatencyStats.UDP_ACK))
        assertTrue(stats.summary().contains("udp_ack n=5 median_ms=30"))
    }

    // ---- Trace de execução sem conteúdo ----

    @Test
    fun controlTraceSanitizesAndRoundTrips() {
        val entry = ControlTrace.entry(
            command = "remote_key.up; DROP TABLE",
            channel = "udp",
            result = "ack_udp",
            durationMs = 12,
            atMs = 1234
        )
        assertFalse(entry.command.contains(" "))
        assertFalse(entry.command.contains(";"))
        assertEquals(entry, ControlTrace.decode(ControlTrace.encode(entry)))
        assertTrue(ControlTrace.isSuccess("ack_udp"))
        assertFalse(ControlTrace.isSuccess("sem_ack"))
    }

    @Test
    fun controlTraceSupervisionRecordHonestPostcondition() {
        val ack = ControlTrace.supervisionRecord(
            ControlTrace.entry("remote_key.ok", "udp", "ack_udp", 9),
            "12345678-uuid"
        )
        assertEquals("mobile-remote", ack.getString("agent"))
        assertEquals("ok", ack.getString("outcome"))
        assertEquals(9, ack.getInt("latency_ms"))
        // ACK é recebimento, nunca injeção declarada.
        assertTrue(ack.getString("postcondition").contains("nao injecao"))
        val failed = ControlTrace.supervisionRecord(
            ControlTrace.entry("remote_key.ok", "udp", "sem_ack", 600),
            "12345678-uuid2"
        )
        assertEquals("falhou", failed.getString("outcome"))
        assertFalse(failed.has("postcondition"))
        val http = ControlTrace.supervisionRecord(
            ControlTrace.entry("power_off", "http", "executado_http", 80, true),
            "12345678-uuid3"
        )
        assertEquals("ok=true do projetor", http.getString("postcondition"))
        assertTrue(http.getBoolean("sensitive_confirmed"))
    }

    // ---- Atualizar projetor (dono) ----

    @Test
    fun ownerUpdateOnlyForOwnerPairing() {
        assertTrue(OwnerLauncherUpdate.isOwner(""))
        assertFalse(OwnerLauncherUpdate.isOwner("client-123"))
        val sha = OwnerLauncherUpdate.sha256Hex("abc".toByteArray())
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha
        )
        assertTrue(
            OwnerLauncherUpdate.uploadPath(sha)
                .startsWith("/upload?name=jarvis-launcher.apk&sha256=")
        )
        val payload = JSONObject(OwnerLauncherUpdate.updatePayload(sha))
        assertEquals("update_jarvis", payload.getString("action"))
        assertEquals(sha, payload.getString("sha256"))
        assertTrue(
            OwnerLauncherUpdate.judge(200, "{\"ok\":true,\"executed\":true}")
                .contains("atualizando sozinho")
        )
        assertTrue(
            OwnerLauncherUpdate.judge(403, "{\"ok\":false,\"error\":\"forbidden\"}")
                .contains("forbidden")
        )
    }
}
