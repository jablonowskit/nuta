package app.nuta.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import app.nuta.ui.theme.LocalNutaPalette
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Znak wodny kasety magnetofonowej pod treścią ekranu. Szpule kręcą się tylko przy [playing]
 * (w pauzie animacja stoi). [progress] (0..1 = pozycja/długość utworu) nawija taśmę z lewej
 * szpuli na prawą: promień zwoju rośnie z pierwiastkiem postępu, bo ilość taśmy to pole
 * pierścienia, nie sam promień — inaczej środek utworu wyglądałby jak prawie pełna prawa
 * szpula. Zweryfikowane wizualnie 01.10.2026.
 */
@Composable
fun CassetteBackground(
    playing: Boolean,
    progress: Float,
    modifier: Modifier = Modifier,
) {
    val palette = LocalNutaPalette.current
    // Obudowa neutralna, etykieta i szpule w kolorze skórki. Wypełnienia są słabe (tekst list leży
    // wprost na nich), wyraźniejsze są tylko cienkie linie.
    val outline = palette.onBackground.copy(alpha = 0.15f)
    val accent = palette.primary
    val hubCutout = palette.background
    val angle by rememberReelAngle(playing)
    Canvas(modifier) {
        val upright = cassetteUpright(size)
        val cassette = cassetteSize(size)
        val topLeft = Offset((size.width - cassette.width) / 2f, (size.height - cassette.height) / 2f)
        // Obrót o 90° w prawo wokół środka: lewa (oddająca) szpula trafia na górę.
        rotate(if (upright) 90f else 0f) {
            drawCassette(topLeft, cassette, angle, progress.coerceIn(0f, 1f), outline, accent, hubCutout)
        }
    }
}

/** Kąt szpul; rośnie tylko przy [playing], w pauzie stoi. */
@Composable
internal fun rememberReelAngle(playing: Boolean): State<Float> {
    val rotation = remember { Animatable(0f) }
    LaunchedEffect(playing) {
        if (!playing) return@LaunchedEffect
        while (true) {
            // Ujemny przyrost = obrót przeciwnie do wskazówek zegara (obie szpule tak samo).
            rotation.animateTo(rotation.value - 360f, tween(durationMillis = 2800, easing = LinearEasing))
            rotation.snapTo(rotation.value % 360f)
        }
    }
    return rotation.asState()
}

/** Kaseta leży wzdłuż dłuższego boku miejsca, które dostała — na telefonie w pionie stoi. */
internal fun cassetteUpright(area: Size): Boolean = area.height > area.width

/** Wymiary kasety przed obrotem (szerokość = dłuższy bok), największe mieszczące się w [area]. */
internal fun cassetteSize(area: Size, fill: Float = if (cassetteUpright(area)) 0.94f else 0.8f): Size {
    val upright = cassetteUpright(area)
    val along = if (upright) area.height else area.width
    val across = if (upright) area.width else area.height
    val width = min(along * fill, across * fill * CASSETTE_ASPECT)
    return Size(width, width / CASSETTE_ASPECT)
}

private const val CASSETTE_ASPECT = 1.6f

