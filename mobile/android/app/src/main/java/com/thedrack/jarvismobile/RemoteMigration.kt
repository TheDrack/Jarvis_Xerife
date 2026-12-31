package com.thedrack.jarvismobile

import org.json.JSONObject
import java.net.URLDecoder

/**
 * Migração Remote -> Mobile (ordem do Comandante, 31/12/2026:
 * "pegar o que estava funcionando do Remote e migrar pro Mobile").
 *
 * Lógica pura portada do app Remote separado
 * (mobile/projector/remote/.../jarvisremotehid/): QrPayload +
 * ConnectLink (parse do QR), recuperação sem controle
 * (POST /pair/show-connect), Diag/UsageLog (companion_diagnostic
 * enxugado), Tutorial (passos/prática) e AppShortcuts (atalhos de
 * link com nome editável). Sem imports de Android: os testes JVM
 * cobrem parse hostil, teto do diagnóstico e estado do tutorial.
 *
 * Regra permanente: função nova nasce no Mobile; o Remote separado
 * é só reserva até os 9 critérios de docs/REMOTE_NO_MOBILE.md
 * estarem provados. Token nunca entra em log nem em UI.
 */

// ---------------------------------------------------------------------
// QR do projetor (QrPayload.java + ConnectLink.java do Remote)
// ---------------------------------------------------------------------

/**
 * QR dinâmico da tela "Conectar celular" do projetor, nos dois
 * modos (31/12/2026):
 * - dono: `http://<ip>:18765/remote/setup?t=<token>` (ou deep link
 *   `jarvisremote://connect?ip=..&port=..&t=..`) carrega IP+token;
 * - cliente: `...?c=<código de 6 dígitos>` carrega código de uso
 *   único, trocado por cliente escopado `remote` via /pair/claim.
 * Qualquer outra coisa (QR de outro aparelho, site, Wi-Fi) devolve
 * null para a UI declarar e manter a configuração anterior intacta.
 */
object QrConnect {
    enum class Mode { OWNER, CLIENT }

    data class Target(
        val ip: String,
        val port: Int,
        val token: String,
        val pairCode: String
    ) {
        /** Código presente = cliente escopado, mesmo se vier token junto. */
        val mode: Mode
            get() = if (pairCode.isNotEmpty()) Mode.CLIENT else Mode.OWNER
    }

    // jarvisremote: esquema historico que a pagina de setup do
    // projetor abre (provado pelo leitor do Google em 31/12/2026:
    // QR -> link interno -> setup -> deep link). O Mobile registra
    // o MESMO esquema para receber a configuracao no lugar do
    // Remote antigo; jarvismobile e o esquema proprio futuro.
    private val SCHEMES = listOf("jarvisremote", "jarvismobile")
    private const val HOST = "connect"

    fun parse(text: String?): Target? {
        if (text == null) return null
        val s = text.trim()
        if (SCHEMES.any { s.startsWith("$it://") }) return parseDeepLink(s)
        // http://<ip-privado>:<porta>/remote/setup?t=.. ou ?c=..
        if (!s.startsWith("http://")) return null
        val rest = s.removePrefix("http://")
        val slash = rest.indexOf('/')
        if (slash <= 0) return null
        val authority = rest.substring(0, slash)
        val pathAndQuery = rest.substring(slash)
        val q = pathAndQuery.indexOf('?')
        if (q < 0) return null
        if (pathAndQuery.substring(0, q) != "/remote/setup") return null
        var ip = authority
        var port = DotProjectorContract.HTTP_PORT
        val colon = authority.lastIndexOf(':')
        if (colon > 0) {
            ip = authority.substring(0, colon)
            port = authority.substring(colon + 1).toIntOrNull() ?: return null
        }
        val query = parseQuery(pathAndQuery.substring(q + 1))
        return target(ip, port, query["t"].orEmpty(), query["c"].orEmpty())
    }

    private fun parseDeepLink(uri: String): Target? {
        val prefix = SCHEMES.map { "$it://$HOST" }
            .firstOrNull { uri.startsWith(it) } ?: return null
        val rest = uri.substring(prefix.length)
        if (!rest.startsWith("?")) return null
        val query = parseQuery(rest.substring(1))
        val port = (query["port"] ?: DotProjectorContract.HTTP_PORT.toString())
            .toIntOrNull() ?: return null
        return target(
            query["ip"].orEmpty().trim(), port,
            query["t"].orEmpty(), query["c"].orEmpty()
        )
    }

