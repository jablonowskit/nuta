package app.nuta.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import app.nuta.AppContainer
import app.nuta.core.logging.MemoryLogger
import app.nuta.data.fake.FakeAudioPlayer
import app.nuta.domain.SignedOutSpotifyRepository
import app.nuta.settings.InMemoryPlaybackSettingsStore
import app.nuta.ui.screens.CompactSettingsScreen
import app.nuta.ui.screens.SettingsSection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class CompactSettingsScreenTest {
    /** Rysuje menu albo grupę (obraz w build/ui-preview), dotyka [tapY] i zwraca otwartą grupę. */
    private fun render(name: String, start: SettingsSection?, tapY: Float? = null): SettingsSection? = runBlocking {
        var section by mutableStateOf(start)
        val logger = MemoryLogger(now = { "" })
        val container = AppContainer(
            spotifyRepository = SignedOutSpotifyRepository(),
            audioPlayer = FakeAudioPlayer(this, logger),
            logger = logger,
            playbackSettings = InMemoryPlaybackSettingsStore(),
        )
        val scene = ImageComposeScene(360, 740, Density(1f), coroutineContext = Dispatchers.Unconfined) {
            CompositionLocalProvider(LocalLoadCovers provides false) {
                androidx.compose.material.MaterialTheme(colors = app.nuta.ui.theme.LocalNutaPalette.current.toColors()) {
                    androidx.compose.material.Surface { CompactSettingsScreen(container, section, { section = it }) }
                }
            }
        }
        try {
            repeat(3) { scene.render(it * 16_000_000L).close() }
            if (tapY != null) {
                scene.sendPointerEvent(PointerEventType.Press, Offset(150f, tapY))
                scene.sendPointerEvent(PointerEventType.Release, Offset(150f, tapY))
            }
            val image = scene.render(64_000_000L)
            File("build/ui-preview").apply { mkdirs() }.resolve("$name.png").writeBytes(image.encodeToData()!!.bytes)
            image.close()
        } finally {
            scene.close()
        }
        section
    }

    @Test
    fun menuOpensTheTappedGroup() {
        assertEquals(null, render("ustawienia-menu", null))
        assertEquals(SettingsSection.APPEARANCE, render("ustawienia-menu-dotkniecie", null, tapY = 30f))
    }

    @Test
    fun everyGroupRenders() = SettingsSection.entries.forEach { assertEquals(it, render("ustawienia-${it.name.lowercase()}", it)) }
}
