package app.nuta.youtube

import app.nuta.core.logging.NutaLogger
import app.nuta.settings.PlaybackSettingsStore

/** Desktop: wspólny [InnerTubeResolver] bez solvera JS — formaty, które go wymagają, są pomijane. */
fun nutaYouTubeResolver(logger: NutaLogger, settingsStore: PlaybackSettingsStore, matches: VideoMatchCache) =
    InnerTubeResolver(logger, matches) { formats ->
        val settings = settingsStore.settings.value
        AudioFormatSelector.select(formats, settings.quality, settings.codec)
    }
