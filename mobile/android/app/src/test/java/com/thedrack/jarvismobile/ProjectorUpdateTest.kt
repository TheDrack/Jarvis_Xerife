package com.thedrack.jarvismobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectorUpdateTest {

    @Test
    fun ownerCredentialIsPairingWithoutClientId() {
        assertTrue(ProjectorUpdateLogic.hasOwnerCredential(""))
        assertTrue(ProjectorUpdateLogic.hasOwnerCredential("  "))
        assertFalse(ProjectorUpdateLogic.hasOwnerCredential("client-123"))
        assertFalse(ProjectorUpdateLogic.hasOwnerCredential(null))
    }

    @Test
    fun payloadCarriesOnlyTheAction() {
        val payload = ProjectorUpdateLogic.payload(
            ProjectorUpdateLogic.ACTION_INSTALL
        )
        assertTrue(payload.contains("launcher_update_install"))
        assertFalse(payload.contains("token"))
    }

    @Test
    fun scopeDenialDeclaresOwnerPath() {
        val message = ProjectorUpdateLogic.judgeReply(
            403, """{"ok":false,"error":"scope_denied:maintenance"}"""
        )
        assertTrue(message.contains("não é de dono"))
        assertTrue(message.contains("Atualização automática"))
    }

    @Test
    fun availableUpdateIsDeclaredWithVersions() {
        val message = ProjectorUpdateLogic.judgeReply(
            200,
            """{"ok":true,"update_available":true,""" +
                """"offer_version_name":"4.90",""" +
                """"launcher_version_name":"4.89",""" +
                """"launcher_version_code":94,""" +
                """"update_status":"Atualização disponível."}"""
        )
        assertTrue(message.contains("4.90"))
        assertTrue(message.contains("4.89"))
    }

    @Test
    fun rollbackOfferIsDeclared() {
        val message = ProjectorUpdateLogic.judgeReply(
            200,
            """{"ok":true,"launcher_version_name":"4.90",""" +
                """"launcher_version_code":95,""" +
                """"rollback_offered":true,""" +
                """"previous_version_code":94,""" +
                """"update_status":"sem health"}"""
        )
        assertTrue(message.contains("94"))
        assertTrue(message.contains("Volta"))
    }

    @Test
    fun unreadableReplyAffirmsNothing() {
        val message = ProjectorUpdateLogic.judgeReply(200, "lixo")
        assertTrue(message.contains("ilegível"))
        assertEquals(
            "Atualização automática do projetor",
            ProjectorUpdateLogic.buttonLabel(false, null)
        )
    }
}
