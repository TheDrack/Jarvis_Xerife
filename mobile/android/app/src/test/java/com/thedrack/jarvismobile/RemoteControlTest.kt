package com.thedrack.jarvismobile

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Controle remoto interno do Mobile, fatia 1 (30/12/2026):
 * mapeamento de teclas, julgamento da pós-condição, rota de
 * transporte/fallback, grade de ferramentas e critérios de
 * aposentadoria do Remote separado.
 */
class RemoteControlTest {

    @Test
    fun keyMappingMatchesLauncherRemoteKeyProtocol() {
        // Nomes e keycodes são os do remote_key do Launcher
        // (LanServer.remoteAction); mudar aqui sem mudar lá quebra.
        assertEquals("up", RemoteKey.UP.wire); assertEquals(19, RemoteKey.UP.keyCode)
        assertEquals("down", RemoteKey.DOWN.wire); assertEquals(20, RemoteKey.DOWN.keyCode)
        assertEquals("left", RemoteKey.LEFT.wire); assertEquals(21, RemoteKey.LEFT.keyCode)
        assertEquals("right", RemoteKey.RIGHT.wire); assertEquals(22, RemoteKey.RIGHT.keyCode)
        assertEquals("ok", RemoteKey.OK.wire); assertEquals(23, RemoteKey.OK.keyCode)
        assertEquals("back", RemoteKey.BACK.wire); assertEquals(4, RemoteKey.BACK.keyCode)
        assertEquals("home", RemoteKey.HOME.wire); assertEquals(3, RemoteKey.HOME.keyCode)
        assertEquals("vol_up", RemoteKey.VOL_UP.wire); assertEquals(24, RemoteKey.VOL_UP.keyCode)
        assertEquals("vol_down", RemoteKey.VOL_DOWN.wire)
        assertEquals(25, RemoteKey.VOL_DOWN.keyCode)
        assertEquals("play_pause", RemoteKey.PLAY_PAUSE.wire)
        assertEquals(RemoteKey.OK, RemoteKey.fromWire("ok"))
        assertNull(RemoteKey.fromWire("power"))
        // Sem tecla duplicada no fio.
        assertEquals(
            RemoteKey.entries.size,
            RemoteKey.entries.map { it.wire }.distinct().size
        )
    }

    @Test
    fun payloadReusesRemoteKeyAction() {
        val payload = JSONObject(RemoteControlContract.remoteKeyPayload(RemoteKey.UP))
        assertEquals("remote_key", payload.getString("action"))
        assertEquals("up", payload.getString("key"))
    }

    @Test
    fun executedOnlyWithProjectorPostconditionEcho() {
        val ok = RemoteControlContract.judgeKeyReply(
            200, """{"ok":true,"key":"up","keycode":19,"inject_ms":12}""", RemoteKey.UP
        )
        assertTrue(ok is RemoteControlContract.Outcome.Executed)
        assertEquals(12L, (ok as RemoteControlContract.Outcome.Executed).injectMs)

        // ok=true de outra tecla não é sucesso da apertada.
        val other = RemoteControlContract.judgeKeyReply(
            200, """{"ok":true,"key":"down","keycode":20}""", RemoteKey.UP
        )
        assertTrue(other is RemoteControlContract.Outcome.Failed)

        // Sem ok, sem sucesso — mesmo com HTTP 200.
        val notOk = RemoteControlContract.judgeKeyReply(
            200, """{"ok":false,"key":"up"}""", RemoteKey.UP
        )
        assertTrue(notOk is RemoteControlContract.Outcome.Failed)
    }

    @Test
    fun failuresDeclareExactReason() {
        val injection = RemoteControlContract.judgeKeyReply(
            200, """{"ok":false,"error":"key_injection_failed"}""", RemoteKey.OK
        )
        assertTrue(
            (injection as RemoteControlContract.Outcome.Failed).reason
                .contains("helper de entrada")
        )
        // 403 de escopo declara escopo; 403 sem escopo declara pareamento.
        val scope = RemoteControlContract.judgeKeyReply(
            403, """{"error":"scope_denied:navigate"}""", RemoteKey.OK
        )
        assertTrue(
            (scope as RemoteControlContract.Outcome.Failed).reason
                .contains("não tem permissão de navegação")
        )
        val auth = RemoteControlContract.judgeKeyReply(403, "{}", RemoteKey.OK)
        assertTrue(
            (auth as RemoteControlContract.Outcome.Failed).reason
                .contains("pareie de novo")
        )
        val unknown = RemoteControlContract.judgeKeyReply(
            200, """{"ok":false,"error":"unknown_key"}""", RemoteKey.HOME
        )
        assertTrue(
            (unknown as RemoteControlContract.Outcome.Failed).reason
                .contains("não conhece a tecla home")
        )
        val garbage = RemoteControlContract.judgeKeyReply(200, "não-json", RemoteKey.BACK)
        assertTrue(garbage is RemoteControlContract.Outcome.Failed)
    }

