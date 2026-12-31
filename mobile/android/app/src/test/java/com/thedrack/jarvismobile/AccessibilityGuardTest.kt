package com.thedrack.jarvismobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Paridade MuseDive com gates mais duros (30/12/2026). */
class AccessibilityGuardTest {
    private val own = "com.thedrack.jarvismobile"

    @Test
    fun blockedAndOwnPackagesAreNeverReadOrTouched() {
        assertEquals(
            AccessibilityGuard.Decision.BLOCKED_BY_OWNER,
            AccessibilityGuard.decide("com.exemplo.banco", own, setOf("com.exemplo.banco"), emptySet(), false)
        )
        assertEquals(
            AccessibilityGuard.Decision.BLOCKED_BY_OWNER,
            AccessibilityGuard.decide(own, own, emptySet(), emptySet(), false)
        )
    }

    @Test
    fun sensitivePackageHeuristicFailsSafe() {
        assertTrue(AccessibilityGuard.looksSensitivePackage("com.exemplo.wallet"))
        assertTrue(AccessibilityGuard.looksSensitivePackage("br.com.exemplo.banco"))
        assertFalse(AccessibilityGuard.looksSensitivePackage("com.google.android.youtube"))
        assertEquals(
            AccessibilityGuard.Decision.BLOCKED_SENSITIVE,
            AccessibilityGuard.decide("com.exemplo.wallet", own, emptySet(), emptySet(), false)
        )
        // Sem janela conhecida não lê nada.
        assertEquals(
            AccessibilityGuard.Decision.BLOCKED_SENSITIVE,
            AccessibilityGuard.decide(null, own, emptySet(), emptySet(), false)
        )
    }

    @Test
    fun killSwitchAndPauseWinButEscapeAlwaysWorks() {
        assertEquals(
            AccessibilityGuard.Decision.KILL_SWITCH,
            AccessibilityGuard.decide("com.exemplo.pagamento", own, emptySet(), setOf("com.exemplo.pagamento"), false)
        )
        assertEquals(
            AccessibilityGuard.Decision.PAUSED,
            AccessibilityGuard.decide("com.google.android.youtube", own, emptySet(), emptySet(), true)
        )
        assertEquals(
            AccessibilityGuard.Decision.ALLOW,
            AccessibilityGuard.decide("com.exemplo.banco", own, setOf("com.exemplo.banco"), emptySet(), true, escapeAction = true)
        )
    }

    @Test
    fun sensitiveLabelsNeedOwnerConfirmation() {
        assertTrue(AccessibilityGuard.isSensitiveLabel("Enviar"))
        assertTrue(AccessibilityGuard.isSensitiveLabel("Confirmar compra"))
        assertTrue(AccessibilityGuard.isSensitiveLabel("Pagar agora"))
        assertTrue(AccessibilityGuard.isSensitiveLabel("Excluir conta"))
        assertFalse(AccessibilityGuard.isSensitiveLabel("Reproduzir"))
        assertFalse(AccessibilityGuard.isSensitiveLabel("Próximo vídeo"))
    }

    @Test
    fun confirmationDigestBindsExactCommandAndExpires() {
        val digest = AccessibilityGuard.confirmationDigest("click_text", "Enviar", "com.whatsapp")
        assertTrue(
            AccessibilityGuard.confirmationValid(digest, "click_text", "Enviar", "com.whatsapp", 2_000, 1_000)
        )
        // Alvo trocado = outro digest = negado.
        assertFalse(
            AccessibilityGuard.confirmationValid(digest, "click_text", "Pagar", "com.whatsapp", 2_000, 1_000)
        )
        // App trocado = negado. Vencido = negado.
        assertFalse(
            AccessibilityGuard.confirmationValid(digest, "click_text", "Enviar", "com.outro.app", 2_000, 1_000)
        )
        assertFalse(
            AccessibilityGuard.confirmationValid(digest, "click_text", "Enviar", "com.whatsapp", 2_000, 2_001)
        )
    }

    @Test
    fun packageListParsingIsForgivingButTyped() {
        assertEquals(
            setOf("com.a.b", "com.c.d"),
            AccessibilityGuard.parsePackageList("com.a.b, COM.C.D\nlixo-sem-ponto")
        )
    }
}
