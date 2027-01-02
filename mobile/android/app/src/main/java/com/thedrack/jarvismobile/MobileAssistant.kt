package com.thedrack.jarvismobile

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Assistente virtual móvel (02/01/2027): melhorias do DOT que não
 * dependem de servidor novo. Tudo aqui é lógica pura, testável na
 * JVM; a persistência local fica em [AssistantStore].
 *
 * - Continuação de conversa: uma janela curta depois da resposta,
 *   sem repetir "Hey Jarvis", com teto de turnos.
 * - Macros: "modo filme" executa passos; o usuário grava novos modos
 *   falando. Passo sensível nunca entra em macro.
 * - Memória local: apelidos e comandos ensinados ("quando eu disser
 *   X, faça Y"). Nada sai do aparelho.
 * - Boletim rápido: "status" resume pareamento e canal.
 * - Aprendizado: comandos não reconhecidos pelo projetor ficam numa
 *   lista local para o usuário ensinar.
 */
object VoiceFollowUp {
    const val MAX_CHAIN = 3
    const val DEFAULT_ENABLED = true

    /** Só continua depois de turno executado, dentro do teto. */
    fun shouldContinue(
        enabled: Boolean,
        chain: Int,
        outcome: String
    ): Boolean = enabled && outcome == "ok" && chain < MAX_CHAIN

    /** Espera pelo TTS crescer com o tamanho da fala, com teto. */
    fun delayFor(spokenAnswer: String): Long =
        (1_500L + spokenAnswer.length * 45L).coerceIn(1_500L, 6_000L)
}

/** Macro de voz: nome normalizado ("modo x") e passos falados. */
data class VoiceMacro(val name: String, val steps: List<String>)

object VoiceMacros {
    const val MAX_STEPS = 8

    private val builtins = listOf(
        VoiceMacro("modo filme", listOf("home", "abre o youtube")),
        VoiceMacro("modo musicas", listOf("toca musicas boas"))
    )

    fun builtin(): List<VoiceMacro> = builtins

    fun normalizeName(raw: String): String {
        val folded = DotParser.fold(raw).trim().trim(',', '.', '!', '?')
        return if (folded.startsWith("modo ")) folded else "modo $folded"
    }

    fun all(saved: Map<String, List<String>>): List<VoiceMacro> {
        val out = builtins.toMutableList()
        for ((name, steps) in saved) {
            val normalized = normalizeName(name)
            out.removeAll { it.name == normalized }
            if (steps.isNotEmpty()) out.add(VoiceMacro(normalized, steps))
        }
        return out
    }

    /** "grava modo X" / "começa a gravar modo X" -> "modo x". */
    fun parseRecordStart(raw: String): String? {
        val folded = DotParser.fold(raw).trim().trim(',', '.', '!', '?')
        val match = Regex(
            "^(?:grava|gravar|comeca a gravar|comecar a gravar)\\s+modo\\s+(.{1,40})$"
        ).find(folded) ?: return null
        val name = match.groupValues[1].trim()
        return if (name.isBlank()) null else normalizeName(name)
    }

    fun parseRecordStop(raw: String): Boolean {
        val folded = DotParser.fold(raw).trim().trim(',', '.', '!', '?')
        return folded in setOf(
            "fim da gravacao", "termina a gravacao", "terminar a gravacao",
            "para de gravar", "parar de gravar", "salva o modo", "salvar o modo"
        )
    }

    /** "modo filme", "executa modo filme", "roda modo filme". */
    fun match(raw: String, saved: Map<String, List<String>>): VoiceMacro? {
        val folded = DotParser.fold(raw).trim().trim(',', '.', '!', '?')
        val cleaned = folded
            .removePrefix("executa ").removePrefix("executar ")
            .removePrefix("roda ").removePrefix("rodar ")
            .trim()
        return all(saved).firstOrNull { it.name == cleaned }
    }

    /** Passo de macro nunca é sensível nem mexe em Power/Sleep. */
    fun isSafeStep(raw: String): Boolean {
        val text = raw.trim()
        if (text.isBlank()) return false
        if (DotParser.parse(text) is DotIntent.Sensitive) return false
        if (DotParser.isWakePhrase(text)) return false
        val folded = DotParser.fold(text)
        return listOf("desliga", "power", "sleep", "modo espera", "apaga a tela")
            .none { it in folded }
    }
}

/** Edição de memória local detectada na fala. */
sealed interface VoiceMemoryEdit {
    data class Remember(val alias: String, val value: String) : VoiceMemoryEdit
    data class Forget(val alias: String) : VoiceMemoryEdit
}

object VoiceMemory {
    fun normalize(raw: String): String =
        DotParser.fold(raw).trim().trim(',', '.', '!', '?')

    /**
     * "lembra que X é Y", "quando eu disser X, faça Y" e "esquece X".
     * Tudo avaliado na forma dobrada (sem acento), como o parser.
     */
    fun parseEdit(raw: String): VoiceMemoryEdit? {
        val folded = DotParser.fold(raw).trim().trim(',', '.', '!', '?')
        Regex(
            "^(?:lembra que|memoriza que|guarda que)\\s+(.+?)\\s+(?:e|eh)\\s+(.+)$"
        ).find(folded)?.let {
            val alias = normalize(it.groupValues[1])
            val value = it.groupValues[2].trim()
            if (alias.isNotBlank() && value.isNotBlank()) {
                return VoiceMemoryEdit.Remember(alias, value)
            }
        }
        Regex(
            "^quando eu (?:disser|falar)\\s+(.+?)[,]?\\s+(?:faz|faca|executa|manda)\\s+(.+)$"
        ).find(folded)?.let {
            val alias = normalize(it.groupValues[1])
            val value = it.groupValues[2].trim()
            if (alias.isNotBlank() && value.isNotBlank()) {
                return VoiceMemoryEdit.Remember(alias, value)
            }
        }
        Regex(
            "^(?:esquece|esqueca|apaga da memoria)\\s+(.+)$"
        ).find(folded)?.let {
            val alias = normalize(it.groupValues[1])
            if (alias.isNotBlank()) return VoiceMemoryEdit.Forget(alias)
        }
        return null
    }

    /** Troca apelidos por inteiro (palavra inteira), do maior ao menor. */
    fun applyAliases(raw: String, aliases: Map<String, String>): String {
        if (aliases.isEmpty()) return raw
        var out = DotParser.fold(raw)
        for ((alias, value) in aliases.entries.sortedByDescending { it.key.length }) {
            val key = normalize(alias)
            if (key.isBlank()) continue
            val pattern =
                Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(key) + "(?![\\p{L}\\p{N}])")
            out = pattern.replace(out) { match ->
                // "coloca sala" com sala -> "coloca desenho" nao vira
                // "coloca coloca desenho": o verbo repetido colapsa.
                val before = out.substring(0, match.range.first)
                    .trimEnd().substringAfterLast(' ')
                val firstWord = value.substringBefore(' ')
                if (before.isNotBlank() && before == firstWord &&
                    value.length > firstWord.length
                ) {
                    value.removePrefix(firstWord).trimStart()
                } else {
                    value
                }
            }
        }
        return out
    }
}