    @Test
    fun discreteKeyNeverWaitsOnBluetooth() {
        // O defeito de 30/12 (HID preso, D-pad morto) não se repete:
        // pareado no Wi-Fi, botão vai pelo Wi-Fi com ou sem Bluetooth.
        assertEquals(
            RemoteTransport.WIFI_LAN,
            RemoteTransportRouter.routeForKey(bluetoothConnected = false, wifiPaired = true)
        )
        assertEquals(
            RemoteTransport.WIFI_LAN,
            RemoteTransportRouter.routeForKey(bluetoothConnected = true, wifiPaired = true)
        )
        assertEquals(
            RemoteTransport.BLUETOOTH_HID,
            RemoteTransportRouter.routeForKey(bluetoothConnected = true, wifiPaired = false)
        )
        assertEquals(
            RemoteTransport.NONE,
            RemoteTransportRouter.routeForKey(bluetoothConnected = false, wifiPaired = false)
        )
        assertTrue(
            RemoteTransportRouter.declareKeyTransport(wifiPaired = true)
                .contains("não depende de Bluetooth")
        )
        assertTrue(
            RemoteTransportRouter.declareKeyTransport(wifiPaired = false)
                .contains("sem transporte")
        )
    }

    @Test
    fun pointerFallsBackToWifiWhenBluetoothDrops() {
        assertEquals(
            RemoteTransport.BLUETOOTH_HID,
            RemoteTransportRouter.routeForPointer(bluetoothConnected = true, wifiPaired = true)
        )
        assertEquals(
            RemoteTransport.WIFI_LAN,
            RemoteTransportRouter.routeForPointer(bluetoothConnected = false, wifiPaired = true)
        )
        assertEquals(
            RemoteTransport.NONE,
            RemoteTransportRouter.routeForPointer(bluetoothConnected = false, wifiPaired = false)
        )
    }

    @Test
    fun toolGridIsLauncherOfJarvisToolsWithRemoteFeatured() {
        val tools = JarvisToolGrid.tools()
        assertEquals("controle-remoto", JarvisToolGrid.featured().id)
        assertTrue(JarvisToolGrid.featured().featured)
        assertEquals(1, tools.count { it.featured })
        assertEquals(tools.size, tools.map { it.id }.distinct().size)
        // Controle interno mora na própria aba; o resto abre a aba dona.
        assertEquals(
            JarvisPages.CONTROLE,
            tools.first { it.id == "controle-remoto" }.targetPage
        )
        assertEquals(
            JarvisPages.CONVERSA,
            tools.first { it.id == "conversa" }.targetPage
        )
        assertEquals(
            JarvisPages.MUNDO,
            tools.first { it.id == "mundo" }.targetPage
        )
        assertNull(tools.first { it.id == "remote-separado" }.targetPage)
        // Launcher: toda ferramenta pronta abre página interna;
        // conversa é ferramenta exclusiva do assistente.
        assertTrue(
            tools.filter { it.state == JarvisToolState.PRONTA }
                .all { it.targetPage != null }
        )
        // Touchpad/laser implementados na atualização completa.
        assertEquals(
            JarvisToolState.PRONTA,
            tools.first { it.id == "touchpad-laser" }.state
        )
        assertEquals(
            JarvisToolState.RESERVA,
            tools.first { it.id == "remote-separado" }.state
        )
    }

    @Test
    fun separateAppRetiresOnlyAtHundredPercentProven() {
        // Fatia 1 implementa sem prova física: nada conta como provado.
        assertEquals(0, RemoteRetirement.provenCount())
        assertFalse(RemoteRetirement.canRetireSeparateApp())
        val byId = RemoteRetirement.criteria().associateBy { it.id }
        assertEquals(
            RemoteRetirement.CriterionState.IMPLEMENTADO_SEM_PROVA,
            byId.getValue("dpad-ok-voltar-home-volume").state
        )
        assertEquals(
            RemoteRetirement.CriterionState.IMPLEMENTADO_SEM_PROVA,
            byId.getValue("touchpad").state
        )
        assertEquals(
            RemoteRetirement.CriterionState.IMPLEMENTADO_SEM_PROVA,
            byId.getValue("laser").state
        )
        assertEquals(
            RemoteRetirement.CriterionState.IMPLEMENTADO_SEM_PROVA,
            byId.getValue("voz-controle").state
        )
        assertEquals(
            RemoteRetirement.CriterionState.IMPLEMENTADO_SEM_PROVA,
            byId.getValue("cantos").state
        )
        assertEquals(
            RemoteRetirement.CriterionState.PENDENTE,
            byId.getValue("prova-fisica").state
        )
        assertEquals(
            RemoteRetirement.criteria().size,
            RemoteRetirement.criteria().map { it.id }.distinct().size
        )
    }

