package com.thedrack.jarvismobile

import android.content.Context
import org.json.JSONObject

/**
 * DOT: falar com o agente sem abrir tela, com registro corrigível.
 *
 * Núcleo testado em Python (`app/communication/dot/`, PR #998); no
 * aparelho, o motor openWakeWord "hey Jarvis" roda local em
 * [DotService]/[WakePipeline] e esta camada guarda consentimento e
 * registro local redigido. [DotState.wakeEngineReady] reflete os modelos
 * presentes nos assets do APK — sem modelo, a UI declara em vez de
 * fingir escuta. Nenhum áudio sai do celular antes da wake word.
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

/**
 * Julgamento honesto do turno do DOT (puro, testável na JVM).
 *
 * Mídia só é sucesso com pós-condição: `executed=true` do projetor
 * pelo canal LAN pareado ([DotProjectorClient]). Ação proposta pelo
 * cérebro sem execução -- ou mídia que o projetor não executou --
 * NÃO aconteceu: declarar "ok" era o bug de 29/12/2026 (sucesso
 * falado sem pós-condição, supervisão sem nada para marcar). Aqui o
 * outcome vira "falhou", a resposta falada ganha o motivo exato e a
 * pós-condição fica nula para o veredito de supervisão flagrar.
 */
object DotOutcome {
    const val NO_PROJECTOR_CHANNEL_SUFFIX =
        " Mas ainda não tenho canal com o projetor para executar isso daqui."
    const val VOLUME_NOT_APPLIED_SUFFIX =
        " Mas não consegui aplicar o volume aqui."

    data class Verdict(val outcome: String, val answer: String)

    fun judge(
        success: Boolean,
        answer: String,
        mediaRequested: Boolean,
        actionType: String?,
        postcondition: String?,
        mediaExecutedOnProjector: Boolean = false,
        mediaFailureReason: String? = null
    ): Verdict {
        if (!success) {
            // Cérebro falhou E mídia não executou: os dois motivos.
            val suffix = mediaFailureReason?.let { " E $it." }
            return Verdict(
                "falhou",
                if (suffix != null) withSuffix(answer, suffix) else answer
            )
        }
        // Projetor executou pelo canal LAN: pós-condição real.
        if (mediaRequested && mediaExecutedOnProjector) return Verdict("ok", answer)
        if (postcondition != null && !mediaRequested) return Verdict("ok", answer)
        // Mídia pedida e não executada: mesmo com volume local
        // aplicado (comando composto), a parte de mídia não
        // aconteceu e não pode declarar sucesso. O sufixo é o
        // motivo exato do canal, não genérico.
        if (mediaRequested) {
            val suffix = mediaFailureReason?.let { " Mas $it." }
                ?: NO_PROJECTOR_CHANNEL_SUFFIX
            return Verdict("falhou", withSuffix(answer, suffix))
        }
        if (actionType != null && actionType != "volume") {
            return Verdict("falhou", withSuffix(answer, NO_PROJECTOR_CHANNEL_SUFFIX))
        }
        if (actionType == "volume" && postcondition == null) {
            return Verdict("falhou", withSuffix(answer, VOLUME_NOT_APPLIED_SUFFIX))
        }
        return Verdict("ok", answer)
    }

    /**
     * Fala de resposta curta para comando executado (historico do
     * Remote, 26-30/12/2026: TTS de resposta somava 2-16 s depois
     * de comando ja feito). Primeira frase, teto de 80 chars; o
     * registro tres lados guarda o texto completo.
     */
    fun shortReply(answer: String): String {
        val clean = answer.trim()
        if (clean.length <= 80) return clean
        val firstSentence = clean.substringBefore(". ").trim()
        val candidate = if (firstSentence.length in 1..80) {
            firstSentence + "."
        } else {
            clean.take(80).substringBeforeLast(" ").trim() + "."
        }
        return candidate
    }

    private fun withSuffix(answer: String, suffix: String): String =
        if (answer.contains(suffix.trim())) answer else answer.trimEnd() + suffix
}

/**
 * Fila persistente de registros de supervisão pendentes (lógica pura).
 *
 * Antes, syncDotRecord falhava em silêncio e o registro sumia: a
 * supervisão ficou cega (count=0 em 29/12/2026). Agora o registro
 * redigido espera no aparelho até o servidor aceitar; só sai da fila
 * com aceite. Teto de [MAX_PENDING]: estourando, cai o mais antigo
 * (declarado, nunca crescimento sem limite). Reenvio do mesmo
 * client_record_id não duplica -- o servidor também é idempotente.
 */
object DotPendingQueue {
    const val MAX_PENDING = 50

    fun enqueue(existing: List<String>, recordJson: String): List<String> {
        val id = recordId(recordJson)
        val kept = if (id.isBlank()) existing
            else existing.filter { recordId(it) != id }
        return (kept + recordJson).takeLast(MAX_PENDING)
    }

    fun remove(existing: List<String>, clientRecordId: String): List<String> =
        existing.filter { recordId(it) != clientRecordId }

    fun recordId(recordJson: String): String =
        runCatching { JSONObject(recordJson).optString("client_record_id") }
            .getOrDefault("")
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
        // Motor embutido se os modelos verificados estão nos assets.
        wakeEngineReady = OpenWakeWordEngine.modelsPresent(ctx),
        logEntries = entries().size
    )

    fun consentGiven(): Boolean = prefs.getBoolean(KEY_CONSENT, false)

    fun setConsent(given: Boolean) {
        val editor = prefs.edit().putBoolean(KEY_CONSENT, given)
        // Revogar apaga registro local e fila de supervisão pendente:
        // nada redigido espera no aparelho sem consentimento.
        if (!given) editor.remove(KEY_LOG).remove(KEY_PENDING)
            .remove(ControlTraceStore.KEY_TRACE)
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

    /** Registros de supervisão esperando aceite do servidor, em ordem. */
    fun pendingRecords(): List<JSONObject> = synchronized(QUEUE_LOCK) {
        pendingJson().mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
    }

    fun enqueuePending(record: JSONObject) {
        synchronized(QUEUE_LOCK) {
            writePending(DotPendingQueue.enqueue(pendingJson(), record.toString()))
        }
    }

    /** Só chamar com aceite do servidor: é o que tira da fila. */
    fun removePending(clientRecordId: String) {
        synchronized(QUEUE_LOCK) {
            writePending(DotPendingQueue.remove(pendingJson(), clientRecordId))
        }
    }

    fun clearPending() {
        synchronized(QUEUE_LOCK) {
            prefs.edit().remove(KEY_PENDING).commit()
        }
    }

    private fun pendingJson(): List<String> =
        prefs.getString(KEY_PENDING, "")?.split("\n")?.filter { it.isNotBlank() }
            ?: emptyList()

    private fun writePending(items: List<String>) {
        // commit (não apply): a fila precisa sobreviver à morte do
        // processo entre o turno e o próximo retry.
        prefs.edit().putString(KEY_PENDING, items.joinToString("\n")).commit()
    }

    companion object {
        private const val PREFS = "jarvis_session"
        private const val KEY_CONSENT = "dot_voice_log_consent"
        private const val KEY_LOG = "dot_voice_log_entries"
        private const val KEY_PENDING = "dot_supervision_pending"
        private const val MAX_ENTRIES = 500
        // finishTurn (main) enfileira e o executor de supervisão
        // drena: leitura-modificação-escrita da fila é serializada.
        private val QUEUE_LOCK = Any()
    }
}
