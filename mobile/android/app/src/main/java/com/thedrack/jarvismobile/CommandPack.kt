package com.thedrack.jarvismobile

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Comandos como dados (31/12/2026): pack versionado com fonte no
 * Supabase (escrita só do dono), servido pelo projetor na LAN
 * (GET /command-pack pelo canal pareado) — sem Render no caminho,
 * sem chave no app. Cache local offline e fallback embutido.
 * Payload é dado declarativo validado — enum fechado de
 * ações, allowlist de teclas, sem shell/URL/eval. Pack não concede
 * escopo: power nem entra na allowlist.
 */
object CommandPack {
    const val PACK_ID = "default"
    private const val CACHE_FILE = "command-pack-cache.json"
    private const val MAX_AGE_MS = 6 * 60 * 60 * 1000L

    val ALLOWED_KEYS = setOf(
        "up", "down", "left", "right", "ok", "back", "home",
        "vol_up", "vol_down", "play_pause", "next", "prev", "menu"
    )
    val ALLOWED_ACTIONS = setOf("remote_key", "volume_set", "speak", "automation")

    /** Fallback embutido = seed v1 (pause/play tecla de mídia). */
    const val EMBEDDED_VERSION = 1
    const val EMBEDDED_PAYLOAD =
        """{"commands":[{"id":"pause","frases":["pausa","pause","pausar"],"acao":"remote_key","tecla":"play_pause"},{"id":"play","frases":["continua","play","retoma"],"acao":"remote_key","tecla":"play_pause"}]}"""

    data class Pack(val version: Int, val payload: JSONObject, val sha256: String)

    fun validate(payload: JSONObject): List<String> {
        val errors = mutableListOf<String>()
        val cmds = payload.optJSONArray("commands")
        if (cmds == null || cmds.length() !in 1..200) {
            return listOf("commands: lista de 1..200 obrigatória")
        }
        val seen = mutableSetOf<String>()
        for (i in 0 until cmds.length()) {
            val c = cmds.optJSONObject(i)
            if (c == null) { errors += "comando não-objeto"; continue }
            val id = c.optString("id")
            if (id.isEmpty() || !seen.add(id)) errors += "id inválido/duplicado: $id"
            val frases = c.optJSONArray("frases")
            if (frases == null || frases.length() == 0 ||
                (0 until frases.length()).any {
                    val f = frases.optString(it); f.isEmpty() || f.length > 80
                }
            ) errors += "$id: frases inválidas"
            errors += actionErrors(id, c, allowAutomation = true)
        }
        return errors
    }

    /** Campos de cada ação, no comando e em cada passo de automação. */
    private fun actionErrors(
        label: String,
        c: JSONObject?,
        allowAutomation: Boolean
    ): List<String> {
        if (c == null) return listOf("$label: passo fora do enum")
        val acao = c.opt("acao")
        if (acao !is String || acao !in ALLOWED_ACTIONS ||
            (!allowAutomation && acao == "automation")
        ) {
            return listOf(
                if (allowAutomation) "$label: ação fora do enum: $acao"
                else "$label: passo fora do enum"
            )
        }
        return when (acao) {
            "remote_key" -> {
                val tecla = c.opt("tecla")
                if (tecla !is String || tecla !in ALLOWED_KEYS)
                    listOf("$label: tecla fora da allowlist")
                else emptyList()
            }
            "volume_set" -> {
                val pct = c.opt("percent")
                if (pct !is Int || pct !in 0..100)
                    listOf("$label: percent inválido")
                else emptyList()
            }
            "speak" -> {
                val texto = c.opt("texto")
                if (texto !is String || texto.length !in 1..200)
                    listOf("$label: texto inválido")
                else emptyList()
            }
            "automation" -> {
                val passos = c.optJSONArray("passos")
                if (passos == null || passos.length() !in 1..8) {
                    listOf("$label: passos 1..8")
                } else {
                    val out = mutableListOf<String>()
                    for (j in 0 until passos.length()) {
                        out += actionErrors(
                            "$label: passo ${j + 1}",
                            passos.optJSONObject(j),
                            allowAutomation = false
                        )
                    }
                    out
                }
            }
            else -> emptyList()
        }
    }

    /** JSON canônico (chaves ordenadas) — mesmo hash do servidor. */
    fun canonical(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().sorted()
            .joinToString(",", "{", "}") {
                JSONObject.quote(it) + ":" + canonical(value.get(it))
            }
        is JSONArray -> (0 until value.length())
            .joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        is Boolean, is Number -> value.toString()
        else -> JSONObject.quote(value.toString())
    }

