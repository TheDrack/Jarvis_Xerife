package com.thedrack.jarvismobile

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Shapes
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.cos
import kotlin.math.sin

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
    val PanelHigh = Color(0xFF0A2439)
    val Ink = Color(0xFFE6F7FF)
    val Muted = Color(0xFF6D97AE)
    val Dim = Color(0xFF5D7F93)
    val Mint = Color(0xFF54D7FF)
    val Aqua = Color(0xFFA5ECFF)
    val Amber = Color(0xFFFFB45C)
    val Red = Color(0xFFFF6F85)
    val Line = Color(0x3356C4FF)
    val Surface = Color(0xFF02121D)
}

private val JarvisColorScheme = darkColorScheme(
    primary = JarvisColors.Mint,
    onPrimary = JarvisColors.Surface,
    primaryContainer = Color(0xFF0A2E45),
    onPrimaryContainer = JarvisColors.Aqua,
    inversePrimary = JarvisColors.Surface,
    secondary = JarvisColors.Aqua,
    onSecondary = JarvisColors.Surface,
    secondaryContainer = Color(0xFF0A2E45),
    onSecondaryContainer = JarvisColors.Aqua,
    tertiary = JarvisColors.Amber,
    onTertiary = JarvisColors.Surface,
    tertiaryContainer = Color(0xFF3A2708),
    onTertiaryContainer = Color(0xFFFFE2BF),
    background = JarvisColors.Void,
    onBackground = JarvisColors.Ink,
    surface = JarvisColors.Bg,
    onSurface = JarvisColors.Ink,
    surfaceVariant = JarvisColors.Panel,
    onSurfaceVariant = JarvisColors.Muted,
    surfaceTint = JarvisColors.Mint,
    inverseSurface = JarvisColors.Ink,
    inverseOnSurface = JarvisColors.Void,
    error = JarvisColors.Red,
    onError = Color(0xFF1D0208),
    errorContainer = Color(0xFF3D0A14),
    onErrorContainer = Color(0xFFFFD7DD),
    outline = JarvisColors.Line,
    outlineVariant = Color(0x1F56C4FF),
    scrim = Color(0xFF000000),
    surfaceBright = JarvisColors.PanelHigh,
    surfaceDim = JarvisColors.Void,
    surfaceContainerLowest = JarvisColors.Void,
    surfaceContainerLow = JarvisColors.Bg,
    surfaceContainer = JarvisColors.Panel,
    surfaceContainerHigh = JarvisColors.PanelHigh,
    surfaceContainerHighest = Color(0xFF0D2A44)
)

private val JarvisTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        letterSpacing = 3.sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        letterSpacing = 2.sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        letterSpacing = 1.sp
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        letterSpacing = 1.2.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        letterSpacing = 1.6.sp
    ),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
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

/** Espaçamento padrão do HUD, para telas respirarem igual. */
object JarvisSpace {
    val Screen = 16.dp
    val Gap = 12.dp
    val Tight = 8.dp
}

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

/** Selo compacto de estado: ponto colorido + texto mono. */
@Composable
fun HudPill(label: String, color: Color = JarvisColors.Mint, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .background(color.copy(alpha = 0.12f), RoundedCornerShape(2.dp))
            .padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(6.dp)
                .background(color, RoundedCornerShape(1.dp))
        )
        Spacer(Modifier.width(5.dp))
        Text(label.uppercase(), style = MaterialTheme.typography.labelSmall, color = color)
    }
}

/** Painel do HUD: borda ciano fina, cabeçalho rotulado, raio de 2px. */
@Composable
fun HudPanel(
    title: String,
    tag: String? = null,
    modifier: Modifier = Modifier,
    accent: Color = JarvisColors.Mint,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(2.dp),
        colors = CardDefaults.cardColors(containerColor = Color.Transparent),
        border = BorderStroke(1.dp, JarvisColors.Line)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            JarvisColors.Panel.copy(alpha = 0.92f),
                            JarvisColors.Bg.copy(alpha = 0.92f)
                        )
                    )
                )
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                HudLabel(title, tag)
                Spacer(Modifier.weight(1f))
                trailing?.invoke()
            }
            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(
                        Brush.horizontalGradient(
                            listOf(accent.copy(alpha = 0.55f), Color.Transparent)
                        )
                    )
            )
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

/**
 * Botão do HUD: primário (preenchido ciano) para a ação principal da tela,
 * secundário (contorno) para o resto. Raio de 2px, rótulo mono curto.
 * Nunca use dois primários no mesmo bloco: o usuário não sabe qual tocar.
 */