object VoiceLearning {
    const val MAX_UNKNOWN = 10

    /** Lista local de comandos que o projetor não reconheceu. */
    fun add(existing: List<String>, text: String): List<String> {
        val clean = text.trim()
        if (clean.isBlank()) return existing
        val key = DotParser.fold(clean)
        val kept = existing.filter { DotParser.fold(it) != key }
        return (kept + clean).takeLast(MAX_UNKNOWN)
    }

    fun remove(existing: List<String>, text: String): List<String> {
        val key = DotParser.fold(text.trim())
        return existing.filter { DotParser.fold(it) != key }
    }
}

/** Boletim rápido do estado, falado primeiro e curto. */
object VoiceBrief {
    fun channelProven(testChannelReply: String): Boolean =
        testChannelReply.startsWith("Canal com o projetor provado")

    fun status(
        anyPaired: Boolean,
        dotPaired: Boolean,
        remotePaired: Boolean,
        testChannelReply: String
    ): String {
        if (!anyPaired) {
            return "Projetor sem pareamento neste celular. " +
                "Pareie no painel Projetor da aba Início."
        }
        val parts = mutableListOf<String>()
        when {
            dotPaired && remotePaired -> parts.add("controle e DOT pareados")
            remotePaired -> parts.add("controle pareado; DOT ainda não")
            dotPaired -> parts.add("DOT pareado; controle ainda não")
        }
        parts.add(
            if (channelProven(testChannelReply)) "canal com o projetor ok"
            else testChannelReply.ifBlank { "canal sem prova agora" }
        )
        return parts.joinToString(". ") + "."
    }
}

