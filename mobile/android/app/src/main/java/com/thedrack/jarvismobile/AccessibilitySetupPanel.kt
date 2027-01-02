package com.thedrack.jarvismobile

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.text.TextUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Detalhes da automação (paridade MuseDive): estado, apps proibidos,
 * kill-switch, avatar flutuante, Pausar/Retomar/Parar e trace de
 * comandos sem conteúdo de tela. Segue o tema HUD com painéis.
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
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        HudPanel(
            "Automação Android nativa",
            tag = "ACESSO",
            accent = if (enabled) JarvisColors.Mint else JarvisColors.Amber,
            trailing = {
                HudPill(
                    label = when {
                        !enabled -> "desativado"
                        paused -> "pausado"
                        else -> "ativo"
                    },
                    color = when {
                        !enabled -> JarvisColors.Amber
                        paused -> JarvisColors.Amber
                        else -> JarvisColors.Mint
                    }
                )
            }
        ) {
            Text(
                if (enabled) {
                    when {
                        paused -> "Serviço ativo, mas pausado: nenhum comando lê ou toca a tela."
                        else -> "Serviço de acessibilidade ativo e executando comandos."
                    }
                } else {
                    "Serviço de acessibilidade desativado. Ative nas configurações do Android."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = JarvisColors.Ink
            )
            Text(
                "A ativação concede ao Jarvis acesso à árvore da interface e capacidade " +
                    "de executar gestos. App proibido ou sensível (banco, pagamento, senha) " +
                    "nunca é lido nem tocado. Enviar, pagar ou apagar exige tua confirmação " +
                    "na notificação. Screenshot só sob demanda e nada fica gravado no aparelho.",
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.Muted,
                modifier = Modifier.padding(top = 6.dp)
            )
            if (!enabled) {
                HudNotice(
                    "Com o serviço desligado, os botões abaixo não executam nada.",
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HudButton(
                    label = "Parear Termux",
                    onClick = {
                        context.startActivity(
                            Intent(context, AccessibilityPairingActivity::class.java)
                        )
                    },
                    primary = true,
                    modifier = Modifier.weight(1f)
                )
                HudButton(
                    label = "Abrir Acessibilidade",
                    onClick = {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    modifier = Modifier.weight(1f)
                )
            }
            HudSwitchRow(
                title = "Avatar flutuante de voz",
                description = "Toque no avatar para falar com o DOT, arraste para mover, " +
                    "segure para esconder. Só aparece com a acessibilidade ativa.",
                checked = avatar,
                onCheckedChange = { show ->
                    avatar = show
                    AccessibilityGuard.setShowAvatar(context, show)
                    JarvisAccessibilityService.refreshAvatar(context)
                },
                modifier = Modifier.padding(top = 10.dp)
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HudButton(
                    label = if (paused) "Retomar automação" else "Pausar automação",
                    onClick = {
                        paused = !paused
                        AccessibilityGuard.setPaused(context, paused)
                        AccessibilityGuard.recordTrace(
                            context, if (paused) "pause" else "resume", "by_owner", 0
                        )
                    },
                    modifier = Modifier.weight(1f)
                )
                HudButton(
                    label = "Parar (desliga o serviço)",
                    onClick = {
                        JarvisAccessibilityService.stopAutomation(context)
                        paused = true
                        avatar = false
                        AccessibilityGuard.setShowAvatar(context, false)
                    },
                    tone = JarvisColors.Red,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        HudPanel("Listas de segurança", tag = "BLOQUEIO") {
            Text(
                "Apps proibidos nunca são lidos nem tocados. O kill-switch " +
                    "desliga o serviço quando um desses apps abre.",
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.Muted
            )
            HudTextField(
                value = blockedText,
                onValueChange = { blockedText = it; saved = false },
                label = "Apps proibidos (um pacote por linha)",
                placeholder = "com.exemplo.banco",
                singleLine = false,
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
            )
            HudTextField(
                value = killText,
                onValueChange = { killText = it; saved = false },
                label = "Kill-switch: desliga ao abrir (um pacote por linha)",
                placeholder = "com.exemplo.pagamento",
                singleLine = false,
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            )
            HudButton(
                label = "Salvar listas",
                onClick = {
                    AccessibilityGuard.setBlockedPackages(context, blockedText)
                    AccessibilityGuard.setKillSwitchPackages(context, killText)
                    blockedText = AccessibilityGuard.formatPackageList(
                        AccessibilityGuard.blockedPackages(context)
                    )
                    killText = AccessibilityGuard.formatPackageList(
                        AccessibilityGuard.killSwitchPackages(context)
                    )
                    saved = true
                },
                primary = true,
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
            )
            if (saved) {
                HudNotice(
                    "Listas salvas.",
                    tone = JarvisColors.Mint,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }

        HudPanel(
            "Últimos comandos",
            tag = "TRACE",
            trailing = {
                HudPill(
                    label = "${trace.size} registros",
                    color = JarvisColors.Muted
                )
            }
        ) {
            Text(
                "Sem conteúdo de tela: só comando, resultado e duração.",
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.Muted
            )
            if (trace.isEmpty()) {
                Text(
                    "Nenhum comando registrado ainda.",
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.Dim,
                    modifier = Modifier.padding(top = 8.dp)
                )
            } else {
                Spacer(Modifier.height(6.dp))
                trace.forEach { entry ->
                    Text(
                        "${timeFormat.format(Date(entry.atMs))} · ${entry.command} · " +
                            "${entry.result} · ${entry.durationMs} ms",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = JarvisColors.Ink,
                        modifier = Modifier.padding(top = 3.dp)
                    )
                }
            }
            Text(
                "Endpoint local: 127.0.0.1:${JarvisAccessibilityService.PORT}. " +
                    "O segredo de pareamento é gerado no aparelho e precisa ser " +
                    "configurado no Termux.",
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.Muted,
                modifier = Modifier.padding(top = 10.dp)
            )
        }
        Spacer(Modifier.height(4.dp))
    }
}
