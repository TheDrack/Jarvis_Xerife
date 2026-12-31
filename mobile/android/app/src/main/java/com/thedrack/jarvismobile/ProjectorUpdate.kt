package com.thedrack.jarvismobile

import org.json.JSONObject

/**
 * Espelho no Mobile do botão "Atualização automática" do Launcher
 * (requisito do Comandante, 31/12/2026): com credencial de dono
 * (token do QR em modo dono) ou manutenção, o Mobile manda o
 * projetor verificar/baixar/conferir/instalar sozinho — ninguém
 * baixa APK na mão no projetor nem digita URL.
 *
 * O servidor do Launcher exige escopo maintenance nessas ações:
 * cliente escopado remote é recusado lá, e aqui o botão nem
 * aparece sem credencial de dono. A resposta declara o estado
 * exato (versão instalada, oferta, rollback); sucesso de
 * instalação só é afirmado pelo health no projetor, nunca aqui.
 *
 * Lógica pura e coberta por testes JVM; transporte fica em
 * [DotProjectorClient.projectorUpdate].
 */
object ProjectorUpdateLogic {
    const val ACTION_CHECK = "launcher_update_check"
    const val ACTION_INSTALL = "launcher_update_install"
    const val ACTION_ROLLBACK = "launcher_update_rollback"
    const val ACTION_STATUS = "launcher_update_status"

    val ACTIONS = listOf(
        ACTION_CHECK, ACTION_INSTALL, ACTION_ROLLBACK, ACTION_STATUS
    )

    /**
     * Credencial de dono neste celular: pareamento do controle
     * sem client_id (token permanente do QR em modo dono).
     * Cliente escopado tem client_id e não atualiza o projetor.
     */
    fun hasOwnerCredential(remoteClientId: String?): Boolean =
        remoteClientId != null && remoteClientId.isBlank()

    fun payload(action: String): String {
        require(action in ACTIONS) { "ação de atualização inválida" }
        return JSONObject().put("action", action).toString()
    }

    fun buttonLabel(updateAvailable: Boolean, offerVersionName: String?): String =
        if (updateAvailable && !offerVersionName.isNullOrBlank()) {
            "⬆ Atualizar projetor para $offerVersionName"
        } else {
            "Atualização automática do projetor"
        }

    /**
     * Julga a resposta do projetor e devolve a mensagem falável.
     * Recusa de escopo (cliente sem maintenance) declara o motivo
     * e o caminho: parear como dono pelo QR da tela do projetor.
     */
    fun judgeReply(httpCode: Int, body: String): String {
        val root = runCatching { JSONObject(body) }.getOrNull()
            ?: return "O projetor respondeu algo ilegível " +
                "(HTTP $httpCode); nada foi afirmado como feito."
        if (httpCode !in 200..299 || !root.optBoolean("ok", false)) {
            val error = root.optString("error").ifBlank { "HTTP $httpCode" }
            return if (error.contains("scope") ||
                error.contains("maintenance") ||
                error.contains("forbidden") ||
                httpCode == 401 || httpCode == 403
            ) {
                "O projetor recusou: esta credencial não é de dono/" +
                    "manutenção ($error). Pareie como dono pelo QR " +
                    "da tela do projetor (modo dono) ou use o botão " +
                    "Atualização automática na Home dele."
            } else {
                "O projetor recusou a atualização: $error."
            }
        }
        val status = root.optString("update_status")
        val installed = root.optString("launcher_version_name")
        val installedCode = root.optInt("launcher_version_code", 0)
        val available = root.optBoolean("update_available", false)
        val offerName = root.optString("offer_version_name")
        val busy = root.optBoolean("update_busy", false)
        val rollback = root.optBoolean("rollback_offered", false)
        val previous = root.optInt("previous_version_code", 0)
        val head = when {
            busy -> "Projetor trabalhando na atualização…"
            available && offerName.isNotBlank() ->
                "Atualização do projetor disponível: $offerName " +
                    "(instalado: $installed, build $installedCode). " +
                    "Um toque manda ele baixar, conferir assinatura " +
                    "e SHA-256 e instalar."
            installed.isNotBlank() ->
                "Projetor no Launcher $installed (build " +
                    "$installedCode)."
            else -> "Projetor respondeu à atualização."
        }
        val tail = buildString {
            if (status.isNotBlank()) append(" ").append(status)
            if (rollback && previous > 0) {
                append(" Volta ao build anterior ($previous) ")
                    .append("oferecida no projetor e aqui.")
            }
        }
        return head + tail
    }
}
