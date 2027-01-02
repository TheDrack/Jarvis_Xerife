package com.thedrack.jarvismobile

import android.content.Context
import org.json.JSONObject

/** Resposta de /v1/message já interpretada para a interface. */
data class ChatReply(val success: Boolean, val text: String, val error: String?)

/**
 * Resposta do cérebro de voz (/v1/voice/chat) para o DOT.
 * [agent] declara quem respondeu; [actionJson] é a ação proposta pelo
 * modelo (nunca executada sem passar pelo vocabulário local).
 */
data class VoiceReply(
    val success: Boolean,
    val text: String,
    val error: String?,
    val agent: String,
    val actionJson: String? = null
)

/** Resposta de /v1/status usada pelo cabeçalho do chat. */
data class JarvisStatus(
    val appName: String,
    val version: String,
    val isActive: Boolean,
    val wakeWord: String,
    val language: String
)

/** Cliente de conversa e status. Usa a mesma sessão renovável do restante do app. */
object JarvisApi {
    /** Limite de envio no cliente; o servidor também valida o texto. */
    const val MAX_MESSAGE_CHARS = 2000

    /**
     * Envia texto ao núcleo Jarvis (POST /v1/message).
     * Lança IllegalArgumentException para texto vazio ou longo demais.
     */
    fun sendMessage(
        context: Context, text: String, readTimeoutMs: Int = 8_000
    ): ChatReply {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "Digite uma mensagem." }
        require(trimmed.length <= MAX_MESSAGE_CHARS) { "Mensagem longa demais (máximo $MAX_MESSAGE_CHARS caracteres)." }
        val body = JSONObject().put("text", trimmed).toString()
        val result = MobilePushClient.authenticatedRequest(
            context, "/v1/message", "POST", body, readTimeoutMs
        )
            ?: return ChatReply(false, "", "Sem conexão com o Jarvis.")
        return JarvisParsing.parseChatReply(result.code, result.body)
    }

    /**
     * Cérebro de voz do DOT: POST /v1/voice/chat com teto curto
     * declarado (12s, historico do Remote: fallback silencioso de
     * 14s+ era o gargalo). Timeout/sessao/rede viram erro curto
     * falado na hora, sem segunda espera longa; fallback para
     * /v1/message so quando o cerebro de voz esta desativado
     * (503), tambem com teto curto.
     */
    fun sendVoiceMessage(context: Context, text: String): VoiceReply {
        val trimmed = text.trim().take(500)
        if (trimmed.isEmpty()) return VoiceReply(false, "", "Não ouvi o comando.", "nenhum")
        val body = JarvisParsing.voicePayload(trimmed)
        val result = MobilePushClient.authenticatedRequestDetailed(
            context, "/v1/voice/chat", "POST", body, readTimeoutMs = 12_000
        )
        val reply = JarvisParsing.parseVoiceReply(result.code, result.body, result.failure)
        if (reply.success || result.code != 503) return reply
        // Cérebro de voz desativado: caminho antigo, declarado.
        val fallback = sendMessage(context, trimmed, readTimeoutMs = 6_000)
        return VoiceReply(
            fallback.success, fallback.text,
            // Render fora: os dois caminhos dão 503; o marcador
            // deixa a voz única declarar cérebro indisponível.
            fallback.error?.takeIf { it.isNotBlank() }
                ?: "Erro do servidor (HTTP 503).",
            agent = if (fallback.success) "agente (fallback)" else "nenhum"
        )
    }

    /**
     * Sincroniza o registro três lados para supervisão do Muse.
     * Só chamar com consentimento ligado; texto já redigido por quem
     * chama. Retorna true se o servidor aceitou (idempotente).
     */
    fun syncDotRecord(context: Context, record: JSONObject): Boolean {
        val result = MobilePushClient.authenticatedRequestDetailed(
            context, "/v1/dot/supervision/records", "POST", record.toString(),
            readTimeoutMs = 15_000
        )
        return result.failure == null && result.code in 200..299
    }

    /** Correção do Muse para um registro, ou null se ainda pendente. */
    fun fetchDotCorrection(context: Context, clientRecordId: String): String? {
        val result = MobilePushClient.authenticatedRequestDetailed(
            context, "/v1/dot/supervision/records/$clientRecordId", "GET", null,
            readTimeoutMs = 15_000
        )
        if (result.failure != null || result.code !in 200..299) return null
        return JarvisParsing.parseDotCorrection(result.body)
    }

    /** Lê o status público (GET /v1/status). Retorna null se o servidor não responder. */
    fun fetchStatus(context: Context): JarvisStatus? {
        val result = MobilePushClient.publicGet(context, "/v1/status") ?: return null
        return JarvisParsing.parseStatus(result.code, result.body)
    }
}

