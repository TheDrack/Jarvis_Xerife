package com.thedrack.jarvismobile

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Design system extraído do Strategic HUD (`app/static/jarvis-desktop.html`).
 *
 * Tokens canônicos do HUD: --void #01060c, --bg #020b16, --ink #e6f7ff,
 * --muted #6d97ae, --mint #54d7ff, --amber #ffb45c, --red #ff6f85,
 * raio de 2px e rótulos mono com letter-spacing largo. O Mobile inteiro
 * (login, âncora, conversa, shell) usa este tema: um produto visual só.
 */
object JarvisColors {
    val Void = Color(0xFF01060C)
    val Bg = Color(0xFF020B16)
    val Panel = Color(0xFF071B2D)
    val Ink = Color(0xFFE6F7FF)
    val Muted = Color(0xFF6D97AE)
    val Dim = Color(0xFF5D7F93)
    val Mint = Color(0xFF54D7FF)
    val Aqua = Color(0xFFA5ECFF)
    val Amber = Color(0xFFFFB45C)
    val Red = Color(0xFFFF6F85)
    val Line = Color(0x3356C4FF)
}

private val JarvisColorScheme = darkColorScheme(
    primary = JarvisColors.Mint,
    onPrimary = Color(0xFF02121D),
    primaryContainer = Color(0xFF0A2E45),
    onPrimaryContainer = JarvisColors.Aqua,
    secondary = JarvisColors.Aqua,
    onSecondary = Color(0xFF02121D),
    background = JarvisColors.Void,
    onBackground = JarvisColors.Ink,
    surface = JarvisColors.Bg,
    onSurface = JarvisColors.Ink,
    surfaceVariant = JarvisColors.Panel,
    onSurfaceVariant = JarvisColors.Muted,
    outline = JarvisColors.Line,
    error = JarvisColors.Red,
    onError = Color(0xFF1D0208),
    errorContainer = Color(0xFF3D0A14),
    onErrorContainer = Color(0xFFFFD7DD)
)

private val JarvisTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 26.sp,
        letterSpacing = 4.sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        letterSpacing = 2.sp
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        letterSpacing = 2.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 10.sp,
        letterSpacing = 2.sp
    ),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 17.sp)
)

private val JarvisShapes = Shapes(
    extraSmall = RoundedCornerShape(2.dp),
    small = RoundedCornerShape(2.dp),
    medium = RoundedCornerShape(2.dp),
    large = RoundedCornerShape(2.dp),
    extraLarge = RoundedCornerShape(2.dp)
)

@Composable
fun JarvisTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = JarvisColorScheme,
        typography = JarvisTypography,
        shapes = JarvisShapes,
        content = content
    )
}

/** Rótulo mono maiúsculo do HUD, com tag opcional à esquerda. */
@Composable
fun HudLabel(text: String, tag: String? = null, color: Color = JarvisColors.Muted) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (tag != null) {
            Text(
                tag,
                style = MaterialTheme.typography.labelSmall,
                color = JarvisColors.Mint,
                modifier = Modifier
                    .background(Color(0x1A54D7FF))
                    .padding(horizontal = 5.dp, vertical = 2.dp)
            )
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = color
        )
    }
}

/** Painel do HUD: borda ciano fina, cabeçalho rotulado, raio de 2px. */
@Composable
fun HudPanel(
    title: String,
    tag: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(2.dp),
        colors = CardDefaults.cardColors(containerColor = JarvisColors.Panel.copy(alpha = 0.88f)),
        border = BorderStroke(1.dp, JarvisColors.Line)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            HudLabel(title, tag)
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}

/**
 * Orbe de status do HUD: anéis concêntricos ciano. [active] acende o núcleo;
 * inativo fica em dim. Sem animação infinita: estado honesto, sem drenar bateria.
 */
@Composable
fun JarvisOrb(active: Boolean, modifier: Modifier = Modifier) {
    val ring = if (active) JarvisColors.Mint else JarvisColors.Dim
    Box(modifier = modifier.size(72.dp), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.size(72.dp)) {
            val center = Offset(size.width / 2f, size.height / 2f)
            listOf(0.48f, 0.36f, 0.24f).forEachIndexed { index, fraction ->
                drawCircle(
                    color = ring.copy(alpha = 0.9f - index * 0.25f),
                    radius = size.minDimension * fraction,
                    center = center,
                    style = Stroke(width = 2f)
                )
            }
            drawCircle(
                color = if (active) JarvisColors.Aqua else JarvisColors.Dim,
                radius = size.minDimension * 0.09f,
                center = center
            )
        }
    }
}
