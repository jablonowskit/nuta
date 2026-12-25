package app.nuta.android

import app.nuta.update.AppUpdater
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.nuta.core.logging.LogLevel
import app.nuta.core.logging.MemoryLogger
import app.nuta.core.security.SecretValue
import app.nuta.likes.LikedLinks
import app.nuta.likes.LikedSync
import app.nuta.listenbrainz.ListenBrainzRepository
import app.nuta.listenbrainz.ListenBrainzScrobbler
import app.nuta.listenbrainz.PendingListens
import app.nuta.musicbrainz.MusicBrainzRepository
import app.nuta.domain.SpotifyRepository
import app.nuta.offline.OfflineFirstMediaService
import app.nuta.offline.OfflineLibrary
import app.nuta.player.CarLibrary
import app.nuta.player.QueueContinuation
import app.nuta.player.SleepTimer
import app.nuta.player.SleepTimerState
import app.nuta.resources.Res
import app.nuta.resources.nav_home
import app.nuta.resources.nav_liked
import app.nuta.resources.nav_playlists
import app.nuta.resources.offline_title
import app.nuta.settings.DataSource
import app.nuta.spotify.SpotifyWebToken
import app.nuta.ui.initPlatformBrowser
import app.nuta.youtube.SourceSelectingMediaService
import app.nuta.youtube.TrackVersions
import app.nuta.youtube.VideoMatchCache
import app.nuta.youtube.YouTubeMediaService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.compose.resources.getString
import java.io.File
import java.time.Instant

/**
 * Usługi o czasie życia procesu. Player i MediaController nie mogą należeć do Activity:
 * serwis odtwarzania (i kontrolki na ekranie blokady) żyją dłużej niż UI.
 */
object AppServices {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    @Volatile private var started = false
    /** Anulowany i tworzony od nowa przy każdym połączeniu — patrz connectController. */
    @Volatile private var scrobblerScope: CoroutineScope? = null
    @Volatile private var reconnectJob: Job? = null
    /** True od startu buildAsync do sukcesu/porażki — blokuje równoległy drugi connect. */
    @Volatile private var connecting = false
    @Volatile private var appContext: Context? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    lateinit var logger: MemoryLogger
        private set
    lateinit var playbackSettings: AndroidPlaybackSettingsStore
        private set
    /** Dla Settings: uszkodzony blob tokenu ListenBrainz — czytaj świeżo, nie cache'uj w Compose. */
    val listenBrainzTokenUnreadable: Boolean
        get() = if (::playbackSettings.isInitialized) playbackSettings.listenBrainzTokenUnreadable else false
    lateinit var youtubeMediaService: YouTubeMediaService
        private set
    lateinit var listenBrainzRepository: ListenBrainzRepository
        private set
    lateinit var offlineLibrary: OfflineLibrary
        private set
    lateinit var trackVersions: TrackVersions
        private set
    lateinit var carLibrary: CarLibrary
        private set
    lateinit var likedSync: LikedSync
        private set
    /** Jedna na proces: scrobbler powstaje od nowa przy każdym połączeniu z usługą. */
    private lateinit var pendingListens: PendingListens

    val audioPlayer = MutableStateFlow<Media3AudioPlayer?>(null)
    val playerConnectFailed = MutableStateFlow(false)
    /** Przeżywa przebudowy AppContainer w MainActivity; player zawsze aktualny po reconnect. */
    val sleepTimer = SleepTimer(player = { audioPlayer.value })
    /** Jeden na proces, żeby stan pobierania przetrwał przebudowę kontenera i obrót ekranu. */
    val appUpdater = AppUpdater(install = { url, onProgress ->
        ApkInstaller.install(checkNotNull(appContext) { "AppServices nie wystartował" }, url, onProgress)
    })
    /** Repozytorium bieżącego kontenera UI (zmienia się z sesją Spotify) — dla [QueueContinuation]. */
    @Volatile var repository: SpotifyRepository? = null
    lateinit var queueContinuation: QueueContinuation
        private set
    /** Emitowane przy powrocie sieci — UI odświeża listy (App.kt). Nie przy każdym onResume. */
    private val _networkResumed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val networkResumed: SharedFlow<Unit> = _networkResumed.asSharedFlow()
    /** Sesja Spotify unieważniona (401/403) — MainActivity zeruje token. */
    private val _spotifySessionInvalid = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val spotifySessionInvalid: SharedFlow<Unit> = _spotifySessionInvalid.asSharedFlow()

