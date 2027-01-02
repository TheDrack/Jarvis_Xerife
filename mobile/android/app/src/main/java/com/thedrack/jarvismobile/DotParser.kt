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
    /**
     * Comando pré-pronto do controle (vocabulário do Remote):
     * executa no projetor pelo canal LAN pareado, parser
     * determinístico dele, sem IA e sem Render.
     */
    data class Projector(val text: String) : DotIntent
    /** Mídia via agente + volume local no mesmo comando composto. */
    data class MediaAndVolume(val text: String, val volume: Volume) : DotIntent
    /** Power, pagamento, dispatch, credencial: exige confirmação. */
    data class Sensitive(val text: String, val scope: String) : DotIntent
    /** Boletim rápido do projetor: pareamento e canal, local. */
    data object Status : DotIntent
    /** Não casou com método local: cérebro no Render. */
    data class Agent(val text: String) : DotIntent
}

object DotParser {
    private val sensitivePatterns = listOf(
        "power" to listOf(
            "desliga", "desligar", "apaga a tela", "apertar o power", "power",
            "sleep", "modo espera"
        ),
        "payment" to listOf("paga", "pagar", "pix", "transfere", "transferir", "compra", "comprar"),
        "credential" to listOf("senha", "token", "codigo de pareamento"),
        "agent.dispatch" to listOf("manda o agente", "despacha", "executa no termux", "roda no termux")
    )

    // Vocabulário pré-pronto do Remote que o Launcher executa
    // local (home/voltar/ok/setas/abrir app/parar de falar).
    // Frase exata ou prefixo de abertura; resto não vira chute.
    private val projectorExact = setOf(
        "home", "inicio", "tela inicial", "menu principal",
        "vai pra home", "vai para home", "volta pra home",
        "voltar", "volta", "retorna",
        "ok", "confirma", "clica", "seleciona", "enter", "aperta ok",
        "pra cima", "para cima", "cima", "sobe",
        "pra baixo", "para baixo", "baixo", "desce",
        "pra esquerda", "para esquerda", "esquerda",
        "pra direita", "para direita", "direita",
        "para de falar", "pare de falar", "cala a boca", "fica quieto",
        "proximo", "proximo video", "seguinte", "video seguinte",
        "anterior", "video anterior",
        "musicas boas", "toca musicas boas", "coloca musicas boas",
        "transmitir tela", "transmite a tela", "espelhar tela",
        "quem esta assistindo", "troca pro perfil kids",
        "troca para o perfil kids", "coloca no perfil kids",
        "coloca no meu perfil", "troca pro meu perfil",
        // Casos reais do historico do Remote (26-30/12/2026):
        // perfil e comando de perfil, nunca tocar isso no YouTube;
        // play/pause sempre deterministico, nunca fala livre.
        "abre no meu perfil", "abrir no meu perfil",
        "abre no meu perfil sai do youtube kids",
        "sai do youtube kids", "sair do youtube kids",
        "abre no perfil kids", "vai pro meu perfil",
        "vai para o meu perfil", "troca de perfil",
        "muda de perfil", "troca o perfil",
        "play", "aperte o play", "aperta o play", "aperte play",
        "aperta play", "da play", "solta o play", "toca o play",
        "pause", "aperte o pause", "aperta o pause",
        "pausa", "pausar", "pausa o video", "continua",
        "continua o video", "retoma",
        "liga o projetor", "liga a tela", "acorda o projetor",
        "acorda", "volta a tela"
    )

    /** Acordar do blank: escopo power, sem confirmação. */
    fun isWakePhrase(text: String): Boolean =
        fold(text).trim() in setOf(
            "liga o projetor", "liga a tela", "acorda o projetor",
            "acorda", "volta a tela"
        )
    private val projectorPrefixes = listOf(
        "abre ", "abrir ", "abra ", "lanca ", "inicia ",
        "entra no ", "entra na ", "vai pro ", "vai para o ",
        "vai pra ", "vai para a "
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
        if (lower in setOf(
                "status", "status do projetor", "como esta o projetor",
                "como ta o projetor", "boletim", "boletim rapido",
                "resumo do projetor"
            )
        ) {
            return DotIntent.Status
        }
        for ((scope, hints) in sensitivePatterns) {
            if (hints.any { it in lower }) return DotIntent.Sensitive(text, scope)
        }

        // Volume/mudo DO PROJETOR é comando do controle (LAN);
        // volume sem destino continua local neste aparelho.
        if ("projetor" in lower &&
            ("volume" in lower || "abaixa" in lower ||
                "aumenta" in lower || "mudo" in lower ||
                "silencia" in lower || "som" in lower)
        ) {
            return DotIntent.Projector(text)
        }
        if (lower in projectorExact ||
            projectorPrefixes.any { lower.startsWith(it) }
        ) {
            return DotIntent.Projector(text)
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