/** Persistência local do assistente (nada sai do aparelho). */
class AssistantStore(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun followUpEnabled(): Boolean =
        prefs.getBoolean(KEY_FOLLOW_UP, VoiceFollowUp.DEFAULT_ENABLED)

    fun setFollowUpEnabled(on: Boolean) {
        prefs.edit().putBoolean(KEY_FOLLOW_UP, on).apply()
    }

    fun aliases(): Map<String, String> {
        val raw = prefs.getString(KEY_ALIASES, "") ?: ""
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (key in root.keys()) {
            val value = root.optString(key)
            if (key.isNotBlank() && value.isNotBlank()) out[key] = value
        }
        return out
    }

    fun rememberAlias(alias: String, value: String) {
        val key = VoiceMemory.normalize(alias)
        if (key.isBlank() || value.isBlank()) return
        val map = aliases().toMutableMap()
        map[key] = value.trim()
        prefs.edit().putString(KEY_ALIASES, JSONObject(map as Map<*, *>).toString()).apply()
    }

    fun forgetAlias(alias: String) {
        val key = VoiceMemory.normalize(alias)
        val map = aliases().toMutableMap()
        if (map.remove(key) != null) {
            prefs.edit().putString(KEY_ALIASES, JSONObject(map as Map<*, *>).toString()).apply()
        }
    }

    fun macros(): Map<String, List<String>> {
        val raw = prefs.getString(KEY_MACROS, "") ?: ""
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, List<String>>()
        for (name in root.keys()) {
            val array = root.optJSONArray(name) ?: continue
            val steps = (0 until array.length())
                .mapNotNull { array.optString(it).takeIf { s -> s.isNotBlank() } }
            if (steps.isNotEmpty()) out[name] = steps
        }
        return out
    }

    fun saveMacro(name: String, steps: List<String>) {
        val key = VoiceMacros.normalizeName(name)
        val clean = steps.map { it.trim() }.filter { it.isNotBlank() }
            .take(VoiceMacros.MAX_STEPS)
        if (clean.isEmpty()) return
        val map = macros().toMutableMap()
        map[key] = clean
        val root = JSONObject()
        for ((k, v) in map) root.put(k, JSONArray(v))
        prefs.edit().putString(KEY_MACROS, root.toString()).apply()
    }

    fun unknownCommands(): List<String> {
        val raw = prefs.getString(KEY_UNKNOWN, "") ?: ""
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull {
            array.optString(it).takeIf { s -> s.isNotBlank() }
        }
    }

    fun addUnknown(text: String) {
        val next = VoiceLearning.add(unknownCommands(), text)
        prefs.edit().putString(KEY_UNKNOWN, JSONArray(next).toString()).apply()
    }

    fun removeUnknown(text: String) {
        val next = VoiceLearning.remove(unknownCommands(), text)
        prefs.edit().putString(KEY_UNKNOWN, JSONArray(next).toString()).apply()
    }

    fun clearUnknowns() {
        prefs.edit().remove(KEY_UNKNOWN).apply()
    }

    companion object {
        private const val PREFS = "jarvis_session"
        private const val KEY_FOLLOW_UP = "assistant_follow_up"
        private const val KEY_ALIASES = "assistant_memory_aliases"
        private const val KEY_MACROS = "assistant_macros"
        private const val KEY_UNKNOWN = "assistant_unknown_commands"
    }
}
