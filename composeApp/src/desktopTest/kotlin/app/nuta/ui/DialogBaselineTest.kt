package app.nuta.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.AlertDialog
import androidx.compose.material.Text
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DialogBaselineTest {
    /** Położenia listy w oknie dialogu po kolejnych małych przewinięciach. */
    private fun listPositions(content: Modifier): Set<Float> = runBlocking {
        val state = LazyListState()
        val positions = mutableSetOf<Float>()
        var y = Float.NaN
        val scene = ImageComposeScene(500, 800, coroutineContext = Dispatchers.Unconfined) {
            AlertDialog(
                onDismissRequest = {},
                title = { Text("Wersja") },
                text = {
                    Column(content) {
                        LazyColumn(Modifier.fillMaxWidth().height(320.dp).onGloballyPositioned { y = it.positionInRoot().y }, state) {
                            items(40) { Column(Modifier.padding(8.dp)) { Text("Film $it"); Text("kanał") } }
                        }
                    }
                },
                buttons = {},
            )
        }
        try {
            var time = 0L
            fun frame() = repeat(3) { time += 16_000_000; scene.render(time).close() }
            frame()
            repeat(20) {
                state.dispatchRawDelta(7f)
                frame()
                positions += y
            }
            assertTrue(state.firstVisibleItemIndex > 0, "lista się nie przewinęła")
        } finally {
            scene.close()
        }
        positions
    }

    @Test
    fun scrollingListDoesNotMoveDialogContent() {
        assertTrue(listPositions(Modifier).size > 1, "AlertDialog sam trzyma treść w miejscu — fixedDialogBaseline jest zbędne")
        assertEquals(1, listPositions(Modifier.fixedDialogBaseline()).size)
    }
}
