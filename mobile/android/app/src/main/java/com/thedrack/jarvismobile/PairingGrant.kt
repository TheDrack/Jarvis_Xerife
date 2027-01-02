package com.thedrack.jarvismobile

import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.Base64

/**
 * Contrato canônico do grant de pareamento (não mudar sem mudar a CLI junto):
 *
 * {"version":1,"session_id":str,"profile":str,"capabilities":[ordenadas],
 *  "secret_sha256":hex,"issued_at":ISO8601 UTC,"pairing_expires_at":ISO,
 *  "absolute_expires_at":ISO,"nonce":str}
 *
 * Bytes canônicos = JSON com chaves ordenadas, separadores (",",":"), UTF-8,
 * sem espaços. A assinatura é ECDSA P-256 (SHA256withECDSA, DER) sobre esses
 * bytes, em base64url sem padding; a chave pública é SubjectPublicKeyInfo
 * DER, também base64url sem padding.
 *
 * Este arquivo é Kotlin/JVM puro (sem Android framework) para ser testável em
 * testes unitários JVM. O segredo do pareamento nunca chega aqui: o grant só
 * carrega o SHA-256 dele.
 */
data class PairingGrant(
    val version: Int,
    val sessionId: String,
    val profile: String,
    val capabilities: List<String>,
    val secretSha256: String,
    val issuedAtRaw: String,
    val pairingExpiresAtRaw: String,
    val absoluteExpiresAtRaw: String,
    val nonce: String,
    val issuedAt: Instant,
    val pairingExpiresAt: Instant,
    val absoluteExpiresAt: Instant
) {
    /** JSON canônico: chaves ordenadas, separadores (",",":"), sem espaços. */
    fun canonicalJson(): String {
        val caps = capabilities.joinToString(",") { jsonEscape(it) }
        return "{" +
            "\"absolute_expires_at\":${jsonEscape(absoluteExpiresAtRaw)}," +
            "\"capabilities\":[$caps]," +
            "\"issued_at\":${jsonEscape(issuedAtRaw)}," +
            "\"nonce\":${jsonEscape(nonce)}," +
            "\"pairing_expires_at\":${jsonEscape(pairingExpiresAtRaw)}," +
            "\"profile\":${jsonEscape(profile)}," +
            "\"secret_sha256\":${jsonEscape(secretSha256)}," +
            "\"session_id\":${jsonEscape(sessionId)}," +
            "\"version\":$version" +
            "}"
    }

    fun canonicalBytes(): ByteArray = canonicalJson().toByteArray(Charsets.UTF_8)

    /** Prefixo curto do hash para conferência visual; nunca o hash inteiro. */
    fun secretHashPrefix(): String = secretSha256.take(8)
}

class PairingGrantException(message: String) : Exception(message)

object PairingGrantContract {
    const val VERSION = 1
    const val MAX_GRANT_JSON_CHARS = 16_384
    const val MAX_CAPABILITIES = 64

    /** Teto absoluto: no máximo 7 dias depois da emissão (igual é aceito). */
    val MAX_ABSOLUTE_LIFETIME: Duration = Duration.ofDays(7)

    /** Tolerância para issued_at levemente à frente do relógio do aparelho. */
    val ISSUED_AT_CLOCK_SKEW: Duration = Duration.ofMinutes(5)

    private val EXPECTED_FIELDS = setOf(
        "version", "session_id", "profile", "capabilities", "secret_sha256",
        "issued_at", "pairing_expires_at", "absolute_expires_at", "nonce"
    )

