package app.nuta.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import app.nuta.ui.theme.LocalNutaPalette
import kotlin.math.sqrt

private val WindowColor = Color(0xFF0B0D10)
private val TapeColor = Color(0xFF4A3426)
private val TapeRingColor = Color(0xFF6B4D39)

/**
 * Kaseta w pełnych kolorach — główny element ekranu odtwarzania (znak wodny pod listami rysuje
 * [CassetteBackground]). Okładka jest naklejką kasety. Ustawia się wzdłuż dłuższego boku miejsca,
 * więc na telefonie w pionie stoi; okładka zostaje wtedy nieobrócona.
 */
@Composable
internal fun CassetteDeck(playing: Boolean, progress: Float, coverUrl: String?, modifier: Modifier = Modifier) {
    val palette = LocalNutaPalette.current
    val angle by rememberReelAngle(playing)
    val cover = coverUrl?.takeIf { LocalLoadCovers.current }
    val shell = lerp(palette.surface, palette.onBackground, 0.16f)
    val edge = lerp(palette.surface, palette.onBackground, 0.45f)
    val grip = lerp(palette.surface, palette.onBackground, 0.08f)
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val area = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val upright = cassetteUpright(area)
        val flat = cassetteSize(area, fill = 1f)
        val outer = if (upright) Size(flat.height, flat.width) else flat
        val label = cassetteLabelRect(flat, upright)
        with(LocalDensity.current) {
            Box(Modifier.size(outer.width.toDp(), outer.height.toDp())) {
                Canvas(Modifier.fillMaxSize()) {
                    drawFlat(upright) { topLeft, cassette -> drawShell(topLeft, cassette, shell, edge, grip, palette.primary, palette.onPrimary, palette.background) }
                }
                if (cover != null) {
                    Box(
                        Modifier.offset(label.left.toDp(), label.top.toDp())
                            .size(label.width.toDp(), label.height.toDp())
                            .clip(RoundedCornerShape((flat.width * 0.025f).toDp())),
                    ) {
                        // Najpierw miniatura (już w cache), na wierzchu duża wersja, gdy dojdzie.
                        PlatformRemoteImage(cover, null, Modifier.fillMaxSize())
                        largeCoverUrl(cover).takeIf { it != cover }?.let { PlatformRemoteImage(it, null, Modifier.fillMaxSize()) }
                    }
                }
                Canvas(Modifier.fillMaxSize()) {
                    drawFlat(upright) { topLeft, cassette -> drawWindow(topLeft, cassette, angle, progress.coerceIn(0f, 1f), edge, palette.onBackground) }
                }
            }
        }
    }
}

/** Naklejka w układzie narysowanej kasety: przy stojącej (obrót o 90° w prawo) jej góra wypada z prawej. */
internal fun cassetteLabelRect(flat: Size, upright: Boolean): Rect {
    val rect = Rect(Offset(flat.width * 0.07f, flat.height * 0.08f), Size(flat.width * 0.86f, flat.height * 0.58f))
    if (!upright) return rect
    return Rect(Offset(flat.height - rect.bottom, rect.left), Size(rect.height, rect.width))
}

/** Rysuje w układzie leżącej kasety, a przy stojącej obraca całość na wymiar płótna. */
private fun DrawScope.drawFlat(upright: Boolean, block: DrawScope.(topLeft: Offset, cassette: Size) -> Unit) {
    val cassette = if (upright) Size(size.height, size.width) else size
    val topLeft = Offset((size.width - cassette.width) / 2f, (size.height - cassette.height) / 2f)
    rotate(if (upright) 90f else 0f) { block(topLeft, cassette) }
}

private fun DrawScope.drawShell(
    topLeft: Offset,
    size: Size,
    shell: Color,
    edge: Color,
    grip: Color,
    label: Color,
    onLabel: Color,
    hole: Color,
) {
    val w = size.width
    val h = size.height
    val line = w * 0.006f
    fun at(x: Float, y: Float) = Offset(topLeft.x + x * w, topLeft.y + y * h)

    drawRoundRect(shell, topLeft, size, CornerRadius(w * 0.04f))
    drawRoundRect(edge, at(0.004f, 0.006f), Size(w * 0.992f, h * 0.988f), CornerRadius(w * 0.037f), style = Stroke(line))
    // Widoczna, gdy utwór nie ma okładki.
    drawRoundRect(label, at(0.07f, 0.08f), Size(w * 0.86f, h * 0.58f), CornerRadius(w * 0.025f))
    for (y in listOf(0.15f, 0.21f)) drawLine(onLabel.copy(alpha = 0.4f), at(0.12f, y), at(0.88f, y), strokeWidth = line * 0.7f)

    val trapezoid = Path().apply {
        moveTo(at(0.2f, 0.99f).x, at(0.2f, 0.99f).y)
        lineTo(at(0.26f, 0.76f).x, at(0.26f, 0.76f).y)
        lineTo(at(0.74f, 0.76f).x, at(0.74f, 0.76f).y)
        lineTo(at(0.8f, 0.99f).x, at(0.8f, 0.99f).y)
        close()
    }
    drawPath(trapezoid, grip)
    drawPath(trapezoid, edge, style = Stroke(line))
    for (x in listOf(0.34f, 0.66f)) drawCircle(hole, h * 0.028f, at(x, 0.88f))
    for (x in listOf(0.43f, 0.57f)) drawCircle(hole, h * 0.018f, at(x, 0.88f))
    for ((x, y) in listOf(0.035f to 0.06f, 0.965f to 0.06f, 0.035f to 0.94f, 0.965f to 0.94f, 0.5f to 0.71f)) {
        drawCircle(edge, h * 0.016f, at(x, y))
    }
}

private fun DrawScope.drawWindow(topLeft: Offset, size: Size, angle: Float, progress: Float, edge: Color, reel: Color) {
    val w = size.width
    val h = size.height
    fun at(x: Float, y: Float) = Offset(topLeft.x + x * w, topLeft.y + y * h)
    val window = Rect(at(0.22f, 0.27f), Size(w * 0.56f, h * 0.34f))
    val corner = CornerRadius(window.height / 2f)
    val path = Path().apply { addRoundRect(RoundRect(window, corner)) }
    val left = at(0.325f, 0.44f)
    val right = at(0.675f, 0.44f)
    val hub = h * 0.085f
    val maxTape = h * 0.29f
    // Pole pierścienia ~ ilość taśmy → promień ~ sqrt(udziału).
    fun tape(share: Float) = hub + (maxTape - hub) * sqrt(share)

    drawPath(path, WindowColor)
    clipPath(path) {
        drawTapePack(left, hub, tape(1f - progress), TapeColor, TapeRingColor, WindowColor)
        drawTapePack(right, hub, tape(progress), TapeColor, TapeRingColor, WindowColor)
    }
    drawReel(left, hub, angle, reel)
    drawReel(right, hub, angle, reel)
    drawPath(path, edge, style = Stroke(w * 0.006f))
}
