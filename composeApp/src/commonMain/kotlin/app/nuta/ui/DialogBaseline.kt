package app.nuta.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.LastBaseline
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.sp

/**
 * Dla treści `AlertDialog` z przewijaną listą. Okno ustawia treść według linii bazowej jej
 * pierwszego tekstu, a przy liście jest nim co chwilę inny wiersz — bez stałej wartości
 * całe okienko skacze podczas przewijania.
 */
internal fun Modifier.fixedDialogBaseline(): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val baseline = 14.sp.roundToPx()
    layout(placeable.width, placeable.height, mapOf(FirstBaseline to baseline, LastBaseline to baseline)) {
        placeable.place(0, 0)
    }
}
