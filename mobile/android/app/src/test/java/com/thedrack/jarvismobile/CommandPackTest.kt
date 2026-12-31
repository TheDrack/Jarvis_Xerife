package com.thedrack.jarvismobile

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandPackTest {
    @Test
    fun embeddedSeedPauseMediaKeyAndHash() {
        val pack = CommandPack.embedded()
        assertEquals("play_pause", CommandPack.keyForPhrase(pack, "pausa"))
        assertEquals(
            "fbfd39e73632d1693b05baf4eebb7eb3b14866226c2685509cfba5f4181b158a",
            pack.sha256
        )
    }

    @Test
    fun rejectsArbitraryActionAndPowerKey() {
        val shell = JSONObject(
            """{"commands":[{"id":"x","frases":["x"],"acao":"shell"}]}"""
        )
        assertTrue(CommandPack.validate(shell).isNotEmpty())
        val power = JSONObject(
            """{"commands":[{"id":"x","frases":["x"],"acao":"remote_key","tecla":"power"}]}"""
        )
        assertTrue(CommandPack.validate(power).isNotEmpty())
        assertNull(CommandPack.parse(2, shell, CommandPack.sha256(shell)))
    }

    @Test
    fun hashMismatchRejected() {
        val payload = JSONObject(CommandPack.EMBEDDED_PAYLOAD)
        assertNull(CommandPack.parse(2, payload, "0".repeat(64)))
    }
}
