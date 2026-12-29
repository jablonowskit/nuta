package app.nuta

import app.nuta.update.AppUpdater
import app.nuta.core.logging.MemoryLogger
import app.nuta.domain.AudioPlayer
import app.nuta.domain.SpotifyRepository
import app.nuta.likes.LikedSync
import app.nuta.offline.OfflineLibrary
import app.nuta.player.QueueContinuation
import app.nuta.player.SleepTimer
import app.nuta.youtube.TrackVersions
import app.nuta.youtube.YouTubeMediaService
import app.nuta.settings.InMemoryPlaybackSettingsStore
import app.nuta.settings.PlaybackSettingsStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

data class AppContainer(
    val spotifyRepository: SpotifyRepository,
    val audioPlayer: AudioPlayer,
    val logger: MemoryLogger,
    val youtubeMediaService: YouTubeMediaService? = null,
    val playbackSettings: PlaybackSettingsStore = InMemoryPlaybackSettingsStore(),
    /** Powrót sieci — UI odświeża listy. Desktop: emptyFlow. */
    val networkResumed: Flow<Unit> = emptyFlow(),
    /** Wywołane gdy Spotify zwróci 401 — Android czyści token. */
    val onSpotifySessionInvalid: () -> Unit = {},
    /** Otwiera logowanie do Spotify; ustawione tylko, gdy nie ma sesji — ekrany pokazują wtedy zaproszenie do logowania. */
    val onSpotifyLogin: (() -> Unit)? = null,
    /**
     * Keystore nie odszyfrował tokenu LB. Getter (nie stała bool), żeby Compose czytał
     * świeżą wartość przy każdym sprawdzeniu — inaczej `remember` zamrażał stan ze startu.
     */
    val listenBrainzTokenUnreadable: () -> Boolean = { false },
    /** Jeden na proces, przekazywany do każdego nowego kontenera — patrz [SleepTimer]. */
    val sleepTimer: SleepTimer = SleepTimer(player = { audioPlayer }),
    /** Jak [sleepTimer]: jeden na proces, żyje poza UI (tryb podobnych ♬+). */
    val queueContinuation: QueueContinuation = QueueContinuation(playbackSettings, { spotifyRepository }, logger),
    /** Aktualizacja z GitHuba — tylko Android (desktop: null, sekcja w Ustawieniach się nie pokazuje). */
    val appUpdater: AppUpdater? = null,
    /** Utwory pobrane na urządzenie — tylko Android. */
    val offline: OfflineLibrary? = null,
    /** Ręczny wybór filmu YouTube dla utworu. */
    val trackVersions: TrackVersions? = null,
    /** Wyrównywanie ulubionych Spotify i ListenBrainz; jeden na proces. */
    val likedSync: LikedSync? = null,
)