    @Synchronized
    fun start(context: Context) {
        if (started) return
        started = true
        appContext = context.applicationContext
        initPlatformBrowser(context)
        logger = MemoryLogger(now = { Instant.now().toString() }, initialLevel = LogLevel.DEBUG, jsonSink = { line -> Log.d("NutaLog", line) })
        val credentials = AndroidCredentialStore(context.getSharedPreferences("credentials-encrypted", Context.MODE_PRIVATE))
        playbackSettings = AndroidPlaybackSettingsStore(
            context.getSharedPreferences("playback-settings", Context.MODE_PRIVATE),
            credentials,
        )
        val listensPreferences = context.getSharedPreferences("listenbrainz-pending", Context.MODE_PRIVATE)
        pendingListens = PendingListens(
            playbackSettings, logger, scope,
            load = { listensPreferences.getString("listens", "").orEmpty() },
            save = { listensPreferences.edit().putString("listens", it).apply() },
        ).also { it.attach() }
        val matchPreferences = context.getSharedPreferences("youtube-matches", Context.MODE_PRIVATE)
        val matches = VideoMatchCache(
            load = { matchPreferences.getString("matches", "").orEmpty() },
            save = { matchPreferences.edit().putString("matches", it).apply() },
        )
        val youTube = androidYouTubeResolver(logger, playbackSettings, context.applicationContext, matches)
        trackVersions = TrackVersions(youTube, matches)
        val soundCloud = AndroidSoundCloudMediaService(logger, playbackSettings)
        val onlineMedia = SourceSelectingMediaService(playbackSettings, youTube, soundCloud, logger)
        // filesDir, nie cacheDir: system sam czyści cacheDir, gdy brakuje miejsca
        offlineLibrary = OfflineLibrary(
            directory = File(context.applicationContext.filesDir, "offline"),
            scope = scope,
            downloader = AndroidStreamDownloader(onlineMedia),
            networkAllowed = { isOnline(unmeteredOnly = playbackSettings.settings.value.downloadOnWifiOnly) },
            logger = logger,
        )
        youtubeMediaService = OfflineFirstMediaService(onlineMedia, offlineLibrary)
        val likedCache = SharedPreferencesLikedTracksCache(
            context.getSharedPreferences("listenbrainz-liked-cache", Context.MODE_PRIVATE),
        )
        listenBrainzRepository = ListenBrainzRepository(
            playbackSettings,
            MusicBrainzRepository(logger),
            logger,
            likedCache,
        )
        queueContinuation = QueueContinuation(playbackSettings, { repository ?: listenBrainzRepository }, logger).also {
            it.attach(audioPlayer, scope)
        }
        val spotifySession = context.getSharedPreferences("spotify-session", Context.MODE_PRIVATE)
        val spotifyCache = context.getSharedPreferences("spotify-playlists-cache", Context.MODE_PRIVATE)
        carLibrary = CarLibrary(
            repository = {
                if (playbackSettings.settings.value.dataSource == DataSource.LISTENBRAINZ) listenBrainzRepository
                else SpotifyAndroidRepository(storedSpotifyToken(spotifySession), logger, spotifyCache)
            },
            downloaded = { offlineLibrary.state.value.saved.map { it.track } },
            folderTitle = { id ->
                getString(when (id) {
                    CarLibrary.PlaylistsId -> Res.string.nav_playlists
                    CarLibrary.LikedId -> Res.string.nav_liked
                    CarLibrary.DownloadedId -> Res.string.offline_title
                    else -> Res.string.nav_home
                })
            },
        )
        val linkPreferences = context.getSharedPreferences("liked-links", Context.MODE_PRIVATE)
        likedSync = LikedSync(
            scope, playbackSettings,
            LikedLinks(
                load = { linkPreferences.getString("links", "").orEmpty() },
                save = { linkPreferences.edit().putString("links", it).apply() },
            ),
            logger, listenBrainzRepository,
        ) {
            storedSpotifyToken(spotifySession)?.let { token ->
                // odrzucony token nie może wracać z pamięci do końca swojej ważności
                SpotifyAndroidRepository(token, logger, spotifyCache, onSessionInvalid = { spotifySession.edit().remove("accessToken").apply() })
            }
        }
        registerNetworkCallback(context.applicationContext)
        connectController(context.applicationContext, attempt = 0)
    }

