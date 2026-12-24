package app.nuta.ui

import androidx.compose.ui.graphics.Color

/** Średni kolor pikseli ARGB bez prawie czarnych i prawie białych (patrz [rememberCoverColor]). */
internal fun averageCoverColor(pixels: IntArray): Color? {
    var r = 0L; var g = 0L; var b = 0L; var n = 0
    for (p in pixels) {
        val pr = (p shr 16) and 0xFF; val pg = (p shr 8) and 0xFF; val pb = p and 0xFF
        val luma = (299 * pr + 587 * pg + 114 * pb) / 1000
        if (luma < 20 || luma > 235) continue
        r += pr; g += pg; b += pb; n++
    }
    if (n == 0) return null
    return Color((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
}
