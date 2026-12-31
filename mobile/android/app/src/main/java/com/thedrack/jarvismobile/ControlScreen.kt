package com.thedrack.jarvismobile

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Padrão de launcher multiplataforma (Comandante, 30/12/2026):
 * em qualquer plataforma o Jarvis abre numa tela inicial tipo
 * launcher, com um botão para cada ferramenta; o design se adapta
 * ao tamanho da tela, o padrão é o mesmo. Esta Home do Mobile é a
 * primeira aplicação do padrão fora do projetor: todas as
 * ferramentas à mostra (controle remoto e conversa exclusiva entre
 * elas) e, na parte de baixo do app, os botões de configuração
 * levando a telas de configuração específicas por área.
 *
 * A página do controle remoto mantém o design anterior do app
 * Jarvis Remote que o Comandante aprovou: mesmo padrão de botões,
 * mesma posição e mesmo tamanho (medidas portadas de
 * mobile/projector/remote MainActivity.buildRemotePanel/buildUi).
 * Ferramenta ainda em fatia (touchpad, laser, cantos, teclado,
 * atalhos) aparece na posição dela e declara o estado ao toque —
 * nada finge funcionar. O Remote separado segue como reserva até
 * o módulo interno estar 100% funcional e provado
 * (docs/REMOTE_NO_MOBILE.md).
 */
@Composable
fun HomeLauncherGrid(
    onOpenPage: (String) -> Unit,
    onOpenSeparateRemote: () -> Unit
) {
    val tools = remember { JarvisToolGrid.tools() }
    var notice by remember { mutableStateOf<String?>(null) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        HudLabel("Ferramentas do Jarvis", tag = "LAUNCHER")
        Spacer(Modifier.weight(1f))
        HudPill("${tools.size} ferramentas", JarvisColors.Muted)
    }
    Text(
        "Um botão para cada ferramenta. Configurações ficam na barra de baixo.",
        style = MaterialTheme.typography.bodySmall,
        color = JarvisColors.Muted
    )
    tools.chunked(2).forEach { rowTools ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            rowTools.forEach { tool ->
                ToolTile(tool = tool, modifier = Modifier.weight(1f)) {
                    when {
                        tool.id == "remote-separado" -> onOpenSeparateRemote()
                        tool.targetPage != null -> onOpenPage(tool.targetPage)
                        else -> notice = tool.subtitle
                    }
                }
            }
            if (rowTools.size == 1) Spacer(Modifier.weight(1f))
        }
    }
    notice?.let {
        Text(
            it,
            style = MaterialTheme.typography.bodySmall,
            color = JarvisColors.Amber,
            modifier = Modifier
                .fillMaxWidth()
                .background(JarvisColors.Amber.copy(alpha = 0.08f), RoundedCornerShape(2.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp)
        )
    }
}