    private fun target(
        ip: String, port: Int, rawToken: String, rawCode: String
    ): Target? {
        if (!DotProjectorContract.isPrivateIpv4(ip)) return null
        if (port !in 1024..65535) return null
        val token = rawToken.trim()
        val code = rawCode.trim()
        val tokenOk = token.matches(Regex("[A-Za-z0-9_-]{8,64}"))
        val codeOk = code.matches(Regex("[0-9]{6}"))
        if (!tokenOk && !codeOk) return null
        return Target(
            ip = ip,
            port = port,
            // Token fora do formato nunca é guardado, nem junto de
            // código válido (o ConnectLink do Remote deixava passar).
            token = if (tokenOk) token else "",
            pairCode = if (codeOk) code else ""
        )
    }

    fun parseQuery(query: String?): Map<String, String> {
        val out = mutableMapOf<String, String>()
        if (query.isNullOrEmpty()) return out
        for (pair in query.split("&")) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            runCatching {
                out[URLDecoder.decode(pair.substring(0, eq), "UTF-8")] =
                    URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            }
        }
        return out
    }
}

// ---------------------------------------------------------------------
// Recuperação sem controle (POST /pair/show-connect, 31/12/2026)
// ---------------------------------------------------------------------

/**
 * "Sem controle? Pedir pareamento ao projetor": o Mobile descobre
 * o projetor na LAN e pede que ele mostre o código/QR na tela
 * dele. O código aparece SÓ na tela do projetor; a resposta nunca
 * carrega código nem credencial, e o julgamento aqui ignora
 * qualquer campo desse tipo mesmo se um Launcher futuro mandar.
 * Rate limit do Launcher: um pedido a cada 5 minutos
 * (ProductMode.RECOVERY_MIN_INTERVAL_MS); 429 declara a espera.
 */
object ShowConnect {
    /** Corpo do pedido: vazio de propósito, nenhuma credencial. */
    fun payload(): String = JSONObject().toString()

    sealed interface Outcome {
        data class Shown(
            val shownOnProjector: Boolean,
            val productMode: String
        ) : Outcome

        /** Já mostrou há pouco: usar o código da tela ou aguardar. */
        data object RateLimited : Outcome
        data class Failed(val reason: String) : Outcome
    }

    fun judge(httpCode: Int, body: String): Outcome {
        if (httpCode == 429) return Outcome.RateLimited
        val root = runCatching { JSONObject(body) }.getOrNull()
            ?: return Outcome.Failed(
                "o projetor respondeu de um jeito que não entendi"
            )
        if (httpCode !in 200..299 || !root.optBoolean("ok", false)) {
            val error = root.optString("error")
            return Outcome.Failed(
                if (error.isNotBlank()) "o projetor recusou: $error"
                else "o projetor não confirmou o pedido de pareamento"
            )
        }
        return Outcome.Shown(
            shownOnProjector = root.optBoolean("shown_on_projector", false),
            productMode = root.optString("product_mode")
        )
    }

    /** Mensagem falável; nunca contém código nem token. */
    fun message(outcome: Outcome): String = when (outcome) {
        is Outcome.Shown ->
            if (outcome.shownOnProjector) {
                "Olhe a tela do projetor: leia o QR Code com o botão " +
                    "📷 Ler QR Code ou digite aqui o código de 6 dígitos " +
                    "que apareceu lá."
            } else {
                "O projetor aceitou o pedido, mas não confirmou a tela " +
                    "de conexão. No projetor, abra Home → 📷 Conectar " +
                    "celular e leia o QR Code ou o código de lá."
            }
        Outcome.RateLimited ->
            "O projetor já mostrou um código há pouco. Use o código " +
                "da tela dele ou aguarde alguns minutos: um pedido novo " +
                "só é aceito a cada 5 minutos, para não virar popup " +
                "permanente na tela."
        is Outcome.Failed -> "Não deu para pedir pareamento: ${outcome.reason}."
    }
}

// ---------------------------------------------------------------------
// Diagnóstico do Mobile (Diag.java/UsageLog.java do Remote)
// ---------------------------------------------------------------------

/**
 * Contadores de uso/falha do controle interno, sem conteúdo:
 * só nomes de evento (tecla/ação e desfecho), nunca texto de tela
 * nem texto digitado. Porte enxugado do UsageLog do Remote.
 */
class MobileUsageLog {
    private val counts = linkedMapOf<String, Long>()
    private val lines = ArrayDeque<String>()
    private var lastSource = "none"
    private var lastSourceMs = 0L
    private var failures = 0L

