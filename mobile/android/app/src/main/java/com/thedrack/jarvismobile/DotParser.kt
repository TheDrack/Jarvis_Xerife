package com.thedrack.jarvismobile

/**
 * Parser determinístico PT-BR do DOT no aparelho: método cristalizado
 * executa local, sem IA e sem nuvem. O que não casa vira [DotIntent.Agent]
 * e cai para o cérebro no Render. Escopo sensível nunca executa direto:
 * vira [DotIntent.Sensitive] e exige confirmação falada (Voice ID é fatia
 * seguinte; sem ele, confirmação explícita é o gate, fail-closed).
 */
sealed interface DotIntent {
    /** Volume de mídia do celular: delta em passos ou percentual absoluto. */
    data class Volume(val deltaSteps: Int?, val percent: Int?) : DotIntent
    data object Mute : DotIntent
    /** Comando de mídia/projetor resolvido pelo agente (LAN/nuvem). */
    data class Media(val text: String) : DotIntent
    /** Mídia via agente + volume local no mesmo comando composto. */
    data class MediaAndVolume(val text: String, val volume: Volume) : DotIntent
    /** Power, pagamento, dispatch, credencial: exige confirmação. */
    data class Sensitive(val text: String, val scope: String) : DotIntent
    /** Não casou com método local: cérebro no Render. */
    data class Agent(val text: String) : DotIntent
}

object DotParser {
    private val sensitivePatterns = listOf(
        "power" to listOf("desliga", "desligar", "apaga a tela", "apertar o power", "power"),
        "payment" to listOf("paga", "pagar", "pix", "transfere", "transferir", "compra", "comprar"),
        "credential" to listOf("senha", "token", "codigo de pareamento"),
        "agent.dispatch" to listOf("manda o agente", "despacha", "executa no termux", "roda no termux")
    )

    private val mediaHints = listOf(
        "coloca", "poe", "assistir", "assiste", "quero ver", "toca",
        "desenho", "video", "musica", "youtube",
        "pausa", "pausar", "continua", "proximo", "anterior",
        "perfil kids", "quem esta assistindo"
    )

    private val numberWords = mapOf(
        "zero" to 0, "dez" to 10, "vinte" to 20, "trinta" to 30,
        "quarenta" to 40, "cinquenta" to 50, "sessenta" to 60,
        "setenta" to 70, "oitenta" to 80, "noventa" to 90, "cem" to 100
    )

    /** Remove a wake word transcrita junto: "hey jarvis, abaixa o volume". */
    fun stripWakePrefix(raw: String): String {
        val cleaned = raw.trim().trimStart(',', '.', '!', '?', ' ')
        val lower = fold(cleaned)
        for (prefix in listOf("hey jarvis", "ei jarvis", "oi jarvis", "ola jarvis", "jarvis")) {
            if (lower == prefix) return ""
            if (lower.startsWith("$prefix ") || lower.startsWith("$prefix,")) {
                return cleaned.substring(prefix.length).trimStart(',', '.', '!', '?', ' ')
            }
        }
        return cleaned
    }

    /** Minúsculas sem acento: STT varia "põe/poe", "música/musica". */
    fun fold(text: String): String =
        java.text.Normalizer.normalize(text.lowercase(), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")

    fun parse(raw: String): DotIntent {
        val text = stripWakePrefix(raw)
        val lower = fold(text)
        if (lower.isBlank()) return DotIntent.Agent(text)

        // Sensível primeiro: "desliga o som" é mudo, não power.
        if ("desliga o som" in lower || "silencia" in lower || "mudo" in lower) {
            return DotIntent.Mute
        }
        for ((scope, hints) in sensitivePatterns) {
            if (hints.any { it in lower }) return DotIntent.Sensitive(text, scope)
        }

        if ("volume" in lower || "abaixa" in lower || "aumenta" in lower) {
            val percent = Regex("""(\d{1,3})\s*(%|por cento)""").find(lower)
                ?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 100)
                ?: numberWords.entries.firstOrNull { (word, _) ->
                    Regex("""\b$word\b""").containsMatchIn(lower) &&
                        ("por cento" in lower || "volume" in lower)
                }?.value
            val volume = when {
                percent != null -> DotIntent.Volume(null, percent)
                "abaixa" in lower || "diminui" in lower || "mais baixo" in lower ->
                    DotIntent.Volume(-2, null)
                "aumenta" in lower || "mais alto" in lower ->
                    DotIntent.Volume(2, null)
                else -> null
            }
            if (volume != null) {
                // "coloca desenho e abaixa o volume": não perder a mídia.
                // Mas "coloca o volume em 30%" é só volume: verbo genérico
                // sozinho não é mídia; exige substantivo de mídia ou uma
                // cláusula separada por " e " antes do ajuste de volume.
                val genericVerbs = setOf("coloca", "poe", "toca")
                val strongMedia = mediaHints.any { it !in genericVerbs && it in lower }
                val compoundClause = genericVerbs.any { it in lower } && " e " in lower
                return if (strongMedia || compoundClause) {
                    DotIntent.MediaAndVolume(text, volume)
                } else {
                    volume
                }
            }
            if ("volume" in lower) return DotIntent.Agent(text)
        }

        if (mediaHints.any { it in lower }) return DotIntent.Media(text)
        return DotIntent.Agent(text)
    }

    /** Resposta de confirmação falada: só "sim" explícito confirma. */
    fun isConfirmation(raw: String): Boolean {
        val lower = fold(raw.trim())
        return lower == "sim" || lower.startsWith("sim ") ||
            lower in setOf("confirma", "confirmo", "pode", "pode sim", "isso")
    }

    fun isRefusal(raw: String): Boolean {
        val lower = fold(raw.trim())
        return lower == "nao" ||
            lower.startsWith("nao ") || lower in setOf("cancela", "cancelar", "para")
    }
}
