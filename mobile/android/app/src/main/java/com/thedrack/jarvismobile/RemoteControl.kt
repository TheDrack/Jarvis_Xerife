package com.thedrack.jarvismobile

import org.json.JSONObject

/**
 * Controle remoto multiplataforma DENTRO do Jarvis Mobile
 * (decisão do Comandante, 30/12/2026; desenho em
 * docs/REMOTE_NO_MOBILE.md).
 *
 * O Remote só era app à parte porque era tratado só como controle
 * do projetor. Como ferramenta de controle do Jarvis, ele mora no
 * Mobile: mesma identidade, mesmo pareamento por dispositivo e
 * mesma wake word/DOT — falar e apertar botão são o mesmo app.
 * O app Remote separado NÃO aposenta nesta fatia: só quando o
 * módulo interno estiver 100% funcional (critérios objetivos em
 * [RemoteRetirement] e no desenho), com prova física dele.
 *
 * Transporte dos botões discretos (D-pad/OK/voltar/home/volume):
 * Wi-Fi LAN direto, um comando por requisição, sem manter conexão
 * e sem depender de Bluetooth — o D-pad parado de 30/12/2026
 * (Bluetooth HID preso sem fallback) não pode se repetir aqui por
 * desenho: botão discreto nunca espera Bluetooth. Bluetooth, se
 * entrar numa fatia seguinte, é acelerador do ponteiro/laser
 * contínuo, com o Wi-Fi como fallback declarado. Sucesso só com
 * a pós-condição do projetor (`ok=true` ecoando a tecla); qualquer
 * outro desfecho declara o motivo exato.
 *
 * Protocolo reaproveitado, sem duplicar: `POST /cmd`
 * `{"action":"remote_key","key":...}` do Launcher (escopo
 * navigate, já coberto pelo pareamento por dispositivo do Mobile;
 * nenhum pareamento novo, nenhum escopo novo nesta fatia).
 */
enum class RemoteKey(val label: String, val wire: String, val keyCode: Int) {
    UP("▲", "up", 19),
    DOWN("▼", "down", 20),
    LEFT("◀", "left", 21),
    RIGHT("▶", "right", 22),
    OK("OK", "ok", 23),
    BACK("↩ Voltar", "back", 4),
    HOME("⌂ Home", "home", 3),
    VOL_UP("🔊 +", "vol_up", 24),
    VOL_DOWN("🔉 −", "vol_down", 25),
    PLAY_PAUSE("⏯", "play_pause", 85),
    PREV("◂◂", "prev", 88),
    NEXT("▸▸", "next", 87),
    BACKSPACE("⌫", "backspace", 67);

    companion object {
        fun fromWire(wire: String): RemoteKey? =
            entries.firstOrNull { it.wire == wire }
    }
}

/** Transporte declarado na UI; nunca "conectando" com botão morto. */
enum class RemoteTransport(val label: String) {
    WIFI_LAN("Wi-Fi direto (LAN)"),
    BLUETOOTH_HID("Bluetooth HID"),
    NONE("sem transporte")
}

/**
 * Rota por tipo de comando. Lógica pura, testável.
 *
 * Botão discreto: Wi-Fi primeiro e sempre que pareado — é comando
 * direto com pós-condição, não depende de conexão Bluetooth viva.
 * Só cai para Bluetooth se não houver pareamento Wi-Fi (reserva
 * futura) e declara NONE sem nenhum dos dois, em vez de enfileirar
 * botão que não vai andar.
 *
 * Ponteiro/laser contínuo (fatia seguinte): Bluetooth quando
 * conectado, Wi-Fi como fallback quando ele cair.
 */
object RemoteTransportRouter {
    fun routeForKey(bluetoothConnected: Boolean, wifiPaired: Boolean): RemoteTransport =
        when {
            wifiPaired -> RemoteTransport.WIFI_LAN
            bluetoothConnected -> RemoteTransport.BLUETOOTH_HID
            else -> RemoteTransport.NONE
        }