    @Synchronized
    fun note(source: String, ok: Boolean, nowMs: Long) {
        val clean = source.ifBlank { "unknown" }.take(40)
        counts[clean] = (counts[clean] ?: 0L) + 1L
        lastSource = clean
        lastSourceMs = nowMs
        if (!ok) failures++
        lines.addLast("$nowMs $clean ${if (ok) "ok" else "fail"}")
        while (lines.size > MAX_LINES) lines.removeFirst()
    }

    @Synchronized
    fun snapshot(nowMs: Long): String {
        val sb = StringBuilder()
        sb.append("usage last=").append(lastSource)
            .append(" last_age_ms=")
            .append(if (lastSourceMs == 0L) -1 else nowMs - lastSourceMs)
            .append(" failures=").append(failures)
            .append(" counts=")
        var first = true
        for ((k, v) in counts) {
            if (!first) sb.append(',')
            first = false
            sb.append(k).append(':').append(v)
        }
        return sb.toString()
    }

    @Synchronized
    fun historyText(): String = lines.joinToString("\n")

    companion object {
        const val MAX_LINES = 200
    }
}

/** Registro vivo do processo; o diagnóstico lê daqui. */
object MobileUsage {
    val log = MobileUsageLog()
    fun note(source: String, ok: Boolean) =
        log.note(source, ok, System.currentTimeMillis())
}

/**
 * companion_diagnostic do Mobile, enxugado por contrato: histórico
 * ≤ 5.000 chars e corpo inteiro abaixo dos 8 KiB dos Launchers
 * antigos (o teto novo é 64 KiB; caber no antigo é o que garante
 * que o diagnóstico automático da falha de canal sempre chegue —
 * 413 body_too_large de 30/12/2026 não se repete). O resumo de uso
 * vai primeiro no histórico, onde sobrevive ao corte.
 */
object MobileDiagnostic {
    const val HISTORY_MAX_CHARS = 5_000

    /** Teto antigo do LanServer; o corpo tem que caber nele. */
    const val BODY_MAX_BYTES = 8 * 1024

    fun build(
        appVersion: String,
        status: String,
        usage: String,
        history: String,
        auto: Boolean
    ): String {
        val usageClean = usage.take(1_000)
        var hist = usageClean + "\n" + history
        if (hist.length > HISTORY_MAX_CHARS) {
            hist = hist.substring(hist.length - HISTORY_MAX_CHARS)
        }
        while (true) {
            val payload = JSONObject()
                .put("action", "companion_diagnostic")
                .put(
                    "app_version",
                    "mobile-" + appVersion.take(40) +
                        if (auto) "-auto-channel-failure" else ""
                )
                .put("status", status.take(300))
                .put("stats", usageClean)
                .put("usage", usageClean)
                .put("history", hist)
                .put("transport", "wifi_lan")
                .toString()
            if (payload.toByteArray(Charsets.UTF_8).size <= BODY_MAX_BYTES) {
                return payload
            }
            // Escape JSON (aspas/barras/unicode) pode dobrar o
            // tamanho: corta o histórico até caber, nunca estoura.
            if (hist.isEmpty()) return payload
            hist = hist.substring(hist.length / 4)
        }
    }

    /** Resumo de erro sem conteúdo sensível (Diag.summarize). */
    fun summarize(stage: String, error: Throwable?): String {
        val name = error?.javaClass?.simpleName ?: "erro desconhecido"
        val msg = error?.message?.trim()?.replace('\n', ' ')?.replace('\r', ' ')
        val sb = StringBuilder()
        sb.append(stage.ifBlank { "erro" }).append(": ").append(name)
        if (!msg.isNullOrEmpty()) {
            sb.append(" — ").append(
                if (msg.length > 160) msg.substring(0, 160) + "…" else msg
            )
        }
        return sb.toString()
    }
}

// ---------------------------------------------------------------------
// Tutorial do controle (Tutorial.java do Remote, adaptado ao Mobile)
// ---------------------------------------------------------------------

/**
 * Guia interativo do controle dentro do Mobile: destaca o botão
 * real, dá tarefa prática, confirma e avança um passo; mostra uma
 * vez e fica em Configurações do controle › Ajuda. Todo passo pode
 * ser pulado e voltar é sempre permitido — prática nunca prende.
 */
object MobileTutorial {
    enum class Target {
        NONE, PRIMARY, SHORTCUTS, OK, VOLUME, LASER, HOME, SETTINGS
    }

    enum class Action { NONE, HOME, VOLUME, SHORTCUTS, LASER }

