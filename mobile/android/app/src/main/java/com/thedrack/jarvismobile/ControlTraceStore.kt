package com.thedrack.jarvismobile

import android.content.Context
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Persistência e sincronização do trace do controle interno
 * (31/12/2026). Local sem conteúdo, sempre; ledger só com o
 * mesmo consentimento do registro DOT ("registro acessível ao
 * Muse"), pela mesma fila persistente e endpoint de supervisão
 * do DOT — sem consentimento, nada sobe; revogar apaga a fila
 * (DotVoiceStore.setConsent) e este trace local.
 */
class ControlTraceStore(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun append(entry: ControlTrace.Entry) {
        synchronized(LOCK) {
            val kept = (lines() + ControlTrace.encode(entry))
                .takeLast(ControlTrace.MAX_ENTRIES)
            prefs.edit()
                .putString(KEY_TRACE, kept.joinToString("\n"))
                .apply()
        }
        val dotStore = DotVoiceStore(ctx)
        if (!dotStore.consentGiven()) return
        dotStore.enqueuePending(
            ControlTrace.supervisionRecord(
                entry, UUID.randomUUID().toString()
            )
        )
        SYNC_IO.execute { drain() }
    }

    /** Mais recentes primeiro, para a tela de configuração. */
    fun entries(): List<ControlTrace.Entry> =
        lines().mapNotNull { ControlTrace.decode(it) }.reversed()

    private fun lines(): List<String> =
        prefs.getString(KEY_TRACE, "")?.split("\n")
            ?.filter { it.isNotBlank() } ?: emptyList()

    /**
     * Drena a fila de supervisão compartilhada com o DOT, em
     * ordem; para no primeiro sem aceite (retry no próximo
     * registro). Consentimento revogado apaga em vez de enviar.
     */
    private fun drain() {
        val dotStore = DotVoiceStore(ctx)
        if (!dotStore.consentGiven()) {
            dotStore.clearPending()
            return
        }
        for (record in dotStore.pendingRecords()) {
            if (!dotStore.consentGiven()) {
                dotStore.clearPending()
                return
            }
            val ok = runCatching { JarvisApi.syncDotRecord(ctx, record) }
                .getOrDefault(false)
            if (!ok) return
            dotStore.removePending(record.optString("client_record_id"))
        }
    }

    companion object {
        private const val PREFS = "jarvis_session"
        const val KEY_TRACE = "control_command_trace"
        private val LOCK = Any()
        private val SYNC_IO = Executors.newSingleThreadExecutor()
    }
}

/** Atalho de registro: trace + contadores de uso do diagnóstico. */
fun recordControlTrace(
    context: Context,
    command: String,
    channel: String,
    result: String,
    durationMs: Long,
    sensitiveConfirmed: Boolean = false
) {
    val entry = ControlTrace.entry(
        command, channel, result, durationMs, sensitiveConfirmed
    )
    MobileUsage.note(entry.command, ControlTrace.isSuccess(entry.result))
    ControlTraceStore(context).append(entry)
}
