package com.thedrack.jarvismobile

import android.content.Context
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/**
 * Política pura do canal de acessibilidade (paridade MuseDive, 30/12/2026).
 *
 * O MuseDive provou gadget tipado, lista de apps proibidos, kill-switch
 * de um app de pagamento, log sem conteúdo e Stop visível — mas não
 * bloqueia enviar/pagar/apagar. Aqui a regra é mais dura:
 *  - app proibido (lista do dono) ou sensível por heurística de pacote
 *    (banco/pagamento/senha/autenticador) nunca é lido nem tocado;
 *  - app na lista kill-switch desliga o próprio serviço ao aparecer;
 *  - rótulo sensível (enviar/pagar/apagar/transferir/confirmar compra…)
 *    exige confirmação do dono na notificação, amarrada por digest ao
 *    comando exato, uso único e janela curta;
 *  - trace guarda só comando, resultado e duração — nunca texto de
 *    tela, texto digitado, pacote ou coordenada.
 */
object AccessibilityGuard {
    const val PREFS = "jarvis_accessibility_guard"
    private const val KEY_BLOCKED = "blocked_packages"
    private const val KEY_KILL = "kill_switch_packages"
    private const val KEY_PAUSED = "paused"
    private const val KEY_TRACE = "command_trace"
    private const val KEY_AVATAR = "show_avatar"
    const val CONFIRM_TTL_MS = 120_000L
    const val TRACE_MAX = 100

    enum class Decision { ALLOW, BLOCKED_BY_OWNER, BLOCKED_SENSITIVE, KILL_SWITCH, PAUSED }

    fun normalizePackage(raw: String?): String =
        raw.orEmpty().trim().lowercase(Locale.US)

    fun parsePackageList(raw: String?): Set<String> =
        raw.orEmpty().split(',', ';', '\n', ' ', '\t')
            .map { normalizePackage(it) }
            .filter { it.isNotEmpty() && it.contains('.') }
            .toSet()

    fun formatPackageList(packages: Set<String>): String =
        packages.sorted().joinToString("\n")

    /**
     * Heurística fail-safe: falso positivo só recusa automação (o dono
     * pode tirar o app da frente e tentar de novo); falso negativo é o
     * risco real. Segmentos de pacote, nunca substring solta curta.
     */
    fun looksSensitivePackage(raw: String?): Boolean {
        val pkg = normalizePackage(raw)
        if (pkg.isEmpty()) return false
        val segments = pkg.split('.')
        val markers = setOf(
            "bank", "banco", "wallet", "password", "vault", "authenticator",
            "otp", "pix", "pagamento", "payments", "payment", "finance",
            "financas", "credito", "cartao", "gov", "senha"
        )
        if (segments.any { it in markers }) return true
        val joined = segments.joinToString("")
        return listOf(
            "nubank", "picpay", "mercadopago", "pagseguro", "itau",
            "bradesco", "santander", "caixa", "c6bank", "interbank",
            "lastpass", "bitwarden", "1password", "keepass", "authy"
        ).any { joined.contains(it) }
    }

    fun decide(
        foregroundPackage: String?,
        ownPackage: String,
        blocked: Set<String>,
        killSwitch: Set<String>,
        paused: Boolean,
        escapeAction: Boolean = false
    ): Decision {
        val pkg = normalizePackage(foregroundPackage)
        if (pkg.isNotEmpty() && pkg in killSwitch.map { normalizePackage(it) }.toSet()) {
            return Decision.KILL_SWITCH
        }
        if (paused && !escapeAction) return Decision.PAUSED
        // Sair (home/back/recents) sempre pode, mesmo de app proibido:
        // é a rota de fuga do dono, igual ao desenho do MuseDive.
        if (escapeAction) return Decision.ALLOW
        if (pkg.isEmpty()) return Decision.BLOCKED_SENSITIVE
        if (pkg == normalizePackage(ownPackage)) return Decision.BLOCKED_BY_OWNER
        if (pkg in blocked.map { normalizePackage(it) }.toSet()) {
            return Decision.BLOCKED_BY_OWNER
        }
        if (looksSensitivePackage(pkg)) return Decision.BLOCKED_SENSITIVE
        return Decision.ALLOW
    }