    data class Step(
        val title: String,
        val body: String,
        val target: Target,
        val action: Action
    ) {
        val isPractice: Boolean get() = action != Action.NONE
    }

    private val steps = listOf(
        Step(
            "Bem-vindo ao Jarvis! 👋",
            "Este guia rápido mostra, tocando de verdade, como usar " +
                "o projetor pelo Jarvis Mobile — o controle agora mora " +
                "aqui dentro, no mesmo app da wake word. Você pode " +
                "voltar, pular qualquer passo ou sair e continuar " +
                "depois em Configurações do controle › Tutorial.",
            Target.NONE, Action.NONE
        ),
        Step(
            "1. Ligar e conectar",
            "Ligue o projetor no botão dele (a luz fica azul) e deixe " +
                "o celular no mesmo Wi-Fi de casa. Celular novo conecta " +
                "com uma leitura do QR Code na tela do projetor " +
                "(Home → 📷 Conectar celular): em Configurações do " +
                "controle, toque em 📷 Ler QR Code. Sem controle físico " +
                "para abrir essa tela? Toque em \"Sem controle? Pedir " +
                "pareamento ao projetor\" e o código aparece na tela " +
                "dele. O botão destacado reconecta.",
            Target.PRIMARY, Action.NONE
        ),
        Step(
            "2. Assistir ao YouTube",
            "Toque em Atalhos e depois em YouTube (ou em 🎵 Músicas " +
                "boas). O vídeo abre direto no projetor, sem digitar nada.",
            Target.SHORTCUTS, Action.NONE
        ),
        Step(
            "3. Controlar pelo celular",
            "As setas movem a seleção na tela e o OK confirma, igual " +
                "ao controle remoto. Abaixo, arrastar o dedo no " +
                "touchpad move o ponteiro, como um mouse; o clique é " +
                "na posição exibida dele.",
            Target.OK, Action.NONE
        ),
        Step(
            "4. Volume — tente você! 🔊",
            "Toque no botão de volume destacado (+ ou −) para ajustar " +
                "o som do projetor. Pode tocar de verdade: eu espero " +
                "você conseguir.",
            Target.VOLUME, Action.VOLUME
        ),
        Step(
            "5. Atalhos — tente você! ⚡",
            "Toque em Atalhos, o botão destacado. É lá que ficam " +
                "YouTube, músicas, os apps do projetor e os seus " +
                "atalhos de link com nome editável, a um toque.",
            Target.SHORTCUTS, Action.SHORTCUTS
        ),
        Step(
            "6. Laser — tente você! 🔴",
            "Toque no botão Laser destacado para ligar a mira, mova " +
                "o celular apontando para a tela e toque de novo para " +
                "congelar. A mira não clica ao soltar.",
            Target.LASER, Action.LASER
        ),
        Step(
            "7. Home e Voltar — tente você! ⌂",
            "Home sempre volta para a tela inicial do Jarvis, de " +
                "qualquer lugar. Voltar (ao lado do Laser) retorna uma " +
                "tela. Aperte o Home destacado agora.",
            Target.HOME, Action.HOME
        ),
        Step(
            "8. Voz e wake word",
            "O botão 🎤 Voz ouve um comando pré-pronto (\"coloca " +
                "desenho\", \"pausa\", \"próximo\"). E o \"Hey Jarvis\" " +
                "funciona no mesmo app, com o mesmo pareamento: falar " +
                "e apertar botão são o mesmo Jarvis Mobile.",
            Target.SETTINGS, Action.NONE
        ),
        Step(
            "9. Problemas comuns",
            "Sem imagem? Confira se o projetor está ligado (luz " +
                "azul). Sem som? Suba o volume aqui. Controle não " +
                "responde? O botão de verdade é o Wi-Fi direto — não " +
                "depende de Bluetooth. Confira o mesmo Wi-Fi e, em " +
                "Configurações do controle, use Testar canal ou " +
                "Enviar diagnóstico ao projetor.",
            Target.SETTINGS, Action.NONE
        ),
        Step(
            "10. Segurança 🔒",
            "Nunca compartilhe senhas, códigos ou o token do Jarvis " +
                "com ninguém — nem por mensagem. Use só o Wi-Fi da sua " +
                "casa. A mira vermelha é digital, não é um laser de " +
                "verdade, mas evite apontar o projetor para os olhos. " +
                "Atualizações chegam dentro deste app, com um toque.",
            Target.NONE, Action.NONE
        ),
        Step(
            "Pronto! 🎉",
            "Você já sabe ligar, assistir, controlar, usar atalhos, " +
                "laser e voz — tudo dentro do Jarvis Mobile. Para rever " +
                "este guia: Configurações do controle › Tutorial. " +
                "Bom filme!",
            Target.NONE, Action.NONE
        )
    )