    fun routeForPointer(bluetoothConnected: Boolean, wifiPaired: Boolean): RemoteTransport =
        when {
            bluetoothConnected -> RemoteTransport.BLUETOOTH_HID
            wifiPaired -> RemoteTransport.WIFI_LAN
            else -> RemoteTransport.NONE
        }

    /** Linha honesta de transporte para a UI da fatia atual. */
    fun declareKeyTransport(wifiPaired: Boolean): String =
        if (wifiPaired) {
            "Transporte: ${RemoteTransport.WIFI_LAN.label}, comando direto " +
                "sem manter conexão. Botão não depende de Bluetooth."
        } else {
            "Transporte: ${RemoteTransport.NONE.label}. Pareie o projetor " +
                "na aba Início para o controle interno funcionar."
        }
}

object RemoteControlContract {
    const val NOT_PAIRED_REASON =
        "o controle interno ainda não está pareado com o projetor; " +
            "o pareamento é no painel Projetor da aba Início, pelo " +
            "celular (sem código) ou com o código da tela dele"

    fun remoteKeyPayload(key: RemoteKey): String = JSONObject()
        .put("action", "remote_key")
        .put("key", key.wire)
        .toString()

    sealed interface Outcome {
        /** Projetor injetou a tecla: pós-condição é ok=true + eco. */
        data class Executed(val key: RemoteKey, val injectMs: Long?) : Outcome
        /** Não executou, com motivo exato para a UI declarar. */
        data class Failed(val reason: String) : Outcome
    }

    // ---- Ações do controle completo (laser/touchpad/teclado/atalhos) ----
    // Mesmo POST /cmd e escopos existentes (navigate/open); nenhum
    // protocolo, pareamento, escopo ou token novo.

    fun laserShowPayload(): String =
        JSONObject().put("action", "laser_show").toString()

    fun laserHidePayload(): String =
        JSONObject().put("action", "laser_hide").toString()

    /** Mira do laser em coordenadas normalizadas 0..1 da tela. */
    fun laserMovePayload(x: Double, y: Double): String = JSONObject()
        .put("action", "laser_move")
        .put("x", x.coerceIn(0.0, 1.0))
        .put("y", y.coerceIn(0.0, 1.0))
        .toString()

    /** Arrasto do touchpad: delta em pixels da tela do projetor. */
    fun remoteMovePayload(dx: Int, dy: Int): String = JSONObject()
        .put("action", "remote_move").put("dx", dx).put("dy", dy)
        .toString()

    /** Clique exatamente na posição exibida do ponteiro. */
    fun remoteTapPayload(button: Int): String = JSONObject()
        .put("action", "remote_tap").put("button", button)
        .toString()

    fun remoteScrollPayload(ticks: Int): String = JSONObject()
        .put("action", "remote_scroll").put("ticks", ticks)
        .toString()

    fun remoteTextPayload(text: String): String = JSONObject()
        .put("action", "remote_text").put("text", text)
        .toString()

    fun openAppPayload(packageName: String): String = JSONObject()
        .put("action", "open_app").put("package", packageName)
        .toString()

    fun openPlaylistPayload(url: String): String = JSONObject()
        .put("action", "open_youtube_playlist").put("url", url.trim())
        .toString()

    // Power/Sleep (autorizado com um toque, 30/12/2026): escopo
    // power so na funcao remote. Power exige confirmacao explicita
    // na UI antes; payload ja nasce confirmado, dry nunca.
    fun powerOffPayload(): String = JSONObject()
        .put("action", "power_off").put("confirm", true)
        .toString()

    /** Sleep: blank reversivel liga/desliga pelo estado real. */
    fun screenTogglePayload(): String =
        JSONObject().put("action", "screen_toggle").toString()

    const val POWER_WARNING =
        "Desligar no Power pode pedir o botão físico para religar. " +
            "Sleep apaga a tela e volta pelo controle."

    sealed interface ActionOutcome {
        data class Executed(val detail: String) : ActionOutcome
        data class Failed(val reason: String) : ActionOutcome
    }

