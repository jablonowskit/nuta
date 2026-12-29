package app.nuta.ui

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import app.nuta.AppContainer
import app.nuta.core.logging.MemoryLogger
import app.nuta.data.fake.FakeAudioPlayer
import app.nuta.domain.SignedOutSpotifyRepository
import app.nuta.domain.SpotifyRepository
import app.nuta.settings.DataSource
import app.nuta.settings.InMemoryPlaybackSettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class SpotifyLoginPromptTest {
    private class CountingRepository : SpotifyRepository by SignedOutSpotifyRepository() {
        var homeCalls = 0
        override suspend fun getPlaylists() = emptyList<app.nuta.core.models.Playlist>().also { homeCalls++ }
    }

    /** Ile razy ekran Start zapytał źródło o playlisty. */
    private fun homeCalls(source: DataSource, signedOut: Boolean): Int = runBlocking {
        val logger = MemoryLogger(now = { "" })
        val repository = CountingRepository()
        val settings = InMemoryPlaybackSettingsStore().apply { update { it.copy(dataSource = source) } }
        val container = AppContainer(
            spotifyRepository = repository,
            audioPlayer = FakeAudioPlayer(this, logger),
            logger = logger,
            playbackSettings = settings,
            onSpotifyLogin = if (signedOut) ({}) else null,
        )
        val scene = ImageComposeScene(1280, 760, Density(1f), coroutineContext = Dispatchers.Unconfined) { NutaApp(container) }
        try {
            repeat(5) { scene.render(it * 16_000_000L).close() }
        } finally {
            scene.close()
        }
        repository.homeCalls
    }

    @Test
    fun `bez sesji Start nie pyta Spotify o playlisty`() = assertEquals(0, homeCalls(DataSource.SPOTIFY, signedOut = true))

    @Test
    fun `z sesją Start pobiera playlisty`() = assertEquals(1, homeCalls(DataSource.SPOTIFY, signedOut = false))

    @Test
    fun `brak sesji Spotify nie blokuje ListenBrainz`() = assertEquals(1, homeCalls(DataSource.LISTENBRAINZ, signedOut = true))
}