    fun stepCount(): Int = steps.size

    fun stepAt(index: Int): Step = steps[clamp(index)]

    fun clamp(index: Int): Int = index.coerceIn(0, steps.size - 1)

    /** Estado de navegação; a UI persiste em SharedPreferences. */
    class State(index: Int = 0, seen: Boolean = false, done: Boolean = false) {
        var index: Int = clamp(index)
            private set
        var seen: Boolean = seen
            private set
        var done: Boolean = done
            private set

        fun step(): Step = steps[index]
        fun isFirst(): Boolean = index == 0
        fun isLast(): Boolean = index == steps.size - 1

        /** 0..100, para a barra de progresso. */
        fun progressPercent(): Int = (index + 1) * 100 / steps.size

        /** Avança um passo; no último, conclui. */
        fun next() {
            if (isLast()) done = true else index++
        }

        fun prev() {
            if (index > 0) index--
            done = false
        }

        /** Pula o tutorial sem prender; progresso fica para retomar. */
        fun skipTutorial() {
            seen = true
        }

        /** Recomeça do início (Repetir). */
        fun restart() {
            index = 0
            seen = true
            done = false
        }

        /**
         * Ação real no controle. Só avança (exatamente um passo)
         * quando é a prática do passo atual.
         */
        fun onAction(action: Action): Boolean {
            if (action == Action.NONE) return false
            if (step().action != action) return false
            next()
            return true
        }

        /** Mostra sozinho só na primeiríssima abertura. */
        fun shouldAutoShow(): Boolean = !seen && !done

        /** Ajuda oferece "continuar" em vez de "começar". */
        fun inProgress(): Boolean = seen && !done && index > 0
    }
}

// ---------------------------------------------------------------------
// Atalhos customizados (AppShortcuts.java do Remote)
// ---------------------------------------------------------------------

/**
 * Atalho de link com nome editável: qualquer nome + link http(s)
 * ou deep link de app de streaming, abrindo no projetor pela ação
 * `open_link` já existente (escopo open). "Músicas boas" é só um
 * exemplo do que cabe aqui. Persistência local neste aparelho.
 */
data class CustomShortcut(val name: String, val url: String)

object CustomShortcuts {
    const val MAX_SHORTCUTS = 24

    /** Só links com host e sem credencial embutida. */
    fun normalizeUrl(raw: String?): String {
        if (raw == null) return ""
        val s = raw.trim()
        if (s.length > 2048 || s.contains(' ') || s.contains('\n') ||
            s.contains('\t')
        ) return ""
        val lower = s.lowercase()
        val schemeEnd = lower.indexOf("://")
        if (schemeEnd < 0) return ""
        val scheme = lower.substring(0, schemeEnd)
        if (!scheme.matches(Regex("[a-z][a-z0-9+.-]{1,30}")) ||
            scheme == "intent" || scheme == "file" ||
            scheme == "content" || scheme == "javascript" ||
            scheme == "data"
        ) return ""
        val rest = s.substring(schemeEnd + 3)
        var end = rest.length
        val slash = rest.indexOf('/')
        val query = rest.indexOf('?')
        if (slash >= 0) end = minOf(end, slash)
        if (query >= 0) end = minOf(end, query)
        val host = rest.substring(0, end)
        if (host.isEmpty() || host.contains('@')) return ""
        if ((scheme == "https" || scheme == "http") &&
            !host.contains('.')
        ) return ""
        return s
    }

    fun valid(entry: CustomShortcut): Boolean =
        entry.name.trim().isNotEmpty() && normalizeUrl(entry.url).isNotEmpty()

    /**
     * Adiciona (nome+link normalizados); null se inválido, duplicado
     * pelo link ou lista cheia — a UI declara o motivo.
     */
    fun add(
        list: List<CustomShortcut>,
        name: String,
        url: String
    ): List<CustomShortcut>? {
        val entry = CustomShortcut(name.trim().take(60), normalizeUrl(url))
        if (!valid(entry)) return null
        if (list.size >= MAX_SHORTCUTS) return null
        if (list.any { it.url == entry.url }) return null
        return list + entry
    }

    fun remove(list: List<CustomShortcut>, url: String): List<CustomShortcut> =
        list.filter { it.url != url }