    /**
     * Faz parse estrito e valida o grant. Lança [PairingGrantException] com
     * motivo legível (sem ecoar valores sensíveis) para qualquer grant
     * malformado, versão errada ou prazos incoerentes.
     */
    fun parseAndValidate(json: String, now: Instant): PairingGrant {
        if (json.length > MAX_GRANT_JSON_CHARS) {
            throw PairingGrantException("grant grande demais")
        }
        val root = JsonParser(json).parseDocument()
        val obj = root as? Map<*, *>
            ?: throw PairingGrantException("grant não é um objeto JSON")
        @Suppress("UNCHECKED_CAST")
        val fields = obj as Map<String, Any?>
        if (fields.keys != EXPECTED_FIELDS) {
            throw PairingGrantException("campos do grant diferentes do contrato")
        }

        val versionRaw = (fields["version"] as? JsonNumber)?.raw
            ?: throw PairingGrantException("version ausente ou não numérica")
        if (versionRaw != VERSION.toString()) {
            throw PairingGrantException("version não suportada: $versionRaw")
        }

        val sessionId = requiredString(fields, "session_id", maxChars = 128)
        val profile = requiredString(fields, "profile", maxChars = 64)
        val nonce = requiredString(fields, "nonce", maxChars = 128)
        val secretSha256 = requiredString(fields, "secret_sha256", maxChars = 64)
        if (secretSha256.length != 64 || secretSha256.any { it !in HEX_CHARS }) {
            throw PairingGrantException("secret_sha256 não é um SHA-256 em hex")
        }

        val capabilities = parseCapabilities(fields["capabilities"])

        val issuedAtRaw = requiredString(fields, "issued_at", maxChars = 40)
        val pairingRaw = requiredString(fields, "pairing_expires_at", maxChars = 40)
        val absoluteRaw = requiredString(fields, "absolute_expires_at", maxChars = 40)
        val issuedAt = parseInstant(issuedAtRaw, "issued_at")
        val pairingExpiresAt = parseInstant(pairingRaw, "pairing_expires_at")
        val absoluteExpiresAt = parseInstant(absoluteRaw, "absolute_expires_at")

        if (issuedAt.isAfter(now.plus(ISSUED_AT_CLOCK_SKEW))) {
            throw PairingGrantException("issued_at no futuro")
        }
        if (!pairingExpiresAt.isAfter(now)) {
            throw PairingGrantException("pairing_expires_at já venceu")
        }
        if (!pairingExpiresAt.isAfter(issuedAt)) {
            throw PairingGrantException("pairing_expires_at não é depois de issued_at")
        }
        if (!absoluteExpiresAt.isAfter(issuedAt)) {
            throw PairingGrantException("absolute_expires_at não é depois de issued_at")
        }
        if (pairingExpiresAt.isAfter(absoluteExpiresAt)) {
            throw PairingGrantException("pairing_expires_at depois do teto absoluto")
        }
        if (absoluteExpiresAt.isAfter(issuedAt.plus(MAX_ABSOLUTE_LIFETIME))) {
            throw PairingGrantException("teto absoluto além de issued_at + 7 dias")
        }

        return PairingGrant(
            version = VERSION,
            sessionId = sessionId,
            profile = profile,
            capabilities = capabilities,
            secretSha256 = secretSha256,
            issuedAtRaw = issuedAtRaw,
            pairingExpiresAtRaw = pairingRaw,
            absoluteExpiresAtRaw = absoluteRaw,
            nonce = nonce,
            issuedAt = issuedAt,
            pairingExpiresAt = pairingExpiresAt,
            absoluteExpiresAt = absoluteExpiresAt
        )
    }

    /** Resposta de sucesso gravada em Download/jarvis-pairing-grant.json. */
    fun signedResponseJson(grant: PairingGrant, signatureB64Url: String, publicKeyB64Url: String): String =
        "{\"grant\":${grant.canonicalJson()}," +
            "\"signature\":${jsonEscape(signatureB64Url)}," +
            "\"public_key\":${jsonEscape(publicKeyB64Url)}}"

    /** Resposta de recusa explícita, para a CLI detectar sem esperar timeout. */
    fun refusalJson(nonce: String): String =
        "{\"error\":\"recusado\",\"nonce\":${jsonEscape(nonce)}}"

