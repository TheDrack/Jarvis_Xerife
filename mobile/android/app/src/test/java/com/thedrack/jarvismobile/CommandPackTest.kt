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

    @Test
    fun packCommandsAndAutomationFeedMacros() {
        val payload = JSONObject(
            """{"commands":[
              {"id":"pause","frases":["pausa"],"acao":"remote_key","tecla":"play_pause"},
              {"id":"silencia","frases":["silencia"],"acao":"volume_set","percent":20},
              {"id":"cinema","frases":["cinema","modo cinema"],"acao":"automation",
               "passos":[{"acao":"remote_key","tecla":"home"},
                          {"acao":"volume_set","percent":40},
                          {"acao":"speak","texto":"Pronto"}]}
            ]}"""
        )
        val pack = CommandPack.parse(2, payload, CommandPack.sha256(payload))
        assertTrue(pack != null)
        assertEquals("play_pause", CommandPack.keyForPhrase(pack!!, "pausa"))
        assertEquals("volume_set", CommandPack.commandForPhrase(pack, "silencia")?.optString("acao"))
        assertNull(CommandPack.keyForPhrase(pack, "silencia"))

        val macros = CommandPack.macros(pack)
        assertEquals(1, macros.size)
        val cinema = VoiceMacros.match("cinema", emptyMap(), macros)
        assertEquals("modo cinema", cinema?.name)
        assertEquals(3, cinema?.packSteps?.length())
        assertEquals(
            listOf("tecla home", "volume 40 por cento", "falar Pronto"),
            cinema?.steps
        )
        assertTrue(VoiceMacros.match("modo cinema", emptyMap(), macros) != null)
    }

    @Test
    fun automationStepsValidateTheirOwnFields() {
        fun packWithStep(step: String): JSONObject {
            val raw = "{\"commands\":[{\"id\":\"x\",\"frases\":[\"x\"]," +
                "\"acao\":\"automation\",\"passos\":[" + step + "]}]}"
            return JSONObject(raw)
        }
        assertTrue(CommandPack.validate(
            packWithStep("""{"acao":"remote_key","tecla":"power"}""")
        ).isNotEmpty())
        assertTrue(CommandPack.validate(
            packWithStep("""{"acao":"volume_set","percent":101}""")
        ).isNotEmpty())
        assertTrue(CommandPack.validate(
            packWithStep("""{"acao":"speak","texto":""}""")
        ).isNotEmpty())
        assertTrue(CommandPack.validate(
            packWithStep("""{"acao":"automation","passos":[]}""")
        ).isNotEmpty())
        assertTrue(CommandPack.validate(
            packWithStep("""{"acao":"remote_key","tecla":"home"}""")
        ).isEmpty())
        assertTrue(CommandPack.validate(
            packWithStep("""{"acao":"volume_set","percent":40}""")
        ).isEmpty())
    }
}
