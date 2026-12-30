package com.thedrack.jarvismobile

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.util.concurrent.Executors

/**
 * Aba Controle (30/12/2026): grade estilo Launcher com as
 * ferramentas do Jarvis em vez dos apps do aparelho, controle
 * remoto interno em destaque. Wake word/DOT e controle moram no
 * mesmo app e no mesmo pareamento por dispositivo; o app Remote
 * separado continua instalado como reserva até o módulo interno
 * estar 100% funcional e provado (docs/REMOTE_NO_MOBILE.md).
 */
@Composable
fun ControlTab(
    projectorStatus: String,
    speechReady: Boolean,
    onOpenTab: (Int) -> Unit,
    onSpeak: () -> Unit
) {
    val context = LocalContext.current
    val tools = remember { JarvisToolGrid.tools() }
    var selectedId by remember { mutableStateOf(JarvisToolGrid.featured().id) }
    val selected = tools.first { it.id == selectedId }
    var notice by remember { mutableStateOf<String?>(null) }

    fun openSeparateRemote() {
        val intent = context.packageManager
            .getLaunchIntentForPackage(DotProjectorContract.REMOTE_PACKAGE)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } else {
            notice = "Jarvis Remote separado não encontrado neste aparelho."
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        HudLabel("Ferramentas do Jarvis", tag = "CONTROLE")
        Text(
            "Mesma grade do Launcher, com as ferramentas do Jarvis em vez " +
                "dos apps do aparelho. Controle e wake word no mesmo app.",
            style = MaterialTheme.typography.bodySmall,
            color = JarvisColors.Muted
        )

        // Destaque: controle remoto interno, largura inteira.
        val featured = JarvisToolGrid.featured()
        ToolTile(
            tool = featured,
            selected = selectedId == featured.id,
            modifier = Modifier.fillMaxWidth()
        ) { selectedId = featured.id }

        // Restante da grade: 3 colunas, geometria fixa.
        tools.filter { !it.featured }.chunked(3).forEach { rowTools ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                rowTools.forEach { tool ->
                    ToolTile(
                        tool = tool,
                        selected = selectedId == tool.id,
                        modifier = Modifier.weight(1f)
                    ) { selectedId = tool.id }
                }
                repeat(3 - rowTools.size) { Spacer(Modifier.weight(1f)) }
            }
        }

        when (selected.id) {
            "controle-remoto" -> RemoteModule(
                projectorStatus = projectorStatus,
                onOpenSeparateRemote = ::openSeparateRemote,
                onOpenPairing = { onOpenTab(0) }
            )
            "remote-separado" -> HudPanel("Remote separado · reserva", tag = "RESERVA") {
                Text(
                    "O app atual não aposenta agora: só quando o módulo " +
                        "interno estiver 100% funcional e provado " +
                        "(${RemoteRetirement.provenCount()}/" +
                        "${RemoteRetirement.totalCount()} critérios provados). " +
                        "Touchpad, Laser, cantos e voz do controle ainda " +
                        "moram nele.",
                    style = MaterialTheme.typography.bodySmall
                )
                Button(
                    onClick = ::openSeparateRemote,
                    modifier = Modifier.padding(top = 8.dp)
                ) { Text("Abrir Jarvis Remote (reserva)") }
            }
            "touchpad-laser" -> HudPanel("Touchpad e Laser · fatia seguinte", tag = "EM FATIA") {
                Text(
                    "Ainda não está no Mobile: touchpad com setas, clique " +
                        "na posição exibida e botão Laser escrito entram na " +
                        "próxima fatia, com Wi-Fi de fallback declarado. " +
                        "Até lá, o Remote separado cobre.",
                    style = MaterialTheme.typography.bodySmall
                )
                Button(
                    onClick = ::openSeparateRemote,
                    modifier = Modifier.padding(top = 8.dp)
                ) { Text("Abrir no Remote (reserva)") }
            }
            else -> HudPanel(selected.title, tag = selected.state.label.uppercase()) {
                Text(selected.subtitle, style = MaterialTheme.typography.bodySmall)
                if (selected.id == "dot-voz") {
                    Button(
                        onClick = onSpeak,
                        enabled = speechReady,
                        modifier = Modifier.padding(top = 8.dp)
                    ) { Text("Testar voz neste aparelho") }
                }
                selected.targetTab?.let { tab ->
                    Button(
                        onClick = { onOpenTab(tab) },
                        modifier = Modifier.padding(top = 8.dp)
                    ) { Text("Abrir ${selected.title}") }
                }
            }
        }

        notice?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = JarvisColors.Amber)
        }
        Spacer(Modifier.padding(bottom = 16.dp))
    }
}

@Composable
private fun ToolTile(
    tool: JarvisTool,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Card(
        modifier = modifier.clickable(onClick = onClick),
        shape = RoundedCornerShape(2.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) {
                JarvisColors.Panel
            } else {
                JarvisColors.Bg
            }
        ),
        border = BorderStroke(
            if (selected) 2.dp else 1.dp,
            if (selected) JarvisColors.Mint else JarvisColors.Line
        )
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tool.glyph, color = JarvisColors.Mint)
                Spacer(Modifier.padding(start = 6.dp))
                Text(
                    tool.state.label.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = when (tool.state) {
                        JarvisToolState.PRONTA -> JarvisColors.Mint
                        JarvisToolState.EM_FATIA -> JarvisColors.Amber
                        JarvisToolState.RESERVA -> JarvisColors.Muted
                    }
                )
            }
            Text(
                tool.title,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(top = 6.dp)
            )
            if (tool.featured) {
                Text(
                    tool.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.Muted,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
    }
}

