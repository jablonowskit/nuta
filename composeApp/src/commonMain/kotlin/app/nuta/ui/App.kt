package app.nuta.ui

import app.nuta.update.AppUpdater
import app.nuta.update.UpdateState
import app.nuta.core.BuildInfo
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.AlertDialog
import androidx.compose.material.Button
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Divider
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedButton
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalDensity
import org.jetbrains.compose.resources.stringResource
import app.nuta.resources.*
import app.nuta.AppContainer
import app.nuta.ui.screens.DiagnosticsScreen
import app.nuta.ui.screens.HistoryScreen
import app.nuta.ui.screens.HomeScreen
import app.nuta.ui.screens.LikedScreen
import app.nuta.ui.screens.PlaylistDetails
import app.nuta.ui.screens.PlaylistsScreen
import app.nuta.ui.screens.QueueScreen
import app.nuta.ui.screens.SearchScreen
import app.nuta.ui.screens.StatsScreen
import app.nuta.ui.screens.CompactSettingsScreen
import app.nuta.ui.screens.SettingsScreen
import app.nuta.ui.screens.SettingsSection
import app.nuta.ui.theme.LocalNutaPalette
import app.nuta.ui.theme.ProvideNutaPalette
import app.nuta.ui.theme.toPalette
import app.nuta.core.models.Artist
import app.nuta.core.models.Destination
import app.nuta.core.models.PlayerStatus
import app.nuta.core.models.Playlist
import app.nuta.core.models.SearchResult
import app.nuta.core.models.Track
import app.nuta.settings.AudioSource
import app.nuta.settings.DataSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay

/** Przerwy między kolejnymi próbami wczytania Startu; null = ostatnia próba, dalej czeka na powrót sieci. */
private val HomeRetryDelaysMs = listOf(3_000L, 10_000L, 30_000L, 60_000L, null)

internal data class SearchViewState(
    val query: String = "",
    val result: SearchResult = SearchResult(emptyList(), emptyList()),
    val error: String? = null,
    val lastExecutedQuery: String = "",
    val searchTracks: Boolean = true,
    val searchArtists: Boolean = true,
    val searchPlaylists: Boolean = true,
    /** Zakres filtrów, dla którego pobrano [result] — zmiana checkboxa wymaga nowego zapytania MusicBrainz. */
    val lastSearchTracks: Boolean = true,
    val lastSearchArtists: Boolean = true,
    val lastSearchPlaylists: Boolean = true,
    /**
     * Trwa zapytanie sieciowe do bieżącego `query`. Bez tego pola ekran przez cały czas
     * oczekiwania (debounce + samo zapytanie, wydłużone przez retry na 503 z MusicBrainz —
     * potrafi to trwać kilka sekund) pokazywał "brak wyników" zamiast informacji, że
     * wyszukiwanie jeszcze trwa — użytkownik odczytywał to jako "nie działa".
     */
    val loading: Boolean = false,
    /** Źródło danych, z którego pochodzi [result] — wyniki czyścimy tylko przy jego faktycznej zmianie. */
    val resultDataSource: app.nuta.settings.DataSource? = null,
)

@Composable
internal fun ScrollableLazyColumn(
    modifier: Modifier = Modifier,
    reverseLayout: Boolean = false,
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    scrollToIndex: Int? = null,
    onVisibleRangeChanged: ((IntRange) -> Unit)? = null,
    /** Z zewnątrz, gdy ekran potrzebuje układu listy (przeciąganie w Kolejce). */
    listState: LazyListState = rememberLazyListState(),
    content: LazyListScope.() -> Unit,
) {
    // Po powrocie na zakładkę lista ma przywróconą pozycję (SaveableStateProvider w NutaApp) —
    // pierwsze automatyczne przewinięcie do bieżącego utworu by ją nadpisało, więc je pomijamy.
    // Kolejne zmiany scrollToIndex (np. nowy utwór) przewijają jak zawsze.
    val restored = remember { listState.firstVisibleItemIndex != 0 || listState.firstVisibleItemScrollOffset != 0 }
    var firstScroll by remember { mutableStateOf(true) }
    LaunchedEffect(scrollToIndex) {
        val skip = firstScroll && restored
        firstScroll = false
        if (skip) return@LaunchedEffect
        scrollToIndex?.takeIf { it >= 0 }?.let { index ->
            listState.animateScrollToItem(index)
        }
    }
    if (onVisibleRangeChanged != null) {
        LaunchedEffect(listState) {
            var debounceJob: Job? = null
            snapshotFlow { listState.layoutInfo.visibleItemsInfo.map { it.index } }.collect { indices ->
                debounceJob?.cancel()
                if (indices.isEmpty()) return@collect
                debounceJob = launch {
                    delay(250)
                    onVisibleRangeChanged(indices.min()..indices.max())
                }
            }
        }
    }
    Box(modifier) {
        LazyColumn(
            state = listState,
            reverseLayout = reverseLayout,
            verticalArrangement = verticalArrangement,
            modifier = Modifier.fillMaxSize().padding(end = 12.dp),
            content = content,
        )
        PlatformVerticalScrollbar(listState, Modifier.align(Alignment.CenterEnd).fillMaxHeight())
    }
}

/** Eksperymentalny prefetch: śledzi widoczny zakres listy (debounced) i rozwiązuje strumień dla tych utworów z wyprzedzeniem. */
@Composable
internal fun rememberPrefetchHandler(tracks: List<Track>, container: AppContainer): (IntRange) -> Unit {
    val settings by container.playbackSettings.settings.collectAsState()
    var visibleRange by remember { mutableStateOf(0..2) }
    LaunchedEffect(visibleRange, tracks, settings.prefetchEnabled) {
        if (!settings.prefetchEnabled) return@LaunchedEffect
        val toPrefetch = (visibleRange.first..visibleRange.last).mapNotNull(tracks::getOrNull)
        if (toPrefetch.isNotEmpty()) container.audioPlayer.prefetch(toPrefetch)
    }
    return { range -> visibleRange = range }
}