@Composable
fun HudButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
    tone: Color = JarvisColors.Mint
) {
    val contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
    val text = @Composable {
        Text(
            label,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
    if (primary) {
        Button(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier,
            shape = RoundedCornerShape(2.dp),
            contentPadding = contentPadding,
            colors = ButtonDefaults.buttonColors(
                containerColor = tone,
                contentColor = JarvisColors.Surface,
                disabledContainerColor = JarvisColors.Panel,
                disabledContentColor = JarvisColors.Dim
            )
        ) { text() }
    } else {
        OutlinedButton(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier,
            shape = RoundedCornerShape(2.dp),
            contentPadding = contentPadding,
            border = BorderStroke(
                1.dp,
                if (enabled) tone.copy(alpha = 0.45f) else JarvisColors.Line.copy(alpha = 0.3f)
            ),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = JarvisColors.Panel.copy(alpha = 0.6f),
                contentColor = tone,
                disabledContentColor = JarvisColors.Muted
            )
        ) { text() }
    }
}

/** Campo de texto do HUD com o mesmo contorno, fundo e cursor em todo o app. */
@Composable
fun HudTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    supportingText: String? = null,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else 4,
    enabled: Boolean = true,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it, color = JarvisColors.Dim) } },
        supportingText = supportingText?.let {
            { Text(it, style = MaterialTheme.typography.bodySmall) }
        },
        singleLine = singleLine,
        minLines = minLines,
        maxLines = maxLines,
        shape = RoundedCornerShape(2.dp),
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = JarvisColors.Mint,
            unfocusedBorderColor = JarvisColors.Line,
            disabledBorderColor = JarvisColors.Line,
            focusedContainerColor = JarvisColors.Panel,
            unfocusedContainerColor = JarvisColors.Panel,
            disabledContainerColor = JarvisColors.Panel,
            focusedLabelColor = JarvisColors.Mint,
            unfocusedLabelColor = JarvisColors.Muted,
            focusedTextColor = JarvisColors.Ink,
            unfocusedTextColor = JarvisColors.Ink,
            disabledTextColor = JarvisColors.Dim,
            cursorColor = JarvisColors.Mint
        )
    )
}

/** Linha de chave liga/desliga com título e explicação curta. */
@Composable
fun HudSwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                color = JarvisColors.Ink
            )
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.Muted,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        Spacer(Modifier.width(10.dp))
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = JarvisColors.Surface,
                checkedTrackColor = JarvisColors.Mint,
                uncheckedThumbColor = JarvisColors.Muted,
                uncheckedTrackColor = JarvisColors.Panel,
                uncheckedBorderColor = JarvisColors.Line,
                disabledCheckedTrackColor = JarvisColors.Panel,
                disabledUncheckedTrackColor = JarvisColors.Panel
            )
        )
    }
}

/** Aviso curto em faixa âmbar/vermelha para estado, erro ou alerta. */
@Composable
fun HudNotice(text: String, modifier: Modifier = Modifier, tone: Color = JarvisColors.Amber) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = tone,
        modifier = modifier
            .fillMaxWidth()
            .background(tone.copy(alpha = 0.08f), RoundedCornerShape(2.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
    )
}

/**
 * Orbe de status do HUD: anéis concêntricos ciano, halo suave e marcas
 * radiais quando ativo. Sem animação infinita: estado honesto, sem
 * drenar bateria.
 */
@Composable
fun JarvisOrb(active: Boolean, modifier: Modifier = Modifier, diameter: Dp = 72.dp) {
    val ring = if (active) JarvisColors.Mint else JarvisColors.Dim
    val core = if (active) JarvisColors.Aqua else JarvisColors.Dim
    Box(modifier = modifier.size(diameter), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.size(diameter)) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val radius = size.minDimension / 2f
            if (active) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            JarvisColors.Mint.copy(alpha = 0.28f),
                            Color.Transparent
                        ),
                        center = center,
                        radius = radius
                    ),
                    radius = radius,
                    center = center
                )
                val tickCount = 12
                for (index in 0 until tickCount) {
                    val angle = Math.toRadians(index * (360.0 / tickCount))
                    val outer = radius * 0.96f
                    val inner = radius * 0.82f
                    drawLine(
                        color = JarvisColors.Mint.copy(alpha = 0.45f),
                        start = Offset(
                            center.x + (cos(angle) * inner).toFloat(),
                            center.y + (sin(angle) * inner).toFloat()
                        ),
                        end = Offset(
                            center.x + (cos(angle) * outer).toFloat(),
                            center.y + (sin(angle) * outer).toFloat()
                        ),
                        strokeWidth = 1.5f
                    )
                }
            }
            listOf(0.46f, 0.34f, 0.22f).forEachIndexed { index, fraction ->
                drawCircle(
                    color = ring.copy(alpha = 0.9f - index * 0.25f),
                    radius = radius * fraction,
                    center = center,
                    style = Stroke(width = 2f)
                )
            }
            drawCircle(
                color = core,
                radius = radius * 0.09f,
                center = center
            )
        }
    }
}
