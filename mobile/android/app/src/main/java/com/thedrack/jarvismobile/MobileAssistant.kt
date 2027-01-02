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

/**
 * Macro de voz: nome normalizado ("modo x") e passos falados.
 * [packSteps] existe quando a macro vem do pack de comandos
 * (Supabase -> projetor -> celular); [phrases] são os gatilhos
 * falados do pack, sem o prefixo "modo".
 */
data class VoiceMacro(
    val name: String,
    val steps: List<String>,
    val phrases: List<String> = emptyList(),
    val packSteps: JSONArray? = null
)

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

    fun all(
        saved: Map<String, List<String>>,
        pack: List<VoiceMacro> = emptyList()
    ): List<VoiceMacro> {
        // Pack vence o embutido; macro local do usuário vence os dois.
        val out = builtins
            .filter { b -> pack.none { it.name == b.name } }
            .toMutableList()
        out.addAll(pack)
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
    fun match(
        raw: String,
        saved: Map<String, List<String>>,
        pack: List<VoiceMacro> = emptyList()
    ): VoiceMacro? {
        val folded = DotParser.fold(raw).trim().trim(',', '.', '!', '?')
        val cleaned = folded
            .removePrefix("executa ").removePrefix("executar ")
            .removePrefix("roda ").removePrefix("rodar ")
            .trim()
        return all(saved, pack).firstOrNull { macro ->
            macro.name == cleaned || macro.phrases.any {
                DotParser.fold(it).trim() == cleaned
            }
        }
    }

    /** "espera 2 segundos" / "pausa 2" -> milissegundos; null se não é pausa. */
    fun parseWaitMs(raw: String): Long? {
        val folded = DotParser.fold(raw).trim()
        val match = Regex(
            "^(?:espera|esperar|pausa|pausar|aguarda|aguardar)\\s+(\\d{1,2})\\s*(segundos?|s|minutos?|min)?$"
        ).find(folded) ?: return null
        val n = match.groupValues[1].toLongOrNull() ?: return null
        val unit = match.groupValues[2]
        return if (unit.startsWith("min")) n * 60_000L else n * 1_000L
    }

    /** Passos da tela: um por linha ou separados por ponto e vírgula. */
    fun parseSteps(raw: String): List<String> =
        raw.split(";", "\n").map { it.trim() }.filter { it.isNotBlank() }

    /** Passo de macro nunca é sensível nem mexe em Power/Sleep. */
    fun isSafeStep(raw: String): Boolean {
        val text = raw.trim()
        if (text.isBlank()) return false
        if (parseWaitMs(text) != null) return true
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
        testChannelReply: String,
        lastOpenApp: String = "",
        lastMessage: String = ""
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
        if (lastOpenApp.isNotBlank()) parts.add("último app aberto: $lastOpenApp")
        if (lastMessage.isNotBlank()) parts.add("recado do projetor: $lastMessage")
        return parts.joinToString(". ") + "."
    }
}

/** Modo criança: comandos permitidos e recusa declarada. */
object VoiceChildMode {
    const val BLOCKED_REASON =
        "Modo criança: esse comando não é permitido. " +
            "Peça um comando de volume, mídia ou controle."

    fun isAllowed(intent: DotIntent): Boolean = when (intent) {
        is DotIntent.Volume, DotIntent.Mute, is DotIntent.Media,
        is DotIntent.MediaAndVolume, is DotIntent.Projector,
        DotIntent.Status -> true
        is DotIntent.Sensitive, is DotIntent.Agent -> false
    }
}

/** Rotina por horário: só dispara com o DOT ligado e visível. */
data class VoiceRoutine(
    val time: String,
    val macro: String,
    val enabled: Boolean = true,
    val lastDate: String = ""
)

object VoiceRoutines {
    /** "8:5" vira "08:05"; null se fora de 00:00..23:59. */
    fun validTime(raw: String): String? {
        val match = Regex("^(\\d{1,2}):(\\d{2})$").find(raw.trim()) ?: return null
        val hh = match.groupValues[1].toIntOrNull() ?: return null
        val mm = match.groupValues[2].toIntOrNull() ?: return null
        if (hh !in 0..23 || mm !in 0..59) return null
        return "%02d:%02d".format(hh, mm)
    }