    /** Payload da ação existente do Launcher (escopo open). */
    fun openLinkPayload(entry: CustomShortcut): String = JSONObject()
        .put("action", "open_link")
        .put("url", entry.url)
        .put("label", entry.name)
        .toString()

    fun encode(list: List<CustomShortcut>): String =
        list.filter { valid(it) }.joinToString("\n") {
            escape(it.name) + "\t" + escape(it.url)
        }

    fun decode(raw: String?): List<CustomShortcut> {
        if (raw.isNullOrEmpty()) return emptyList()
        val out = mutableListOf<CustomShortcut>()
        for (line in raw.split("\n")) {
            val parts = line.split("\t", limit = 2)
            if (parts.size != 2) continue
            val entry = CustomShortcut(unescape(parts[0]), unescape(parts[1]))
            if (valid(entry) && out.none { it.url == entry.url }) out.add(entry)
        }
        return out.take(MAX_SHORTCUTS)
    }

    private fun escape(s: String): String =
        s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

    private fun unescape(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                val n = s[++i]
                sb.append(
                    when (n) {
                        't' -> '\t'
                        'n' -> '\n'
                        else -> n
                    }
                )
            } else {
                sb.append(c)
            }
            i++
        }
        return sb.toString()
    }
}

// ---------------------------------------------------------------------
// Caminho rápido (UdpChannel.java do Remote) + latência medida
// ---------------------------------------------------------------------

/**
 * Por que o Remote antigo responde mais rápido (observação do
 * Comandante, 31/12/2026), confirmado no código dos dois lados:
 * - Remote: botão discreto vai por Bluetooth HID ou, no fallback
 *   Wi-Fi, por UM datagrama UDP fire-and-forget (duplicado com o
 *   mesmo seq, dedupe sid+seq no Launcher), sem handshake TCP e
 *   sem esperar pós-condição; o ACK "OK <seq>" só alimenta a linha
 *   de status. Lanes separadas botão × movimento.
 * - Mobile (antes desta fatia): cada tecla era um POST HTTP com
 *   conexão nova (disconnect() matava o keep-alive), esperando a
 *   resposta inteira, numa fila serial ÚNICA compartilhada com
 *   touchpad/laser — tecla esperava atrás de movimento.
 * Migração: mesmo canal UDP do Remote (porta 18766, allowlist
 * remote_/laser_ do Launcher, escopo `remote` da credencial do
 * controle), IP cacheado com redescoberta só na falha de ACK,
 * lanes separadas e ACK medido sem mentir sucesso: ACK do
 * Launcher é "recebido e autenticado", enviado antes da injeção;
 * a UI declara recebimento + ms, nunca "executado" pelo ACK.
 * Sem credencial `remote` (só DOT), o caminho HTTP com
 * pós-condição continua, declarado como tal.
 */
object FastChannel {
    const val UDP_PORT = 18766

    /** Espera de ACK antes de declarar falha/redescobrir IP. */
    const val ACK_TIMEOUT_MS = 600L

    /** Ações que o Launcher aceita no canal UDP. */
    fun isUdpAction(action: String): Boolean =
        action.startsWith("remote_") ||
            action == "laser_show" || action == "laser_hide" ||
            action == "laser_move" || action == "ping"

    fun isMoveAction(action: String): Boolean =
        action == "remote_move" || action == "laser_move"

    /**
     * Datagrama do canal rápido: payload original + token + sid +
     * seq, igual ao UdpChannel do Remote. O token viaja só dentro
     * do datagrama LAN; nunca em log/UI/diagnóstico.
     */
    fun buildDatagram(
        payloadJson: String,
        token: String,
        sid: String,
        seq: Long
    ): String {
        val root = runCatching { JSONObject(payloadJson) }
            .getOrElse { JSONObject() }
        root.put("token", token.trim())
        root.put("sid", sid)
        root.put("seq", seq)
        return root.toString()
    }

    /** Resultado pos-execucao do Launcher 4.88+: OK/ERR <seq>. */
    data class AckResult(val seq: Long, val ok: Boolean, val error: String)

    /**
     * "OK <seq>" = executou; "ERR <seq> <erro>" = nao executou,
     * com o erro exato (helper morto, freio global...). Antes do
     * 4.88 o OK era so chegada e o erro de injecao sumia: sucesso
     * falso. Qualquer outra coisa, null.
     */
    fun parseResult(message: String?): AckResult? {
        if (message == null) return null
        val parts = message.trim().split(" ", limit = 3)
        if (parts.size < 2) return null
        val seq = parts[1].toLongOrNull() ?: return null
        return when (parts[0]) {
            "OK" -> AckResult(seq, true, "")
            "ERR" -> AckResult(
                seq, false,
                parts.getOrNull(2)?.trim().orEmpty()
                    .ifBlank { "execution_failed" }
            )
            else -> null
        }
    }