    private fun fold(raw: String?): String {
        val text = raw.orEmpty().lowercase(Locale.US)
        return Normalizer.normalize(text, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .trim()
    }

    /** Rótulo que envia, paga, apaga ou confirma compromisso. */
    fun isSensitiveLabel(raw: String?): Boolean {
        val label = fold(raw)
        if (label.isEmpty()) return false
        val exact = setOf(
            "enviar", "send", "pagar", "pay", "apagar", "excluir", "delete",
            "transferir", "transfer", "confirmar", "confirm", "comprar",
            "buy", "assinar", "subscribe", "autorizar", "authorize",
            "permitir", "allow", "instalar", "install", "desinstalar",
            "uninstall", "sacar", "depositar", "pix"
        )
        if (label in exact) return true
        val phrases = listOf(
            "enviar mensagem", "send message", "confirmar compra",
            "confirm purchase", "confirmar pagamento", "confirm payment",
            "pagar agora", "pay now", "apagar conta", "delete account",
            "excluir conta", "transferir dinheiro", "fazer pix",
            "enviar pix", "confirmar transferencia", "aceitar e continuar",
            "concordo", "i agree"
        )
        return phrases.any { label.contains(it) }
    }

    /** Digest do comando exato; mudar alvo/app/comando muda o digest. */
    fun confirmationDigest(action: String, target: String, foregroundPackage: String?): String {
        val material = listOf(action, target, normalizePackage(foregroundPackage))
            .joinToString("\u0000")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun confirmationValid(
        approvedDigest: String?,
        action: String,
        target: String,
        foregroundPackage: String?,
        expiresAtMs: Long,
        nowMs: Long
    ): Boolean {
        if (approvedDigest.isNullOrEmpty() || nowMs > expiresAtMs) return false
        val expected = confirmationDigest(action, target, foregroundPackage)
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            approvedDigest.toByteArray(Charsets.UTF_8)
        )
    }

    // --- Estado persistido (só política e trace sem conteúdo) ---

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun blockedPackages(context: Context): Set<String> =
        parsePackageList(prefs(context).getString(KEY_BLOCKED, ""))

    fun killSwitchPackages(context: Context): Set<String> =
        parsePackageList(prefs(context).getString(KEY_KILL, ""))

    fun setBlockedPackages(context: Context, raw: String) {
        prefs(context).edit()
            .putString(KEY_BLOCKED, formatPackageList(parsePackageList(raw)))
            .apply()
    }

    fun setKillSwitchPackages(context: Context, raw: String) {
        prefs(context).edit()
            .putString(KEY_KILL, formatPackageList(parsePackageList(raw)))
            .apply()
    }

    fun isPaused(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PAUSED, false)

    fun setPaused(context: Context, paused: Boolean) {
        prefs(context).edit().putBoolean(KEY_PAUSED, paused).apply()
    }

    fun showAvatar(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AVATAR, false)

    fun setShowAvatar(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean(KEY_AVATAR, show).apply()
    }

    data class TraceEntry(val atMs: Long, val command: String, val result: String, val durationMs: Long)

    /** Trace sem conteúdo: comando, código de resultado e duração. */
    @Synchronized
    fun recordTrace(context: Context, command: String, result: String, durationMs: Long) {
        val safeCommand = command.filter { it.isLetterOrDigit() || it == '_' || it == '.' }
            .take(48).ifEmpty { "unknown" }
        val safeResult = result.filter { it.isLetterOrDigit() || it == '_' || it == '.' }
            .take(48).ifEmpty { "unknown" }
        val line = "${System.currentTimeMillis()}|$safeCommand|$safeResult|${durationMs.coerceAtLeast(0)}"
        val old = prefs(context).getString(KEY_TRACE, "").orEmpty()
            .split('\n').filter { it.isNotBlank() }
        val next = (old + line).takeLast(TRACE_MAX)
        prefs(context).edit().putString(KEY_TRACE, next.joinToString("\n")).apply()
    }

    fun trace(context: Context): List<TraceEntry> =
        prefs(context).getString(KEY_TRACE, "").orEmpty()
            .split('\n').filter { it.isNotBlank() }.mapNotNull { line ->
                val parts = line.split('|')
                if (parts.size != 4) null else TraceEntry(
                    parts[0].toLongOrNull() ?: return@mapNotNull null,
                    parts[1], parts[2], parts[3].toLongOrNull() ?: 0L
                )
            }.reversed()
}