    fun sha256(payload: JSONObject): String =
        MessageDigest.getInstance("SHA-256")
            .digest(canonical(payload).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Pack válido: esquema + hash conferem. */
    fun parse(version: Int, payload: JSONObject, sha: String): Pack? {
        if (version <= 0 || validate(payload).isNotEmpty()) return null
        if (sha256(payload) != sha) return null
        return Pack(version, payload, sha)
    }

    fun embedded(): Pack {
        val payload = JSONObject(EMBEDDED_PAYLOAD)
        return Pack(EMBEDDED_VERSION, payload, sha256(payload))
    }

    private fun cacheFile(ctx: Context) = File(ctx.filesDir, CACHE_FILE)

    fun cached(ctx: Context): Pack? = runCatching {
        val raw = cacheFile(ctx).readText()
        val o = JSONObject(raw)
        parse(o.getInt("version"), o.getJSONObject("payload"),
            o.getString("payload_sha256"))
    }.getOrNull()

    /** Cache válido vence embutido; sem cache, embutido. */
    fun active(ctx: Context): Pack = cached(ctx) ?: embedded()

    /**
     * [fetch] busca o corpo do pack no projetor pela LAN pareada
     * (DotProjectorClient.fetchCommandPackBody). Aceita só versão
     * maior com hash/esquema válidos; falha mantém cache/embutido.
     */
    fun refresh(ctx: Context, fetch: () -> String?): String {
        val current = active(ctx)
        val file = cacheFile(ctx)
        if (file.exists() &&
            System.currentTimeMillis() - file.lastModified() < MAX_AGE_MS
        ) return "cache v${current.version} válido"
        val body = runCatching { fetch() }.getOrNull()
            ?: return "projetor fora da rede; usando v${current.version}"
        val o = runCatching { JSONObject(body) }.getOrNull()
            ?: return "resposta inválida; usando v${current.version}"
        val pack = parse(
            o.optInt("version", 0),
            o.optJSONObject("payload") ?: JSONObject(),
            o.optString("payload_sha256")
        ) ?: return "pack rejeitado (esquema/hash); usando v${current.version}"
        if (pack.version <= current.version) {
            return "pack v${pack.version} não é mais novo; usando v${current.version}"
        }
        runCatching {
            file.writeText(
                JSONObject()
                    .put("version", pack.version)
                    .put("payload", pack.payload)
                    .put("payload_sha256", pack.sha256)
                    .toString()
            )
        }
        return "pack v${pack.version} aplicado"
    }

    /** Frase do pack -> comando do pack, ou null se não casou. */
    fun commandForPhrase(pack: Pack, text: String): JSONObject? {
        val norm = text.trim().lowercase()
        val cmds = pack.payload.optJSONArray("commands") ?: return null
        for (i in 0 until cmds.length()) {
            val c = cmds.optJSONObject(i) ?: continue
            val frases = c.optJSONArray("frases") ?: continue
            for (j in 0 until frases.length()) {
                if (frases.optString(j).lowercase() == norm) return c
            }
        }
        return null
    }

    /** Frase do pack -> tecla wire, ou null se não é comando do pack. */
    fun keyForPhrase(pack: Pack, text: String): String? {
        val c = commandForPhrase(pack, text) ?: return null
        if (c.optString("acao") != "remote_key") return null
        return c.optString("tecla").takeIf { it in ALLOWED_KEYS }
    }

    /**
     * Automações do pack viram macros: cada comando `automation`
     * usa as frases como gatilho e os passos como roteiro validado.
     */
    fun macros(pack: Pack): List<VoiceMacro> {
        val cmds = pack.payload.optJSONArray("commands") ?: return emptyList()
        val out = mutableListOf<VoiceMacro>()
        for (i in 0 until cmds.length()) {
            val c = cmds.optJSONObject(i) ?: continue
            if (c.optString("acao") != "automation") continue
            val passos = c.optJSONArray("passos") ?: continue
            val frases = c.optJSONArray("frases") ?: continue
            val phrases = (0 until frases.length())
                .map { frases.optString(it).trim() }
                .filter { it.isNotEmpty() }
            if (phrases.isEmpty()) continue
            val steps = (0 until passos.length()).mapNotNull {
                describeStep(passos.optJSONObject(it))
            }
            out.add(
                VoiceMacro(
                    name = VoiceMacros.normalizeName(phrases.first()),
                    steps = steps,
                    phrases = phrases,
                    packSteps = passos
                )
            )
        }
        return out
    }

    private fun describeStep(p: JSONObject?): String? =
        when (p?.optString("acao")) {
            "remote_key" -> "tecla ${p.optString("tecla")}"
            "volume_set" -> "volume ${p.optInt("percent")} por cento"
            "speak" -> "falar ${p.optString("texto")}"
            else -> null
        }
}