    /** Julga ação genérica: sucesso só com ok=true do projetor. */
    fun judgeActionReply(httpCode: Int, body: String): ActionOutcome {
        val root = runCatching { JSONObject(body) }.getOrNull()
        val error = root?.optString("error") ?: ""
        if (error.startsWith("scope_denied")) {
            return ActionOutcome.Failed(
                if (error == "scope_denied:power") {
                    "Power/Sleep não autorizados para esta credencial; " +
                        "autoriza com um toque em Configurações do controle"
                } else {
                    "o pareamento do Mobile não tem permissão para essa ação no projetor"
                }
            )
        }
        if (httpCode == 401 || httpCode == 403) {
            return ActionOutcome.Failed(
                "o projetor recusou o pareamento do Mobile; pareie de novo " +
                    "no painel Projetor da aba Início"
            )
        }
        if (root == null) {
            return ActionOutcome.Failed(
                "o projetor respondeu de um jeito que não entendi"
            )
        }
        if (root.optBoolean("ok", false)) {
            val label = root.optString("label")
            return ActionOutcome.Executed(
                if (label.isNotBlank()) label else root.optString("action")
            )
        }
        return ActionOutcome.Failed(
            when (error) {
                "overlay_permission_missing" ->
                    "o projetor não tem permissão de sobreposição para o ponteiro"
                "tap_injection_failed", "scroll_injection_failed",
                "key_injection_failed" ->
                    "o projetor recebeu, mas não conseguiu injetar (helper de entrada caído)"
                "ime_not_active_or_helper_down", "ime_not_active_or_no_editor" ->
                    "nenhum campo de texto ativo no projetor para receber o teclado"
                "package_not_launchable" ->
                    "esse app não é abrível no projetor"
                "invalid_playlist_url" ->
                    "link de playlist inválido; cole o link das músicas boas"
                "invalid_link_url" ->
                    "link do atalho inválido; confira o endereço salvo"
                "no_app_for_link" ->
                    "nenhum app do projetor abre esse link"
                "launch_failed" -> "o projetor não conseguiu abrir"
                "confirmation_required" ->
                    "o projetor exigiu confirmação explícita"
                "power_off_recently_sent" ->
                    "Power já foi apertado agora pouco; não repito para não religar"
                "rate_limited" ->
                    "o projetor pediu para esperar um pouco entre comandos"
                else ->
                    if (error.isNotBlank()) "o projetor recusou: $error"
                    else "o projetor não confirmou a ação"
            }
        )
    }

    /** Julga a resposta do remote_key sem fingir sucesso. */
    fun judgeKeyReply(httpCode: Int, body: String, expected: RemoteKey): Outcome {
        val root = runCatching { JSONObject(body) }.getOrNull()
        val error = root?.optString("error") ?: ""
        // Escopo negado vem com 403 do Launcher: motivo exato antes
        // do genérico de pareamento recusado.
        if (error.startsWith("scope_denied")) {
            return Outcome.Failed(
                "o pareamento do Mobile não tem permissão de navegação no projetor"
            )
        }
        if (httpCode == 401 || httpCode == 403) {
            return Outcome.Failed(
                "o projetor recusou o pareamento do Mobile; pareie de novo " +
                    "no painel Projetor da aba Início"
            )
        }
        if (root == null) {
            return Outcome.Failed("o projetor respondeu de um jeito que não entendi")
        }
        return when {
            error == "rate_limited" -> Outcome.Failed(
                "o projetor pediu para esperar um pouco entre comandos"
            )
            error == "unknown_key" -> Outcome.Failed(
                "o Launcher do projetor não conhece a tecla ${expected.wire}"
            )
            error == "key_injection_failed" -> Outcome.Failed(
                "o projetor recebeu a tecla, mas não conseguiu injetá-la " +
                    "(helper de entrada dele caído)"
            )
            root.optBoolean("ok", false) &&
                root.optString("key") == expected.wire -> Outcome.Executed(
                key = expected,
                injectMs = if (root.has("inject_ms")) root.optLong("inject_ms") else null
            )
            root.optBoolean("ok", false) -> Outcome.Failed(
                "o projetor confirmou outra tecla (${root.optString("key")}); " +
                    "não declaro sucesso da que foi apertada"
            )
            else -> Outcome.Failed(
                if (error.isNotBlank()) "o projetor recusou a tecla: $error"
                else "o projetor não confirmou a tecla"
            )
        }
    }
}