    fun base64UrlNoPadding(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** Fingerprint SHA-256 da chave pública (DER), hex maiúsculo com ":". */
    fun fingerprintSha256(publicKeyDer: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(publicKeyDer)
        return digest.joinToString(":") { byte ->
            (byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0')
        }
    }

    private val HEX_CHARS = ('0'..'9').toSet() + ('a'..'f').toSet() + ('A'..'F').toSet()

    private fun requiredString(fields: Map<String, Any?>, name: String, maxChars: Int): String {
        val value = fields[name] as? String
            ?: throw PairingGrantException("$name ausente ou não é texto")
        if (value.isEmpty() || value.length > maxChars) {
            throw PairingGrantException("$name vazio ou grande demais")
        }
        if (value.any { it < ' ' || it == '\u007F' }) {
            throw PairingGrantException("$name contém caracteres de controle")
        }
        return value
    }

    private fun parseCapabilities(raw: Any?): List<String> {
        val list = raw as? List<*>
            ?: throw PairingGrantException("capabilities ausente ou não é lista")
        if (list.size > MAX_CAPABILITIES) {
            throw PairingGrantException("capabilities demais")
        }
        val capabilities = list.map { item ->
            val capability = item as? String
                ?: throw PairingGrantException("capability não é texto")
            if (capability.isEmpty() || capability.length > 128 ||
                capability.any { it <= ' ' || it == '\u007F' }
            ) {
                throw PairingGrantException("capability inválida")
            }
            capability
        }
        // Contrato exige lista ordenada; duplicada também quebra a ordem estrita.
        for (index in 1 until capabilities.size) {
            if (capabilities[index - 1] >= capabilities[index]) {
                throw PairingGrantException("capabilities fora de ordem ou duplicadas")
            }
        }
        return capabilities
    }

    private fun parseInstant(raw: String, name: String): Instant {
        if (!raw.contains('T')) {
            throw PairingGrantException("$name não é ISO 8601")
        }
        try {
            return Instant.parse(raw)
        } catch (_: DateTimeParseException) {
            // Tenta com offset explícito (ex.: -03:00) antes de recusar.
        }
        try {
            return OffsetDateTime.parse(raw).toInstant()
        } catch (_: DateTimeParseException) {
            throw PairingGrantException("$name não é ISO 8601 válido")
        }
    }
}

/** Escape JSON mínimo e determinístico (mesmo resultado do json.dumps UTF-8). */
internal fun jsonEscape(value: String): String {
    val out = StringBuilder(value.length + 2)
    out.append('"')
    for (ch in value) {
        when (ch) {
            '"' -> out.append("\\\"")
            '\\' -> out.append("\\\\")
            '\b' -> out.append("\\b")
            '\u000C' -> out.append("\\f")
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            else -> if (ch < ' ') {
                out.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
            } else {
                out.append(ch)
            }
        }
    }
    out.append('"')
    return out.toString()
}

internal class JsonNumber(val raw: String)

/**
 * Parser JSON mínimo e estrito: rejeita chaves duplicadas, lixo após o
 * documento, controles crus em strings e profundidade excessiva. Existe para
 * a validação/canonicalização não depender do org.json do Android (stub em
 * teste JVM) nem aceitar silenciosamente o que o contrato não prevê.
 */
internal class JsonParser(private val input: String) {
    private var pos = 0

    fun parseDocument(): Any? {
        val value = parseValue(depth = 0)
        skipWhitespace()
        if (pos != input.length) fail("conteúdo após o documento JSON")
        return value
    }

    private fun parseValue(depth: Int): Any? {
        if (depth > MAX_DEPTH) fail("JSON profundo demais")
        skipWhitespace()
        if (pos >= input.length) fail("fim inesperado do JSON")
        return when (val ch = input[pos]) {
            '{' -> parseObject(depth)
            '[' -> parseArray(depth)
            '"' -> parseString()
            't' -> parseLiteral("true", true)
            'f' -> parseLiteral("false", false)
            'n' -> parseLiteral("null", null)
            '-', in '0'..'9' -> parseNumber()
            else -> fail("caractere inesperado no JSON: $ch")
        }
    }

    private fun parseObject(depth: Int): Map<String, Any?> {
        pos++ // '{'
        val result = LinkedHashMap<String, Any?>()
        skipWhitespace()
        if (consume('}')) return result
        while (true) {
            skipWhitespace()
            if (pos >= input.length || input[pos] != '"') fail("chave de objeto esperada")
            val key = parseString()
            skipWhitespace()
            if (!consume(':')) fail("':' esperado após chave")
            val value = parseValue(depth + 1)
            if (result.containsKey(key)) fail("chave duplicada no JSON")
            result[key] = value
            skipWhitespace()
            if (consume('}')) return result
            if (!consume(',')) fail("',' ou '}' esperado em objeto")
        }
    }

    private fun parseArray(depth: Int): List<Any?> {
        pos++ // '['
        val result = mutableListOf<Any?>()
        skipWhitespace()
        if (consume(']')) return result
        while (true) {
            result.add(parseValue(depth + 1))
            skipWhitespace()
            if (consume(']')) return result
            if (!consume(',')) fail("',' ou ']' esperado em lista")
        }
    }

    private fun parseString(): String {
        pos++ // '"'
        val out = StringBuilder()
        while (true) {
            if (pos >= input.length) fail("string não terminada")
            val ch = input[pos++]
            when {
                ch == '"' -> return out.toString()
                ch == '\\' -> out.append(parseEscape())
                ch < ' ' -> fail("caractere de controle cru em string")
                ch.isHighSurrogate() -> {
                    if (pos < input.length && input[pos].isLowSurrogate()) {
                        out.append(ch).append(input[pos++])
                    } else {
                        fail("surrogate alto sem par")
                    }
                }
                ch.isLowSurrogate() -> fail("surrogate baixo sem par")
                else -> out.append(ch)
            }
        }
    }

    private fun parseEscape(): String {
        if (pos >= input.length) fail("escape não terminado")
        return when (val esc = input[pos++]) {
            '"' -> "\""
            '\\' -> "\\"
            '/' -> "/"
            'b' -> "\b"
            'f' -> "\u000C"
            'n' -> "\n"
            'r' -> "\r"
            't' -> "\t"
            'u' -> {
                val first = parseHex4()
                when {
                    first.isHighSurrogate() -> {
                        if (pos + 1 < input.length && input[pos] == '\\' && input[pos + 1] == 'u') {
                            pos += 2
                            val second = parseHex4()
                            if (!second.isLowSurrogate()) fail("surrogate baixo esperado")
                            String(charArrayOf(first, second))
                        } else {
                            fail("surrogate alto sem par")
                        }
                    }
                    first.isLowSurrogate() -> fail("surrogate baixo sem par")
                    else -> first.toString()
                }
            }
            else -> fail("escape inválido: \\$esc")
        }
    }

    private fun parseHex4(): Char {
        if (pos + 4 > input.length) fail("\\u incompleto")
        var value = 0
        repeat(4) {
            val ch = input[pos++]
            val digit = when (ch) {
                in '0'..'9' -> ch - '0'
                in 'a'..'f' -> ch - 'a' + 10
                in 'A'..'F' -> ch - 'A' + 10
                else -> fail("hex inválido em \\u")
            }
            value = value * 16 + digit
        }
        return value.toChar()
    }

    private fun parseNumber(): JsonNumber {
        val start = pos
        if (pos < input.length && input[pos] == '-') pos++
        if (pos >= input.length) fail("número incompleto")
        when {
            input[pos] == '0' -> pos++
            input[pos] in '1'..'9' -> while (pos < input.length && input[pos].isDigit()) pos++
            else -> fail("número inválido")
        }
        if (pos < input.length && input[pos] == '.') {
            pos++
            if (pos >= input.length || !input[pos].isDigit()) fail("fração inválida")
            while (pos < input.length && input[pos].isDigit()) pos++
        }
        if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
            pos++
            if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
            if (pos >= input.length || !input[pos].isDigit()) fail("expoente inválido")
            while (pos < input.length && input[pos].isDigit()) pos++
        }
        return JsonNumber(input.substring(start, pos))
    }

    private fun parseLiteral(word: String, value: Any?): Any? {
        if (!input.startsWith(word, pos)) fail("literal inválido")
        pos += word.length
        return value
    }

    private fun skipWhitespace() {
        while (pos < input.length &&
            (input[pos] == ' ' || input[pos] == '\t' || input[pos] == '\n' || input[pos] == '\r')
        ) {
            pos++
        }
    }

    private fun consume(expected: Char): Boolean {
        if (pos < input.length && input[pos] == expected) {
            pos++
            return true
        }
        return false
    }

    private fun fail(message: String): Nothing = throw PairingGrantException(message)

    private companion object {
        const val MAX_DEPTH = 8
    }
}
