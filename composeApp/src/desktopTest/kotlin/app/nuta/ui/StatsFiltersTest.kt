package app.nuta.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import app.nuta.listenbrainz.StatsKind
import app.nuta.listenbrainz.StatsRange
import app.nuta.ui.screens.StatsFilters
import app.nuta.ui.theme.LocalNutaPalette
import kotlinx.coroutines.Dispatchers
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class StatsFiltersTest {
    /** Na telefonie dotyka pierwszej listy i jej drugiej pozycji; obrazy zostają w build/ui-preview. */
    @Test
    fun compactMenuChangesTheChoice() {
        var mine by mutableStateOf(true)
        val scene = ImageComposeScene(336, 300, Density(1f), coroutineContext = Dispatchers.Unconfined) {
            MaterialTheme(colors = LocalNutaPalette.current.toColors()) {
                Surface(Modifier.fillMaxSize()) {
                    Column { StatsFilters(true, mine, { mine = it }, StatsKind.ARTISTS, {}, StatsRange.MONTH, {}) }
                }
            }
        }
        var frame = 0L
        fun draw(name: String) {
            repeat(30) { scene.render(frame++ * 16_000_000L).close() }
            val image = scene.render(frame++ * 16_000_000L)
            File("build/ui-preview").apply { mkdirs() }.resolve("$name.png").writeBytes(image.encodeToData()!!.bytes)
            image.close()
        }
        fun tap(x: Float, y: Float) {
            scene.sendPointerEvent(PointerEventType.Press, Offset(x, y))
            scene.sendPointerEvent(PointerEventType.Release, Offset(x, y))
        }
        try {
            draw("statystyki-filtry")
            tap(30f, 24f)
            draw("statystyki-filtry-lista")
            tap(30f, 48f + 8f + 48f + 24f)
            draw("statystyki-filtry-po-wyborze")
        } finally {
            scene.close()
        }
        assertEquals(false, mine)
    }
}
