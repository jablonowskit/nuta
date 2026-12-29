package app.nuta.ui

import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import app.nuta.AppContainer
import app.nuta.core.logging.MemoryLogger
import app.nuta.core.models.PlayerState
import app.nuta.core.models.Playlist
import app.nuta.core.models.Track
import app.nuta.data.fake.FakeAudioPlayer
import app.nuta.domain.SignedOutSpotifyRepository
import app.nuta.settings.InMemoryPlaybackSettingsStore
import app.nuta.ui.screens.PlaylistDetails
import app.nuta.ui.theme.LocalNutaPalette
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertEquals

class PlaylistPlaybackTest {
    /** Stuknięcie utworu gra od niego dalej; powtórzony utwór nie cofa do pierwszego wystąpienia. */
    @Test
    fun tappingTrackQueuesWholePlaylistFromThatTrack() {
        val a = Track("a", "Pierwszy", listOf("X"), "", 200_000)
        val tracks = listOf(a, a.copy(id = "b", title = "Drugi"), a, a.copy(id = "c", title = "Ostatni"))
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        val logger = MemoryLogger(now = { "" })
        val player = FakeAudioPlayer(scope, logger)
        val container = AppContainer(SignedOutSpotifyRepository(), player, logger, playbackSettings = InMemoryPlaybackSettingsStore())
        val scene = ImageComposeScene(620, 300, Density(1f), coroutineContext = Dispatchers.Unconfined) {
            CompositionLocalProvider(LocalLoadCovers provides false, LocalPhoneLayout provides true) {
                MaterialTheme(colors = LocalNutaPalette.current.toColors()) {
                    Surface { PlaylistDetails(Playlist("p", "Lista", "", tracks), PlayerState(), container, {}, {}) }
                }
            }
        }
        try {
            repeat(3) { scene.render(it * 16_000_000L).close() }
            // nagłówek ok. 52 dp, wiersze po 64 dp („+” 48 dp i odstępy): trzeci wiersz
            scene.sendPointerEvent(PointerEventType.Press, Offset(250f, 212f))
            scene.sendPointerEvent(PointerEventType.Release, Offset(250f, 212f))
            repeat(5) { scene.render((it + 4) * 16_000_000L).close() }
            assertEquals(tracks, player.state.value.queue)
            assertEquals(2, player.state.value.currentIndex)
        } finally {
            scene.close()
            scope.cancel()
        }
    }
}
