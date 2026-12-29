package com.thedrack.jarvismobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Instant

class PairingGrantTest {

    private val now: Instant = Instant.parse("2026-12-29T12:00:00Z")
    private val hash = "a".repeat(64)

    private fun grantJson(
        version: String = "1",
        sessionId: String = "\"sess-123\"",
        profile: String = "\"termux\"",
        capabilities: String = "[\"shell\",\"status\"]",
        secretSha256: String = "\"$hash\"",
        issuedAt: String = "\"2026-12-29T11:59:00Z\"",
        pairingExpiresAt: String = "\"2026-12-29T12:10:00Z\"",
        absoluteExpiresAt: String = "\"2027-01-05T11:59:00Z\"",
        nonce: String = "\"nonce-abc\"",
        extraField: String = ""
    ): String =
        "{\"version\":$version,\"session_id\":$sessionId,\"profile\":$profile," +
            "\"capabilities\":$capabilities,\"secret_sha256\":$secretSha256," +
            "\"issued_at\":$issuedAt,\"pairing_expires_at\":$pairingExpiresAt," +
            "\"absolute_expires_at\":$absoluteExpiresAt,\"nonce\":$nonce$extraField}"

    private fun parse(json: String): PairingGrant =
        PairingGrantContract.parseAndValidate(json, now)

    private fun assertRejected(json: String) {
        assertThrows(PairingGrantException::class.java) { parse(json) }
    }

    @Test
    fun acceptsValidGrantAtExactlySevenDayCeiling() {
        val grant = parse(grantJson())
        assertEquals(1, grant.version)
        assertEquals("sess-123", grant.sessionId)
        assertEquals("termux", grant.profile)
        assertEquals(listOf("shell", "status"), grant.capabilities)
        assertEquals("nonce-abc", grant.nonce)
        assertEquals("aaaaaaaa", grant.secretHashPrefix())
    }

    @Test
    fun canonicalJsonSortsKeysAndUsesCompactSeparators() {
        val grant = parse(grantJson())
        assertEquals(
            "{\"absolute_expires_at\":\"2027-01-05T11:59:00Z\"," +
                "\"capabilities\":[\"shell\",\"status\"]," +
                "\"issued_at\":\"2026-12-29T11:59:00Z\"," +
                "\"nonce\":\"nonce-abc\"," +
                "\"pairing_expires_at\":\"2026-12-29T12:10:00Z\"," +
                "\"profile\":\"termux\"," +
                "\"secret_sha256\":\"$hash\"," +
                "\"session_id\":\"sess-123\",\"version\":1}",
            grant.canonicalJson()
        )
        assertEquals(
            grant.canonicalJson(),
            String(grant.canonicalBytes(), Charsets.UTF_8)
        )
    }

    @Test
    fun canonicalJsonEscapesLikeUtf8JsonDumps() {
        // Aspas, barra e unicode cru (UTF-8, sem \uXXXX para acento).
        val grant = parse(grantJson(profile = "\"perfil \\\"x\\\" \\\\ ç\""))
        assertTrue(grant.canonicalJson().contains("\"profile\":\"perfil \\\"x\\\" \\\\ ç\""))
        // Controles viram escapes curtos ou \u00XX, como no json.dumps.
        assertEquals("\"a\\nb\\u0001c\"", jsonEscape("a\nb\u0001c"))
    }

    @Test
    fun canonicalBytesSignAndVerifyWithEcP256() {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val keyPair = generator.generateKeyPair()
        val grant = parse(grantJson())

        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private)
        signer.update(grant.canonicalBytes())
        val signature = signer.sign()

        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(keyPair.public)
        verifier.update(grant.canonicalBytes())
        assertTrue(verifier.verify(signature))