@Composable
fun NutaApp(container: AppContainer) {
    val settings by container.playbackSettings.settings.collectAsState()
    val density = LocalDensity.current
    val palette = settings.theme.toPalette()
    val scope = rememberCoroutineScope()
    val versions = container.trackVersions?.takeIf { settings.audioSource != AudioSource.SOUNDCLOUD }
    var versionTrack by remember { mutableStateOf<Track?>(null) }
    val openVersions: ((Track) -> Unit)? = if (versions == null) null else ({ versionTrack = it })
    CompositionLocalProvider(
        LocalDensity provides Density(density.density, settings.fontScale),
        LocalLoadCovers provides settings.loadCovers,
        LocalOfflineLibrary provides container.offline,
        LocalVersionPicker provides openVersions,
    ) {
        ProvideNutaPalette(palette) {
            MaterialTheme(colors = palette.toColors()) {
                NutaAppContent(container)
                val track = versionTrack
                if (track != null && versions != null) {
                    val offline = container.offline?.state?.collectAsState()?.value
                    val stored = offline != null && (track.id in offline.savedIds || track.id in offline.pendingIds)
                    VersionPickerDialog(
                        track = track,
                        versions = versions,
                        downloaded = stored,
                        onDismiss = { versionTrack = null },
                        onConfirm = { chosen ->
                            versionTrack = null
                            val before = versions.current(track)
                            versions.choose(track, chosen)
                            // ten sam film (albo nadal automatycznie) — nie ma czego wczytywać od nowa
                            val unchanged = if (chosen == null) before?.pinned != true else before?.candidate?.videoId == chosen.videoId
                            if (!unchanged) {
                                if (stored) container.offline?.run { remove(setOf(track.id)); download(listOf(track)) }
                                scope.launch { container.audioPlayer.reloadTrack(track.id) }
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun NutaAppContent(container: AppContainer) {
        val playerState by container.audioPlayer.state.collectAsState()
        val playbackSettings by container.playbackSettings.settings.collectAsState()
        LaunchedEffect(playerState.currentIndex, playerState.queue, playbackSettings.prefetchEnabled) {
            if (!playbackSettings.prefetchEnabled) return@LaunchedEffect
            val upcoming = (playerState.currentIndex + 1..playerState.currentIndex + 3).mapNotNull(playerState.queue::getOrNull)
            if (upcoming.isNotEmpty()) container.audioPlayer.prefetch(upcoming)
        }
        // rememberSaveable (nie remember) — na Androidzie obrót ekranu domyślnie odtwarza
        // Activity od nowa; bez tego zakładka zawsze wracała do Start po obrocie.
        var destination by rememberSaveable(
            stateSaver = Saver<Destination, String>(save = { it.name }, restore = { name -> Destination.valueOf(name) }),
        ) { mutableStateOf(Destination.HOME) }
        // Otwarta grupa ustawień na telefonie; null to menu grup.
        var settingsSection by rememberSaveable { mutableStateOf<SettingsSection?>(null) }
        var selectedPlaylist by remember { mutableStateOf<Playlist?>(null) }
        // ListenBrainz nie ma okładek playlist, a lista zapisanych playlist przychodzi bez utworów —
        // okładkę (pierwszego utworu z okładką) zapamiętujemy przy otwarciu playlisty.
        val playlistCovers = remember { androidx.compose.runtime.mutableStateMapOf<String, String>() }
        fun withCover(p: Playlist) = if (p.imageUrl != null) p else p.copy(imageUrl = playlistCovers[p.id] ?: p.tracks.firstNotNullOfOrNull { it.imageUrl })
        // Historia zakładek dla systemowego „wstecz”: każda zmiana zakładki (z dowolnego miejsca)
        // odkłada poprzednią; cofnięcie zdejmuje ją bez ponownego odkładania. Bez tego „wstecz”
        // na Androidzie zamykało aplikację zamiast wracać.
        val destinationHistory = remember { mutableStateListOf<Destination>() }
        var lastDestination by remember { mutableStateOf(destination) }
        var navigatingBack by remember { mutableStateOf(false) }
        LaunchedEffect(destination) {
            if (destination != lastDestination) {
                if (!navigatingBack) {
                    destinationHistory.remove(lastDestination)
                    destinationHistory.add(lastDestination)
                }
                navigatingBack = false
                lastDestination = destination
            }
        }
        var loading by remember { mutableStateOf(false) }
        var loadError by remember { mutableStateOf<String?>(null) }
        // Otwieranie playlisty/wykonawcy w toku — anulowane przy zmianie zakładki i kolejnym otwarciu,
        // inaczej wolna odpowiedź podmieniała zakładkę, na którą użytkownik zdążył już przejść.
        var openJob by remember { mutableStateOf<Job?>(null) }
        // „Ponów” po nieudanym otwarciu playlisty/wykonawcy ma powtórzyć TO otwarcie — wcześniej
        // przeładowywało listy na Start, a użytkownik lądował z powrotem na zakładce bez playlisty.
        var retryOpen by remember { mutableStateOf<(() -> Unit)?>(null) }
        fun goBack() {
            if (loading || retryOpen != null) {
                // „wstecz” w trakcie otwierania (albo na błędzie otwarcia) rezygnuje z otwarcia
                openJob?.cancel()
                retryOpen = null
                loading = false
                loadError = null
            } else if (selectedPlaylist != null) {
                selectedPlaylist = null
            } else if (destination == Destination.SETTINGS && settingsSection != null) {
                settingsSection = null
            } else {
                navigatingBack = true
                destination = destinationHistory.removeLastOrNull() ?: Destination.HOME
            }
        }
        PlatformBackHandler(enabled = loading || retryOpen != null || selectedPlaylist != null || destinationHistory.isNotEmpty() || destination != Destination.HOME, onBack = ::goBack)
        var playlists by remember { mutableStateOf<List<Playlist>>(emptyList()) }
        var savedPlaylists by remember { mutableStateOf<List<Playlist>>(emptyList()) }
        var savedPlaylistsLoaded by remember { mutableStateOf(false) }
        // Osobno od loading/loadError (otwieranie playlisty): dotyczy tylko ekranu Start i nie może
        // zasłaniać innych zakładek, np. Ustawień tuż po zmianie źródła danych.
        var homeLoading by remember { mutableStateOf(true) }
        var homeError by remember { mutableStateOf<String?>(null) }
        var loadRetryGeneration by remember { mutableStateOf(0) }
        var searchState by remember { mutableStateOf(SearchViewState()) }
        var likedTracks by remember { mutableStateOf<List<Track>>(emptyList()) }
        var likedLoading by remember { mutableStateOf(false) }
        var likedLoaded by remember { mutableStateOf(false) }
        var likedRetryGeneration by remember { mutableStateOf(0) }
        var likedError by remember { mutableStateOf<String?>(null) }
        // Stan trybu podobnych (♬+) żyje w QueueContinuation — dokładanie działa też przy zgaszonym ekranie.
        val similar by container.queueContinuation.state.collectAsState()
        var lyricsVisible by rememberSaveable { mutableStateOf(false) }
        // Telefon: pełny ekran odtwarzania nad zakładkami (rememberSaveable — przeżywa obrót).
        var nowPlayingOpen by rememberSaveable { mutableStateOf(false) }
        var nowPlayingView by rememberSaveable { mutableStateOf(NowPlayingView.COVER) }
        // Biblioteka na telefonie wraca do ostatnio oglądanej części: playlist albo polubionych.
        var libraryPart by rememberSaveable { mutableStateOf(Destination.PLAYLISTS) }
        LaunchedEffect(destination) { if (destination in LibraryDestinations) libraryPart = destination }
        var currentTrackLiked by remember { mutableStateOf(false) }
        // tylko stan ręcznego kliknięcia — celowo NIE dzielony z tłowym sprawdzaniem "czy polubione"
        // przy zmianie utworu; gdyby to sprawdzenie się zawiesiło, nie może trwale zablokować przycisku
        var favoriteLoading by remember { mutableStateOf(false) }
        var createPlaylistDialogOpen by remember { mutableStateOf(false) }
        var addToPlaylistTrack by remember { mutableStateOf<Track?>(null) }
        var playlistActionLoading by remember { mutableStateOf(false) }
        var playlistActionError by remember { mutableStateOf<String?>(null) }
        var listenBrainzAuthWarning by remember { mutableStateOf<String?>(null) }
        val scope = rememberCoroutineScope()
        val displayedTrackLiked = currentTrackLiked || playerState.currentTrack?.id?.let { id -> likedTracks.any { it.id == id } } == true
        val savedPlaylistsFailedPrefix = stringResource(Res.string.saved_playlists_failed_prefix)
        val unknownErrorLabel = stringResource(Res.string.unknown_error)
        val likedFetchFailedLabel = stringResource(Res.string.liked_fetch_failed)
        val errorUnknownLabel = stringResource(Res.string.error_unknown)
        val listenBrainzTokenInvalidLabel = stringResource(Res.string.listenbrainz_token_invalid)
        val listenBrainzTokenUnreadableLabel = stringResource(Res.string.listenbrainz_token_unreadable)
        val listenBrainzTokenConfigureLabel = stringResource(Res.string.listenbrainz_token_configure)

        // Bez sesji Spotify nie ma czego pobierać; po zalogowaniu zmienia się repozytorium i efekty ruszają same.
        val spotifyLogin = container.onSpotifyLogin?.takeIf { playbackSettings.dataSource == DataSource.SPOTIFY }

        LaunchedEffect(container.networkResumed) {
            container.networkResumed.collect {
                loadRetryGeneration++
                if (likedLoaded) likedRetryGeneration++
            }
        }

        LaunchedEffect(
            playbackSettings.dataSource,
            playbackSettings.listenBrainzApiToken,
            playbackSettings.listenBrainzUsername,
        ) {
            if (playbackSettings.dataSource != DataSource.LISTENBRAINZ) {
                listenBrainzAuthWarning = null
                return@LaunchedEffect
            }
            // Getter — świeża wartość z Keystore, nie zamrożona w remember AppContainer.
            if (container.listenBrainzTokenUnreadable()) {
                listenBrainzAuthWarning = listenBrainzTokenUnreadableLabel
                return@LaunchedEffect
            }
            if (playbackSettings.listenBrainzApiToken.isBlank()) {
                listenBrainzAuthWarning = if (playbackSettings.listenBrainzUsername.isNotBlank()) {
                    listenBrainzTokenConfigureLabel
                } else null
                return@LaunchedEffect
            }
            // null (sieć) ≠ false (token nieprawidłowy) — ostrzeżenie tylko przy valid == false.
            val valid = runCatching { container.spotifyRepository.validateSession() }.getOrNull()
            listenBrainzAuthWarning = if (valid == false) listenBrainzTokenInvalidLabel else null
        }

        val screenStates = rememberSaveableStateHolder()
        fun navigate(target: Destination) {
            openJob?.cancel()
            retryOpen = null
            settingsSection = null
            destination = target
            selectedPlaylist = null
            loadError = null
            loading = false
        }

        // Lista pobranych nie potrzebuje sieci, więc musi dać się otworzyć także z ekranu błędu.
        val offlineLabel = stringResource(Res.string.offline_title)
        fun openOffline() {
            openJob?.cancel()
            retryOpen = null
            loading = false
            loadError = null
            selectedPlaylist = Playlist(OfflinePlaylistId, offlineLabel, "", emptyList())
        }

        fun selectPlaylist(playlist: Playlist) {
            openJob?.cancel()
            openJob = scope.launch {
                loading = true
                loadError = null
                retryOpen = null
                runCatching { container.spotifyRepository.getPlaylistTracks(playlist.id) }
                    .onSuccess { tracks ->
                        tracks.firstNotNullOfOrNull { it.imageUrl }?.let { playlistCovers[playlist.id] = it }
                        selectedPlaylist = playlist.copy(tracks = tracks)
                    }
                    .onFailure { error ->
                        if (error is CancellationException) throw error
                        // bez ?: przy wyjątku bez komunikatu nie pokazywało się nic — ani błąd, ani playlista
                        loadError = error.message ?: errorUnknownLabel
                        retryOpen = { selectPlaylist(playlist) }
                        container.logger.error(
                            "SpotifyPlaylist",
                            "playlist_open_failed",
                            "Nie udało się otworzyć playlisty",
                            fields = mapOf("playlistIdLength" to playlist.id.length.toString()),
                            throwable = error,
                        )
                    }
                loading = false
            }
        }

        /**
         * Wejście w wykonawcę z ekranu Szukaj. Utwory dociągane z serwisu (nie tylko te
         * z bieżących wyników) trafiają do syntetycznej playlisty, więc pokazuje je ten sam
         * [PlaylistDetails] co playlisty — bez osobnego ekranu i drugiej ścieżki nawigacji.
         */
        fun selectArtist(artist: Artist) {
            openJob?.cancel()
            openJob = scope.launch {
                loading = true
                loadError = null
                retryOpen = null
                runCatching { container.spotifyRepository.getArtistTracks(artist) }
                    .onSuccess { tracks ->
                        selectedPlaylist = Playlist(
                            id = "artist-${artist.id}",
                            name = artist.name,
                            description = "",
                            tracks = tracks,
                        )
                    }
                    .onFailure { error ->
                        if (error is CancellationException) throw error
                        loadError = error.message ?: errorUnknownLabel
                        retryOpen = { selectArtist(artist) }
                        container.logger.warn(
                            "Search", "artist_open_failed", "Nie udało się otworzyć wykonawcy",
                            fields = mapOf("reason" to (error.message ?: "unknown")),
                        )
                    }
                loading = false
            }
        }

        fun openAddToPlaylistDialog(track: Track) {
            playlistActionError = null
            addToPlaylistTrack = track
            // lista playlist jest doczytywana leniwie dopiero na ekranie biblioteki — dialog
            // może zostać otwarty z wyszukiwania, gdzie jej jeszcze nie ma
            if (!savedPlaylistsLoaded) scope.launch {
                runCatching { container.spotifyRepository.getSavedPlaylists() }
                    .onSuccess { savedPlaylists = it; savedPlaylistsLoaded = true }
                    .onFailure { error ->
                        if (error is CancellationException) throw error
                        playlistActionError = error.message ?: unknownErrorLabel
                    }
            }
        }

        LaunchedEffect(playbackSettings.dataSource) {
            savedPlaylistsLoaded = false
            savedPlaylists = emptyList()
            // Start pokazywał playlisty poprzedniego źródła, a przy błędzie pobierania zostawały na stałe.
            playlists = emptyList()
            // Otwarta playlista mogła pochodzić z poprzedniego źródła — jej id nic nie znaczy
            // dla nowo aktywnego backendu (np. odświeżenie wysłałoby ID Spotify do ListenBrainz).
            selectedPlaylist = null
        }

        LaunchedEffect(container.spotifyRepository, playbackSettings.dataSource, loadRetryGeneration) {
            if (spotifyLogin != null) return@LaunchedEffect
            // Odświeżenie (powrót sieci) przy już pokazanej liście idzie po cichu, bez spinnera i błędu.
            val refreshing = playlists.isNotEmpty()
            homeError = null
            homeLoading = !refreshing
            container.logger.info("Application", "app_started", "Uruchomiono Nuta")
            // Po nieudanym starcie (chwilowy brak sieci) próbujemy dalej sami, w tle: błąd z przyciskiem
            // „Ponów” zostaje na ekranie do pierwszego sukcesu.
            for (retryDelayMs in HomeRetryDelaysMs) {
                var retry = false
                runCatching { container.spotifyRepository.getPlaylists() }
                    .onSuccess { playlists = it; homeError = null }
                    .onFailure { error ->
                        // Jak przy ulubionych/wyszukiwaniu: anulowanie LaunchedEffect przy zmianie
                        // źródła/ekranu nie jest błędem sieci — inaczej w UI ląduje
                        // „The coroutine scope left the composition" (zrzut 2026-10-03).
                        if (error is CancellationException) throw error
                        if (error.message?.contains("Sesja Spotify wygasła", ignoreCase = true) == true) {
                            container.onSpotifySessionInvalid()
                        } else retry = !refreshing
                        if (!refreshing) homeError = error.message ?: errorUnknownLabel
                    }
                homeLoading = false
                if (!retry || retryDelayMs == null) break
                delay(retryDelayMs)
            }
        }

        LaunchedEffect(destination, container.spotifyRepository, playbackSettings.dataSource, loadRetryGeneration) {
            if (spotifyLogin != null) return@LaunchedEffect
            if (destination != Destination.PLAYLISTS || savedPlaylistsLoaded) return@LaunchedEffect
            if (retryOpen == null) loadError = null
            runCatching { container.spotifyRepository.getSavedPlaylists() }
                .onSuccess { savedPlaylists = it; savedPlaylistsLoaded = true }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    loadError = "$savedPlaylistsFailedPrefix ${error.message ?: unknownErrorLabel}"
                    container.logger.warn("SpotifyLibrary", "saved_playlists_failed", "Nie udało się pobrać zapisanych playlist", fields = mapOf("reason" to (error.message ?: "unknown")))
                }
        }

        LaunchedEffect(container.spotifyRepository) {
            if (likedTracks.isEmpty() && !likedLoaded) {
                runCatching { container.spotifyRepository.getCachedLikedTracks() }
                    .onSuccess { cached -> if (likedTracks.isEmpty() && !likedLoaded) likedTracks = cached }
            }
        }

        LaunchedEffect(playbackSettings.dataSource) {
            likedLoaded = false
            likedTracks = emptyList()
        }
        LaunchedEffect(destination, container.spotifyRepository, playbackSettings.dataSource, likedRetryGeneration) {
            // Bez `|| likedLoading` w warunku: anulowany przebieg (szybkie Biblioteka → Lubię) zostawiał
            // flagę na true, nowy wychodził od razu i zostawał wieczny spinner albo pusta lista.
            // Każdy przebieg sam ustawia flagę, a anulowany nie zeruje jej za plecami następnego.
            if (spotifyLogin != null) return@LaunchedEffect
            if (destination != Destination.PLAYLISTS && destination != Destination.LIKED || likedLoaded) return@LaunchedEffect
            likedLoading = true
            likedError = null
            runCatching { container.spotifyRepository.getLikedTracks() }
                .onSuccess {
                    likedTracks = it
                    likedLoaded = true
                }
                .onFailure { error ->
                    // Zmiana źródła danych/ekranu anuluje ten efekt — bez tego rzutu anulowanie
                    // lądowało w likedError i użytkownik widział czerwony błąd zamiast po prostu
                    // przerwanego ładowania.
                    if (error is CancellationException) throw error
                    likedError = error.message ?: likedFetchFailedLabel
                    if (likedTracks.isEmpty()) {
                        likedTracks = runCatching { container.spotifyRepository.getCachedLikedTracks() }.getOrDefault(emptyList())
                    }
                }
            likedLoading = false
        }

        LaunchedEffect(playerState.currentTrack?.id, container.spotifyRepository, playbackSettings.dataSource) {
            val trackId = playerState.currentTrack?.id
            currentTrackLiked = false
            if (trackId == null) return@LaunchedEffect
            // unikamy zapytania sieciowego, jeśli już wiemy z załadowanej listy Ulubionych —
            // odciąża endpoint /v1/me/tracks, który Spotify łatwo rate-limituje (HTTP 429)
            if (likedTracks.any { it.id == trackId }) { currentTrackLiked = true; return@LaunchedEffect }
            runCatching { container.spotifyRepository.isTrackLiked(trackId) }
                .onSuccess { liked ->
                    // Efekt jest anulowany przy zmianie utworu, więc dotarcie tutaj oznacza,
                    // że wynik dotyczy nadal aktualnego trackId.
                    currentTrackLiked = liked
                }
                .onFailure { error ->
                    container.logger.warn(
                        "SpotifyLiked", "liked_status_failed", "Nie udało się sprawdzić, czy utwór jest w ulubionych",
                        fields = mapOf("reason" to (error::class.simpleName ?: "unknown"), "message" to (error.message ?: "")),
                    )
                }
        }

        val toggleCurrentTrackLiked = {
            val track = playerState.currentTrack
            if (track != null && !favoriteLoading) {
                // to, co widać (serce), a nie samo currentTrackLiked — gdy sprawdzenie per utwór padło
                // (np. 429), serce było pełne z listy polubionych, a klik polubiał zamiast cofać
                val targetLiked = !displayedTrackLiked
                scope.launch {
                    favoriteLoading = true
                    runCatching { container.spotifyRepository.setTrackLiked(track, targetLiked) }
                        .onSuccess {
                            container.likedSync?.mirror(track, targetLiked)
                            if (playerState.currentTrack?.id == track.id) currentTrackLiked = targetLiked
                            likedTracks = if (targetLiked) {
                                (listOf(track) + likedTracks).distinctBy(Track::id)
                            } else {
                                likedTracks.filterNot { it.id == track.id }
                            }
                        }
                        .onFailure { error ->
                            container.logger.warn(
                                "SpotifyLiked", "liked_update_failed", "Nie udało się zmienić ulubionego utworu",
                                fields = mapOf("reason" to (error::class.simpleName ?: "unknown"), "message" to (error.message ?: "")),
                            )
                        }
                    favoriteLoading = false
                }
            }
            Unit
        }

        Surface(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing), color = MaterialTheme.colors.background) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
            // Leave enough room for the desktop sidebar and player controls.
            val compact = maxWidth < 960.dp
            val sideTabs = compact && useSideTabs(maxWidth, maxHeight)
            val nowPlayingVisible = compact && nowPlayingOpen
            val tabsVisible = compact && WindowInsets.ime.getBottom(LocalDensity.current) == 0
            // W poziomie klawiatura zostawia tak mało miejsca, że górne paski też ustępują.
            val typingInLandscape = sideTabs && !tabsVisible
            CompositionLocalProvider(LocalPhoneLayout provides compact, LocalLandscapePhone provides sideTabs) {
            // Zasłonięte listy znikają też dla czytnika ekranu.
            Column(Modifier.fillMaxSize().then(if (nowPlayingVisible) Modifier.clearAndSetSemantics {} else Modifier)) {
                if (compact) {
                    if (!typingInLandscape) CompactTopBar(
                        title = settingsSection?.takeIf { destination == Destination.SETTINGS }?.let { stringResource(it.title) } ?: compactTitle(destination),
                        onBack = if (selectedPlaylist == null && destination !in TabDestinations) ::goBack else null,
                        updater = container.appUpdater,
                        onOpenSettings = { navigate(Destination.SETTINGS) }.takeIf { destination != Destination.SETTINGS },
                        player = if (sideTabs && playerState.currentTrack != null) ({
                            MiniPlayerBar(playerState, container) { nowPlayingView = NowPlayingView.COVER; nowPlayingOpen = true }
                        }) else null,
                    )
                } else TopBar(container.appUpdater) { navigate(Destination.SETTINGS) }
                // Podczas pisania zakładki ustępują miejsca wynikom wyszukiwania.
                val selectTab: (Destination) -> Unit = { navigate(if (it == Destination.PLAYLISTS) libraryPart else it) }
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    if (sideTabs && tabsVisible) SideNavigation(destination, selectTab)
                    if (!compact) Sidebar(destination) {
                        navigate(it)
                        container.logger.debug("Navigation", "destination_changed", "Zmieniono ekran", fields = mapOf("destination" to it.name))
                    }
                    if (!compact) Divider(Modifier.fillMaxHeight().width(1.dp), color = LocalNutaPalette.current.divider)
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                    if (compact && !typingInLandscape && selectedPlaylist == null && destination in LibraryDestinations) LibraryTabs(destination, ::navigate)
                    Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = if (compact) 12.dp else 24.dp, vertical = if (sideTabs) 6.dp else if (compact) 12.dp else 24.dp)) {
                        // Na telefonie kaseta jest na ekranie odtwarzania, a listy zostają czytelne.
                        if (playbackSettings.cassetteBackground && !compact) {
                            CassetteBackground(
                                playing = playerState.status == PlayerStatus.PLAYING,
                                progress = if (playerState.durationMs > 0) playerState.positionMs.toFloat() / playerState.durationMs else 0f,
                                modifier = Modifier.matchParentSize(),
                            )
                        }
                        val onHome = destination == Destination.HOME && selectedPlaylist == null
                        val offlineOpen = selectedPlaylist?.id == OfflinePlaylistId
                        val visibleError = (loadError ?: homeError.takeIf { onHome }).takeIf { !offlineOpen }
                        when {
                            spotifyLogin != null && selectedPlaylist == null && destination in SpotifyDestinations -> SpotifyLoginPrompt(
                                onLogin = spotifyLogin,
                                onOpenStats = { destination = Destination.STATS },
                                onOpenHistory = { destination = Destination.HISTORY },
                            )
                            loading || (onHome && homeLoading) -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                            visibleError != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                ErrorState(visibleError)
                                Spacer(Modifier.height(10.dp))
                                Button(onClick = {
                                    val retry = retryOpen
                                    if (retry != null) retry() else {
                                        savedPlaylistsLoaded = false
                                        loadRetryGeneration++
                                    }
                                }) { Text(stringResource(Res.string.retry)) }
                                Spacer(Modifier.height(10.dp))
                                OpenOfflineButton(::openOffline)
                            }
                            offlineOpen -> OfflineTracks(selectedPlaylist!!, playerState, container, onAddToPlaylist = ::openAddToPlaylistDialog, onBack = { selectedPlaylist = null })
                            selectedPlaylist != null -> PlaylistDetails(
                                selectedPlaylist!!,
                                playerState,
                                container,
                                onAddToPlaylist = ::openAddToPlaylistDialog,
                                // Wracamy na tę samą zakładkę, z której weszliśmy — searchState
                                // żyje wyżej, więc wyniki wyszukiwania są nadal na miejscu.
                                onBack = { selectedPlaylist = null },
                                onTracksChanged = { tracks -> selectedPlaylist = selectedPlaylist?.copy(tracks = tracks) },
                            )
                            // SaveableStateProvider: każda zakładka pamięta swój stan (pozycję listy,
                            // filtr) po przejściu na inną — wcześniej wracało się zawsze na górę.
                            else -> screenStates.SaveableStateProvider(destination.name) { when (destination) {
                                Destination.HOME -> HomeScreen(
                                    playlists = playlists,
                                    onSelectPlaylist = ::selectPlaylist,
                                    onOpenStats = { destination = Destination.STATS },
                                    onOpenHistory = { destination = Destination.HISTORY },
                                )
                                Destination.PLAYLISTS -> PlaylistsScreen(savedPlaylists.map(::withCover), ::selectPlaylist, onCreatePlaylist = { createPlaylistDialogOpen = true }, onOpenOffline = ::openOffline)
                                Destination.LIKED -> LikedScreen(
                                    likedTracks,
                                    likedLoading,
                                    likedError,
                                    playerState,
                                    container,
                                    onAddToPlaylist = ::openAddToPlaylistDialog,
                                    onRetry = {
                                        likedLoaded = false
                                        likedRetryGeneration++
                                    },
                                )
                                Destination.SEARCH -> SearchScreen(
                                    container = container,
                                    state = searchState,
                                    onStateChange = { searchState = it },
                                    onPlaylist = ::selectPlaylist,
                                    onArtist = ::selectArtist,
                                    onAddToPlaylist = ::openAddToPlaylistDialog,
                                )
                                Destination.STATS -> StatsScreen(playerState, container, onArtist = ::selectArtist, compact = compact)
                                Destination.HISTORY -> HistoryScreen(playerState, container, onAddToPlaylist = ::openAddToPlaylistDialog)
                                Destination.QUEUE -> QueueScreen(playerState, container)
                                Destination.SETTINGS -> if (compact) {
                                    CompactSettingsScreen(container, settingsSection, { settingsSection = it }, listenBrainzAuthWarning)
                                } else SettingsScreen(container, authWarning = listenBrainzAuthWarning)
                                Destination.DIAGNOSTICS -> DiagnosticsScreen(container)
                            } }
                        }
                    }
                    }
                }
                val openQueue = { navigate(Destination.QUEUE) }
                // Player jest częścią chrome'u aplikacji: widoczny na każdej zakładce, gdy jest co grać.
                // Na zakładce Kolejka pokazujemy go nawet bez utworu (stan „Nic nie gra”).
                val showPlayerBar = destination == Destination.QUEUE || playerState.currentTrack != null
                val setCollapsed: (Boolean) -> Unit = {
                    container.playbackSettings.update { current -> current.copy(playerCollapsed = it) }
                }
                if (compact) {
                    if (!sideTabs && playerState.currentTrack != null) {
                        Divider(color = LocalNutaPalette.current.divider)
                        MiniPlayerBar(playerState, container) { nowPlayingView = NowPlayingView.COVER; nowPlayingOpen = true }
                    }
                    if (!sideTabs && tabsVisible) BottomNavigation(destination, selectTab)
                } else if (showPlayerBar) {
                    Divider(color = LocalNutaPalette.current.divider)
                    // Pasek desktopowy ma stałe 82 dp — tekst idzie nad nim, nie w nim.
                    if (lyricsVisible && !playbackSettings.playerCollapsed) {
                        LyricsPanel(playerState.currentTrack, playerState.positionMs, Modifier.fillMaxWidth().height(200.dp).background(LocalNutaPalette.current.chrome))
                        Divider(color = LocalNutaPalette.current.divider)
                    }
                    PlayerBar(
                        state = playerState,
                        container = container,
                        similar = similar,
                        onSimilarModeChange = container.queueContinuation::setSimilarMode,
                        onOpenQueue = openQueue,
                        isLiked = displayedTrackLiked,
                        favoriteLoading = favoriteLoading,
                        onToggleLiked = toggleCurrentTrackLiked,
                        collapsed = playbackSettings.playerCollapsed,
                        onCollapsedChange = setCollapsed,
                        lyricsVisible = lyricsVisible,
                        onLyricsVisibleChange = { lyricsVisible = it },
                    )
                }
            }
            }
            AnimatedVisibility(nowPlayingVisible, enter = slideInVertically { it }, exit = slideOutVertically { it }) {
                NowPlayingScreen(
                    state = playerState,
                    container = container,
                    similar = similar,
                    onSimilarModeChange = container.queueContinuation::setSimilarMode,
                    isLiked = displayedTrackLiked,
                    favoriteLoading = favoriteLoading,
                    onToggleLiked = toggleCurrentTrackLiked,
                    view = nowPlayingView,
                    onViewChange = { nowPlayingView = it },
                    showCassette = playbackSettings.cassetteBackground,
                    onClose = { nowPlayingOpen = false },
                )
            }
            }

            if (createPlaylistDialogOpen) CreatePlaylistDialog(
                loading = playlistActionLoading,
                error = playlistActionError,
                onDismiss = { createPlaylistDialogOpen = false; playlistActionError = null },
                onConfirm = { name, description ->
                    scope.launch {
                        playlistActionLoading = true
                        playlistActionError = null
                        runCatching { container.spotifyRepository.createPlaylist(name, description) }
                            .onSuccess { created ->
                                savedPlaylists = savedPlaylists + created
                                createPlaylistDialogOpen = false
                            }
                            .onFailure { playlistActionError = it.message ?: unknownErrorLabel }
                        playlistActionLoading = false
                    }
                },
            )

            addToPlaylistTrack?.let { track ->
                AddToPlaylistDialog(
                    track = track,
                    playlists = savedPlaylists,
                    loading = playlistActionLoading,
                    error = playlistActionError,
                    onDismiss = { addToPlaylistTrack = null; playlistActionError = null },
                    onCreateNew = { addToPlaylistTrack = null; createPlaylistDialogOpen = true },
                    onConfirm = { playlist ->
                        scope.launch {
                            playlistActionLoading = true
                            playlistActionError = null
                            runCatching { container.spotifyRepository.addTracksToPlaylist(playlist.id, listOf(track)) }
                                .onSuccess { addToPlaylistTrack = null }
                                .onFailure { playlistActionError = it.message ?: unknownErrorLabel }
                            playlistActionLoading = false
                        }
                    },
                )
            }
        }
    }