private fun DrawScope.drawCassette(
    topLeft: Offset,
    size: Size,
    angle: Float,
    progress: Float,
    color: Color,
    accent: Color,
    hubCutout: Color,
) {
    val w = size.width
    val h = size.height
    val stroke = Stroke(width = w * 0.008f)
    fun at(x: Float, y: Float) = Offset(topLeft.x + x * w, topLeft.y + y * h)

    drawRoundRect(color.copy(alpha = 0.03f), topLeft, size, CornerRadius(w * 0.04f))
    drawRoundRect(accent.copy(alpha = 0.05f), at(0.07f, 0.08f), Size(w * 0.86f, h * 0.58f), CornerRadius(w * 0.025f))
    drawRoundRect(color, topLeft, size, CornerRadius(w * 0.04f), style = stroke)
    drawRoundRect(color, at(0.07f, 0.08f), Size(w * 0.86f, h * 0.58f), CornerRadius(w * 0.025f), style = stroke)
    for (y in listOf(0.15f, 0.21f)) drawLine(color, at(0.12f, y), at(0.88f, y), strokeWidth = stroke.width * 0.6f)

    val windowTop = 0.30f
    val windowHeight = 0.28f
    drawRoundRect(color, at(0.27f, windowTop), Size(w * 0.46f, h * windowHeight), CornerRadius(h * 0.14f), style = stroke)

    val leftCenter = at(0.335f, windowTop + windowHeight / 2f)
    val rightCenter = at(0.665f, windowTop + windowHeight / 2f)
    val hubRadius = h * 0.065f
    val maxTape = h * 0.22f
    // Pole pierścienia ~ ilość taśmy → promień ~ sqrt(udziału).
    val leftShare = 1f - progress
    val rightShare = progress
    val leftTape = hubRadius + (maxTape - hubRadius) * sqrt(leftShare)
    val rightTape = hubRadius + (maxTape - hubRadius) * sqrt(rightShare)
    val window = Path().apply {
        addRoundRect(RoundRect(Rect(at(0.27f, windowTop), Size(w * 0.46f, h * windowHeight)), CornerRadius(h * 0.14f)))
    }
    val tapeFill = accent.copy(alpha = 0.10f)
    val tapeRing = accent.copy(alpha = 0.24f)
    clipPath(window) {
        drawTapePack(leftCenter, hubRadius, leftTape, tapeFill, tapeRing, hubCutout)
        drawTapePack(rightCenter, hubRadius, rightTape, tapeFill, tapeRing, hubCutout)
        // Taśma między szpulami — cienki mostek u dołu okienka.
        val bridgeY = leftCenter.y + maxTape * 0.55f
        drawLine(
            tapeRing,
            Offset(leftCenter.x + leftTape * 0.15f, bridgeY),
            Offset(rightCenter.x - rightTape * 0.15f, bridgeY),
            strokeWidth = h * 0.012f,
            cap = StrokeCap.Round,
        )
    }
    val reelColor = accent.copy(alpha = 0.34f)
    drawReel(leftCenter, hubRadius, angle, reelColor)
    drawReel(rightCenter, hubRadius, angle, reelColor)

    val trapezoid = Path().apply {
        moveTo(at(0.2f, 1f).x, at(0.2f, 1f).y)
        lineTo(at(0.26f, 0.76f).x, at(0.26f, 0.76f).y)
        lineTo(at(0.74f, 0.76f).x, at(0.74f, 0.76f).y)
        lineTo(at(0.8f, 1f).x, at(0.8f, 1f).y)
    }
    drawPath(trapezoid, color, style = stroke)
    for (x in listOf(0.34f, 0.66f)) drawCircle(color, h * 0.025f, at(x, 0.88f), style = stroke)
    for (x in listOf(0.43f, 0.57f)) drawCircle(color, h * 0.015f, at(x, 0.88f))

    for ((x, y) in listOf(0.035f to 0.06f, 0.965f to 0.06f, 0.035f to 0.94f, 0.965f to 0.94f, 0.5f to 0.7f)) {
        drawCircle(color, h * 0.014f, at(x, y))
    }
}

/** Zwój taśmy: wypełniony pierścień + kilka koncentrycznych linii jak nawinięcia. */
internal fun DrawScope.drawTapePack(
    center: Offset,
    hubRadius: Float,
    outerRadius: Float,
    fill: Color,
    ring: Color,
    hubCutout: Color,
) {
    if (outerRadius <= hubRadius * 1.05f) return
    drawCircle(fill, outerRadius, center)
    // Wykrawamy hub kolorem tła skórki — bez tego zwój zasłania szprychy.
    drawCircle(hubCutout, hubRadius * 1.05f, center)
    val rings = 4
    val span = outerRadius - hubRadius
    for (i in 1..rings) {
        val r = hubRadius + span * (i / (rings + 1f))
        drawCircle(ring, r, center, style = Stroke(width = span * 0.04f))
    }
}

internal fun DrawScope.drawReel(center: Offset, radius: Float, angle: Float, color: Color) {
    val spokeStroke = Stroke(width = radius * 0.22f, cap = StrokeCap.Round)
    drawCircle(color, radius, center, style = Stroke(width = radius * 0.14f))
    rotate(angle, center) {
        for (i in 0 until 6) {
            val rad = Math.toRadians(i * 60.0)
            val inner = radius * 0.2f
            val outer = radius * 0.92f
            drawLine(
                color,
                Offset(center.x + cos(rad).toFloat() * inner, center.y + sin(rad).toFloat() * inner),
                Offset(center.x + cos(rad).toFloat() * outer, center.y + sin(rad).toFloat() * outer),
                strokeWidth = spokeStroke.width,
                cap = StrokeCap.Round,
            )
        }
    }
    drawCircle(color, radius * 0.18f, center)
}