/** Interpretação pura das respostas, sem tipos Android, para testes unitários na JVM. */
object JarvisParsing {
    /**
     * Corpo de /v1/voice/chat do DOT. O contexto declara o aparelho
     * (o Remote já declara "projetor"): sem isso o cérebro não sabe
     * que quem fala é o celular, sem canal com o projetor, e propõe
     * ação de mídia como se pudesse executá-la daqui.
     */
    fun voicePayload(text: String): String = JSONObject()
        .put("texto", text)
        .put("contexto", JSONObject().put("aparelho", "celular-dot"))
        .toString()

    fun parseChatReply(code: Int, body: String): ChatReply {
        if (code == 401) return ChatReply(false, "", "Sessão expirada. Entre novamente.")
        if (code == 429) return ChatReply(false, "", "Muitas mensagens em pouco tempo. Aguarde um instante.")
        if (code !in 200..299) return ChatReply(false, "", "Erro do servidor (HTTP $code).")
        return try {
            val json = JSONObject(body)
            val success = json.optBoolean("success", false)
            val response = json.text("response")
            val error = json.text("error").takeIf { it.isNotBlank() }
            when {
                response.isNotBlank() -> ChatReply(success, response, if (success) null else error)
                else -> ChatReply(false, "", error ?: "Resposta vazia do Jarvis.")
            }
        } catch (_: Exception) {
            ChatReply(false, "", "Resposta inválida do servidor.")
        }
    }

    /** Interpreta /v1/voice/chat com erro falável distinto por classe. */
    fun parseVoiceReply(code: Int, body: String, failure: String?): VoiceReply {
        when (failure) {
            "timeout" -> return VoiceReply(
                false, "", "O agente demorou demais para pensar. Tenta de novo.", "nenhum"
            )
            "rede" -> return VoiceReply(
                false, "", "Sem rede para falar com o Jarvis agora.", "nenhum"
            )
            "endereco_invalido" -> return VoiceReply(
                false, "", "Endereço do Jarvis inválido nas configurações.", "nenhum"
            )
            "sem_sessao" -> return VoiceReply(
                false, "", "Sessão expirada. Abre o Jarvis Mobile e entra de novo.", "nenhum"
            )
        }
        if (code == 401) return VoiceReply(
            false, "", "Sessão expirada. Abre o Jarvis Mobile e entra de novo.", "nenhum"
        )
        return try {
            val json = JSONObject(body)
            if (code in 200..299) {
                val resposta = json.text("resposta")
                val acao = if (json.isNull("acao_proposta")) null
                    else json.optJSONObject("acao_proposta")?.toString()
                if (resposta.isNotBlank()) {
                    VoiceReply(true, resposta, null, "cérebro de voz", acao)
                } else {
                    VoiceReply(false, "", "O agente respondeu vazio.", "nenhum")
                }
            } else {
                val erro = json.optJSONObject("erro")
                val mensagem = erro?.optString("mensagem_falavel").orEmpty()
                VoiceReply(
                    false, "",
                    mensagem.ifBlank { "Erro do servidor (HTTP $code)." },
                    "nenhum"
                )
            }
        } catch (_: Exception) {
            VoiceReply(false, "", "Resposta inválida do servidor.", "nenhum")
        }
    }

    /** speak_text da correção do Muse, ou null se pendente/revisado sem fala. */
    fun parseDotCorrection(body: String): String? = try {
        val json = JSONObject(body)
        if (json.optString("status") == "corrected") {
            json.text("speak_text").takeIf { it.isNotBlank() }
        } else null
    } catch (_: Exception) {
        null
    }

    fun parseStatus(code: Int, body: String): JarvisStatus? {
        if (code !in 200..299) return null
        return try {
            val json = JSONObject(body)
            JarvisStatus(
                appName = json.text("app_name"),
                version = json.text("version"),
                isActive = json.optBoolean("is_active", false),
                wakeWord = json.text("wake_word"),
                language = json.text("language")
            )
        } catch (_: Exception) {
            null
        }
    }

    /** Campo textual; JSON null vira string vazia (optString devolveria "null"). */
    private fun JSONObject.text(name: String): String = if (isNull(name)) "" else optString(name, "")
}