/** Zakładki telefonu; reszta ekranów otwiera się z nich i ma strzałkę powrotu. */
private val LibraryDestinations = setOf(Destination.PLAYLISTS, Destination.LIKED)
private val TabDestinations = LibraryDestinations + Destination.HOME + Destination.SEARCH

/** Zakładki, które bez sesji Spotify nie mają czego pokazać. */
private val SpotifyDestinations = setOf(Destination.HOME, Destination.PLAYLISTS, Destination.LIKED, Destination.SEARCH)

@Composable
private fun SpotifyLoginPrompt(onLogin: () -> Unit, onOpenStats: () -> Unit, onOpenHistory: () -> Unit) {
    Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
        Text(stringResource(Res.string.spotify_login_needed), color = LocalNutaPalette.current.muted)
        Spacer(Modifier.height(16.dp))
        Button(onClick = onLogin) { Text(stringResource(Res.string.spotify_login)) }
        Spacer(Modifier.height(16.dp))
        // Statystyki i historia są z ListenBrainz, a wchodzi się do nich tylko ze Startu.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onOpenStats) { Text(stringResource(Res.string.home_open_stats)) }
            OutlinedButton(onClick = onOpenHistory) { Text(stringResource(Res.string.home_open_history)) }
        }
    }
}

/** Lista na żywo: utwór usunięty z pobranych znika, a świeżo pobrany się pojawia. */
@Composable
private fun OfflineTracks(
    playlist: Playlist,
    playerState: app.nuta.core.models.PlayerState,
    container: AppContainer,
    onAddToPlaylist: (Track) -> Unit,
    onBack: () -> Unit,
) {
    val library = container.offline ?: return
    val state by library.state.collectAsState()
    val tracks = remember(state.saved) { state.saved.map { it.track } }
    PlaylistDetails(playlist.copy(tracks = tracks), playerState, container, onAddToPlaylist, onBack)
}

