package com.thedrack.jarvismobile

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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Padrão de launcher multiplataforma (Comandante, 30/12/2026): em
 * qualquer plataforma o Jarvis abre numa tela inicial tipo
 * launcher, com um botão para cada ferramenta. Esta Home do Mobile
 * é a primeira aplicação do padrão fora do projetor: as
 * ferramentas à mostra (controle remoto e conversa exclusiva entre
 * elas) e, na parte de baixo do app, os botões de configuração
 * levando a telas de configuração específicas por área.
 *
 * A página do controle remoto mora em
 * remote/RemotePageActivity.java, no tema HUD desde 02/01/2027. A
 * cópia Compose antiga (RemotePage) ficou sem uso quando o controle
 * interno virou a única tela e foi removida em 02/01/2027. O Remote
 * separado foi descontinuado quando o controle interno ficou pronto.
 */
@Composable
fun HomeLauncherGrid(
    onOpenPage: (String) -> Unit
) {
    val tools = remember { JarvisToolGrid.tools() }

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
                    tool.targetPage?.let(onOpenPage)
                }
            }
            if (rowTools.size == 1) Spacer(Modifier.weight(1f))
        }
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