    @Test
    fun powerPayloadsAreConfirmedAndScopeDeniedIsExact() {
        val power = org.json.JSONObject(
            RemoteControlContract.powerOffPayload()
        )
        assertEquals("power_off", power.getString("action"))
        assertEquals(true, power.getBoolean("confirm"))
        assertEquals(
            "screen_toggle",
            org.json.JSONObject(
                RemoteControlContract.screenTogglePayload()
            ).getString("action")
        )
        val denied = RemoteControlContract.judgeActionReply(
            403, """{"ok":false,"error":"scope_denied:power"}"""
        ) as RemoteControlContract.ActionOutcome.Failed
        assertEquals(true, denied.reason.contains("Power/Sleep"))
        val recent = RemoteControlContract.judgeActionReply(
            409, """{"ok":false,"error":"power_off_recently_sent"}"""
        ) as RemoteControlContract.ActionOutcome.Failed
        assertEquals(true, recent.reason.contains("não repito"))
        val claim = org.json.JSONObject(
            DotProjectorContract.pairClaimPayload("123456", "remote")
        )
        assertEquals("remote", claim.getString("function"))
    }

    @Test
    fun settingsBarOpensSpecificConfigPages() {
        val entries = JarvisSettingsBar.entries()
        assertEquals(JarvisPages.HOME, entries.first().page)
        assertEquals(
            listOf(
                JarvisPages.CFG_CONTROLE,
                JarvisPages.CFG_CONEXAO,
                JarvisPages.CFG_VOZ,
                JarvisPages.CFG_SESSAO
            ),
            entries.drop(1).map { it.page }
        )
        assertEquals(entries.size, entries.map { it.page }.distinct().size)
    }

    @Test
    fun completeControlPayloadsReuseExistingLanActions() {
        assertEquals("prev", RemoteKey.PREV.wire); assertEquals(88, RemoteKey.PREV.keyCode)
        assertEquals("next", RemoteKey.NEXT.wire); assertEquals(87, RemoteKey.NEXT.keyCode)
        assertEquals(
            "laser_show",
            JSONObject(RemoteControlContract.laserShowPayload()).getString("action")
        )
        val move = JSONObject(RemoteControlContract.laserMovePayload(1.4, -0.2))
        assertEquals("laser_move", move.getString("action"))
        assertEquals(1.0, move.getDouble("x"), 0.001)
        assertEquals(0.0, move.getDouble("y"), 0.001)
        assertEquals(
            "remote_move",
            JSONObject(RemoteControlContract.remoteMovePayload(10, -5))
                .getString("action")
        )
        assertEquals(
            1,
            JSONObject(RemoteControlContract.remoteTapPayload(1)).getInt("button")
        )
        assertEquals(
            "remote_text",
            JSONObject(RemoteControlContract.remoteTextPayload("oi"))
                .getString("action")
        )
        assertEquals(
            "open_app",
            JSONObject(RemoteControlContract.openAppPayload("com.x"))
                .getString("action")
        )
    }

    @Test
    fun actionOutcomeOnlyWithOkTrue() {
        assertTrue(
            RemoteControlContract.judgeActionReply(
                200, "{\"ok\":true,\"action\":\"laser_show\"}"
            ) is RemoteControlContract.ActionOutcome.Executed
        )
        val denied = RemoteControlContract.judgeActionReply(
            403, "{\"ok\":false,\"error\":\"scope_denied:power\"}"
        )
        assertTrue(denied is RemoteControlContract.ActionOutcome.Failed)
        val ime = RemoteControlContract.judgeActionReply(
            200, "{\"ok\":false,\"error\":\"ime_not_active_or_helper_down\"}"
        )
        assertTrue(ime is RemoteControlContract.ActionOutcome.Failed)
        assertTrue(
            (ime as RemoteControlContract.ActionOutcome.Failed).reason
                .contains("campo de texto")
        )
    }
}
