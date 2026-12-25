package app.nuta.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.Button
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.nuta.AppContainer
import app.nuta.domain.DataSourceSelectingRepository
import app.nuta.core.security.SecretValue
import app.nuta.resources.Res
import app.nuta.resources.playback_connect_failed
import app.nuta.resources.retry
import app.nuta.settings.DataSource
import app.nuta.spotify.SpotifyWebToken
import app.nuta.spotify.restoreSpotifySession
import app.nuta.ui.NutaApp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppServices.start(applicationContext)
        val logger = AppServices.logger
        val playbackSettings = AppServices.playbackSettings
        val youtubeMediaService = AppServices.youtubeMediaService
        val preferences = getSharedPreferences("spotify-session", MODE_PRIVATE)
        val restoredToken = preferences.getString("accessToken", null)?.let { value ->
            val expiry = preferences.getLong("expiresAt", 0L)
            if (expiry > System.currentTimeMillis() + SpotifyAndroidRepository.TokenExpiryMarginMs) {
                SpotifyWebToken(SecretValue.of(value), expiry)
            } else null
        }
        setContent {
            val player by AppServices.audioPlayer.collectAsState()
            val connectFailed by AppServices.playerConnectFailed.collectAsState()
            val activePlayer = player
            if (activePlayer == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (connectFailed) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                            modifier = Modifier.padding(24.dp),
                        ) {
                            Text(stringResource(Res.string.playback_connect_failed))
                            Spacer(Modifier.height(16.dp))
                            Button(onClick = { AppServices.retryConnect(applicationContext) }) {
                                Text(stringResource(Res.string.retry))
                            }
                        }
                    } else {
                        CircularProgressIndicator()
                    }
                }
                return@setContent
            }
            val settings by playbackSettings.settings.collectAsState()
            var token by remember { mutableStateOf(restoredToken) }
            // Ekran logowania dopiero, gdy Spotify odrzuci zapamiętaną sesję. Wcześniej wystarczał
            // wygasły token (ważny godzinę), więc start bez sieci więził na logowaniu, bez dostępu
            // do pobranych utworów.
            var loginRequired by remember { mutableStateOf(false) }
            var startupPending by remember { mutableStateOf(settings.dataSource == DataSource.SPOTIFY && restoredToken == null) }
            var refreshedAtMs by remember { mutableStateOf(0L) }
            val storeToken: (SpotifyWebToken) -> Unit = { session ->
                session.value.use { value ->
                    preferences.edit().putString("accessToken", value).putLong("expiresAt", session.expiresAtMs).apply()
                }
                refreshedAtMs = System.currentTimeMillis()
                loginRequired = false
                token = session
            }
            LaunchedEffect(Unit) { delay(StartupWaitMs); startupPending = false }
            LaunchedEffect(token == null, settings.dataSource, loginRequired) {
                if (settings.dataSource != DataSource.SPOTIFY || token != null || loginRequired) return@LaunchedEffect
                val restored = restoreSpotifySession(
                    fetch = { fetchSpotifyToken(logger) },
                    onUnavailable = { error ->
                        startupPending = false
                        logger.warn("SpotifySession", "session_restore_postponed", "Nie udało się odtworzyć sesji Spotify — ponowię", fields = mapOf("reason" to (error::class.simpleName ?: "unknown")))
                    },
                    awaitRetry = { maxWaitMs ->
                        withTimeoutOrNull(maxWaitMs) { AppServices.networkResumed.first() }
                        // sygnał sieci przychodzi, zanim stanie się ona domyślną
                        delay(NetworkSettleMs)
                    },
                )
                if (restored != null) {
                    logger.info("SpotifySession", "session_restored", "Odtworzono sesję Spotify bez logowania")
                    storeToken(restored)
                } else {
                    logger.info("SpotifySession", "login_required", "Spotify odrzuciło zapamiętaną sesję — logowanie")
                    loginRequired = true
                }
                startupPending = false
            }
            LaunchedEffect(Unit) {
                AppServices.spotifySessionInvalid.collect {
                    if (token == null) return@collect
                    // Świeżo pobrany token też odrzucony: ciche odświeżanie kręciłoby się w kółko.
                    if (System.currentTimeMillis() - refreshedAtMs < FreshTokenMs) loginRequired = true
                    preferences.edit().remove("accessToken").remove("expiresAt").apply()
                    token = null
                }
            }
            // Cichy refresh tylko w trybie Spotify. Przy failu nie kasujemy tokenu, dopóki
            // expiresAt jest jeszcze poza marginesem — inaczej chwilowy brak sieci wylogowywał.
            val activeExpiry = token?.expiresAtMs
            LaunchedEffect(activeExpiry, settings.dataSource) {
                if (settings.dataSource != DataSource.SPOTIFY) return@LaunchedEffect
                val expiry = activeExpiry ?: return@LaunchedEffect
                while (true) {
                    val refreshAt = expiry - TokenRefreshLeadMs
                    val waitMs = (refreshAt - System.currentTimeMillis()).coerceAtLeast(0L)
                    delay(waitMs)
                    val refreshed = runCatching { fetchSpotifyToken(logger) }.getOrNull()
                    if (refreshed != null) {
                        storeToken(refreshed)
                        logger.info("SpotifySession", "token_refresh_ok", "Odświeżono token Spotify z cookies")
                        return@LaunchedEffect
                    }
                    val stillValid = expiry > System.currentTimeMillis() + SpotifyAndroidRepository.TokenExpiryMarginMs
                    if (stillValid) {
                        logger.warn("SpotifySession", "token_refresh_retry", "Refresh nieudany — zostawiam ważny token, ponowię")
                        delay(TokenRefreshRetryMs)
                        continue
                    }
                    preferences.edit().remove("accessToken").remove("expiresAt").apply()
                    token = null
                    logger.warn("SpotifySession", "token_refresh_failed", "Cichy refresh Spotify nieudany — odtwarzam sesję")
                    return@LaunchedEffect
                }
            }
            if (settings.dataSource == DataSource.SPOTIFY && token == null && startupPending) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            } else if (settings.dataSource == DataSource.SPOTIFY && token == null && loginRequired) {
                SpotifyAndroidLogin(
                    logger = logger,
                    onSessionDetected = storeToken,
                    onBackToListenBrainz = {
                        loginRequired = false
                        playbackSettings.update { it.copy(dataSource = DataSource.LISTENBRAINZ) }
                    },
                )
            } else {
                val activeToken = token
                val repository = remember(activeToken) {
                    DataSourceSelectingRepository(
                        playbackSettings,
                        SpotifyAndroidRepository(
                            activeToken,
                            logger,
                            getSharedPreferences("spotify-playlists-cache", MODE_PRIVATE),
                            onSessionInvalid = { AppServices.notifySpotifySessionInvalid() },
                        ),
                        AppServices.listenBrainzRepository,
                    )
                }
                AppServices.repository = repository
                val container = remember(repository, activePlayer) {
                    AppContainer(
                        spotifyRepository = repository,
                        audioPlayer = activePlayer,
                        logger = logger,
                        youtubeMediaService = youtubeMediaService,
                        playbackSettings = playbackSettings,
                        networkResumed = AppServices.networkResumed,
                        onSpotifySessionInvalid = { AppServices.notifySpotifySessionInvalid() },
                        listenBrainzTokenUnreadable = { AppServices.listenBrainzTokenUnreadable },
                        sleepTimer = AppServices.sleepTimer,
                        queueContinuation = AppServices.queueContinuation,
                        appUpdater = AppServices.appUpdater,
                        offline = AppServices.offlineLibrary,
                        trackVersions = AppServices.trackVersions,
                        likedSync = AppServices.likedSync,
                    )
                }
                NutaApp(container)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Tylko reconnect gdy brak playera — odświeżanie list idzie z NetworkCallback, nie z każdego resume.
        if (AppServices.audioPlayer.value == null && !AppServices.isReconnectInProgress()) {
            AppServices.retryConnect(applicationContext)
        }
    }

    private companion object {
        const val TokenRefreshLeadMs = 5 * 60_000L
        const val TokenRefreshRetryMs = 3 * 60_000L
        /** Najdłużej tyle kręci się kółko na starcie; potem aplikacja otwiera się bez sesji. */
        const val StartupWaitMs = 5_000L
        const val NetworkSettleMs = 2_000L
        const val FreshTokenMs = 60_000L
    }
}