@Composable
private fun ToolTile(
    tool: JarvisTool,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val stateColor = when (tool.state) {
        JarvisToolState.PRONTA -> JarvisColors.Mint
        JarvisToolState.EM_FATIA -> JarvisColors.Amber
        JarvisToolState.RESERVA -> JarvisColors.Muted
    }
    val borderColor = if (tool.featured) {
        JarvisColors.Mint.copy(alpha = 0.65f)
    } else {
        JarvisColors.Line
    }
    Card(
        modifier = modifier.height(116.dp).clickable(onClick = onClick),
        shape = RoundedCornerShape(2.dp),
        colors = CardDefaults.cardColors(containerColor = Color.Transparent),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            JarvisColors.Panel.copy(alpha = 0.9f),
                            JarvisColors.Bg.copy(alpha = 0.9f)
                        )
                    )
                )
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .background(JarvisColors.Mint.copy(alpha = 0.1f), RoundedCornerShape(2.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(tool.glyph, color = JarvisColors.Mint, fontSize = 15.sp)
                }
                Spacer(Modifier.weight(1f))
                Text(
                    tool.state.label.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = stateColor
                )
            }
            Text(
                tool.title,
                style = MaterialTheme.typography.titleSmall,
                color = JarvisColors.Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 8.dp)
            )
            Text(
                tool.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.Muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

// ---------------------------------------------------------------------
// Página do controle remoto: layout exato do Jarvis Remote atual.
// Medidas portadas (dp): raiz padding 14/12/14/14 sobre gradiente
// rgb(10,20,42)->rgb(5,9,20); cabeçalho 3 células altura 56 com
// pesos 1.15/1.55/0.55 e margens 4; D-pad peso 3 + volume peso 1;
// botão minHeight 52, margens 4, raio 16, fundo rgb(18,38,68),
// pressionado rgb(0,110,160), borda rgb(38,68,110), texto branco
// bold 16 (OK 24); Home/Laser/Voltar pesos iguais, Laser min 50;
// barra Teclado/Voz/Atalhos pesos iguais; touchpad quadrado com
// setas 46dp margens 6 nos 8 pontos, barra de scroll 52dp;
// cliques minHeight 54. Cantos do D-pad (Power/Sleep/Anterior/
// Seguinte) ocupam os espaços vagos, como no Remote instalado.
// ---------------------------------------------------------------------

private val RemoteFill = Color(18, 38, 68)
private val RemotePressed = Color(0, 110, 160)
private val RemoteBorder = Color(38, 68, 110)
private val RemoteCyan = Color(0, 200, 255)
private val RemotePadFill = Color(10, 24, 44)
private val RemotePadBorder = Color(0, 140, 190)
private val RemotePadText = Color(140, 220, 180)

@Composable
fun RemotePage(
    projectorStatus: String,
    onOpenConfig: () -> Unit,
    onOpenVoice: () -> Unit
) {
    val context = LocalContext.current
    val client = remember { DotProjectorClient(context) }
    // Status reflete a credencial que o controle realmente usa
    // (remote ou DOT); só DOT declarava "sem pareamento" com o
    // controle pareado e funcionando (30/12/2026).
    val paired = remember { client.isAnyPaired() }
    var chip by remember {
        mutableStateOf<String?>(
            if (paired) null else RemoteControlContract.NOT_PAIRED_REASON
        )
    }
    var busyKey by remember { mutableStateOf<RemoteKey?>(null) }
    // Lanes separadas botao x movimento (migracao 31/12/2026,
    // igual ao Remote): flood de touchpad/laser nunca atrasa tecla.
    val executor = remember { Executors.newSingleThreadExecutor() }
    val moveExecutor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) {
        onDispose { executor.shutdownNow(); moveExecutor.shutdownNow() }
    }
    // Tutorial do controle (porte do Tutorial.java): mostra uma
    // vez, fica em Configuracoes do controle > Tutorial (ajuda).
    val prefs = remember {
        context.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
    }
    val tutorial = remember {
        MobileTutorial.State(
            index = prefs.getInt("tutorial_index", 0),
            seen = prefs.getBoolean("tutorial_seen", false),
            done = prefs.getBoolean("tutorial_done", false)
        )
    }
    var tutorialVisible by remember { mutableStateOf(false) }
    var tutorialTick by remember { mutableStateOf(0) }
    fun persistTutorial() {
        prefs.edit()
            .putInt("tutorial_index", tutorial.index)
            .putBoolean("tutorial_seen", tutorial.seen)
            .putBoolean("tutorial_done", tutorial.done)
            .apply()
        tutorialTick++
    }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        val requested = prefs.getBoolean("tutorial_open_requested", false)
        if (requested) {
            prefs.edit().putBoolean("tutorial_open_requested", false).apply()
            if (tutorial.done) tutorial.restart()
            tutorialVisible = true
            persistTutorial()
        } else if (tutorial.shouldAutoShow()) {
            tutorialVisible = true
            tutorial.skipTutorial() // marca visto: mostra uma vez so
            persistTutorial()
        }
    }
    fun tutorialAction(action: MobileTutorial.Action) {
        if (!tutorialVisible) return
        if (tutorial.onAction(action)) {
            chip = "Isso! Passo concluído ✓"
            if (tutorial.done) tutorialVisible = false
            persistTutorial()
        }
    }
    // Atalhos customizados de link (porte do AppShortcuts.java).
    var customShortcuts by remember {
        mutableStateOf(
            CustomShortcuts.decode(prefs.getString("custom_shortcuts", ""))
        )
    }
    var shortcutName by remember { mutableStateOf("") }
    var shortcutUrl by remember { mutableStateOf("") }
    fun persistShortcuts() {
        prefs.edit()
            .putString("custom_shortcuts", CustomShortcuts.encode(customShortcuts))
            .apply()
    }
    // Diagnostico automatico em falha de canal (com freio).
    var lastAutoDiagMs by remember { mutableStateOf(0L) }
    fun maybeAutoDiagnostic() {
        val now = System.currentTimeMillis()
        if (now - lastAutoDiagMs < 5 * 60_000L) return
        if (!client.isRemotePaired()) return
        lastAutoDiagMs = now
        Thread {
            val message = client.sendDiagnostic(
                auto = true, status = "falha de canal no controle"
            )
            Handler(Looper.getMainLooper()).post {
                chip = (chip ?: "") + " " + message
            }
        }.start()
    }

    fun press(key: RemoteKey) {
        // Caminho rapido primeiro (31/12/2026): datagrama UDP igual
        // ao do Remote antigo, sem handshake e sem esperar a
        // pos-condicao; ACK mede o recebimento autenticado em ms.
        // Sem credencial do controle, HTTP com pos-condicao na lane
        // de botoes. Botao nunca depende de Bluetooth.
        when (key) {
            RemoteKey.VOL_UP, RemoteKey.VOL_DOWN ->
                tutorialAction(MobileTutorial.Action.VOLUME)
            RemoteKey.HOME -> tutorialAction(MobileTutorial.Action.HOME)
            else -> Unit
        }
        busyKey = key
        chip = "Enviando ${key.label} pelo Wi-Fi…"
        val fast = client.sendFast(
            RemoteControlContract.remoteKeyPayload(key),
            onAck = { ms, ok, error ->
                Handler(Looper.getMainLooper()).post {
                    busyKey = null
                    recordControlTrace(
                        context, "remote_key." + key.wire, "udp",
                        if (ok) "executado_udp" else "falhou", ms
                    )
                    chip = if (ok) {
                        "${key.label} executado no projetor " +
                            "($ms ms, ACK pós-execução)."
                    } else {
                        "${key.label} não executou: $error"
                    }
                    if (!ok) maybeAutoDiagnostic()
                }
            },
            onNoAck = { reason ->
                Handler(Looper.getMainLooper()).post {
                    busyKey = null
                    recordControlTrace(context, "remote_key." + key.wire, "udp", "sem_ack", FastChannel.ACK_TIMEOUT_MS)
                    chip = "${key.label} não confirmado: $reason"
                    maybeAutoDiagnostic()
                }
            }
        )
        if (fast) return
        executor.execute {
            val started = System.currentTimeMillis()
            val outcome = client.sendRemoteKey(key)
            val elapsed = System.currentTimeMillis() - started
            Handler(Looper.getMainLooper()).post {
                busyKey = null
                recordControlTrace(
                    context, "remote_key." + key.wire, "http",
                    if (outcome is RemoteControlContract.Outcome.Executed) {
                        "executado_http"
                    } else {
                        "falhou"
                    },
                    elapsed
                )
                chip = when (outcome) {
                    is RemoteControlContract.Outcome.Executed ->
                        "${key.label} confirmado pelo projetor " +
                            "(${elapsed} ms ida e volta HTTP" +
                            (outcome.injectMs?.let { ", injeção $it ms" } ?: "") +
                            ")."
                    is RemoteControlContract.Outcome.Failed ->
                        "${key.label} não executou: ${outcome.reason}"
                }
                if (outcome is RemoteControlContract.Outcome.Failed) {
                    maybeAutoDiagnostic()
                }
            }
        }
    }

    var laserOn by remember { mutableStateOf(false) }
    var panel by remember { mutableStateOf("") }
    var keyboardText by remember { mutableStateOf("") }
    var playlistText by remember { mutableStateOf(client.playlistUrl()) }
    var shortcutApps by remember {
        mutableStateOf<List<Pair<String, String>>>(emptyList())
    }
    var listening by remember { mutableStateOf(false) }
    // Confirmacao explicita Power/voz sensivel: (rotulo, payload
    // LAN ou "voice:<texto>"). Nada executa antes do toque.
    var confirmAction by remember {
        mutableStateOf<Pair<String, String>?>(null)
    }
    val moveAcc = remember { floatArrayOf(0f, 0f) }
    var lastMoveMs by remember { mutableStateOf(0L) }

    /**
     * Ação LAN genérica: canal rápido UDP quando a ação é da
     * allowlist dele (remote_/laser_), senão HTTP com
     * pós-condição julgada. Chip declara o caminho e o ms.
     */
    fun act(label: String, payload: String, timeoutMs: Int = 3_000) {
        chip = "Enviando $label pelo Wi-Fi…"
        val actionName = runCatching { JSONObject(payload) }
            .getOrNull()?.optString("action").orEmpty()
        val fast = client.sendFast(
            payload,
            onAck = { ms, ok, error ->
                Handler(Looper.getMainLooper()).post {
                    recordControlTrace(
                        context, actionName, "udp",
                        if (ok) "executado_udp" else "falhou", ms
                    )
                    chip = if (ok) {
                        "$label executado no projetor " +
                            "($ms ms, ACK pós-execução)."
                    } else {
                        "$label não executou: $error"
                    }
                    if (!ok) maybeAutoDiagnostic()
                }
            },
            onNoAck = { reason ->
                Handler(Looper.getMainLooper()).post {
                    recordControlTrace(context, actionName, "udp", "sem_ack", FastChannel.ACK_TIMEOUT_MS)
                    chip = "$label não confirmado: $reason"
                    maybeAutoDiagnostic()
                }
            }
        )
        if (fast) return
        executor.execute {
            val started = System.currentTimeMillis()
            val outcome = client.sendAction(payload, timeoutMs)
            val elapsed = System.currentTimeMillis() - started
            Handler(Looper.getMainLooper()).post {
                recordControlTrace(
                    context, actionName, "http",
                    if (outcome is RemoteControlContract.ActionOutcome.Executed) {
                        "executado_http"
                    } else {
                        "falhou"
                    },
                    elapsed
                )
                chip = when (outcome) {
                    is RemoteControlContract.ActionOutcome.Executed ->
                        "$label confirmado pelo projetor."
                    is RemoteControlContract.ActionOutcome.Failed ->
                        "$label não executou: ${outcome.reason}"
                }
                if (outcome is RemoteControlContract.ActionOutcome.Failed) {
                    maybeAutoDiagnostic()
                }
            }
        }
    }

    /** Movimento contínuo: UDP latest-wins ou HTTP na lane de movimento. */
    fun move(payload: String): Boolean {
        if (client.sendFastMove(payload)) return true
        moveExecutor.execute {
            client.sendAction(payload, readTimeoutMs = 1_500)
        }
        return false
    }
    // Movimento continuo agrega no trace (contagem+duracao no fim
    // do arrasto), sem inundar a supervisao a cada datagrama.
    var dragMoves by remember { mutableStateOf(0) }
    var dragStartedMs by remember { mutableStateOf(0L) }
    var dragFast by remember { mutableStateOf(false) }
    var laserMoves by remember { mutableStateOf(0) }

    /** Power/Sleep pela credencial remote; chip declara motivo. */
    fun actPower(label: String, payload: String) {
        chip = "Enviando $label pelo Wi-Fi…"
        val actionName = runCatching { JSONObject(payload) }
            .getOrNull()?.optString("action").orEmpty()
        executor.execute {
            val started = System.currentTimeMillis()
            val outcome = client.sendPowerAction(payload)
            val elapsed = System.currentTimeMillis() - started
            Handler(Looper.getMainLooper()).post {
                recordControlTrace(
                    context, actionName, "http",
                    if (outcome is RemoteControlContract.ActionOutcome.Executed) {
                        "executado_http"
                    } else {
                        "falhou"
                    },
                    elapsed,
                    sensitiveConfirmed = actionName == "power_off"
                )
                chip = when (outcome) {
                    is RemoteControlContract.ActionOutcome.Executed ->
                        "$label confirmado pelo projetor."
                    is RemoteControlContract.ActionOutcome.Failed ->
                        "$label não executou: ${outcome.reason}"
                }
            }
        }
    }

    fun toggleLaser() {
        if (!laserOn) tutorialAction(MobileTutorial.Action.LASER)
        if (laserOn) {
            laserOn = false
            if (laserMoves > 0) {
                recordControlTrace(
                    context, "laser_move.x" + laserMoves, "udp",
                    "enviado", 0
                )
                laserMoves = 0
            }
            act("Laser desligado", RemoteControlContract.laserHidePayload())
        } else {
            laserOn = true
            chip = "Laser ligado: pose atual é o centro; " +
                "mova o celular para mirar, toque em Laser para congelar."
            executor.execute {
                client.sendAction(RemoteControlContract.laserShowPayload())
            }
        }
    }

    // Mira do laser por giroscópio (mesma LaserMath do Remote):
    // pose ao ligar vira o centro; alvo normalizado vai por
    // laser_move com teto de ritmo, sem manter conexão.
    DisposableEffect(laserOn) {
        if (!laserOn) return@DisposableEffect onDispose { }
        val sensorManager = context.getSystemService(
            Context.SENSOR_SERVICE
        ) as? SensorManager
        val sensor = sensorManager?.getDefaultSensor(
            Sensor.TYPE_ROTATION_VECTOR
        ) ?: sensorManager?.getDefaultSensor(
            Sensor.TYPE_GAME_ROTATION_VECTOR
        )
        if (sensorManager == null || sensor == null) {
            chip = "Laser sem sensor de rotação neste aparelho; " +
                "arraste no touchpad para mover o ponteiro."
            return@DisposableEffect onDispose { }
        }
        var calibration: LaserMath.Calibration? = null
        var lastSentMs = 0L
        val listener = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            override fun onSensorChanged(event: SensorEvent) {
                val v = event.values
                if (v.size < 3) return
                val w = if (v.size >= 4) v[3].toDouble() else {
                    val rest = 1.0 - v[0] * v[0] - v[1] * v[1] - v[2] * v[2]
                    if (rest > 0) kotlin.math.sqrt(rest) else 0.0
                }
                val quat = LaserMath.Quat(
                    v[0].toDouble(), v[1].toDouble(), v[2].toDouble(), w
                )
                val base = calibration
                if (base == null) {
                    calibration = LaserMath.Calibration.fromSamples(
                        listOf(quat)
                    )
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastSentMs < 90) return
                lastSentMs = now
                val yp = LaserMath.yawPitch(base, quat)
                val target = LaserMath.laserTarget(yp[0], yp[1], 24.0, 1, 1)
                laserMoves++
                move(
                    RemoteControlContract.laserMovePayload(
                        target[0], target[1]
                    )
                )
            }
        }
        sensorManager.registerListener(
            listener, sensor, SensorManager.SENSOR_DELAY_GAME
        )
        onDispose { sensorManager.unregisterListener(listener) }
    }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            chip = "Permissão de microfone necessária para a voz do controle."
        }
    }

    /** Voz do controle: comando pré-pronto executa no projetor. */
    fun voiceControl() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        listening = true
        chip = "Ouvindo… fala o comando (ex.: coloca desenho, pausa, próximo)."
        VoiceInput(context).listen(
            onPartialText = { chip = "Ouvindo: $it" },
            onFinalText = finalText@{ heard ->
                listening = false
                val intent = DotParser.parse(heard)
                if (intent is DotIntent.Sensitive &&
                    intent.scope == "power"
                ) {
                    confirmAction = heard to "voice:${intent.text}"
                    chip = RemoteControlContract.POWER_WARNING
                    return@finalText
                }
                val text = when (intent) {
                    is DotIntent.Projector -> intent.text
                    is DotIntent.Media -> intent.text
                    else -> null
                }
                if (text == null) {
                    chip = "\"$heard\" não é comando pré-pronto do controle; " +
                        "usa a Conversa ou o Hey Jarvis para o resto."
                } else {
                    chip = "Comando: \"$text\" — enviando ao projetor…"
                    executor.execute {
                        val outcome = if (DotParser.isWakePhrase(text)) {
                            client.powerVoiceCommand(text)
                        } else {
                            client.voiceCommand(text)
                        }
                        Handler(Looper.getMainLooper()).post {
                            recordControlTrace(
                                context, "voice_command", "http",
                                when (outcome) {
                                    is DotProjectorContract.Outcome.Executed ->
                                        "executado_http"
                                    DotProjectorContract.Outcome.NotRecognized ->
                                        "nao_reconhecido"
                                    is DotProjectorContract.Outcome.Failed ->
                                        "falhou"
                                },
                                0
                            )
                            chip = when (outcome) {
                                is DotProjectorContract.Outcome.Executed ->
                                    outcome.replyText.ifBlank {
                                        "Feito no projetor."
                                    }
                                DotProjectorContract.Outcome.NotRecognized ->
                                    "O projetor não reconheceu \"$text\"; " +
                                        "nada foi executado."
                                is DotProjectorContract.Outcome.Failed ->
                                    "Não executou: ${outcome.reason}"
                            }
                        }
                    }
                }
            },
            onFailure = { reason ->
                listening = false
                chip = reason
            }
        )
    }

    fun openShortcuts() {
        tutorialAction(MobileTutorial.Action.SHORTCUTS)
        panel = if (panel == "atalhos") "" else "atalhos"
        if (panel == "atalhos" && shortcutApps.isEmpty()) {
            chip = "Buscando os apps do projetor…"
            executor.execute {
                val apps = client.fetchApps()
                Handler(Looper.getMainLooper()).post {
                    shortcutApps = apps
                    chip = if (apps.isEmpty()) {
                        "Não consegui listar os apps do projetor; " +
                            "confere o pareamento."
                    } else {
                        "${apps.size} apps do projetor nos atalhos."
                    }
                }
            }
        }
    }

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(Color(10, 20, 42), Color(5, 9, 20))
                )
            )
            .padding(start = 14.dp, top = 12.dp, end = 14.dp, bottom = 14.dp)
    ) {
        // Lado do touchpad: mesma fórmula do Remote (quadrado que
        // cabe sem rolar), com o orçamento de altura desta página.
        val sideByWidth = (maxWidth.value - 28 - 52 - 14).toInt()
        val chromeDp = 64 + 180 + 60 + 60 + 62 + 12
        val sideByHeight = (maxHeight.value - chromeDp).toInt()
        val sideDp = maxOf(226, minOf(340, minOf(sideByWidth, sideByHeight)))

        val tutorialTarget = if (tutorialVisible) {
            @Suppress("UNUSED_EXPRESSION") tutorialTick
            tutorial.step().target
        } else {
            MobileTutorial.Target.NONE
        }
        Column(
            modifier = Modifier.fillMaxSize()
                .verticalScroll(rememberScrollState())
        ) {
            // Cartao do tutorial: passo, pratica no botao destacado
            // (borda ciano grossa), voltar/pular/sair sempre livres.
            if (tutorialVisible) {
                @Suppress("UNUSED_EXPRESSION") tutorialTick
                val step = tutorial.step()
                Column(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                        .background(Color(8, 24, 48), RoundedCornerShape(16.dp))
                        .border(1.dp, RemoteCyan, RoundedCornerShape(16.dp))
                        .padding(12.dp)
                ) {
                    Text(
                        step.title,
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        step.body,
                        color = Color(191, 233, 255),
                        fontSize = 14.sp,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    Text(
                        "Passo ${tutorial.index + 1} de " +
                            "${MobileTutorial.stepCount()} · " +
                            "${tutorial.progressPercent()}%" +
                            if (step.isPractice) {
                                " · tente no botão destacado"
                            } else {
                                ""
                            },
                        color = RemotePadText,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Box(Modifier.weight(1f)) {
                            RemoteButton(label = "Voltar", onClick = {
                                tutorial.prev(); persistTutorial()
                            })
                        }
                        Box(Modifier.weight(1f)) {
                            RemoteButton(
                                label = if (tutorial.isLast()) {
                                    "Concluir"
                                } else {
                                    "Próximo"
                                },
                                onClick = {
                                    tutorial.next()
                                    if (tutorial.done) {
                                        tutorialVisible = false
                                        chip = "Tutorial concluído ✓ " +
                                            "Ele fica em Configurações " +
                                            "do controle › Tutorial."
                                    }
                                    persistTutorial()
                                }
                            )
                        }
                        Box(Modifier.weight(1f)) {
                            RemoteButton(label = "Sair", onClick = {
                                tutorial.skipTutorial()
                                tutorialVisible = false
                                persistTutorial()
                            })
                        }
                    }
                }
            }
            // Cabeçalho: conectar | status | configurações (⋮).
            Row(modifier = Modifier.fillMaxWidth()) {
                Box(Modifier.weight(1.15f)) {
                    RemoteButton(
                        label = "🔵 Wi-Fi",
                        textSize = 15,
                        heightDp = 56,
                        highlight = tutorialTarget ==
                            MobileTutorial.Target.PRIMARY,
                        onClick = onOpenConfig
                    )
                }
                Box(
                    Modifier.weight(1.55f).padding(4.dp).height(56.dp)
                        .background(Color(10, 28, 48), RoundedCornerShape(20.dp))
                        .border(1.dp, RemoteBorder, RoundedCornerShape(20.dp))
                        .padding(horizontal = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (paired) "● pareado · Wi-Fi direto"
                        else "● sem pareamento",
                        color = RemotePadText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
                Box(Modifier.weight(0.55f)) {
                    RemoteButton(
                        label = "⋮",
                        textSize = 24,
                        heightDp = 56,
                        highlight = tutorialTarget ==
                            MobileTutorial.Target.SETTINGS,
                        onClick = onOpenConfig
                    )
                }
            }

            // D-pad quadrado (peso 3) + volume/play à direita (peso 1).
            Row(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(3f)) {
                    Row(Modifier.fillMaxWidth()) {
                        Box(Modifier.weight(1f)) {
                            CornerButton("Power") {
                                confirmAction = "Power" to
                                    RemoteControlContract.powerOffPayload()
                                chip = RemoteControlContract.POWER_WARNING
                            }
                        }
                        Box(Modifier.weight(1f)) {
                            KeyButton(RemoteKey.UP, busyKey, ::press)
                        }
                        Box(Modifier.weight(1f)) {
                            CornerButton("Sleep") {
                                actPower(
                                    "Sleep",
                                    RemoteControlContract.screenTogglePayload()
                                )
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth()) {
                        Box(Modifier.weight(1f)) {
                            KeyButton(RemoteKey.LEFT, busyKey, ::press)
                        }
                        Box(Modifier.weight(1f)) {
                            KeyButton(RemoteKey.OK, busyKey, ::press, textSize = 24,
                                highlight = tutorialTarget ==
                                    MobileTutorial.Target.OK)
                        }
                        Box(Modifier.weight(1f)) {
                            KeyButton(RemoteKey.RIGHT, busyKey, ::press)
                        }
                    }
                    Row(Modifier.fillMaxWidth()) {
                        Box(Modifier.weight(1f)) {
                            CornerButton("◂◂") { press(RemoteKey.PREV) }
                        }
                        Box(Modifier.weight(1f)) {
                            KeyButton(RemoteKey.DOWN, busyKey, ::press)
                        }
                        Box(Modifier.weight(1f)) {
                            CornerButton("▸▸") { press(RemoteKey.NEXT) }
                        }
                    }
                }
                Column(Modifier.weight(1f)) {
                    KeyButton(
                        RemoteKey.VOL_UP, busyKey, ::press,
                        highlight = tutorialTarget ==
                            MobileTutorial.Target.VOLUME
                    )
                    KeyButton(
                        RemoteKey.VOL_DOWN, busyKey, ::press,
                        highlight = tutorialTarget ==
                            MobileTutorial.Target.VOLUME
                    )
                    KeyButton(RemoteKey.PLAY_PAUSE, busyKey, ::press)
                }
            }

            // Home, Laser escrito e Voltar, pesos iguais.
            Row(modifier = Modifier.fillMaxWidth()) {
                Box(Modifier.weight(1f)) {
                    KeyButton(
                        RemoteKey.HOME, busyKey, ::press,
                        highlight = tutorialTarget ==
                            MobileTutorial.Target.HOME
                    )
                }
                Box(Modifier.weight(1f)) {
                    RemoteButton(
                        label = if (laserOn) "Laser ligado" else "Laser",
                        heightDp = 52,
                        highlight = tutorialTarget ==
                            MobileTutorial.Target.LASER,
                        onClick = { toggleLaser() }
                    )
                }
                Box(Modifier.weight(1f)) {
                    KeyButton(RemoteKey.BACK, busyKey, ::press)
                }
            }

            // Teclado, Voz e Atalhos dividem a mesma barra.
            Row(modifier = Modifier.fillMaxWidth()) {
                Box(Modifier.weight(1f)) {
                    RemoteButton(
                        label = "⌨ Teclado",
                        onClick = { panel = if (panel == "teclado") "" else "teclado" }
                    )
                }
                Box(Modifier.weight(1f)) {
                    RemoteButton(label = if (listening) "🎤 Ouvindo" else "🎤 Voz", onClick = { voiceControl() })
                }
                Box(Modifier.weight(1f)) {
                    RemoteButton(
                        label = "⚡ Atalhos",
                        highlight = tutorialTarget ==
                            MobileTutorial.Target.SHORTCUTS,
                        onClick = { openShortcuts() }
                    )
                }
            }

            // Touchpad quadrado + barra de scroll vertical à direita.
            Row(modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
                Box(
                    Modifier.size(sideDp.dp)
                        .background(RemotePadFill, RoundedCornerShape(22.dp))
                        .border(1.dp, RemotePadBorder, RoundedCornerShape(22.dp))
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDragEnd = {
                                    if (dragMoves > 0) {
                                        recordControlTrace(
                                            context,
                                            "remote_move.x" + dragMoves,
                                            if (dragFast) "udp" else "http",
                                            "enviado",
                                            System.currentTimeMillis() -
                                                dragStartedMs
                                        )
                                        dragMoves = 0
                                    }
                                },
                                onDrag = { change, drag ->
                                    change.consume()
                                    moveAcc[0] += drag.x
                                    moveAcc[1] += drag.y
                                    val now = System.currentTimeMillis()
                                    if (now - lastMoveMs >= 70) {
                                        lastMoveMs = now
                                        val dx = (moveAcc[0] * 1.6f).toInt()
                                        val dy = (moveAcc[1] * 1.6f).toInt()
                                        moveAcc[0] = 0f; moveAcc[1] = 0f
                                        if (dx != 0 || dy != 0) {
                                            if (dragMoves == 0) {
                                                dragStartedMs =
                                                    System.currentTimeMillis()
                                            }
                                            dragFast = move(
                                                RemoteControlContract
                                                    .remoteMovePayload(dx, dy)
                                            )
                                            dragMoves++
                                        }
                                    }
                                }
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "🖱️ TOUCHPAD\narraste no centro\nsegure as setas",
                        color = RemotePadText,
                        fontSize = 16.sp,
                        textAlign = TextAlign.Center
                    )
                    val arrows = listOf(
                        Triple("↖", Alignment.TopStart, -36 to -36),
                        Triple("↑", Alignment.TopCenter, 0 to -36),
                        Triple("↗", Alignment.TopEnd, 36 to -36),
                        Triple("←", Alignment.CenterStart, -36 to 0),
                        Triple("→", Alignment.CenterEnd, 36 to 0),
                        Triple("↙", Alignment.BottomStart, -36 to 36),
                        Triple("↓", Alignment.BottomCenter, 0 to 36),
                        Triple("↘", Alignment.BottomEnd, 36 to 36)
                    )
                    arrows.forEach { (glyph, alignment, delta) ->
                        Box(
                            Modifier.align(alignment).padding(6.dp).size(46.dp)
                                .background(
                                    Color(16, 44, 80).copy(alpha = 0.67f),
                                    RoundedCornerShape(14.dp)
                                )
                                .border(
                                    1.dp, Color(0, 160, 210),
                                    RoundedCornerShape(14.dp)
                                )
                                .pointerInput(Unit) {
                                    detectTapGestures(
                                        onPress = {
                                            move(
                                                RemoteControlContract
                                                    .remoteMovePayload(
                                                        delta.first, delta.second
                                                    )
                                            )
                                        }
                                    )
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(glyph, color = Color(180, 240, 255), fontSize = 18.sp)
                        }
                    }
                    // Chip de estado sobre o touchpad, como o chip de
                    // voz do Remote: nada no layout se desloca.
                    chip?.let { message ->
                        Box(
                            Modifier.align(Alignment.TopCenter)
                                .padding(8.dp)
                                .background(
                                    Color(8, 24, 48).copy(alpha = 0.88f),
                                    RoundedCornerShape(16.dp)
                                )
                                .border(
                                    1.dp, Color(0, 160, 210),
                                    RoundedCornerShape(16.dp)
                                )
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Text(
                                message,
                                color = Color(191, 233, 255),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
                Column(
                    Modifier.width(52.dp).height(sideDp.dp)
                        .padding(start = 6.dp)
                ) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        RemoteButton(
                            label = "▲",
                            textSize = 22,
                            fillHeight = true,
                            onClick = {
                                act("Scroll para cima",
                                    RemoteControlContract.remoteScrollPayload(3))
                            }
                        )
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        RemoteButton(
                            label = "▼",
                            textSize = 22,
                            fillHeight = true,
                            onClick = {
                                act("Scroll para baixo",
                                    RemoteControlContract.remoteScrollPayload(-3))
                            }
                        )
                    }
                }
            }

            // Cliques esquerdo e direito abaixo do touchpad.
            Row(modifier = Modifier.fillMaxWidth()) {
                Box(Modifier.weight(1f)) {
                    RemoteButton(
                        label = "🖱 Esquerdo",
                        heightDp = 54,
                        onClick = {
                            act("Clique esquerdo",
                                RemoteControlContract.remoteTapPayload(1))
                        }
                    )
                }
                Box(Modifier.weight(1f)) {
                    RemoteButton(
                        label = "🖱 Direito",
                        heightDp = 54,
                        onClick = {
                            act("Clique direito",
                                RemoteControlContract.remoteTapPayload(2))
                        }
                    )
                }
            }

            // Confirmacao Power/voz sensivel, no desenho do Remote.
            confirmAction?.let { (label, payload) ->
                Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    Text(
                        "Confirmar: $label. " +
                            RemoteControlContract.POWER_WARNING,
                        color = Color(255, 210, 140),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Box(Modifier.weight(1f)) {
                            RemoteButton(label = "Confirmar", onClick = {
                                confirmAction = null
                                if (payload.startsWith("voice:")) {
                                    val text = payload.removePrefix("voice:")
                                    chip = "Comando confirmado: \"$text\"…"
                                    executor.execute {
                                        val outcome =
                                            client.powerVoiceCommand(text)
                                        Handler(Looper.getMainLooper()).post {
                                            chip = when (outcome) {
                                                is DotProjectorContract.Outcome.Executed ->
                                                    outcome.replyText.ifBlank {
                                                        "Feito no projetor."
                                                    }
                                                DotProjectorContract.Outcome.NotRecognized ->
                                                    "O projetor não reconheceu; nada executado."
                                                is DotProjectorContract.Outcome.Failed ->
                                                    "Não executou: ${outcome.reason}"
                                            }
                                        }
                                    }
                                } else {
                                    actPower(label, payload)
                                }
                            })
                        }
                        Box(Modifier.weight(1f)) {
                            RemoteButton(label = "Cancelar", onClick = {
                                confirmAction = null
                                chip = "Cancelado; nada foi enviado."
                            })
                        }
                    }
                }
            }

            // Painel do teclado do controle: texto e teclas pelo
            // canal existente (remote_text/remote_key, navigate).
            if (panel == "teclado") {
                Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    OutlinedTextField(
                        value = keyboardText,
                        onValueChange = { keyboardText = it },
                        label = { Text("Texto para o projetor") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Box(Modifier.weight(1f)) {
                            RemoteButton(label = "Enviar texto", onClick = {
                                if (keyboardText.isBlank()) {
                                    chip = "Digita o texto primeiro."
                                } else {
                                    act(
                                        "Texto",
                                        RemoteControlContract
                                            .remoteTextPayload(keyboardText),
                                        timeoutMs = 5_000
                                    )
                                }
                            })
                        }
                        Box(Modifier.weight(1f)) {
                            RemoteButton(label = "⌫ Apagar", onClick = {
                                press(RemoteKey.BACKSPACE)
                            })
                        }
                        Box(Modifier.weight(1f)) {
                            RemoteButton(label = "⏎ Enter", onClick = {
                                press(RemoteKey.OK)
                            })
                        }
                    }
                }
            }

            // Painel de atalhos: apps reais do projetor (GET /apps)
            // abrindo por open_app, e músicas boas pela playlist
            // guardada neste aparelho, como no Remote.
            if (panel == "atalhos") {
                Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    OutlinedTextField(
                        value = playlistText,
                        onValueChange = { playlistText = it },
                        label = { Text("Link da playlist Músicas boas") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Box(Modifier.weight(1f)) {
                            RemoteButton(label = "🎵 Músicas boas", onClick = {
                                client.savePlaylistUrl(playlistText)
                                if (playlistText.isBlank()) {
                                    chip = "Cola o link da playlist primeiro."
                                } else {
                                    act(
                                        "Músicas boas",
                                        RemoteControlContract
                                            .openPlaylistPayload(playlistText),
                                        timeoutMs = 8_000
                                    )
                                }
                            })
                        }
                        Box(Modifier.weight(1f)) {
                            RemoteButton(label = "Salvar link", onClick = {
                                client.savePlaylistUrl(playlistText)
                                chip = "Link das músicas boas salvo neste aparelho."
                            })
                        }
                    }
                    // Atalhos customizados (migracao do
                    // AppShortcuts.java): nome + link editaveis,
                    // abrindo no projetor por open_link.
                    Text(
                        "Meus atalhos de link",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 10.dp)
                    )
                    customShortcuts.chunked(2).forEach { rowShortcuts ->
                        Row(modifier = Modifier.fillMaxWidth()) {
                            rowShortcuts.forEach { entry ->
                                Box(Modifier.weight(1f)) {
                                    RemoteButton(
                                        label = "🔗 " + entry.name,
                                        textSize = 14,
                                        onClick = {
                                            act(
                                                entry.name,
                                                CustomShortcuts
                                                    .openLinkPayload(entry),
                                                timeoutMs = 8_000
                                            )
                                        }
                                    )
                                }
                                Box(Modifier.width(52.dp)) {
                                    RemoteButton(
                                        label = "✕",
                                        textSize = 14,
                                        onClick = {
                                            customShortcuts =
                                                CustomShortcuts.remove(
                                                    customShortcuts, entry.url
                                                )
                                            persistShortcuts()
                                            chip = "Atalho ${entry.name} removido."
                                        }
                                    )
                                }
                            }
                            if (rowShortcuts.size == 1) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                    OutlinedTextField(
                        value = shortcutName,
                        onValueChange = { shortcutName = it },
                        label = { Text("Nome do atalho") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = shortcutUrl,
                        onValueChange = { shortcutUrl = it },
                        label = { Text("Link (https://…)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    RemoteButton(label = "＋ Adicionar atalho", onClick = {
                        val updated = CustomShortcuts.add(
                            customShortcuts, shortcutName, shortcutUrl
                        )
                        if (updated == null) {
                            chip = "Atalho não adicionado: confira nome " +
                                "e link (https com domínio, sem senha " +
                                "embutida), se já existe ou se a lista " +
                                "encheu (${CustomShortcuts.MAX_SHORTCUTS})."
                        } else {
                            customShortcuts = updated
                            persistShortcuts()
                            shortcutName = ""
                            shortcutUrl = ""
                            chip = "Atalho salvo neste aparelho."
                        }
                    })
                    Text(
                        "Apps do projetor",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 10.dp)
                    )
                    shortcutApps.chunked(3).forEach { rowApps ->
                        Row(modifier = Modifier.fillMaxWidth()) {
                            rowApps.forEach { (label, pkg) ->
                                Box(Modifier.weight(1f)) {
                                    RemoteButton(
                                        label = label,
                                        textSize = 14,
                                        onClick = {
                                            act(
                                                label,
                                                RemoteControlContract
                                                    .openAppPayload(pkg),
                                                timeoutMs = 8_000
                                            )
                                        }
                                    )
                                }
                            }
                            repeat(3 - rowApps.size) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }

            Text(
                projectorStatus + " Botão pelo canal rápido UDP igual " +
                    "ao do Remote antigo (ACK medido no chip) com o " +
                    "pareamento do controle; sem ele, HTTP com " +
                    "pós-condição. Remote separado segue como reserva " +
                    "até 100% (${RemoteRetirement.provenCount()}/" +
                    "${RemoteRetirement.totalCount()} critérios provados).",
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.Muted,
                modifier = Modifier.padding(top = 8.dp)
            )
        }
    }
}

/** Botão no padrão exato do Remote: margens 4, raio 16, bold 16. */
@Composable
private fun RemoteButton(
    label: String,
    textSize: Int = 16,
    heightDp: Int = 52,
    fillHeight: Boolean = false,
    muted: Boolean = false,
    highlight: Boolean = false,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        Modifier.padding(4.dp).fillMaxWidth()
            .then(if (fillHeight) Modifier.fillMaxHeight() else Modifier.height(heightDp.dp))
            .background(
                if (pressed) RemotePressed else RemoteFill,
                RoundedCornerShape(16.dp)
            )
            .border(
                if (highlight) 3.dp else 1.dp,
                if (pressed || highlight) RemoteCyan else RemoteBorder,
                RoundedCornerShape(16.dp)
            )
            .clickable(interactionSource = interaction, indication = null) { onClick() }
            .padding(horizontal = 8.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            color = if (muted) Color(140, 170, 205) else Color.White,
            fontSize = textSize.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun KeyButton(
    key: RemoteKey,
    busyKey: RemoteKey?,
    onPress: (RemoteKey) -> Unit,
    textSize: Int = 16,
    highlight: Boolean = false
) {
    RemoteButton(
        label = if (busyKey == key) "…" else key.label,
        textSize = textSize,
        highlight = highlight,
        onClick = { onPress(key) }
    )
}

/**
 * Canto do D-pad na posição e tamanho do Remote instalado.
 * Power e Sleep são símbolos vetoriais desenhados (a fonte do
 * aparelho não renderiza o glifo, como no Remote 5.9); anterior e
 * seguinte são ◂◂/▸▸. Em fatia: toque declara, não finge função.
 */
@Composable
private fun CornerButton(kind: String, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        Modifier.padding(4.dp).fillMaxWidth().height(52.dp)
            .background(
                if (pressed) RemotePressed else RemoteFill,
                RoundedCornerShape(16.dp)
            )
            .border(
                1.dp,
                if (pressed) RemoteCyan else RemoteBorder,
                RoundedCornerShape(16.dp)
            )
            .clickable(interactionSource = interaction, indication = null) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        when (kind) {
            "Power" -> Canvas(Modifier.size(26.dp)) {
                val stroke = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                drawArc(
                    color = Color(255, 150, 130),
                    startAngle = -55f,
                    sweepAngle = 290f,
                    useCenter = false,
                    topLeft = Offset(size.width * 0.14f, size.height * 0.18f),
                    size = Size(size.width * 0.72f, size.height * 0.72f),
                    style = stroke
                )
                drawLine(
                    color = Color(255, 150, 130),
                    start = Offset(size.width / 2f, size.height * 0.04f),
                    end = Offset(size.width / 2f, size.height * 0.46f),
                    strokeWidth = 3.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
            "Sleep" -> Canvas(Modifier.size(26.dp)) {
                drawCircle(
                    color = Color(191, 233, 255),
                    radius = size.minDimension * 0.42f,
                    center = center
                )
                drawCircle(
                    color = RemoteFill,
                    radius = size.minDimension * 0.36f,
                    center = Offset(
                        center.x + size.width * 0.22f,
                        center.y - size.height * 0.16f
                    )
                )
            }
            else -> Text(
                kind,
                color = Color(140, 170, 205),
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
        }
    }
}

/** Abre o app Remote separado (reserva); devolve false se ausente. */
fun openSeparateRemote(context: android.content.Context): Boolean {
    val intent = context.packageManager
        .getLaunchIntentForPackage(DotProjectorContract.REMOTE_PACKAGE)
    return if (intent != null) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } else {
        false
    }
}
