package app.nuta.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import app.nuta.AppContainer
import app.nuta.core.logging.MemoryLogger
import app.nuta.core.models.PlayerState
import app.nuta.core.models.PlayerStatus
import app.nuta.core.models.Track
import app.nuta.data.fake.FakeAudioPlayer
import app.nuta.domain.SignedOutSpotifyRepository
import app.nuta.player.SimilarState
import app.nuta.settings.InMemoryPlaybackSettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NowPlayingScreenTest {
    private val track = Track("1", "Unbelievable", listOf("EMF"), "Schubert Dip", 210_000)
    private val state = PlayerState(PlayerStatus.PAUSED, listOf(track, track.copy(id = "2", title = "Lies")), 0, positionMs = 70_000)

    /** Rysuje ekran w każdym układzie; obrazy zostają w build/ui-preview do obejrzenia. */
    private fun render(name: String, width: Int, height: Int, view: NowPlayingView, action: (ImageComposeScene) -> Unit = {}): Int = runBlocking {
        var closed = 0
        val logger = MemoryLogger(now = { "" })
        val container = AppContainer(
            spotifyRepository = SignedOutSpotifyRepository(),
            audioPlayer = FakeAudioPlayer(this, logger),
            logger = logger,
            playbackSettings = InMemoryPlaybackSettingsStore(),
        )
        val scene = ImageComposeScene(width, height, Density(1f), coroutineContext = Dispatchers.Unconfined) {
            CompositionLocalProvider(LocalLoadCovers provides false) {
                androidx.compose.material.MaterialTheme(colors = app.nuta.ui.theme.LocalNutaPalette.current.toColors()) {
                    androidx.compose.material.Surface {
                        NowPlayingScreen(state, container, SimilarState(), {}, true, false, {}, view, {}, true, onClose = { closed++ })
                    }
                }
            }
        }
        try {
            repeat(3) { scene.render(it * 16_000_000L).close() }
            action(scene)
            val image = scene.render(64_000_000L)
            File("build/ui-preview").apply { mkdirs() }.resolve("$name.png").writeBytes(image.encodeToData()!!.bytes)
            image.close()
        } finally {
            scene.close()
        }
        closed
    }

    @Test
    fun `renders every view in both orientations`() {
        NowPlayingView.entries.filter { it != NowPlayingView.LYRICS }.forEach { view ->
            render("$view-portrait", 360, 740, view)
            render("$view-landscape", 740, 330, view)
        }
    }

    @Test
    fun `dragging the cassette down closes the screen`() {
        val closed = render("drag", 360, 740, NowPlayingView.COVER) { scene ->
            scene.sendPointerEvent(PointerEventType.Press, Offset(180f, 200f))
            for (y in 220..400 step 20) scene.sendPointerEvent(PointerEventType.Move, Offset(180f, y.toFloat()))
            scene.sendPointerEvent(PointerEventType.Release, Offset(180f, 400f))
        }
        assertEquals(1, closed)
    }

    @Test
    fun `cover label stays inside the cassette and turns with it`() {
        val flat = Size(1600f, 1000f)
        val lying = cassetteLabelRect(flat, upright = false)
        val standing = cassetteLabelRect(flat, upright = true)

        assertTrue(lying.left > 0f && lying.right < flat.width && lying.top > 0f && lying.bottom < flat.height)
        assertTrue(standing.left > 0f && standing.right < flat.height && standing.top > 0f && standing.bottom < flat.width)
        assertEquals(lying.width, standing.height, 0.1f)
        // Góra naklejki po obrocie w prawo jest bliżej prawej krawędzi.
        assertTrue(flat.height - standing.right < standing.left)
    }
}
