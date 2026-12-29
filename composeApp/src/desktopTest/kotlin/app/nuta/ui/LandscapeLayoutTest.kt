package app.nuta.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.nuta.core.models.Destination
import app.nuta.core.models.Track
import app.nuta.ui.screens.isLowPane
import app.nuta.ui.theme.LocalNutaPalette
import kotlinx.coroutines.Dispatchers
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LandscapeLayoutTest {
    @Test
    fun sideTabsOnlyOnLowWideScreens() {
        assertTrue(useSideTabs(730.dp, 330.dp))
        assertFalse(useSideTabs(360.dp, 700.dp))
        // telefon w pionie z otwartą klawiaturą
        assertFalse(useSideTabs(360.dp, 340.dp))
        // zwężone okno na komputerze
        assertFalse(useSideTabs(900.dp, 700.dp))
    }

    @Test
    fun shortPlaylistHeaderOnlyInLowPane() {
        assertTrue(isLowPane(610.dp, 250.dp))
        assertFalse(isLowPane(340.dp, 300.dp))
        assertFalse(isLowPane(700.dp, 600.dp))
    }

    @Test
    fun unknownLengthIsBlank() {
        assertEquals("", formatTrackLength(0))
        assertEquals("3:05", formatTrackLength(185_000))
    }

    /** W szerokim wierszu na telefonie zostaje jeden duży „+”, trafiany także przy krawędzi. */
    @Test
    fun wideTrackRowHasOneLargeButtonOnPhone() {
        assertEquals("queue", tapRowEdge(phone = true))
        assertEquals("play", tapRowEdge(phone = false))
    }

    private fun tapRowEdge(phone: Boolean): String {
        var hit = "none"
        val track = Track("1", "Tytuł", listOf("Wykonawca"), album = "Album", durationMs = 0)
        val scene = ImageComposeScene(620, 64, Density(1f), coroutineContext = Dispatchers.Unconfined) {
            MaterialTheme(colors = LocalNutaPalette.current.toColors()) {
                CompositionLocalProvider(LocalPhoneLayout provides phone) {
                    TrackRow(track, active = false, onPlay = { hit = "play" }, titleAction = { TrackPlayButton { hit = "play" } }, subtitleAction = { TrackQueueButton { hit = "queue" } })
                }
            }
        }
        try {
            scene.render(0).close()
            // 12 dp odstępu wiersza + 36 dp: w polu 48 dp, poza polem 24 dp
            scene.sendPointerEvent(PointerEventType.Press, Offset(572f, 20f))
            scene.sendPointerEvent(PointerEventType.Release, Offset(572f, 20f))
            repeat(5) { scene.render((it + 1) * 16_000_000L).close() }
        } finally {
            scene.close()
        }
        return hit
    }

    /** Dotyka środkowej zakładki z boku; obraz zostaje w build/ui-preview. */
    @Test
    fun sideTabsSwitchScreens() {
        var selected by mutableStateOf(Destination.STATS)
        val scene = ImageComposeScene(88, 276, Density(1f), coroutineContext = Dispatchers.Unconfined) {
            MaterialTheme(colors = LocalNutaPalette.current.toColors()) {
                Surface(Modifier.fillMaxSize()) { SideNavigation(selected) { selected = it } }
            }
        }
        try {
            scene.render(0).close()
            scene.sendPointerEvent(PointerEventType.Press, Offset(44f, 138f))
            scene.sendPointerEvent(PointerEventType.Release, Offset(44f, 138f))
            repeat(30) { scene.render((it + 1) * 16_000_000L).close() }
            val image = scene.render(600_000_000L)
            File("build/ui-preview").apply { mkdirs() }.resolve("zakladki-z-boku.png").writeBytes(image.encodeToData()!!.bytes)
            image.close()
        } finally {
            scene.close()
        }
        assertEquals(Destination.SEARCH, selected)
    }
}