/** Estado de uma ferramenta no launcher de tela inicial. */
enum class JarvisToolState(val label: String) {
    PRONTA("pronta"),
    EM_FATIA("em fatia"),
    RESERVA("reserva")
}

/**
 * Ferramenta do Jarvis no launcher de tela inicial (padrão de
 * launcher multiplataforma, Comandante 30/12/2026): independente
 * da plataforma — desktop, projetor, celular, tablet — o Jarvis
 * abre numa tela inicial tipo launcher com um botão para cada
 * ferramenta; o design se adapta ao tamanho da tela, o padrão é o
 * mesmo. [targetPage] é a página interna que o botão abre; null
 * só para o Remote separado (app reserva, fora do Mobile).
 */
data class JarvisTool(
    val id: String,
    val title: String,
    val subtitle: String,
    val glyph: String,
    val state: JarvisToolState,
    val targetPage: String?,
    val featured: Boolean = false
)

/** Páginas internas do Mobile (ferramentas e configurações). */
object JarvisPages {
    const val HOME = "home"
    const val CONTROLE = "controle"
    const val CONVERSA = "conversa"
    const val DOT = "dot"
    const val GAMER = "gamer"
    const val MUNDO = "mundo"
    const val CFG_CONTROLE = "cfg-controle"
    const val CFG_CONEXAO = "cfg-conexao"
    const val CFG_VOZ = "cfg-voz"
    const val CFG_SESSAO = "cfg-sessao"
}

object JarvisToolGrid {
    fun tools(): List<JarvisTool> = listOf(
        JarvisTool(
            id = "controle-remoto",
            title = "Controle remoto",
            subtitle = "Página específica com o design do Remote: " +
                "D-pad, volume, Home/Laser/Voltar, touchpad e cliques",
            glyph = "▣",
            state = JarvisToolState.PRONTA,
            targetPage = JarvisPages.CONTROLE,
            featured = true
        ),
        JarvisTool(
            id = "conversa",
            title = "Conversa",
            subtitle = "Ferramenta exclusiva para conversar com o assistente",
            glyph = "◎",
            state = JarvisToolState.PRONTA,
            targetPage = JarvisPages.CONVERSA
        ),
        JarvisTool(
            id = "dot-voz",
            title = "DOT · voz",
            subtitle = "Hey Jarvis sem abrir tela; mesmo app, mesmo pareamento",
            glyph = "◈",
            state = JarvisToolState.PRONTA,
            targetPage = JarvisPages.DOT
        ),
        JarvisTool(
            id = "gamer",
            title = "Modo Gamer",
            subtitle = "Jogar sem travar, no mesmo aparelho",
            glyph = "✦",
            state = JarvisToolState.PRONTA,
            targetPage = JarvisPages.GAMER
        ),
        JarvisTool(
            id = "mundo",
            title = "Mundo",
            subtitle = "HUD do núcleo: briefing, clima e eventos",
            glyph = "◉",
            state = JarvisToolState.PRONTA,
            targetPage = JarvisPages.MUNDO
        ),
        JarvisTool(
            id = "touchpad-laser",
            title = "Touchpad e Laser",
            subtitle = "Na página do controle, na posição do Remote: " +
                "arrastar move, clique na posição exibida, laser escrito",
            glyph = "✥",
            state = JarvisToolState.PRONTA,
            targetPage = JarvisPages.CONTROLE
        ),
        JarvisTool(
            id = "remote-separado",
            title = "Remote separado",
            subtitle = "App atual segue como reserva até o módulo " +
                "interno estar 100% funcional e provado",
            glyph = "▤",
            state = JarvisToolState.RESERVA,
            targetPage = null
        )
    )

    fun featured(): JarvisTool = tools().first { it.featured }
}

/**
 * Barra inferior de configurações (Comandante, 30/12/2026): na
 * parte de baixo ficam os botões de configuração, cada um mudando
 * para uma tela de configuração específica da área — controle
 * remoto, conexão, voz/registro e sessão/avançado. O primeiro
 * botão volta ao launcher de ferramentas.
 */