    /** Compat: seq de um OK pos-execucao. */
    fun parseAck(message: String?): Long? =
        parseResult(message)?.takeIf { it.ok }?.seq
}

/**
 * Latência botão->ACK/pós-condição medida no aparelho, por canal:
 * udp_ack (recebimento autenticado), http_key/http_action
 * (pós-condição do projetor). É o número que fecha o critério de
 * velocidade dos 9 (Mobile igual ou mais rápido que o Remote
 * antigo) na prova física; vai no diagnóstico, sem conteúdo.
 */
class LatencyStats {
    private val samples = linkedMapOf<String, ArrayDeque<Long>>()

    @Synchronized
    fun record(channel: String, ms: Long) {
        if (ms < 0) return
        val deque = samples.getOrPut(channel) { ArrayDeque() }
        deque.addLast(ms)
        while (deque.size > MAX_SAMPLES) deque.removeFirst()
    }

    @Synchronized
    fun medianMs(channel: String): Long? {
        val deque = samples[channel] ?: return null
        if (deque.isEmpty()) return null
        val sorted = deque.sorted()
        return sorted[sorted.size / 2]
    }

    @Synchronized
    fun count(channel: String): Int = samples[channel]?.size ?: 0

    @Synchronized
    fun summary(): String {
        if (samples.isEmpty()) return "latency none"
        return samples.entries.joinToString(" ") { (channel, deque) ->
            val sorted = deque.sorted()
            val median = sorted[sorted.size / 2]
            val p95 = sorted[minOf(sorted.size - 1, (sorted.size * 95) / 100)]
            "latency $channel n=${deque.size} median_ms=$median p95_ms=$p95"
        }
    }

    companion object {
        const val MAX_SAMPLES = 100
        const val UDP_ACK = "udp_ack"
        const val HTTP_KEY = "http_key"
        const val HTTP_ACTION = "http_action"
    }
}

/** Registro vivo do processo; diagnóstico e chip leem daqui. */
object MobileLatency {
    val stats = LatencyStats()
    fun record(channel: String, ms: Long) = stats.record(channel, ms)
}

// ---------------------------------------------------------------------
// Trace de execução do controle (31/12/2026)
// ---------------------------------------------------------------------

/**
 * Sem registro de execução, 9/9 nunca é provado, só declarado:
 * até aqui nenhum trace provava que o controle interno do Mobile
 * já executou comando no projetor (botões não gravavam nada; o
 * registro DOT é privado e nunca sincronizou; quem executava era
 * o Remote antigo). Cada aperto (botão, canto, clique/scroll do
 * touchpad, laser liga/desliga, teclado, atalho, voz do controle)
 * gera um registro comando+resultado+duração, igual ao trace de
 * acessibilidade: sem conteúdo de tela, sem texto digitado, sem
 * pacote, sem coordenada, sem link. Movimento contínuo
 * (touchpad/laser) agrega contagem no fim do arrasto/toggle, para
 * não inundar a supervisão nem atrasar o canal rápido.
 *
 * Local sempre (sem conteúdo); sincronização redigida para o
 * ledger só com o mesmo consentimento do registro DOT, pelo mesmo
 * endpoint/fila de supervisão. A latência medida alimenta o
 * critério de velocidade dos 9.
 */
object ControlTrace {
    const val MAX_ENTRIES = 200
    const val AGENT = "mobile-remote"

    data class Entry(
        val atMs: Long,
        val command: String,
        val channel: String,
        val result: String,
        val durationMs: Long,
        val sensitiveConfirmed: Boolean = false
    )

    /** Só [a-z0-9_.] sobrevive: conteúdo nunca entra no trace. */
    fun sanitize(raw: String): String =
        raw.lowercase()
            .filter { it.isLetterOrDigit() || it == '_' || it == '.' }
            .take(48)
            .ifEmpty { "unknown" }

    fun entry(
        command: String,
        channel: String,
        result: String,
        durationMs: Long,
        sensitiveConfirmed: Boolean = false,
        atMs: Long = System.currentTimeMillis()
    ): Entry = Entry(
        atMs = atMs,
        command = sanitize(command),
        channel = sanitize(channel),
        result = sanitize(result),
        durationMs = durationMs.coerceAtLeast(0),
        sensitiveConfirmed = sensitiveConfirmed
    )

