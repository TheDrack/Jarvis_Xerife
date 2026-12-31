package com.thedrack.jarvismobile

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.text.TextUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Details da automação (paridade MuseDive): estado, apps proibidos,
 * kill-switch, avatar flutuante, Pausar/Retomar/Parar e trace de
 * comandos sem conteúdo de tela.
 */
@Composable
fun AccessibilitySetupPanel(context: Context) {
    val component = ComponentName(context, JarvisAccessibilityService::class.java)
    val enabledServices = Settings.Secure.getString(
        context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ).orEmpty()
    val enabled = TextUtils.SimpleStringSplitter(':').run {
        setString(enabledServices)
        any { it.equals(component.flattenToString(), ignoreCase = true) }
    }
    var paused by remember { mutableStateOf(AccessibilityGuard.isPaused(context)) }
    var avatar by remember { mutableStateOf(AccessibilityGuard.showAvatar(context)) }
    var blockedText by remember {
        mutableStateOf(AccessibilityGuard.formatPackageList(AccessibilityGuard.blockedPackages(context)))
    }
    var killText by remember {
        mutableStateOf(AccessibilityGuard.formatPackageList(AccessibilityGuard.killSwitchPackages(context)))
    }
    var saved by remember { mutableStateOf(false) }
    val trace = remember { AccessibilityGuard.trace(context).take(20) }
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale("pt", "BR")) }

    Column(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Automação Android nativa", style = MaterialTheme.typography.titleLarge)
        Text(if (enabled) "Serviço de acessibilidade ativo." else "Serviço de acessibilidade desativado.")
        Text(
            "A ativação concede ao Jarvis acesso à árvore da interface e capacidade de executar gestos. " +
                "App proibido ou sensível (banco, pagamento, senha) nunca é lido nem tocado. " +
                "Enviar, pagar ou apagar exige tua confirmação na notificação. " +
                "Screenshot só sob demanda e nada fica gravado no aparelho."
        )
        Button(onClick = {
            context.startActivity(android.content.Intent(context, AccessibilityPairingActivity::class.java))
        }) { Text("Parear Termux e configurar acesso") }
        Button(onClick = {
            context.startActivity(android.content.Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }) { Text("Configurações de Acessibilidade") }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Avatar flutuante de voz", modifier = Modifier.weight(1f))
            Switch(checked = avatar, onCheckedChange = { show ->
                avatar = show
                AccessibilityGuard.setShowAvatar(context, show)
                JarvisAccessibilityService.refreshAvatar(context)
            })
        }
        Text(
            "Toque no avatar para falar com o DOT, arraste para mover, segure para esconder. " +
                "Só aparece com a acessibilidade ativa.",
            style = MaterialTheme.typography.bodySmall
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                paused = !paused
                AccessibilityGuard.setPaused(context, paused)
                AccessibilityGuard.recordTrace(
                    context, if (paused) "pause" else "resume", "by_owner", 0
                )
            }) { Text(if (paused) "Retomar automação" else "Pausar automação") }
            Button(onClick = {
                JarvisAccessibilityService.stopAutomation(context)
                paused = true
                avatar = false
                AccessibilityGuard.setShowAvatar(context, false)
            }) { Text("Parar (desliga o serviço)") }
        }
        if (paused) Text("Automação pausada: nenhum comando lê ou toca a tela.")

        OutlinedTextField(
            value = blockedText,
            onValueChange = { blockedText = it; saved = false },
            label = { Text("Apps proibidos (um pacote por linha)") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 2
        )
        OutlinedTextField(
            value = killText,
            onValueChange = { killText = it; saved = false },
            label = { Text("Kill-switch: desliga o serviço ao abrir (um pacote por linha)") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 2
        )
        Button(onClick = {
            AccessibilityGuard.setBlockedPackages(context, blockedText)
            AccessibilityGuard.setKillSwitchPackages(context, killText)
            blockedText = AccessibilityGuard.formatPackageList(AccessibilityGuard.blockedPackages(context))
            killText = AccessibilityGuard.formatPackageList(AccessibilityGuard.killSwitchPackages(context))
            saved = true
        }) { Text("Salvar listas") }
        if (saved) Text("Listas salvas.")

        Text("Últimos comandos (sem conteúdo de tela)", style = MaterialTheme.typography.titleMedium)
        if (trace.isEmpty()) {
            Text("Nenhum comando registrado ainda.", style = MaterialTheme.typography.bodySmall)
        } else {
            trace.forEach { entry ->
                Text(
                    "${timeFormat.format(Date(entry.atMs))} · ${entry.command} · ${entry.result} · ${entry.durationMs} ms",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        Text(
            "Endpoint local: 127.0.0.1:${JarvisAccessibilityService.PORT}. O segredo de pareamento é gerado no aparelho e precisa ser configurado no Termux.",
            style = MaterialTheme.typography.bodySmall
        )
    }
}
