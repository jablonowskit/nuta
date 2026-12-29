package app.nuta

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.nuta.core.logging.LogLevel
import app.nuta.core.logging.MemoryLogger
import app.nuta.domain.DataSourceSelectingRepository
import app.nuta.domain.SignedOutSpotifyRepository
import app.nuta.domain.SpotifyRepository
import app.nuta.data.FileLikedTracksCache
import app.nuta.data.TextFileStore
import app.nuta.likes.LikedLinks
import app.nuta.likes.LikedSync
import app.nuta.listenbrainz.ListenBrainzRepository
import app.nuta.listenbrainz.ListenBrainzScrobbler
import app.nuta.listenbrainz.PendingListens
import app.nuta.musicbrainz.MusicBrainzRepository
import app.nuta.player.MpvAudioPlayer
import app.nuta.player.QueueContinuation
import app.nuta.platform.RotatingJsonLogSink
import app.nuta.spotify.SpotifyLoginPrototype
import app.nuta.spotify.SpotifyTestTokenStore
import app.nuta.spotify.SpotifyWebSearchRepository
import app.nuta.settings.DataSource
import app.nuta.settings.FilePlaybackSettingsStore
import app.nuta.soundcloud.NutaSoundCloudMediaService
import app.nuta.youtube.SourceSelectingMediaService
import app.nuta.youtube.TrackVersions
import app.nuta.youtube.VideoMatchCache
import app.nuta.youtube.nutaYouTubeResolver
import app.nuta.ui.NutaApp
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import java.awt.Taskbar
import java.time.Instant
import javax.imageio.ImageIO

private fun nutaWindowIcons(): List<java.awt.Image> =
    listOf(16, 32, 48, 256).mapNotNull { size ->
        Thread.currentThread().contextClassLoader.getResourceAsStream("icons/nuta-$size.png")?.use(ImageIO::read)
    }