/**
 * Módulo de controle interno, fatia 1: D-pad/OK/voltar/home/volume
 * (+ play/pause) por Wi-Fi direto, comando sem manter conexão,
 * sucesso só com a pós-condição do projetor. Cantos do D-pad ficam
 * nomeados e desligados até a fatia deles (Power com confirmação,
 * sleep, anterior, seguinte) — nada de botão que finge funcionar.
 */
@Composable
private fun RemoteModule(
    projectorStatus: String,
    onOpenSeparateRemote: () -> Unit,
    onOpenPairing: () -> Unit
) {
    val context = LocalContext.current
    val client = remember { DotProjectorClient(context) }
    val paired = remember { client.isPaired() }
    var status by remember {
        mutableStateOf(
            if (paired) {
                "Pronto. Aperte uma tecla: sucesso só quando o projetor confirmar."
            } else {
                RemoteControlContract.NOT_PAIRED_REASON
            }
        )
    }
    var busyKey by remember { mutableStateOf<RemoteKey?>(null) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) {
        onDispose { executor.shutdownNow() }
    }

    fun press(key: RemoteKey) {
        // Fila serial: ordem do toque é a ordem no projetor; cada
        // aperto é um comando direto, sem conexão mantida.
        busyKey = key
        status = "Enviando ${key.label} pelo Wi-Fi…"
        executor.execute {
            val started = System.currentTimeMillis()
            val outcome = client.sendRemoteKey(key)
            val elapsed = System.currentTimeMillis() - started
            Handler(Looper.getMainLooper()).post {
                busyKey = null
                status = when (outcome) {
                    is RemoteControlContract.Outcome.Executed ->
                        "${key.label} confirmado pelo projetor " +
                            "(${elapsed} ms ida e volta" +
                            (outcome.injectMs?.let { ", injeção $it ms" } ?: "") +
                            ")."
                    is RemoteControlContract.Outcome.Failed ->
                        "${key.label} não executou: ${outcome.reason}"
                }
            }
        }
    }

    HudPanel("Controle remoto · projetor", tag = "HY320") {
        Text(
            RemoteTransportRouter.declareKeyTransport(paired),
            style = MaterialTheme.typography.bodySmall,
            color = JarvisColors.Muted
        )
        Text(
            projectorStatus,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 4.dp)
        )
        if (!paired) {
            Button(onClick = onOpenPairing, modifier = Modifier.padding(top = 8.dp)) {
                Text("Parear na aba Início")
            }
        }

        Spacer(Modifier.height(12.dp))
        // D-pad 3x3 com cantos nomeados (fatia seguinte), como no Remote.
        DPadRow(
            left = { CornerPlaceholder("Power") },
            center = { KeyButton(RemoteKey.UP, busyKey, ::press) },
            right = { CornerPlaceholder("Sleep") }
        )
        DPadRow(
            left = { KeyButton(RemoteKey.LEFT, busyKey, ::press) },
            center = { KeyButton(RemoteKey.OK, busyKey, ::press, primary = true) },
            right = { KeyButton(RemoteKey.RIGHT, busyKey, ::press) }
        )
        DPadRow(
            left = { CornerPlaceholder("◂◂ Anterior") },
            center = { KeyButton(RemoteKey.DOWN, busyKey, ::press) },
            right = { CornerPlaceholder("Seguinte ▸▸") }
        )

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(Modifier.weight(1f)) { KeyButton(RemoteKey.BACK, busyKey, ::press) }
            Box(Modifier.weight(1f)) { KeyButton(RemoteKey.HOME, busyKey, ::press) }
            Box(Modifier.weight(1f)) { KeyButton(RemoteKey.PLAY_PAUSE, busyKey, ::press) }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(Modifier.weight(1f)) { KeyButton(RemoteKey.VOL_DOWN, busyKey, ::press) }
            Box(Modifier.weight(1f)) { KeyButton(RemoteKey.VOL_UP, busyKey, ::press) }
        }

        Text(
            status,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 10.dp)
                .background(JarvisColors.Bg)
                .padding(8.dp)
                .fillMaxWidth()
        )
        Text(
            "Remote separado segue como reserva até 100% " +
                "(${RemoteRetirement.provenCount()}/" +
                "${RemoteRetirement.totalCount()} critérios provados; " +
                "implementado sem prova física não conta).",
            style = MaterialTheme.typography.bodySmall,
            color = JarvisColors.Muted,
            modifier = Modifier.padding(top = 8.dp)
        )
        OutlinedButton(
            onClick = onOpenSeparateRemote,
            modifier = Modifier.padding(top = 8.dp)
        ) { Text("Abrir Remote separado (reserva)") }
    }
}

@Composable
private fun DPadRow(
    left: @Composable () -> Unit,
    center: @Composable () -> Unit,
    right: @Composable () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { left() }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { center() }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { right() }
    }
}

@Composable
private fun KeyButton(
    key: RemoteKey,
    busyKey: RemoteKey?,
    onPress: (RemoteKey) -> Unit,
    primary: Boolean = false
) {
    Button(
        onClick = { onPress(key) },
        modifier = Modifier.fillMaxWidth().height(if (primary) 64.dp else 56.dp)
    ) {
        Text(
            if (busyKey == key) "…" else key.label,
            textAlign = TextAlign.Center
        )
    }
}

/** Canto reservado e desligado: nomeia a fatia, não finge função. */
@Composable
private fun CornerPlaceholder(label: String) {
    Box(
        modifier = Modifier.fillMaxWidth().height(56.dp)
            .background(JarvisColors.Bg, RoundedCornerShape(2.dp))
            .padding(4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            "$label\nfatia seguinte",
            style = MaterialTheme.typography.labelSmall,
            color = JarvisColors.Dim,
            textAlign = TextAlign.Center
        )
    }
}