@Composable
private fun CreatePlaylistDialog(
    loading: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.create_playlist_title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(Res.string.playlist_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().trackTextInputFocus(),
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text(stringResource(Res.string.playlist_description_label)) },
                    modifier = Modifier.fillMaxWidth().trackTextInputFocus(),
                )
                if (error != null) {
                    Spacer(Modifier.height(10.dp))
                    Text(error, color = MaterialTheme.colors.error, fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(name.trim(), description.trim()) }, enabled = name.isNotBlank() && !loading) {
                Text(stringResource(Res.string.create))
            }
        },
        dismissButton = { OutlinedButton(onClick = onDismiss, enabled = !loading) { Text(stringResource(Res.string.cancel)) } },
    )
}

@Composable
private fun AddToPlaylistDialog(
    track: Track,
    playlists: List<Playlist>,
    loading: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onCreateNew: () -> Unit,
    onConfirm: (Playlist) -> Unit,
) {
    var selected by remember { mutableStateOf<Playlist?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.add_to_playlist_title, track.title)) },
        text = {
            Column(Modifier.fixedDialogBaseline()) {
                if (playlists.isEmpty()) {
                    Text(stringResource(Res.string.no_playlists), color = LocalNutaPalette.current.muted, fontSize = 13.sp)
                } else {
                    ScrollableLazyColumn(Modifier.fillMaxWidth().height(260.dp)) {
                        items(playlists, key = { it.id }) { playlist ->
                            val palette = LocalNutaPalette.current
                            Row(
                                Modifier.fillMaxWidth()
                                    .background(if (selected?.id == playlist.id) palette.activeHighlight else Color.Transparent, RoundedCornerShape(8.dp))
                                    .clickable { selected = playlist }
                                    .padding(horizontal = 10.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(if (selected?.id == playlist.id) "●" else "○", color = if (selected?.id == playlist.id) MaterialTheme.colors.primary else palette.muted, modifier = Modifier.width(24.dp))
                                Text(playlist.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                if (error != null) {
                    Spacer(Modifier.height(10.dp))
                    Text(error, color = MaterialTheme.colors.error, fontSize = 13.sp)
                }
                Spacer(Modifier.height(6.dp))
                OutlinedButton(onClick = onCreateNew, enabled = !loading) { Text(stringResource(Res.string.create_playlist_title)) }
            }
        },
        confirmButton = {
            Button(onClick = { selected?.let(onConfirm) }, enabled = selected != null && !loading) {
                Text(stringResource(Res.string.add))
            }
        },
        dismissButton = { OutlinedButton(onClick = onDismiss, enabled = !loading) { Text(stringResource(Res.string.cancel)) } },
    )
}

@Composable
private fun TopBar(updater: AppUpdater?, onOpenUpdate: () -> Unit) {
    val palette = LocalNutaPalette.current
    Row(
        Modifier.fillMaxWidth().height(56.dp).background(palette.chrome).padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Nuta", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colors.primary)
        Spacer(Modifier.width(12.dp))
        Text(stringResource(Res.string.app_tagline), color = palette.muted, fontSize = 13.sp)
        Spacer(Modifier.weight(1f))
        Text(
            "v${BuildInfo.VERSION_NAME} · ${BuildInfo.GIT_SHA}",
            color = MaterialTheme.colors.secondary,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp,
        )
        UpdateBadge(updater, onOpenUpdate)
    }
}

/** Nagłówek telefonu: nazwa ekranu i ustawienia, a w poziomie też [player]. Numer wersji jest w Ustawieniach. */
@Composable
private fun CompactTopBar(title: String, onBack: (() -> Unit)?, updater: AppUpdater?, onOpenSettings: (() -> Unit)?, player: (@Composable () -> Unit)? = null) {
    val palette = LocalNutaPalette.current
    Row(
        Modifier.fillMaxWidth().height(if (player == null) TouchTarget else 54.dp).background(palette.chrome).padding(start = if (onBack == null) 16.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) IconAction(NutaIcons.Back, stringResource(Res.string.back), palette.onBackground, onClick = onBack)
        Text(title, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (player != null) Box(Modifier.weight(1.6f)) { player() }
        if (onOpenSettings != null) {
            UpdateBadge(updater, onOpenSettings)
            IconAction(NutaIcons.Settings, stringResource(Res.string.nav_settings), palette.muted, onClick = onOpenSettings)
        }
    }
}

@Composable
private fun compactTitle(destination: Destination): String = when (destination) {
    in LibraryDestinations -> stringResource(Res.string.nav_playlists)
    Destination.SEARCH -> stringResource(Res.string.nav_search_short)
    else -> destinationLabel(destination)
}

/** „↑ wersja”, gdy jest aktualizacja; szczegóły i instalacja w Ustawieniach. */
@Composable
private fun UpdateBadge(updater: AppUpdater?, onOpenUpdate: () -> Unit) {
    if (updater == null) return
    // raz na start aplikacji
    LaunchedEffect(updater) { if (updater.state.value == UpdateState.Idle) updater.check() }
    val update by updater.state.collectAsState()
    (update as? UpdateState.Available)?.let { available ->
        Text(
            "↑ ${available.version}",
            color = MaterialTheme.colors.primary,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp,
            modifier = Modifier.clickable(onClick = onOpenUpdate).padding(start = 8.dp, top = 6.dp, bottom = 6.dp),
        )
    }
}

/** Przełącznik części Biblioteki na telefonie. */
@Composable
private fun LibraryTabs(selected: Destination, onSelect: (Destination) -> Unit) {
    val palette = LocalNutaPalette.current
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            Destination.PLAYLISTS to stringResource(Res.string.library_playlists),
            Destination.LIKED to stringResource(Res.string.nav_liked),
        ).forEach { (item, label) ->
            val active = item == selected
            Box(
                Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(22.dp))
                    .background(if (active) palette.activeHighlight else palette.surface)
                    .selectable(active, role = Role.Tab) { onSelect(item) },
                contentAlignment = Alignment.Center,
            ) {
                Text(label, color = if (active) MaterialTheme.colors.primary else palette.onBackground, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, fontSize = 14.sp)
            }
        }
    }
}

/** Telefon w poziomie: zakładki z boku, bo pasek na dole zabierał miejsce listom. Niskie okno na komputerze też. */
internal fun useSideTabs(width: Dp, height: Dp): Boolean = width >= 480.dp && height < 480.dp

@Composable
private fun BottomNavigation(selected: Destination, onSelect: (Destination) -> Unit) {
    Row(Modifier.fillMaxWidth().height(56.dp).background(LocalNutaPalette.current.chrome)) {
        NavigationTabs(selected, onSelect) { Modifier.weight(1f).fillMaxHeight() }
    }
}

@Composable
internal fun SideNavigation(selected: Destination, onSelect: (Destination) -> Unit) {
    Column(Modifier.width(88.dp).fillMaxHeight().background(LocalNutaPalette.current.chrome)) {
        NavigationTabs(selected, onSelect) { Modifier.weight(1f).fillMaxWidth() }
    }
}

@Composable
private fun NavigationTabs(selected: Destination, onSelect: (Destination) -> Unit, tabModifier: () -> Modifier) {
    val palette = LocalNutaPalette.current
    // Statystyki i Historia otwierają się ze Startu, więc podświetlają Start.
    val current = when (selected) {
        in LibraryDestinations -> Destination.PLAYLISTS
        Destination.STATS, Destination.HISTORY -> Destination.HOME
        else -> selected
    }
    listOf(
        Triple(Destination.HOME, NutaIcons.Home, stringResource(Res.string.nav_home)),
        Triple(Destination.SEARCH, NutaIcons.Search, stringResource(Res.string.nav_search_short)),
        Triple(Destination.PLAYLISTS, NutaIcons.Library, stringResource(Res.string.nav_playlists)),
    ).forEach { (item, icon, label) ->
        val active = item == current
        val color = if (active) MaterialTheme.colors.primary else palette.muted
        Column(
            tabModifier().selectable(active, role = Role.Tab) { onSelect(item) },
            Arrangement.Center,
            Alignment.CenterHorizontally,
        ) {
            Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(24.dp))
            Text(label, color = color, fontSize = 12.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, maxLines = 1)
        }
    }
}

// SettingsScreen, SettingsGroup i SettingOptions: patrz screens/SettingsScreen.kt

@Composable
private fun Sidebar(selected: Destination, onSelect: (Destination) -> Unit) {
    val palette = LocalNutaPalette.current
    Column(Modifier.width(190.dp).fillMaxHeight().background(palette.chrome).padding(16.dp)) {
        Text(stringResource(Res.string.sidebar_navigation), color = palette.muted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Destination.entries.forEach { item ->
            val active = item == selected
            Box(
                Modifier.fillMaxWidth()
                    .background(if (active) palette.activeHighlight else Color.Transparent, RoundedCornerShape(8.dp))
                    .clickable { onSelect(item) }
                    .padding(horizontal = 12.dp, vertical = 11.dp),
            ) {
                Text(destinationLabel(item), color = if (active) MaterialTheme.colors.primary else palette.onBackground, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
            }
            Spacer(Modifier.height(4.dp))
        }
        Spacer(Modifier.weight(1f))
        Text(stringResource(Res.string.sidebar_phase), color = palette.onMuted, fontSize = 11.sp)
    }
}

@Composable
private fun destinationLabel(destination: Destination): String = stringResource(
    when (destination) {
        Destination.HOME -> Res.string.nav_home
        Destination.PLAYLISTS -> Res.string.nav_playlists
        Destination.LIKED -> Res.string.nav_liked
        Destination.SEARCH -> Res.string.nav_search
        Destination.STATS -> Res.string.nav_stats
        Destination.HISTORY -> Res.string.nav_history
        Destination.QUEUE -> Res.string.nav_queue
        Destination.SETTINGS -> Res.string.nav_settings
        Destination.DIAGNOSTICS -> Res.string.nav_diagnostics
    },
)

// HomeScreen: patrz screens/HomeScreen.kt

// PlaylistsScreen i PlaylistDetails: patrz screens/PlaylistsScreen.kt

// LikedScreen: patrz screens/LikedScreen.kt

// SearchScreen i SearchScopeCheckbox: patrz screens/SearchScreen.kt

// QueueScreen: patrz screens/QueueScreen.kt
