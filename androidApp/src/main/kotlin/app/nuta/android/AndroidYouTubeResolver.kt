package app.nuta.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import app.nuta.core.logging.NutaLogger
import app.nuta.settings.PlaybackSettingsStore
import app.nuta.youtube.AudioFormatSelector
import app.nuta.youtube.InnerTubeResolver
import app.nuta.youtube.VideoMatchCache

/** Android: wspólny [InnerTubeResolver] z solverem w WebView i wyborem jakości zależnym od sieci. */
internal fun androidYouTubeResolver(
    logger: NutaLogger,
    settingsStore: PlaybackSettingsStore,
    context: Context,
    matches: VideoMatchCache,
): InnerTubeResolver {
    val solver = YtEjsSolver(context, logger)
    return InnerTubeResolver(logger, matches, solver = solver::solve) { formats ->
        val settings = settingsStore.settings.value
        val manager = runCatching { context.getSystemService(ConnectivityManager::class.java) }.getOrNull()
        AudioFormatSelector.select(
            formats = formats,
            quality = settings.quality,
            codec = settings.codec,
            unmeteredNetwork = manager?.let(::unmeteredNetwork),
            systemDataSaver = manager?.let(::systemDataSaver) ?: false,
        )
    }
}

/** Tylko dla trybu AUTO: na połączeniu limitowanym nie ciągniemy najwyższego bitrate. */
private fun unmeteredNetwork(manager: ConnectivityManager): Boolean? = runCatching {
    manager.getNetworkCapabilities(manager.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
}.getOrNull()

/**
 * Systemowe „oszczędzanie danych". WHITELISTED oznacza, że użytkownik zwolnił Nutę
 * z ograniczeń, więc nie schodzimy wtedy do najniższej jakości.
 */
private fun systemDataSaver(manager: ConnectivityManager): Boolean = runCatching {
    manager.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
}.getOrDefault(false)
