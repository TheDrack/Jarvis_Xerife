package com.thedrack.jarvismobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HudShellTest {
    @Test
    fun mobileUrlAddsFilteredView() {
        assertEquals(
            "http://192.168.0.15:8777/?view=mobile",
            HudTarget.mobileUrl("http://192.168.0.15:8777")
        )
        assertEquals(
            "http://192.168.0.15:8777/?view=mobile",
            HudTarget.mobileUrl("http://192.168.0.15:8777/")
        )
    }

    @Test
    fun dotRedactsSecretsBeforeSync() {
        val redacted = DotContract.redact("minha senha é abc123 e token: xyz")
        assertFalse(redacted.contains("abc123"))
        assertFalse(redacted.contains("xyz"))
    }

    @Test
    fun dotPrivateMarkerNeverSyncs() {
        assertTrue(DotContract.isPrivate("isso não sobe: coloca desenho"))
        assertFalse(DotContract.isPrivate("coloca desenho"))
    }
}
