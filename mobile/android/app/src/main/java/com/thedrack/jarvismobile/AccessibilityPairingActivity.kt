package com.thedrack.jarvismobile

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

/**
 * Tela de pareamento do Termux com o serviço de acessibilidade.
 *
 * O segredo nasce no aparelho, fica oculto até o dono pedir e só é
 * copiado por toque explícito. Rotacionar invalida o antigo. A tela
 * segue o tema HUD, igual ao resto do app.
 */
class AccessibilityPairingActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            JarvisTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = JarvisColors.Void) {
                    AccessibilityPairingScreen(
                        initialToken = AccessibilityBridgeCredentials.getOrCreate(this),
                        onRotate = {
                            AccessibilityGuard.recordTrace(
                                this,
                                "token_rotate", "by_owner", 0
                            )
                            AccessibilityBridgeCredentials.rotate(this)
                        },
                        onOpenSettings = {
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                        onClose = { finish() }
                    )
                }
            }
        }
    }
}

@Composable
private fun AccessibilityPairingScreen(
    initialToken: String,
    onRotate: () -> String,
    onOpenSettings: () -> Unit,
    onClose: () -> Unit
) {
    var token by remember { mutableStateOf(initialToken) }
    var revealed by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HudLabel("Pareamento de acessibilidade", tag = "ACESSO")
            Spacer(Modifier.weight(1f))
            HudPill(
                label = if (revealed) "segredo visível" else "segredo oculto",
                color = if (revealed) JarvisColors.Amber else JarvisColors.Muted
            )
        }

        HudPanel("Segredo local", tag = "TOKEN") {
            Text(
                "Autentica só conexões locais do Termux neste aparelho. " +
                    "Não envie para serviços externos.",
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.Muted
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
                    .background(JarvisColors.Bg, RoundedCornerShape(2.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                if (revealed) {
                    SelectionContainer {
                        Text(
                            token,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = JarvisColors.Ink
                        )
                    }
                } else {
                    Text(
                        "••••••••••••••••••••••••",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = JarvisColors.Dim
                    )
                    Text(
                        "Toque em Revelar só na hora de parear o Termux.",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.Muted,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HudButton(
                    label = if (revealed) "Ocultar segredo" else "Revelar segredo",
                    onClick = { revealed = !revealed },
                    primary = true,
                    modifier = Modifier.weight(1f)
                )
                HudButton(
                    label = "Copiar segredo",
                    onClick = { clipboard.setText(AnnotatedString(token)) },
                    modifier = Modifier.weight(1f)
                )
            }
            HudButton(
                label = "Rotacionar segredo (invalida o antigo)",
                onClick = {
                    token = onRotate()
                    revealed = true
                },
                tone = JarvisColors.Red,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            )
        }

        HudPanel("Como ativar", tag = "PASSOS") {
            Text(
                "1. Copie o segredo acima.\n" +
                    "2. Abra as configurações e ative “Jarvis Accessibility”.\n" +
                    "3. Use o mesmo segredo no Termux.",
                style = MaterialTheme.typography.bodyMedium,
                color = JarvisColors.Ink
            )
            Text(
                "O Android só mantém o serviço ativo enquanto essa permissão " +
                    "estiver ligada. Desligue a permissão para parar tudo.",
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.Muted,
                modifier = Modifier.padding(top = 8.dp)
            )
            HudButton(
                label = "Abrir configurações de Acessibilidade",
                onClick = onOpenSettings,
                primary = true,
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
            )
        }

        HudButton(
            label = "Voltar",
            onClick = onClose,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
    }
}
