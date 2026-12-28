package com.example.localagent

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

// 夜の港のような紺と、氷のような青、ミント、そこに1つだけ暖かい杏色を差す
private val Mint = Color(0xFF6FE3C1)
private val Ice = Color(0xFF7FB8FF)
private val Apricot = Color(0xFFFFB38A)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFE6F1EF),
    onPrimary = Color(0xFF0C1719),
    primaryContainer = Color(0xFF1C3A3D),
    onPrimaryContainer = Color(0xFFD9F3EC),
    secondary = Mint,
    onSecondary = Color(0xFF05231B),
    background = Color(0xFF0A1315),
    onBackground = Color(0xFFE8F0EF),
    surface = Color(0xFF0A1315),
    onSurface = Color(0xFFE8F0EF),
    onSurfaceVariant = Color(0xFF93A6A8),
    surfaceContainer = Color(0xFF142124),
    surfaceContainerHigh = Color(0xFF1C2B2F),
    outlineVariant = Color(0xFF26373B),
    error = Color(0xFFFF7A66),
    onError = Color(0xFF350700),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF10262A),
    onPrimary = Color(0xFFF4FAF9),
    primaryContainer = Color(0xFFD3E6E6),
    onPrimaryContainer = Color(0xFF10262A),
    secondary = Color(0xFF12795C),
    onSecondary = Color.White,
    background = Color(0xFFEDF3F3),
    onBackground = Color(0xFF10262A),
    surface = Color(0xFFEDF3F3),
    onSurface = Color(0xFF10262A),
    onSurfaceVariant = Color(0xFF55696C),
    surfaceContainer = Color(0xFFFBFDFD),
    surfaceContainerHigh = Color(0xFFFFFFFF),
    outlineVariant = Color(0xFFD2DEDF),
    error = Color(0xFFC63F2A),
    onError = Color.White,
)

private val Phrases = TextStyle(lineBreak = LineBreak.Heading)

private val AgentType = Typography(
    displaySmall = Phrases.copy(fontSize = 32.sp, lineHeight = 42.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.01).em),
    headlineSmall = Phrases.copy(fontSize = 26.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = Phrases.copy(fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 17.sp, lineHeight = 28.sp, lineBreak = LineBreak.Paragraph),
    bodyMedium = TextStyle(fontSize = 15.sp, lineHeight = 23.sp, lineBreak = LineBreak.Paragraph),
    bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 19.sp, lineBreak = LineBreak.Paragraph),
    labelLarge = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
)

@Composable
internal fun AgentTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        typography = AgentType,
    ) { CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground, content = content) }
}

/** 触ったものが行き過ぎずに、すっと落ち着く動き。画面全体でこれにそろえる。 */
internal fun <T> settle() = spring<T>(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow)

/** ものが現れるときの、少しだけ弾む動き。 */
internal fun <T> pop() = spring<T>(dampingRatio = 0.68f, stiffness = Spring.StiffnessMediumLow)

/** AIの様子。しずくの動きの速さと、形のくずれ方が変わる。 */
internal enum class Mood(val speed: Float, val wobble: Float, val scale: Float) {
    CALM(0.55f, 0.055f, 1f),
    THINKING(2.1f, 0.13f, 0.94f),
    ACTING(3.0f, 0.09f, 1f),
}

/**
 * AIの居場所を示すしずく。落ち着いているときはゆっくり息をし、考えると形がくずれ、操作中は速く回る。
 * 状態が変わっても位相は続くので、動きが途中で飛ばない。
 */
@Composable
internal fun Drop(mood: Mood, size: Dp, modifier: Modifier = Modifier) {
    val speed by animateFloatAsState(mood.speed, settle(), label = "speed")
    val wobble by animateFloatAsState(mood.wobble, pop(), label = "wobble")
    val scale by animateFloatAsState(mood.scale, pop(), label = "scale")
    val currentSpeed by rememberUpdatedState(speed)
    var phase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        var last = withFrameNanos { it }
        while (true) {
            withFrameNanos { now ->
                // 画面を離れて戻ったときに飛ばないよう、1コマの進みに上限をつける
                phase += min((now - last) / 1e9f, 0.05f) * currentSpeed
                last = now
            }
        }
    }
    val dark = isSystemInDarkTheme()
    val path = remember { Path() }
    Canvas(modifier.size(size)) {
        val radius = this.size.minDimension * 0.36f * scale
        val glow = this.size.minDimension * 0.5f
        drawCircle(
            Brush.radialGradient(
                0.45f to Ice.copy(alpha = if (dark) 0.26f else 0.30f),
                1f to Color.Transparent,
                center = center,
                radius = glow,
            ),
            radius = glow,
        )
        shape(path, radius * 1.13f, wobble * 1.5f, -phase * 0.8f + 2f)
        drawPath(path, Brush.linearGradient(listOf(Ice.copy(alpha = 0.42f), Mint.copy(alpha = 0.32f))))
        shape(path, radius, wobble, phase)
        val turn = phase * 0.35f
        val reach = Offset(cos(turn), sin(turn)) * radius
        drawPath(path, Brush.linearGradient(listOf(Mint, Ice), center - reach, center + reach))
        // 片側にだけ差す暖かい光が、形に沿ってゆっくり回る
        val light = center + Offset(cos(turn + 2.4f), sin(turn + 2.4f)) * radius * 0.75f
        drawPath(
            path,
            Brush.radialGradient(listOf(Apricot.copy(alpha = 0.95f), Apricot.copy(alpha = 0f)), light, radius * 1.05f),
        )
        val shine = center + Offset(-radius * 0.35f, -radius * 0.5f)
        drawPath(
            path,
            Brush.radialGradient(listOf(Color.White.copy(alpha = 0.55f), Color.Transparent), shine, radius * 0.6f),
        )
    }
}