    /**
     * Usługa świadomie się zamyka (apka zamknięta z ostatnich przy pauzie). Ten kontroler
     * trzymał ją przy życiu — stopSelf() nie niszczy usługi, dopóki ktoś jest do niej podpięty,
     * a onDisconnected od razu łączyło ponownie. Do następnego onResume nie wracamy.
     */
    @Volatile private var shutDown = false

    fun releaseForShutdown() {
        shutDown = true
        reconnectJob?.cancel()
        reconnectJob = null
        clearPlayer(releaseController = true)
    }

    /** Ręczne ponowienie po trwałym błędzie connect albo z onResume / NetworkCallback. */
    fun retryConnect(context: Context? = null) {
        val ctx = context?.applicationContext ?: appContext ?: return
        shutDown = false
        if (!started) {
            start(ctx)
            return
        }
        if (audioPlayer.value != null) return
        if (isConnectInFlight()) return
        playerConnectFailed.value = false
        logger.info("Playback", "retry_connect", "Ponawiam połączenie z usługą odtwarzania")
        scheduleReconnect(ctx, attempt = 0)
    }

    /** Bez MainActivity, która pilnuje sesji tylko w trybie Spotify: dla samochodu i synchronizacji ulubionych. */
    private suspend fun storedSpotifyToken(preferences: SharedPreferences): SpotifyWebToken? {
        val saved = preferences.getString("accessToken", null)
        val expiresAt = preferences.getLong("expiresAt", 0L)
        if (!saved.isNullOrBlank() && expiresAt > System.currentTimeMillis() + SpotifyAndroidRepository.TokenExpiryMarginMs) {
            return SpotifyWebToken(SecretValue.of(saved), expiresAt)
        }
        return try {
            fetchSpotifyToken(logger).also { token ->
                token.value.use { preferences.edit().putString("accessToken", it).putLong("expiresAt", token.expiresAtMs).apply() }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logger.warn("SpotifySession", "stored_session_failed", "Nie udało się odtworzyć sesji Spotify", fields = mapOf("reason" to (error::class.simpleName ?: "unknown")))
            null
        }
    }

    /** Player do żądań z samochodu; łączy się ponownie, gdy aplikację wcześniej zamknięto. */
    suspend fun awaitPlayer(): Media3AudioPlayer {
        audioPlayer.value?.let { return it }
        withContext(Dispatchers.Main) { retryConnect() }
        return withTimeout(PLAYER_WAIT_MS) { audioPlayer.filterNotNull().first() }
    }

    fun notifySpotifySessionInvalid() {
        _spotifySessionInvalid.tryEmit(Unit)
    }

    fun isReconnectInProgress(): Boolean = isConnectInFlight()

    private fun isConnectInFlight(): Boolean =
        connecting || reconnectJob?.isActive == true

    /**
     * Łączy się z usługą odtwarzania i — co najważniejsze — obsługuje rozłączenie. Wcześniej nic
     * go nie wykrywało: po ubiciu usługi przez system `audioPlayer` wskazywał na martwy kontroler,
     * a `started = true` blokowało ponowną inicjalizację, więc play/seek szły w próżnię, a UI
     * pokazywało stan sprzed rozłączenia — bez żadnego komunikatu. Po rozłączeniu zwalniamy
     * kontroler i łączymy się ponownie, żeby odtwarzanie dało się wznowić bez restartu apki.
     */
    private fun connectController(context: Context, attempt: Int) {
        if (connecting) return
        connecting = true
        val sessionToken = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, sessionToken)
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) {
                    logger.warn("Playback", "controller_disconnected", "Usługa odtwarzania rozłączona — łączę ponownie")
                    // Kontroler już się rozłącza — wrapper nie może wołać controller.release() drugi raz.
                    clearPlayer(releaseController = false)
                    if (!shutDown) scheduleReconnect(context, attempt = 0)
                }
            })
            .buildAsync()
        future.addListener({
            runCatching { future.get() }
                .onSuccess { controller ->
                    playerConnectFailed.value = false
                    reconnectJob?.cancel()
                    reconnectJob = null
                    // Najpierw zwolnij poprzedni wrapper+kontroler, dopiero potem buduj nowy
                    // (inaczej previous.release() czyści bridge ustawiony w init nowego playera).
                    clearPlayer(releaseController = true)
                    val player = Media3AudioPlayer(
                        controller,
                        scope,
                        youtubeMediaService,
                        logger,
                        context.getSharedPreferences("playback-queue", Context.MODE_PRIVATE),
                        playbackSettings,
                        PlaybackWakeLock(context),
                        offlineLibrary,
                        isOnline = { isOnline(unmeteredOnly = false) },
                        gaplessAllowed = sleepTimer.state.map { it != SleepTimerState.EndOfTrack },
                    )
                    audioPlayer.value = player
                    connecting = false
                    scrobblerScope?.cancel()
                    val attachScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
                    scrobblerScope = attachScope
                    ListenBrainzScrobbler(playbackSettings, logger, pendingListens).attach(player, attachScope)
                }
                .onFailure { error ->
                    connecting = false
                    logger.error("Playback", "controller_connect_failed", "Nie udało się połączyć z usługą odtwarzania", throwable = error)
                    if (attempt < MAX_CONNECT_ATTEMPTS - 1) {
                        scheduleReconnect(context, attempt + 1)
                    } else {
                        playerConnectFailed.value = true
                    }
                }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun clearPlayer(releaseController: Boolean) {
        val previous = audioPlayer.value
        audioPlayer.value = null
        previous?.release(releaseController = releaseController)
    }

    @Synchronized
    private fun scheduleReconnect(context: Context, attempt: Int) {
        if (reconnectJob?.isActive == true || connecting) return
        reconnectJob = scope.launch {
            if (attempt > 0) delay((CONNECT_RETRY_BASE_MS * (1L shl (attempt - 1))).coerceAtMost(CONNECT_RETRY_MAX_MS))
            connectController(context, attempt)
            reconnectJob = null
        }
    }

    /** Przy błędzie odczytu zakładamy, że sieć jest — najwyżej żądanie się nie uda. */
    private fun isOnline(unmeteredOnly: Boolean): Boolean = runCatching {
        val cm = appContext?.getSystemService(ConnectivityManager::class.java) ?: return@runCatching true
        val capabilities = cm.getNetworkCapabilities(cm.activeNetwork) ?: return@runCatching false
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            (!unmeteredOnly || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }.getOrDefault(!unmeteredOnly)

    private fun registerNetworkCallback(context: Context) {
        if (networkCallback != null) return
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            // Przy zablokowanym ekranie system potrafi odciąć aplikację od działającej sieci — wtedy
            // po odblokowaniu nie ma onAvailable, jest tylko ta zmiana.
            private var blocked = false
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                val unblocked = this.blocked && !blocked
                this.blocked = blocked
                if (unblocked) onAvailable(network)
            }

            override fun onAvailable(network: Network) {
                logger.info("Playback", "network_available", "Sieć dostępna — sygnał odświeżenia")
                _networkResumed.tryEmit(Unit)
                // onAvailable przychodzi, zanim sieć stanie się domyślną — od razu isOnline widziałoby poprzednią
                scope.launch { delay(NETWORK_SETTLE_MS); offlineLibrary.resume(); pendingListens.flush() }
                if (audioPlayer.value == null && !shutDown) retryConnect(context)
            }
        }
        networkCallback = callback
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { cm.registerNetworkCallback(request, callback) }
            .onFailure { logger.warn("Playback", "network_callback_failed", "Nie zarejestrowano NetworkCallback", fields = mapOf("reason" to (it.message ?: "unknown"))) }
    }

    private const val PLAYER_WAIT_MS = 10_000L
    private const val NETWORK_SETTLE_MS = 2_000L
    private const val MAX_CONNECT_ATTEMPTS = 5
    private const val CONNECT_RETRY_BASE_MS = 500L
    private const val CONNECT_RETRY_MAX_MS = 8_000L
}