        // Grant adulterado (perfil trocado) não verifica com a mesma assinatura.
        val tampered = parse(grantJson(profile = "\"admin\""))
        val tamperedVerifier = Signature.getInstance("SHA256withECDSA")
        tamperedVerifier.initVerify(keyPair.public)
        tamperedVerifier.update(tampered.canonicalBytes())
        assertFalse(tamperedVerifier.verify(signature))
    }

    @Test
    fun rejectsMalformedJsonAndTrailingGarbage() {
        assertRejected("não é json")
        assertRejected(grantJson() + " lixo")
        assertRejected(grantJson().dropLast(1))
        assertRejected("[1,2,3]")
    }

    @Test
    fun rejectsDuplicateKeysAndUnknownOrMissingFields() {
        assertRejected(grantJson(extraField = ",\"nonce\":\"outro\""))
        assertRejected(grantJson(extraField = ",\"segredo\":\"não-pode\""))
        assertRejected(grantJson().replace(",\"nonce\":\"nonce-abc\"", ""))
    }

    @Test
    fun rejectsUnsupportedVersion() {
        assertRejected(grantJson(version = "2"))
        assertRejected(grantJson(version = "1.0"))
        assertRejected(grantJson(version = "\"1\""))
    }

    @Test
    fun rejectsUnsortedDuplicateOrInvalidCapabilities() {
        assertRejected(grantJson(capabilities = "[\"status\",\"shell\"]"))
        assertRejected(grantJson(capabilities = "[\"shell\",\"shell\"]"))
        assertRejected(grantJson(capabilities = "[\"shell\",7]"))
        assertRejected(grantJson(capabilities = "\"shell\""))
        assertRejected(grantJson(capabilities = "[\"\"]"))
    }

    @Test
    fun rejectsBadSecretHash() {
        assertRejected(grantJson(secretSha256 = "\"abc\""))
        assertRejected(grantJson(secretSha256 = "\"${"g".repeat(64)}\""))
        assertRejected(grantJson(secretSha256 = "123"))
    }

    @Test
    fun rejectsBlankOrControlFields() {
        assertRejected(grantJson(sessionId = "\"\""))
        assertRejected(grantJson(profile = "\"  \\u0007\""))
        assertRejected(grantJson(nonce = "null"))
    }

    @Test
    fun rejectsPairingExpiryInThePast() {
        assertRejected(grantJson(pairingExpiresAt = "\"2026-12-29T11:59:59Z\""))
        assertRejected(grantJson(pairingExpiresAt = "\"2026-12-29T12:00:00Z\""))
    }

    @Test
    fun rejectsAbsoluteCeilingBeyondSevenDays() {
        assertRejected(grantJson(absoluteExpiresAt = "\"2027-01-05T11:59:01Z\""))
        assertRejected(grantJson(absoluteExpiresAt = "\"2027-02-01T00:00:00Z\""))
    }

    @Test
    fun rejectsIncoherentDeadlines() {
        // Pareamento depois do teto absoluto.
        assertRejected(
            grantJson(
                pairingExpiresAt = "\"2026-12-30T12:00:00Z\"",
                absoluteExpiresAt = "\"2026-12-30T11:00:00Z\""
            )
        )
        // Teto absoluto antes da emissão.
        assertRejected(grantJson(absoluteExpiresAt = "\"2026-12-29T11:00:00Z\""))
        // Emissão no futuro além da tolerância de relógio.
        assertRejected(
            grantJson(
                issuedAt = "\"2026-12-29T13:00:00Z\"",
                pairingExpiresAt = "\"2026-12-29T13:10:00Z\"",
                absoluteExpiresAt = "\"2027-01-05T13:00:00Z\""
            )
        )
        // Datas que não são ISO 8601.
        assertRejected(grantJson(issuedAt = "\"29/12/2026 11:59\""))
        assertRejected(grantJson(pairingExpiresAt = "\"amanhã\""))
    }

    @Test
    fun acceptsIso8601WithOffsetAndFractionalSeconds() {
        val grant = parse(
            grantJson(
                issuedAt = "\"2026-12-29T08:59:00.500-03:00\"",
                pairingExpiresAt = "\"2026-12-29T09:10:00-03:00\"",
                absoluteExpiresAt = "\"2027-01-05T08:59:00-03:00\""
            )
        )
        // Os textos originais são preservados nos bytes canônicos.
        assertTrue(grant.canonicalJson().contains("2026-12-29T08:59:00.500-03:00"))
    }

    @Test
    fun signedAndRefusalResponseShapes() {
        val grant = parse(grantJson())
        val signed = PairingGrantContract.signedResponseJson(grant, "assinatura", "chave")
        assertEquals(
            "{\"grant\":${grant.canonicalJson()},\"signature\":\"assinatura\",\"public_key\":\"chave\"}",
            signed
        )
        assertEquals(
            "{\"error\":\"recusado\",\"nonce\":\"nonce-abc\"}",
            PairingGrantContract.refusalJson("nonce-abc")
        )
        assertEquals(
            "{\"error\":\"recusado\",\"nonce\":\"a\\\"b\"}",
            PairingGrantContract.refusalJson("a\"b")
        )
    }

    @Test
    fun base64UrlHasNoPaddingAndUsesUrlAlphabet() {
        assertEquals("-__-", PairingGrantContract.base64UrlNoPadding(byteArrayOf(0xFB.toByte(), 0xFF.toByte(), 0xFE.toByte())))
        assertEquals("YWI", PairingGrantContract.base64UrlNoPadding("ab".toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun fingerprintIsColonSeparatedUppercaseSha256() {
        // SHA-256("abc") conhecido.
        assertEquals(
            "BA:78:16:BF:8F:01:CF:EA:41:41:40:DE:5D:AE:22:23:" +
                "B0:03:61:A3:96:17:7A:9C:B4:10:FF:61:F2:00:15:AD",
            PairingGrantContract.fingerprintSha256("abc".toByteArray(Charsets.UTF_8))
        )
    }
}