/** 周の上の点を波で出し入れし、なめらかな曲線でつなぐ。 */
private fun DrawScope.shape(path: Path, radius: Float, wobble: Float, phase: Float) {
    fun point(index: Int): Offset {
        val a = index.toFloat() / POINTS * 2f * PI.toFloat()
        val wave = sin(2 * a + phase) * 0.55f + sin(3 * a - phase * 1.3f + 1f) * 0.3f + sin(5 * a + phase * 0.7f) * 0.15f
        val r = radius * (1f + wobble * wave + 0.015f * sin(phase * 1.1f))
        return center + Offset(cos(a) * r, sin(a) * r)
    }
    path.rewind()
    val start = (point(0) + point(1)) / 2f
    path.moveTo(start.x, start.y)
    for (i in 1..POINTS) {
        val control = point(i)
        val end = (control + point(i + 1)) / 2f
        path.quadraticTo(control.x, control.y, end.x, end.y)
    }
    path.close()
}

private const val POINTS = 40

/** 線の太さをそろえた、このアプリだけのアイコン。 */
internal object Glyph {
    val Up = stroke("up", "M12 19V5.5M6 11l6-6 6 6")
    val Stop = fill("stop", "M8.5 6.5h7a2 2 0 0 1 2 2v7a2 2 0 0 1-2 2h-7a2 2 0 0 1-2-2v-7a2 2 0 0 1 2-2z")
    val Tune = stroke("tune", "M4 8h8M18 8h2M4 16h2M12 16h8M15 5.5a2.5 2.5 0 1 1 0 5a2.5 2.5 0 1 1 0-5M9 13.5a2.5 2.5 0 1 1 0 5a2.5 2.5 0 1 1 0-5")
    val New = stroke("new", "M12 5v14M5 12h14")
    val Back = stroke("back", "M19 12H5.5M11 6l-6 6 6 6")
    val Copy = stroke("copy", "M9 9h9.5a1.5 1.5 0 0 1 1.5 1.5v8a1.5 1.5 0 0 1-1.5 1.5h-8a1.5 1.5 0 0 1-1.5-1.5zM5.5 15h-.5a1.5 1.5 0 0 1-1.5-1.5v-8a1.5 1.5 0 0 1 1.5-1.5h8a1.5 1.5 0 0 1 1.5 1.5v.5")
    val Check = stroke("check", "M5 12.5l4.5 4.5L19 7.5")
    val Cross = stroke("cross", "M7 7l10 10M17 7L7 17")
    val Down = stroke("down", "M6 9.5l6 6 6-6")
    val Next = stroke("next", "M9.5 6l6 6-6 6")
    val Lamp = stroke("lamp", "M9 18h6M10 21h4M8.5 14.5a5.8 5.8 0 1 1 7 0c-.7.6-.9 1.2-.9 2h-5.2c0-.8-.2-1.4-.9-2z")
    val Pen = stroke("pen", "M5 19l1-4L16 5l3 3L9 18zM14 7l3 3")
    val Bag = stroke("bag", "M12 4v10M8 10.5l4 4 4-4M5 16v2.5a1.5 1.5 0 0 0 1.5 1.5h11a1.5 1.5 0 0 0 1.5-1.5V16")
    val Press = stroke("press", "M12 9.5a2.5 2.5 0 1 1 0 5a2.5 2.5 0 1 1 0-5M12 3.5v2.5M12 18v2.5M3.5 12h2.5M18 12h2.5")
    val Sound = stroke("sound", "M4.5 9.5v5h3.5l4.5 4v-13l-4.5 4zM16 9a4.5 4.5 0 0 1 0 6M18.5 6.5a8 8 0 0 1 0 11")

    private fun builder(name: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)

    private fun stroke(name: String, data: String): ImageVector = builder(name).addPath(
        pathData = addPathNodes(data),
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.9f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).build()

    private fun fill(name: String, data: String): ImageVector =
        builder(name).addPath(pathData = addPathNodes(data), fill = SolidColor(Color.Black)).build()
}
