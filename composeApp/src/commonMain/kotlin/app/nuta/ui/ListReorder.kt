package app.nuta.ui

import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import app.nuta.core.models.Track
import app.nuta.ui.theme.LocalNutaPalette

/**
 * Przeciąganie wierszy za uchwyt ≡ (Kolejka, edycja playlisty): wiersz jedzie za palcem, a po
 * puszczeniu ląduje tam, gdzie jest środek przeciąganego wiersza. Wiersze mają różną wysokość
 * (1–3 linie tytułu), więc cel liczymy z faktycznego układu listy, a nie z dzielenia przesunięcia.
 */
internal class ListReorderState(private val listState: LazyListState) {
    var draggingIndex by mutableStateOf<Int?>(null)
        private set
    var offset by mutableStateOf(0f)
        private set

    fun start(index: Int) { draggingIndex = index; offset = 0f }
    fun drag(amount: Float) { offset += amount }
    fun cancel() { draggingIndex = null; offset = 0f }

    /** Kończy przeciąganie i zgłasza przeniesienie, jeśli wiersz zmienił miejsce. */
    fun finish(onMove: (from: Int, to: Int) -> Unit) {
        val from = draggingIndex ?: return
        val visible = listState.layoutInfo.visibleItemsInfo
        val target = visible.firstOrNull { it.index == from }?.let { item ->
            val center = item.offset + item.size / 2 + offset
            visible.firstOrNull { center >= it.offset && center < it.offset + it.size }?.index
                ?: if (offset > 0) visible.last().index else visible.first().index
        } ?: from
        cancel()
        if (target != from) onMove(from, target)
    }
}

@Composable
internal fun rememberListReorderState(listState: LazyListState): ListReorderState =
    remember(listState) { ListReorderState(listState) }

/** Przesuwa przeciągany wiersz za palcem i rysuje go nad pozostałymi. */
internal fun Modifier.reorderableRow(state: ListReorderState, index: Int): Modifier {
    val dragging = state.draggingIndex == index
    return zIndex(if (dragging) 1f else 0f).graphicsLayer { translationY = if (dragging) state.offset else 0f }
}

@Composable
internal fun ReorderHandle(state: ListReorderState, index: Int, onMove: (from: Int, to: Int) -> Unit) {
    val move by rememberUpdatedState(onMove)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(width = 40.dp, height = TouchTarget).pointerInput(state, index) {
            detectVerticalDragGestures(
                onDragStart = { state.start(index) },
                onVerticalDrag = { change, amount -> change.consume(); state.drag(amount) },
                onDragEnd = { state.finish { from, to -> move(from, to) } },
                onDragCancel = { state.cancel() },
            )
        },
    ) {
        Text("≡", color = LocalNutaPalette.current.muted, fontSize = 22.sp)
    }
}

/**
 * Klucze wierszy bez indeksu, żeby zmiana kolejności nie unieważniała wszystkich kolejnych wierszy.
 * Ten sam utwór może wystąpić na liście wielokrotnie (LazyColumn rzuca wyjątkiem przy
 * powtórzonym kluczu), więc numerujemy powtórzenia.
 */
internal fun trackListKeys(tracks: List<Track>): List<String> {
    val seen = mutableMapOf<String, Int>()
    return tracks.map { track ->
        val occurrence = seen.getOrElse(track.id) { 0 }
        seen[track.id] = occurrence + 1
        "track-${track.id}-$occurrence"
    }
}