    fun encode(entry: Entry): String =
        "${entry.atMs}|${entry.command}|${entry.channel}|" +
            "${entry.result}|${entry.durationMs}|" +
            if (entry.sensitiveConfirmed) "1" else "0"

    fun decode(line: String): Entry? {
        val parts = line.split('|')
        if (parts.size != 6) return null
        return Entry(
            atMs = parts[0].toLongOrNull() ?: return null,
            command = sanitize(parts[1]),
            channel = sanitize(parts[2]),
            result = sanitize(parts[3]),
            durationMs = parts[4].toLongOrNull() ?: 0L,
            sensitiveConfirmed = parts[5] == "1"
        )
    }

    fun isSuccess(result: String): Boolean =
        result == "ack_udp" || result == "executado_udp" ||
            result == "executado_http" || result == "executado"

    /**
     * Registro de supervisão no mesmo formato do DOT (endpoint e
     * fila existentes, sem DDL novo). Pós-condição honesta: HTTP
     * executado declara ok=true; ACK UDP declara recebimento
     * autenticado, não injeção; falha não declara pós-condição.
     */
    fun supervisionRecord(entry: Entry, clientRecordId: String): JSONObject {
        val success = isSuccess(entry.result)
        val answered = when (entry.result) {
            "ack_udp" -> "recebido pelo projetor (ack do canal rapido)"
            "executado_udp" ->
                "executado no projetor (ack pos-execucao)"
            "executado_http", "executado" ->
                "confirmado pelo projetor (pos-condicao)"
            "sem_ack" -> "sem confirmacao de recebimento do projetor"
            "nao_reconhecido" -> "comando nao reconhecido pelo projetor"
            else -> "falha declarada no controle"
        }
        val record = JSONObject()
            .put("client_record_id", clientRecordId)
            .put("heard", "controle interno do Mobile")
            .put(
                "understood",
                "controle: ${entry.command} via ${entry.channel}"
            )
            .put("answered", answered)
            .put("agent", AGENT)
            .put("outcome", if (success) "ok" else "falhou")
            .put("latency_ms", entry.durationMs.coerceIn(0, 600_000))
            .put(
                "action_proposed",
                JSONObject()
                    .put("type", "control_command")
                    .put("command", entry.command)
                    .put("channel", entry.channel)
                    .put("result", entry.result)
            )
            .put("sensitive_confirmed", entry.sensitiveConfirmed)
        when (entry.result) {
            "executado_http", "executado" ->
                record.put("postcondition", "ok=true do projetor")
            "ack_udp" -> record.put(
                "postcondition",
                "ack udp autenticado (recebimento, nao injecao)"
            )
            "executado_udp" -> record.put(
                "postcondition", "ack udp pos-execucao ok=true"
            )
        }
        return record
    }
}

/**
 * Atualizar o Launcher do projetor pelo Mobile em modo dono
 * (31/12/2026): o pareamento escopado não instala (admin), então
 * quem leu o QR de dono no scanner guarda a chave-mestra e usa
 * /upload + update_jarvis, que já existiam no Launcher sem
 * nenhum cliente. Cliente escopado recebe recusa declarada,
 * nunca tentativa silenciosa.
 */
object OwnerLauncherUpdate {
    const val APK_NAME = "jarvis-launcher.apk"
    const val MAX_APK_BYTES = 32 * 1024 * 1024

    /** Dono = token do QR sem client_id; escopado tem client_id. */
    fun isOwner(clientId: String): Boolean = clientId.isBlank()

    fun sha256Hex(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        return digest.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    fun uploadPath(sha256: String): String =
        "/upload?name=$APK_NAME&sha256=$sha256"

    fun updatePayload(sha256: String): String =
        JSONObject()
            .put("action", "update_jarvis")
            .put("sha256", sha256)
            .toString()

    /** Mensagem falável do resultado; nunca contém token. */
    fun judge(code: Int, body: String): String {
        val root = runCatching { JSONObject(body) }.getOrNull()
        if (code in 200..299 && root?.optBoolean("ok", false) == true) {
            return if (root.optBoolean("executed", false)) {
                "Projetor atualizando sozinho (Device Owner). " +
                    "Aguarde ele voltar e prove o D-pad no controle."
            } else {
                "Atualização enviada. Se o projetor pedir " +
                    "confirmação na tela dele, confirme uma vez."
            }
        }
        val error = root?.optString("error").orEmpty()
        return "Projetor recusou a atualização" +
            if (error.isNotBlank()) ": $error." else " (HTTP $code)."
    }
}