data class JarvisSettingsEntry(
    val id: String,
    val label: String,
    val glyph: String,
    val page: String
)

object JarvisSettingsBar {
    fun entries(): List<JarvisSettingsEntry> = listOf(
        JarvisSettingsEntry("inicio", "Início", "◈", JarvisPages.HOME),
        JarvisSettingsEntry(
            "cfg-controle", "Controle", "⚙", JarvisPages.CFG_CONTROLE
        ),
        JarvisSettingsEntry(
            "cfg-conexao", "Conexão", "⚙", JarvisPages.CFG_CONEXAO
        ),
        JarvisSettingsEntry("cfg-voz", "Voz", "⚙", JarvisPages.CFG_VOZ),
        JarvisSettingsEntry(
            "cfg-sessao", "Sessão", "⚙", JarvisPages.CFG_SESSAO
        )
    )
}

/**
 * Critérios objetivos de "100% funcional" para aposentar o app
 * Remote separado (decisão de 30/12/2026: "Aposenta quando estiver
 * 100% funcional interno no Mobile"). Implementado sem prova
 * física NÃO conta como provado: só a prova do Comandante fecha
 * critério que depende de toque/olho dele.
 */
object RemoteRetirement {
    enum class CriterionState { PENDENTE, IMPLEMENTADO_SEM_PROVA, PROVADO }

    data class Criterion(
        val id: String,
        val label: String,
        val state: CriterionState
    )

    fun criteria(): List<Criterion> = listOf(
        Criterion(
            "dpad-ok-voltar-home-volume",
            "Paridade D-pad/OK/voltar/home/volume (+ play/pause) " +
                "dentro do Mobile, com velocidade igual ou maior " +
                "que a do Remote antigo (botão->ACK medido no " +
                "aparelho, canal rápido UDP migrado em 31/12/2026)",
            CriterionState.IMPLEMENTADO_SEM_PROVA
        ),
        Criterion(
            "fallback-wifi",
            "Botão discreto nunca depende de Bluetooth: Wi-Fi direto " +
                "provado com Bluetooth desligado/caído",
            CriterionState.IMPLEMENTADO_SEM_PROVA
        ),
        Criterion(
            "wake-word-mesmo-app",
            "Wake word/DOT e controle no mesmo app e mesmo " +
                "pareamento por dispositivo, sem código novo",
            CriterionState.IMPLEMENTADO_SEM_PROVA
        ),
        Criterion(
            "touchpad",
            "Touchpad com setas e clique na posição exibida do ponteiro",
            CriterionState.IMPLEMENTADO_SEM_PROVA
        ),
        Criterion(
            "laser",
            "Laser escrito (botão Laser, nunca ponto vermelho ambíguo)",
            CriterionState.IMPLEMENTADO_SEM_PROVA
        ),
        Criterion(
            "cantos",
            "Botões de canto: anterior/seguinte, Power com " +
                "confirmação e Sleep blank reversível (escopo power " +
                "autorizado com um toque em 30/12/2026)",
            CriterionState.IMPLEMENTADO_SEM_PROVA
        ),
        Criterion(
            "voz-controle",
            "Voz do controle (comandos determinísticos e histórico) " +
                "sem sair do Mobile",
            CriterionState.IMPLEMENTADO_SEM_PROVA
        ),
        Criterion(
            "atualizacao-interna",
            "Atualização interna de um toque cobrindo o módulo de " +
                "controle (build novo chega sem caçar link)",
            CriterionState.IMPLEMENTADO_SEM_PROVA
        ),
        Criterion(
            "prova-fisica",
            "Prova física do Comandante no aparelho e no projetor, " +
                "incluindo vídeo da filha sem interrupção",
            CriterionState.PENDENTE
        )
    )

    /** Só PROVADO conta para aposentar; o resto é caminho, não chegada. */
    fun provenCount(): Int =
        criteria().count { it.state == CriterionState.PROVADO }

    fun totalCount(): Int = criteria().size

    fun canRetireSeparateApp(): Boolean = provenCount() == totalCount()
}