    /** Dispara uma vez por dia, no minuto exato, se ligada. */
    fun isDue(
        time: String, nowHHmm: String, enabled: Boolean,
        lastDate: String, today: String
    ): Boolean = enabled && time == nowHHmm && lastDate != today
}

/** Teste de voz: mensagem honesta do resultado. */
object VoiceSelfTest {
    fun resultMessage(heard: String, error: String?): String {
        if (!error.isNullOrBlank()) return "Teste de voz falhou: $error"
        val clean = heard.trim()
        return if (clean.isBlank()) "Teste de voz falhou: não ouvi nada."
        else "Teste de voz ok. Microfone ouviu: $clean"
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
        writeAliases(map)
    }

    fun forgetAlias(alias: String) {
        val key = VoiceMemory.normalize(alias)
        val map = aliases().toMutableMap()
        if (map.remove(key) != null) writeAliases(map)
    }

    private fun writeAliases(map: Map<String, String>) {
        val root = JSONObject()
        for ((k, v) in map) root.put(k, v)
        prefs.edit().putString(KEY_ALIASES, root.toString()).apply()
    }

    fun childMode(): Boolean = prefs.getBoolean(KEY_CHILD_MODE, false)

    fun setChildMode(on: Boolean) {
        prefs.edit().putBoolean(KEY_CHILD_MODE, on).apply()
    }

    fun forgetMacro(name: String) {
        val key = VoiceMacros.normalizeName(name)
        val map = macros().toMutableMap()
        if (map.remove(key) != null) {
            val root = JSONObject()
            for ((k, v) in map) root.put(k, JSONArray(v))
            prefs.edit().putString(KEY_MACROS, root.toString()).apply()
        }
    }

    fun routines(): List<VoiceRoutine> {
        val raw = prefs.getString(KEY_ROUTINES, "") ?: ""
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<VoiceRoutine>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val time = item.optString("time")
            val macro = item.optString("macro")
            if (time.isNotBlank() && macro.isNotBlank()) {
                out.add(
                    VoiceRoutine(
                        time = time,
                        macro = VoiceMacros.normalizeName(macro),
                        enabled = item.optBoolean("enabled", true),
                        lastDate = item.optString("last_date")
                    )
                )
            }
        }
        return out
    }

    private fun writeRoutines(list: List<VoiceRoutine>) {
        val array = JSONArray()
        for (r in list) {
            array.put(
                JSONObject()
                    .put("time", r.time)
                    .put("macro", r.macro)
                    .put("enabled", r.enabled)
                    .put("last_date", r.lastDate)
            )
        }
        prefs.edit().putString(KEY_ROUTINES, array.toString()).apply()
    }

    /** Salva ou substitui a rotina do horário. */
    fun saveRoutine(time: String, macro: String) {
        val cleanTime = VoiceRoutines.validTime(time) ?: return
        val cleanMacro = VoiceMacros.normalizeName(macro)
        if (cleanMacro == "modo ") return
        val list = routines().filter { it.time != cleanTime }.toMutableList()
        list.add(VoiceRoutine(cleanTime, cleanMacro))
        writeRoutines(list.sortedBy { it.time })
    }

    fun removeRoutine(time: String) {
        writeRoutines(routines().filter { it.time != time })
    }

    fun setRoutineEnabled(time: String, enabled: Boolean) {
        writeRoutines(routines().map {
            if (it.time == time) it.copy(enabled = enabled) else it
        })
    }

    fun markRoutineFired(time: String, today: String) {
        writeRoutines(routines().map {
            if (it.time == time) it.copy(lastDate = today) else it
        })
    }

    /** Primeira rotina devida agora, ou null. */
    fun dueRoutine(nowHHmm: String, today: String): VoiceRoutine? =
        routines().firstOrNull {
            VoiceRoutines.isDue(it.time, nowHHmm, it.enabled, it.lastDate, today)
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
        private const val KEY_CHILD_MODE = "assistant_child_mode"
        private const val KEY_ROUTINES = "assistant_routines"
    }
}