fun main() {
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    val sink = RotatingJsonLogSink()
    val configuredLevel = runCatching { LogLevel.valueOf(System.getenv("NUTA_LOG_LEVEL") ?: "DEBUG") }.getOrDefault(LogLevel.DEBUG)
    val logger = MemoryLogger(
        now = { Instant.now().toString() },
        initialLevel = configuredLevel,
        jsonSink = { line -> println(line); sink.write(line) },
    )
    // Jedna instancja dzielona przez UI i resolver strumienia — inaczej suwaki jakości/kodeka
    // zapisywałyby się do innego obiektu niż ten, który czyta wybór formatu.
    // FilePlaybackSettingsStore zamiast InMemoryPlaybackSettingsStore od 19.09.2026 — zgłoszone:
    // użytkownik musiał wpisywać username/token ListenBrainz od nowa po każdym uruchomieniu
    // desktopu, bo poprzedni store żył wyłącznie w pamięci procesu.
    val playbackSettings = FilePlaybackSettingsStore(scope, logger)
    val matchFile = TextFileStore("youtube-matches.txt")
    val matches = VideoMatchCache(matchFile::load, matchFile::save)
    val youTube = nutaYouTubeResolver(logger, playbackSettings, matches)
    val trackVersions = TrackVersions(youTube, matches)
    val youtubeMediaService = SourceSelectingMediaService(
        playbackSettings,
        youTube,
        NutaSoundCloudMediaService(logger, playbackSettings),
        logger,
    )
    val audioPlayer = MpvAudioPlayer(scope, youtubeMediaService, logger, playbackSettings)
    val musicBrainzRepository = MusicBrainzRepository(logger)
    val listenBrainzRepository = ListenBrainzRepository(
        playbackSettings,
        musicBrainzRepository,
        logger,
        FileLikedTracksCache(),
    )
    // Scrobblowanie sam sprawdza dataSource przy każdym utworze, więc podłączamy je raz na
    // starcie niezależnie od aktualnie wybranego źródła danych.
    val pendingFile = TextFileStore("pending-listens.txt")
    val pendingListens = PendingListens(playbackSettings, logger, scope, pendingFile::load, pendingFile::save)
    pendingListens.attach()
    // Desktop nie dostaje sygnału o powrocie sieci, więc zaległości próbujemy co kilka minut.
    scope.launch { while (true) { delay(5 * 60_000L); if (pendingListens.size > 0) pendingListens.flush() } }
    ListenBrainzScrobbler(playbackSettings, logger, pendingListens).attach(audioPlayer, scope)
    val tokenStore = SpotifyTestTokenStore(logger)
    val restoredToken = tokenStore.load()
    // Kontener podmienia się po zalogowaniu do Spotify — getter zawsze bierze bieżące repozytorium.
    var currentRepository: SpotifyRepository? = null
    val queueContinuation = QueueContinuation(playbackSettings, { currentRepository }, logger)
    queueContinuation.attach(flowOf(audioPlayer), scope)
    var currentSpotify: SpotifyRepository? = restoredToken?.let { SpotifyWebSearchRepository(it, logger) }
    val linkFile = TextFileStore("liked-links.txt")
    val likedSync = LikedSync(scope, playbackSettings, LikedLinks(linkFile::load, linkFile::save), logger, listenBrainzRepository) { currentSpotify }
    val container = AppContainer(
        spotifyRepository = DataSourceSelectingRepository(
            playbackSettings,
            currentSpotify ?: SignedOutSpotifyRepository(),
            listenBrainzRepository,
        ),
        audioPlayer = audioPlayer,
        logger = logger,
        youtubeMediaService = youtubeMediaService,
        playbackSettings = playbackSettings,
        queueContinuation = queueContinuation,
        trackVersions = trackVersions,
        likedSync = likedSync,
    )
    currentRepository = container.spotifyRepository

    val shortcuts = PlayerShortcuts(audioPlayer, scope, logger)

    application {
        Window(
            onCloseRequest = {
                logger.info("Application", "app_stopped", "Zamknięto Nuta Linux GUI")
                playbackSettings.flush()
                scope.cancel()
                exitApplication()
            },
            title = "Nuta — Linux GUI",
            state = rememberWindowState(width = 1280.dp, height = 760.dp),
            onPreviewKeyEvent = shortcuts::onKeyEvent,
        ) {
            val windowIcons = remember { nutaWindowIcons() }
            LaunchedEffect(windowIcons) {
                if (windowIcons.isEmpty()) return@LaunchedEffect
                window.setIconImages(windowIcons)
                if (Taskbar.isTaskbarSupported()) {
                    val taskbar = Taskbar.getTaskbar()
                    if (taskbar.isSupported(Taskbar.Feature.ICON_IMAGE)) {
                        runCatching { taskbar.setIconImage(windowIcons.last()) }
                    }
                }
            }
            // Przy starcie próbujemy odtworzyć sesję utrwaloną w profilu WebView.
            var showSpotifyLogin by remember { mutableStateOf(restoredToken == null) }
            var activeContainer by remember { mutableStateOf(
                // Po zamknięciu okna logowania bez zalogowania można je otworzyć ponownie z ekranu Start.
                if (restoredToken == null) container.copy(onSpotifyLogin = { showSpotifyLogin = true }) else container,
            ) }
            var tokenExpiresAtMs by remember { mutableStateOf(restoredToken?.expiresAtMs) }
            var refreshingSession by remember { mutableStateOf(false) }
            // Jak na Androidzie: logowanie i odświeżanie tokenu tylko w trybie Spotify — w trybie
            // ListenBrainz okno logowania zasłaniało aplikację przy starcie i co ~55 minut.
            val spotifyMode = playbackSettings.settings.collectAsState().value.dataSource == DataSource.SPOTIFY

            LaunchedEffect(tokenExpiresAtMs, spotifyMode) {
                if (!spotifyMode) return@LaunchedEffect
                val expiry = tokenExpiresAtMs ?: return@LaunchedEffect
                val refreshAt = expiry - 5 * 60_000L
                val waitMs = (refreshAt - System.currentTimeMillis()).coerceAtLeast(0L)
                delay(waitMs)
                refreshingSession = true
                logger.info(
                    "SpotifySession",
                    "token_refresh_started",
                    "Rozpoczęto automatyczne odświeżanie tokenu Spotify",
                    fields = mapOf("trigger" to "expiry_margin"),
                )
                showSpotifyLogin = true
            }
            if (showSpotifyLogin && spotifyMode) {
                SpotifyLoginPrototype(
                    logger = logger,
                    onSessionDetected = { token ->
                        tokenStore.save(token)
                        val spotify = SpotifyWebSearchRepository(token, logger)
                        currentSpotify = spotify
                        activeContainer = AppContainer(
                            spotifyRepository = DataSourceSelectingRepository(
                                playbackSettings,
                                spotify,
                                listenBrainzRepository,
                            ),
                            audioPlayer = container.audioPlayer,
                            logger = logger,
                            youtubeMediaService = container.youtubeMediaService,
                            // bez tego nowy kontener dostawał świeży store i ustawienia
                            // odtwarzania resetowały się przy każdym odświeżeniu tokenu
                            playbackSettings = playbackSettings,
                            sleepTimer = container.sleepTimer,
                            queueContinuation = queueContinuation,
                            trackVersions = trackVersions,
                            likedSync = likedSync,
                        )
                        currentRepository = activeContainer.spotifyRepository
                        tokenExpiresAtMs = token.expiresAtMs
                        showSpotifyLogin = false
                        if (refreshingSession) {
                            refreshingSession = false
                            logger.info("SpotifySession", "token_refresh_completed", "Odświeżono token Spotify")
                        } else {
                            logger.info("SpotifySession", "session_activated", "Aktywowano sesję Spotify dla wyszukiwania")
                        }
                    },
                    onClose = {
                        showSpotifyLogin = false
                        if (refreshingSession) {
                            refreshingSession = false
                            logger.warn("SpotifySession", "token_refresh_cancelled", "Anulowano odświeżanie tokenu Spotify")
                        }
                    },
                )
            } else {
                NutaApp(activeContainer)
            }
        }
    }
}
