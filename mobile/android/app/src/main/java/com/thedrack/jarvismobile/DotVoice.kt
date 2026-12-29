package com.thedrack.jarvismobile

import android.content.Context

/**
 * DOT: falar com o agente sem abrir tela, com registro corrigível.
 *
 * Estado honesto desta fatia: o núcleo (máquina wake→captura→intenção,
 * parser PT-BR, redação e fila de sync) está testado em Python
 * (`app/communication/dot/`, PR #998). No aparelho, esta camada guarda
 * consentimento e registro local redigido. O motor de wake word local
 * (openWakeWord "hey Jarvis") ainda não está embutido no APK: sem ele,
 * [DotState.wakeEngineReady] é false e a UI declara isso em vez de fingir
 * escuta. Nenhum áudio sai do celular antes da wake word; sem motor,
 * nenhum áudio é capturado pelo DOT.
 */
object DotContract {
    /** Redação antes de qualquer sincronização: segredo nunca sobe. */
    fun redact(text: String): String {
        var out = text
        out = Regex("(?i)(senha|password|token|chave|pin|codigo|código)\\s*(é|e|:|=)\\s*\\S+")
            .replace(out) { "${it.groupValues[1]} [redigido]" }
        out = Regex("\\b\\d{3}\\.\\d{3}\\.\\d{3}-\\d{2}\\b").replace(out, "[cpf redigido]")
        out = Regex("(\\+?55\\s?)?(\\(?\\d{2}\\)?\\s?)?9?\\d{4}[-\\s]?\\d{4}\\b")
            .replace(out, "[telefone redigido]")
        out = Regex("\\b[A-Za-z0-9_\\-]{32,}\\b").replace(out, "[segredo redigido]")
        return out
    }

    /** Comando marcado privado nunca entra na fila de sincronização. */
    fun isPrivate(text: String): Boolean {
        val normalized = text.lowercase()
        return "isso não sobe" in normalized || "isso nao sobe" in normalized
    }
}

data class DotState(
    val consentGiven: Boolean,
    val wakeEngineReady: Boolean,
    val logEntries: Int
)

class DotVoiceStore(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun state(): DotState = DotState(
        consentGiven = prefs.getBoolean(KEY_CONSENT, false),
        // Motor openWakeWord ainda não embutido: declarado, não fingido.
        wakeEngineReady = false,
        logEntries = entries().size
    )

    fun setConsent(given: Boolean) {
        val editor = prefs.edit().putBoolean(KEY_CONSENT, given)
        if (!given) editor.remove(KEY_LOG) // revogar apaga a fila pendente
        editor.apply()
    }

    /**
     * Registra um comando/resposta já redigido, só com consentimento e
     * nunca se marcado privado. Retenção local curta: últimas [MAX_ENTRIES].
     * Correção é acrescentada como entrada nova; original nunca é editado.
     */
    fun append(heard: String, understood: String, answered: String): Boolean {
        if (!prefs.getBoolean(KEY_CONSENT, false)) return false
        if (DotContract.isPrivate(heard)) return false
        val line = listOf(heard, understood, answered)
            .joinToString("\t") { DotContract.redact(it).replace("\n", " ") }
        val kept = (entries() + line).takeLast(MAX_ENTRIES)
        prefs.edit().putString(KEY_LOG, kept.joinToString("\n")).apply()
        return true
    }

    fun entries(): List<String> =
        prefs.getString(KEY_LOG, "")?.split("\n")?.filter { it.isNotBlank() }
            ?: emptyList()

    companion object {
        private const val PREFS = "jarvis_session"
        private const val KEY_CONSENT = "dot_voice_log_consent"
        private const val KEY_LOG = "dot_voice_log_entries"
        private const val MAX_ENTRIES = 500
    }
}
