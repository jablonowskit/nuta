package app.nuta.android

import android.content.SharedPreferences
import android.net.Uri
import android.util.Base64
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.session.MediaController
import app.nuta.core.logging.NutaLogger
import app.nuta.player.LongTrackPositions
import app.nuta.core.models.PlayerState
import app.nuta.core.models.PlayerStatus
import app.nuta.core.models.Track
import app.nuta.core.models.nextIndexIn
import app.nuta.core.models.withAppended
import app.nuta.core.models.withInsertedNext
import app.nuta.core.models.withMoved
import app.nuta.core.models.withRemovedOther
import app.nuta.core.models.withResolvedDuration
import app.nuta.core.models.withShuffledUpcoming
import app.nuta.domain.AudioPlayer
import app.nuta.offline.OfflineFirstMediaService
import app.nuta.offline.OfflineLibrary
import app.nuta.settings.LoudnessNormalization
import app.nuta.settings.PlaybackSettingsStore
import app.nuta.youtube.YouTubeMediaService
import app.nuta.youtube.YouTubeResolution
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class Media3AudioPlayer(
    private val player: Player,
    private val scope: CoroutineScope,
    private val youtube: YouTubeMediaService,
    private val logger: NutaLogger,
    private val queuePreferences: SharedPreferences,
    private val settingsStore: PlaybackSettingsStore,
    private val wakeLock: PlaybackWakeLock,
    private val offline: OfflineLibrary,
    private val isOnline: () -> Boolean,
    /** `false`, gdy po bieżącym utworze ma zapaść cisza (wyłącznik „do końca utworu”). */
    private val gaplessAllowed: Flow<Boolean>,
) : AudioPlayer {
    /** Pozycja z poprzedniej sesji — użyta raz przy pierwszym odtworzeniu przywróconego utworu. */
    private var pendingResumePositionMs = queuePreferences.getLong("positionMs", 0L).coerceAtLeast(0L)
    private var lastPositionSaveMs = 0L
    private val longTrackPositions = LongTrackPositions(
        load = { queuePreferences.getString("longTrackPositions", "").orEmpty() },
        save = { queuePreferences.edit().putString("longTrackPositions", it).apply() },
    )
    private val stateFlow = MutableStateFlow(restoreQueue())
    override val state: StateFlow<PlayerState> = stateFlow.asStateFlow()
    private val loadLock = Any()
    private var loadJob: Job? = null
    private var playbackGeneration = 0L
    private var ticker: Job? = null
    /** Rośnie przy każdym [startTicker]; pozwala starej korutynie rozpoznać, że jest już nieaktualna. */
    private var tickerGeneration = 0
    private var retryingAfterError = false
    private var consecutiveFailures = 0
    /** Reset retryingAfterError czeka na STABLE_PLAYBACK_MS realnie lecącego dźwięku, nie na samo
        chwilowe player.isPlaying == true zaraz po udanym rozwiązaniu URL-a. Bez tego utwór, który
        pada kilka sekund po starcie (typowe dla wygasających/blokowanych URLi YouTube z HTTP 403),
        zdążył na moment "zagrać", zerując flagę PRZED wystąpieniem błędu — retry nigdy się nie
        wysycał i player w kółko odtwarzał ten sam zepsuty utwór (resolve → play → 403 → resolve...). */
    private var stabilityJob: Job? = null
    /**
     * Wpisy trzymają żywe [Deferred], więc mapa nie może rosnąć bez końca — utwory, których
     * użytkownik nigdy nie odtworzy, zostawały w niej na cały czas życia procesu. Kolejność
     * wstawiania z LinkedHashMap pozwala eksmitować najstarsze zamiast blokować nowe prefetche.
     * Dostęp zawsze pod [prefetchLock].
     */
    private val prefetchCache = LinkedHashMap<String, Deferred<YouTubeResolution>>()
    private val prefetchLock = Any()
    private var released = false
    /**
     * Następny utwór dołożony do playlisty ExoPlayera: przechodzi do niego sam, bez ciszy.
     * Zmieniane wyłącznie w wątku głównym, tak jak sam [player].
     */
    @Volatile private var upNext: UpNext? = null
    /** Utwór, przy którym player zgłosił błąd z czekającym następnym — ten idzie już zwykłą drogą. */
    @Volatile private var gaplessBlockedId: String? = null
    @Volatile private var gaplessOn = true
    private var upNextJob: Job? = null
    private var preloadJob: Job? = null
    private var loudnessScanJob: Job? = null
    private var loudnessSettingsJob: Job? = null
    /** Adres bieżącego strumienia — tylko do skanu głośności, nigdy nie logowany. */
    private var currentStreamUrl: String? = null
    private var currentStreamDurationMs = 0L
    private var currentStreamContentLength = 0L
    /**
     * Pauza przyszła, zanim [loadTrack] skończył resolve — wtedy nie wolno mu na końcu wołać
     * play(). Inaczej wyłącznik „do końca utworu” (pauza tuż po przejściu na następny) i pauza
     * użytkownika w trakcie ładowania przegrywały z resolve i muzyka grała dalej.
     * Zeruje ją tylko świadoma akcja użytkownika (play/next/previous/playAt), nie auto-przejście.
     */
    @Volatile private var pauseRequested = false
    /**
     * Trwa rozwiązywanie strumienia: player trzyma jeszcze poprzedni utwór, więc przewinięcie
     * trafia do [seekWhileLoadingMs], a [loadTrack] przekaże je razem z nowym strumieniem. Osobno od
     * positionMs, bo tam spóźniony ticker może jeszcze wpisać pozycję poprzedniego utworu.
     */
    @Volatile private var awaitingStream = false
    @Volatile private var seekWhileLoadingMs: Long? = null
    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                // Pusty player po prepare() też zgłasza ENDED, a to nie jest koniec utworu.
                Player.STATE_ENDED -> if (player.mediaItemCount > 0) scope.launch { advanceAfterEnd() }
                else -> refreshPlayingState()
            }
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // Zatrzymanie tickera na pauzie/stopie: wcześniej biegał dalej i co pół sekundy
            // przepisywał pozycję oraz zapisywał ją do preferencji, mimo że nic nie grało.
            if (isPlaying) startTicker() else stopTicker()
            refreshPlayingState()
        }
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            // W trakcie ładowania item ma już mediaId nowego utworu (publishSessionMetadata), ale
            // strumień i pozycję jeszcze starego — taki skok przypisałby nowemu utworowi końcówkę
            // poprzedniego (podwójne scrobble z ListenBrainz, 27.10.2026).
            if (stateFlow.value.status == PlayerStatus.LOADING || stateFlow.value.status == PlayerStatus.IDLE) return
            // Pozycja należy już do następnego utworu, a stan jeszcze do poprzedniego (patrz onMediaItemTransition).
            if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) return
            val position = newPosition.positionMs.coerceAtLeast(0)
            stateFlow.update { it.copy(positionMs = position) }
            savePlayingPosition(position)
        }
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            onAutoTransition(mediaItem?.mediaId)
        }
        override fun onPlayerError(error: PlaybackException) {
            upNext?.let { gaplessBlockedId = it.track.id }
            dropUpNext()
            // musi pójść PRZED odczytem retryingAfterError — inaczej opóźnione zerowanie ze
            // stabilityJob (zaplanowane, gdy dźwięk na chwilę ruszył) mogło wskoczyć między
            // start błędu a ten odczyt i zresetować flagę tuż przed jej użyciem
            cancelStabilityJob()
            stateFlow.update { it.copy(status = PlayerStatus.ERROR, errorMessage = error.errorCodeName) }
            if (!retryingAfterError && stateFlow.value.currentTrack != null) {
                retryingAfterError = true
                val failedGeneration = playbackGeneration
                scope.launch {
                    delay(250)
                    // w tym czasie użytkownik mógł włączyć inny utwór — nie przerywamy mu startu
                    if (failedGeneration != playbackGeneration) {
                        retryingAfterError = false
                        return@launch
                    }
                    withContext(Dispatchers.Main) {
                        // bez tego retry po chwilowym błędzie sieci zaczynał utwór od 0:00
                        pendingResumePositionMs = player.currentPosition.takeIf { it > 0 } ?: stateFlow.value.positionMs
                        // Bez clearMediaItems: pusta lista zdejmuje powiadomienie i usługę z pierwszego
                        // planu (MediaNotificationManager), a przy zablokowanym telefonie Android nie
                        // pozwala jej tam wrócić — odtwarzanie stawało po pierwszym błędzie strumienia.
                        player.stop()
                    }
                    startPlayback()
                }
            } else if (retryingAfterError) {
                skipFailedTrack("playback_failed")
            }
            logger.error("Media3Player", "playback_failed", "Media3 zgłosił błąd odtwarzania", throwable = error)
        }
    }
    private var bridgeQueueJob: Job? = null
    private var bridgeBufferingJob: Job? = null
    private var wakeLockJob: Job? = null

    init {
        player.addListener(playerListener)
        PlaybackQueueBridge.onNext = { scope.launch { next() } }
        PlaybackQueueBridge.onPrevious = { scope.launch { previous() } }
        bridgeQueueJob = scope.launch {
            stateFlow.collect { state ->
                PlaybackQueueBridge.hasNext.value = state.currentIndex + 1 in state.queue.indices
                PlaybackQueueBridge.hasPrevious.value = state.currentIndex - 1 in state.queue.indices
            }
        }
        // Zwolnienie z opóźnieniem: przejście między utworami i ponowienie po błędzie przechodzą
        // na chwilę przez IDLE/ERROR, a blokada nie może wtedy puścić.
        wakeLockJob = scope.launch {
            try {
                stateFlow
                    .map { it.status == PlayerStatus.LOADING || it.status == PlayerStatus.PLAYING }
                    .distinctUntilChanged()
                    .collectLatest { active ->
                        if (active) wakeLock.acquire() else {
                            delay(WAKE_LOCK_GRACE_MS)
                            wakeLock.release()
                        }
                    }
            } finally {
                // tutaj, nie w release(): cancel() nie czeka, więc korutyna mogłaby założyć blokadę już po zwolnieniu
                wakeLock.release()
            }
        }
        // Kolejka zmieniła następny utwór (przeciągnięcie, „odtwórz jako następny”, tasowanie,
        // dołożenie podobnych) albo włączono wyłącznik: czekający utwór trzeba podmienić lub zdjąć.
        upNextJob = scope.launch {
            combine(
                stateFlow.map { it.queue.getOrNull(it.currentIndex + 1)?.id to (it.status == PlayerStatus.PLAYING) }.distinctUntilChanged(),
                gaplessAllowed.distinctUntilChanged(),
            ) { (nextId, playing), allowed -> Triple(nextId, playing, allowed) }.collect { (nextId, playing, allowed) ->
                gaplessOn = allowed
                withContext(Dispatchers.Main) { if (!allowed || upNext?.track?.id != nextId) dropUpNext() }
                if (playing && nextId != null) preloadNextTrack()
            }
        }
        // jedyne źródło prawdy o LOADING/PLAYING/PAUSED: reaguje zarówno na eventy playera jak i na
        // prawdziwy stan buforowania z serwisu, niezależnie od kolejności ich napłynięcia.
        // MediaController wymaga wywołań z głównego wątku — stąd Dispatchers.Main tutaj.
        bridgeBufferingJob = scope.launch(Dispatchers.Main) {
            PlaybackQueueBridge.buffering.collect { refreshPlayingState() }
        }
        // Po reconnect MediaController ExoPlayer w serwisie może już grać — bez sync UI zostaje
        // przy IDLE/pozycji z prefs, mimo że dźwięk leci (przegląd reconnect 2026-10-03).
        scope.launch(Dispatchers.Main) { syncFromPlayer() }
        // Skan i normalizacja ruszają wyłącznie przy Łagodne/Normalne. Wyłączenie w trakcie
        // utworu przerywa trwający skan; ponowne włączenie skanuje bieżący strumień od nowa.
        loudnessSettingsJob = scope.launch {
            var previous = settingsStore.settings.value.loudnessNormalization
            settingsStore.settings.collect { settings ->
                val mode = settings.loudnessNormalization
                if (mode == previous) return@collect
                val wasOff = previous == LoudnessNormalization.OFF
                previous = mode
                if (mode == LoudnessNormalization.OFF) {
                    loudnessScanJob?.cancel()
                    loudnessScanJob = null
                } else if (wasOff) {
                    val track = stateFlow.value.currentTrack ?: return@collect
                    val url = currentStreamUrl ?: return@collect
                    startLoudnessScan(track, url, currentStreamDurationMs, currentStreamContentLength)
                }
            }
        }
    }

    /**
     * Zwalnia listenery i korutyny tego wrappera.
     * @param releaseController true przy podmianie na nowy MediaController; false w
     *   `onDisconnected`, gdzie kontroler jest już w trakcie zwalniania przez sesję.
     */
    fun release(releaseController: Boolean = true) {
        if (released) return
        released = true
        cancelLoad()
        stopTicker()
        cancelStabilityJob()
        preloadJob?.cancel()
        upNextJob?.cancel()
        upNext = null
        loudnessScanJob?.cancel()
        loudnessSettingsJob?.cancel()
        currentStreamUrl = null
        bridgeQueueJob?.cancel()
        bridgeBufferingJob?.cancel()
        wakeLockJob?.cancel()
        synchronized(prefetchLock) {
            prefetchCache.values.forEach { it.cancel() }
            prefetchCache.clear()
        }
        player.removeListener(playerListener)
        // AppServices woła release() PRZED utworzeniem nowego playera, więc bridge jest jeszcze nasz.
        PlaybackQueueBridge.onNext = null
        PlaybackQueueBridge.onPrevious = null
        if (releaseController) {
            runCatching { (player as? MediaController)?.release() }
        }
    }

    /** Dopasowuje stateFlow do aktualnego ExoPlayera (po reconnect / cold start z żywą sesją). */
    private fun syncFromPlayer() {
        if (released) return
        // Utwór dołożony przez poprzedni wrapper: nie mamy jego danych, a player przeszedłby do niego sam.
        val following = player.currentMediaItemIndex + 1
        if (upNext == null && player.mediaItemCount > following) player.removeMediaItems(following, player.mediaItemCount)
        val mediaId = player.currentMediaItem?.mediaId?.takeIf { it.isNotBlank() }
        val position = player.currentPosition.coerceAtLeast(0)
        val state = stateFlow.value
        val index = when {
            mediaId != null -> state.queue.indexOfFirst { it.id == mediaId }.takeIf { it >= 0 }
            else -> null
        } ?: state.currentIndex
        if (index !in state.queue.indices && player.mediaItemCount == 0) return
        val status = when {
            PlaybackQueueBridge.buffering.value -> PlayerStatus.LOADING
            player.isPlaying -> PlayerStatus.PLAYING
            player.playbackState == Player.STATE_READY -> PlayerStatus.PAUSED
            player.playbackState == Player.STATE_ENDED -> PlayerStatus.ENDED
            player.mediaItemCount > 0 -> PlayerStatus.LOADING
            else -> state.status
        }
        if (player.isPlaying) {
            pendingResumePositionMs = 0
            startTicker()
        }
        stateFlow.update { current -> current.copy(
            currentIndex = if (index in state.queue.indices) index else state.currentIndex,
            positionMs = if (player.mediaItemCount > 0) position else state.positionMs,
            status = status,
            errorMessage = null,
        ) }
        if (player.mediaItemCount > 0) savePosition(position)
        logger.info(
            "Media3Player",
            "synced_from_player",
            "Zsynchronizowano stan UI z ExoPlayerem",
            fields = mapOf(
                "status" to status.name,
                "positionMs" to position.toString(),
                "mediaId" to (mediaId ?: ""),
            ),
        )
    }

    /** Jedyne miejsce, które ustawia LOADING/PLAYING/PAUSED — unika wyścigu między eventami playera a bridge.buffering. */
    private fun refreshPlayingState() {
        if (stateFlow.value.currentTrack == null) return
        when {
            PlaybackQueueBridge.buffering.value -> {
                cancelStabilityJob()
                stateFlow.update { it.copy(status = PlayerStatus.LOADING) }
            }
            player.isPlaying -> {
                if (stabilityJob?.isActive != true) {
                    stabilityJob = scope.launch { delay(STABLE_PLAYBACK_MS); retryingAfterError = false; consecutiveFailures = 0 }
                }
                stateFlow.update { it.copy(status = PlayerStatus.PLAYING) }
            }
            // dowolny status "w trakcie" (w tym LOADING po seeku podczas pauzy) wraca do PAUSED — nie tylko z PLAYING,
            // inaczej pauza + seek zostawiały UI zablokowane na LOADING (brak pasującej gałęzi)
            player.playbackState == Player.STATE_READY && stateFlow.value.status !in TERMINAL_STATUSES -> {
                cancelStabilityJob()
                stateFlow.update { it.copy(status = PlayerStatus.PAUSED) }
            }
        }
    }

    private fun cancelStabilityJob() { stabilityJob?.cancel(); stabilityJob = null }

    override suspend fun setQueue(tracks: List<Track>, startIndex: Int) {
        require(startIndex in tracks.indices || tracks.isEmpty())
        cancelLoad()
        pendingResumePositionMs = 0
        withContext(Dispatchers.Main) { player.stop(); player.clearMediaItems() }
        stateFlow.value = PlayerState(queue = tracks, currentIndex = if (tracks.isEmpty()) -1 else startIndex)
        saveQueue()
        savePosition(0)
    }
    override suspend fun insertNext(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        stateFlow.update { it.withInsertedNext(tracks) }
        saveQueue()
    }
    override suspend fun moveInQueue(from: Int, to: Int) {
        stateFlow.update { it.withMoved(from, to) }
        saveQueue()
    }
    override suspend fun appendToQueue(tracks: List<Track>) { if (tracks.isNotEmpty()) { stateFlow.update { it.withAppended(tracks) }; saveQueue() } }

    override suspend fun removeFromQueue(index: Int) {
        val state = stateFlow.value
        if (index !in state.queue.indices) return
        val newQueue = state.queue.toMutableList().apply { removeAt(index) }
        if (newQueue.isEmpty()) { clearQueue(); return }
        when {
            index < state.currentIndex -> {
                // utwór przed aktualnym: samo przesunięcie indeksu, bez dotykania playera
                stateFlow.update { it.withRemovedOther(index, state.queue[index].id) }
                saveQueue()
            }
            index == state.currentIndex -> {
                val wasPlaying = state.status == PlayerStatus.PLAYING || state.status == PlayerStatus.LOADING
                val newIndex = index.coerceAtMost(newQueue.lastIndex)
                cancelLoad()
                pendingResumePositionMs = 0
                withContext(Dispatchers.Main) { player.stop(); player.clearMediaItems() }
                stateFlow.value = PlayerState(queue = newQueue, currentIndex = newIndex)
                saveQueue(); savePosition(0)
                if (wasPlaying) startPlayback()
            }
            else -> {
                // utwór po aktualnym: nie wpływa na to, co gra teraz
                stateFlow.update { it.withRemovedOther(index, state.queue[index].id) }
                saveQueue()
            }
        }
    }

    override suspend fun clearQueue() {
        cancelLoad()
        pendingResumePositionMs = 0
        ticker?.cancel()
        withContext(Dispatchers.Main) { player.stop(); player.clearMediaItems() }
        stateFlow.value = PlayerState()
        saveQueue()
        savePosition(0)
    }
    override suspend fun shuffleUpcoming() {
        val state = stateFlow.value
        if (state.currentIndex !in state.queue.indices) return
        stateFlow.update { it.withShuffledUpcoming() }
        saveQueue()
        logger.info("Media3Player", "queue_shuffled", "Przetasowano pozostałe utwory kolejki")
    }

    override suspend fun prefetch(tracks: List<Track>) {
        val state = stateFlow.value
        tracks.take(PREFETCH_LIMIT).forEach { track ->
            if (track.id == state.currentTrack?.id) return@forEach
            synchronized(prefetchLock) {
                if (prefetchCache.containsKey(track.id)) return@synchronized
                val startedAtMs = System.currentTimeMillis()
                logger.info("Media3Player", "prefetch_started", "Rozpoczęto prefetch strumienia", fields = mapOf("track" to track.title))
                prefetchCache[track.id] = scope.async {
                    youtube.resolve(track).also {
                        logger.info("Media3Player", "prefetch_ready", "Prefetch gotowy", fields = mapOf(
                            "track" to track.title,
                            "ms" to (System.currentTimeMillis() - startedAtMs).toString(),
                        ))
                    }
                }
                evictOldestPrefetchesLocked()
            }
        }
    }

    /**
     * Skan 9 fragmentów bieżącego utworu. Działa tylko przy włączonej normalizacji
     * (Łagodne albo Normalne). Startuje po `prepare()`, żeby nie opóźniać dźwięku.
     * Wynik trafia do procesora tylko wtedy, gdy utwór się w międzyczasie nie zmienił
     * i ustawienie nadal jest włączone.
     */
    private fun startLoudnessScan(track: Track, url: String, durationMs: Long, contentLength: Long) {
        loudnessScanJob?.cancel()
        if (settingsStore.settings.value.loudnessNormalization == LoudnessNormalization.OFF) return
        val processor = PlaybackQueueBridge.loudnessProcessor ?: return
        val ticket = processor.scanTicket()
        loudnessScanJob = scope.launch(Dispatchers.IO) {
            val startedAtMs = System.currentTimeMillis()
            val rms = runCatching {
                TrackLoudnessScanner.scanLoudestRms(
                    url = url,
                    durationHintMs = durationMs,
                    contentLength = contentLength,
                    equalizerPreset = settingsStore.settings.value.equalizer,
                )
            }.onFailure { error ->
                if (error is CancellationException) throw error
                logger.warn("Media3Player", "loudness_scan_failed", "Skan głośności utworu się nie udał", fields = mapOf(
                    "track" to track.title,
                    "reason" to (error.message ?: error::class.simpleName.orEmpty()),
                ))
            }.getOrNull()
            if (settingsStore.settings.value.loudnessNormalization == LoudnessNormalization.OFF) return@launch
            if (rms == null) {
                logger.info("Media3Player", "loudness_scan_empty", "Skan głośności nie dał pomiaru — zostaje korekta na żywo", fields = mapOf(
                    "track" to track.title,
                    "ms" to (System.currentTimeMillis() - startedAtMs).toString(),
                ))
                return@launch
            }
            processor.applyScan(ticket, rms)
            logger.info("Media3Player", "loudness_scan_ready", "Skan głośności ustawił bazę utworu", fields = mapOf(
                "track" to track.title,
                "rms" to rms.toString(),
                "ms" to (System.currentTimeMillis() - startedAtMs).toString(),
            ))
        }
    }

    /**
     * Po starcie utworu przygotowuje następny z kolejki: adres (prefetch) i początek dźwięku.
     * Woła to sam player, nie UI — prefetch z UI zależy od widocznej listy i staje przy
     * wygaszonym ekranie (kompozycja nie dostaje klatek), a wtedy najczęściej leci muzyka.
     * Tylko jeden następny utwór: bajty dla kilku marnowałyby transfer przy przeskakiwaniu.
     */
    private fun preloadNextTrack() {
        if (!settingsStore.settings.value.prefetchEnabled) return
        val state = stateFlow.value
        val next = state.queue.getOrNull(state.currentIndex + 1) ?: return
        val current = state.currentTrack ?: return
        if (upNext?.track?.id == next.id) return
        val generation = synchronized(loadLock) { playbackGeneration }
        preloadJob?.cancel()
        preloadJob = scope.launch(Dispatchers.IO) {
            val resolution = awaitFreshPrefetch(next) ?: return@launch
            preloadStreamStart(next, resolution.stream.url.use { it })
            withContext(Dispatchers.Main) { armUpNext(UpNext(next, resolution, current.id, generation)) }
        }
    }

    /**
     * Czeka na adres następnego utworu. Nieudany albo wygasły wpis usuwa i próbuje ponownie: prefetch
     * z chwili bez sieci zostawał w cache'u, więc następny utwór nigdy nie był gotowy, a przejście
     * miało 1–1,5 s ciszy (24.12.2026, start przy zablokowanym ekranie).
     */
    private suspend fun awaitFreshPrefetch(track: Track): YouTubeResolution? {
        for (waitMs in PRELOAD_RETRY_DELAYS_MS) {
            delay(waitMs)
            prefetch(listOf(track))
            val pending = synchronized(prefetchLock) { prefetchCache[track.id] } ?: return null
            val resolution = runCatching { pending.await() }.getOrNull()
            // runCatching połyka też anulowanie tej korutyny
            currentCoroutineContext().ensureActive()
            if (resolution != null && resolution.isFresh()) return resolution
            synchronized(prefetchLock) { if (prefetchCache[track.id] === pending) prefetchCache.remove(track.id) }
        }
        return null
    }

    private fun YouTubeResolution.isFresh(): Boolean {
        val expiresAtMs = stream.expiresAtMs ?: return true
        return expiresAtMs - System.currentTimeMillis() > PREFETCH_EXPIRY_MARGIN_MS
    }

    private class UpNext(val track: Track, val resolution: YouTubeResolution, val afterTrackId: String, val generation: Long)

    /**
     * Dokłada następny utwór do playlisty ExoPlayera, który przygotowuje go zawczasu i gra zaraz po
     * bieżącym. Przy jednym elemencie w playliście przejście (koniec → nowy strumień → bufor) dawało
     * ~0,3 s ciszy nawet z początkiem w cache'u (290/305/313 ms, zmierzone 24.12.2026).
     */
    private fun armUpNext(candidate: UpNext) {
        if (released || !gaplessOn || awaitingStream || upNext != null || candidate.track.id == gaplessBlockedId) return
        val state = stateFlow.value
        if (!isCurrentLoad(candidate.generation, candidate.afterTrackId)) return
        if (state.queue.getOrNull(state.currentIndex + 1)?.id != candidate.track.id) return
        // Długi utwór wraca do miejsca przerwania — to potrafi tylko zwykły start z pozycją.
        if (longTrackPositions.positionFor(candidate.track) != null) return
        if (player.mediaItemCount != 1 || player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED) return
        upNext = candidate
        player.addMediaItem(mediaItem(candidate.track, candidate.resolution.stream.url.use { it }))
        logger.info("Media3Player", "up_next_armed", "Następny utwór czeka w playerze", fields = mapOf("track" to candidate.track.title))
    }

    private fun dropUpNext() {
        if (upNext == null) return
        upNext = null
        val following = player.currentMediaItemIndex + 1
        if (player.mediaItemCount > following) player.removeMediaItems(following, player.mediaItemCount)
    }

    /** Player sam przeszedł do [upNext] — dźwięk już leci, zostaje dogonić stan kolejki. */
    private fun onAutoTransition(mediaId: String?) {
        val started = upNext ?: return
        // Zdarzenie potrafi przyjść także dla bieżącego utworu (najpewniej gdy sesja odświeży jego dane),
        // i to z powodem ostatniej prawdziwej zmiany (AUTO). Zerowanie [upNext] w takiej chwili gubiło
        // następne przejście: grał już kolejny utwór, a aplikacja pokazywała poprzedni (24.12.2026).
        // Czekający utwór ma zawsze indeks 1 (patrz armUpNext), więc decyduje miejsce w playliście.
        if (player.currentMediaItemIndex == 0 || started.track.id != mediaId) return
        upNext = null
        val previous = stateFlow.value.currentTrack
        val accepted = synchronized(loadLock) {
            val state = stateFlow.value
            val next = state.currentIndex + 1
            // Użytkownik zdążył przełączyć utwór albo zmienić kolejkę: rządzi tamta zmiana.
            val valid = started.generation == playbackGeneration && state.currentTrack?.id == started.afterTrackId &&
                state.queue.getOrNull(next)?.id == started.track.id
            if (valid) {
                playbackGeneration++
                // Stary ticker mógłby wpisać nowemu utworowi pozycję poprzedniego (patrz startTicker).
                stopTicker()
                stateFlow.update {
                    it.copy(
                        currentIndex = next,
                        positionMs = 0,
                        errorMessage = null,
                        streamBitrate = started.resolution.stream.bitrate,
                        streamCodec = started.resolution.stream.codec,
                    ).withResolvedDuration(started.track.id, started.resolution.match.candidate.durationMs)
                }
            }
            valid
        }
        if (!accepted) {
            logger.info("Media3Player", "gapless_rejected", "Kolejka zmieniła się w chwili przejścia")
            // Zmiana kolejki bez zmiany utworu: gra już stary następny, więc startujemy właściwy.
            if (synchronized(loadLock) { started.generation == playbackGeneration }) {
                player.pause()
                scope.launch { advanceAfterEnd() }
            }
            return
        }
        synchronized(prefetchLock) { prefetchCache.remove(started.track.id) }
        if (player.currentMediaItemIndex > 0) player.removeMediaItems(0, player.currentMediaItemIndex)
        previous?.let(longTrackPositions::forget)
        saveQueue()
        savePosition(0)
        logger.info("Media3Player", "gapless_transition", "Przejście bez przerwy", fields = mapOf("track" to started.track.title))
        if (player.isPlaying) startTicker()
        refreshPlayingState()
        val stream = started.resolution.stream
        val url = stream.url.use { it }
        currentStreamUrl = url
        currentStreamContentLength = stream.contentLength ?: 0L
        currentStreamDurationMs = stateFlow.value.durationMs.takeIf { it > 0L } ?: started.resolution.match.candidate.durationMs ?: 0L
        preloadNextTrack()
        startLoudnessScan(started.track, url, currentStreamDurationMs, currentStreamContentLength)
    }

    private fun mediaItem(track: Track, url: String): MediaItem = MediaItem.Builder()
        .setMediaId(track.id)
        .setUri(url)
        .setMediaMetadata(NotificationArtwork.metadata(track, settingsStore.settings.value.loadCovers))
        .build()

    /**
     * Wczytuje początek strumienia do cache'u ExoPlayera. Sam prefetch adresu nie wystarczał:
     * przejście między utworami i tak trwało ~0,8 s (zmierzone 27.10.2026, światłowód) — prawie
     * cały ten czas to pierwsza odpowiedź googlevideo. Z bajtami w cache'u start idzie z dysku.
     *
     * Żądanie od bajtu 0 bez Range, dokładnie jak pierwsze żądanie playera (patrz
     * ClientAwareDataSourceFactory — Range od 0 dawał 403); czytamy tylko [PRELOAD_BYTES] i
     * zamykamy, a CacheDataSource zapisuje przeczytany fragment. Klucz cache'u to URL, ten sam,
     * którego player użyje po prefetch_hit.
     */
    private fun preloadStreamStart(track: Track, url: String) {
        // pobrany utwór i tak idzie z dysku, a ta fabryka umie tylko http
        if (url.startsWith(OfflineFirstMediaService.FileUrlPrefix)) return
        val factory = PlaybackQueueBridge.cachingDataSourceFactory ?: return
        val startedAtMs = System.currentTimeMillis()
        val source = factory.createDataSource()
        runCatching {
            source.open(DataSpec(Uri.parse(url)))
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (total < PRELOAD_BYTES) {
                val read = source.read(buffer, 0, buffer.size)
                if (read == C.RESULT_END_OF_INPUT) break
                total += read
            }
            total
        }.onSuccess { total ->
            logger.info("Media3Player", "preload_ready", "Wczytano początek następnego utworu do cache'u", fields = mapOf(
                "track" to track.title,
                "bytes" to total.toString(),
                "ms" to (System.currentTimeMillis() - startedAtMs).toString(),
            ))
        }.onFailure { error ->
            logger.warn("Media3Player", "preload_failed", "Nie udało się wczytać początku utworu", fields = mapOf(
                "track" to track.title,
                "reason" to (error.message ?: error::class.simpleName.orEmpty()),
            ))
        }
        runCatching { source.close() }
    }

    /** Wymaga trzymania [prefetchLock]. */
    private fun evictOldestPrefetchesLocked() {
        while (prefetchCache.size > PREFETCH_CACHE_LIMIT) {
            val oldest = prefetchCache.entries.firstOrNull() ?: return
            prefetchCache.remove(oldest.key)
            // Anulowanie zwalnia korutynę i połączenie sieciowe wiszące za nieużytym prefetchem.
            oldest.value.cancel()
            logger.debug("Media3Player", "prefetch_evicted", "Usunięto najstarszy wpis prefetchu", fields = mapOf("trackId" to oldest.key))
        }
    }

    override suspend fun cacheSizeBytes(): Long = withContext(Dispatchers.IO) {
        PlaybackQueueBridge.streamCache?.cacheSpace ?: 0L
    }

    override suspend fun clearCache() = withContext(Dispatchers.IO) {
        val cache = PlaybackQueueBridge.streamCache ?: return@withContext
        // usuwanie klucz po kluczu zamiast kasowania plików bezpośrednio — SimpleCache trzyma
        // własny indeks metadanych, więc ręczna ingerencja w katalog na dysku by go rozsynchronizowała
        cache.keys.toList().forEach { key -> runCatching { cache.removeResource(key) } }
        logger.info("Media3Player", "cache_cleared", "Wyczyszczono cache zbuforowanych strumieni")
    }

    /** Zużywa wpis z cache prefetchu, jeśli jest świeży; w przeciwnym razie rozwiązuje strumień normalnie. */
    private suspend fun resolveForPlayback(track: Track): YouTubeResolution {
        val cached = synchronized(prefetchLock) { prefetchCache.remove(track.id) }
        if (cached != null) {
            if (!cached.isCompleted) {
                logger.info("Media3Player", "prefetch_miss_pending", "Prefetch jeszcze się nie zakończył — czekam na niego zamiast startować od nowa", fields = mapOf("track" to track.title))
            }
            // Anulowanie samego prefetchu (eksmisja przez evictOldestPrefetchesLocked) jest tu
            // normalną ścieżką — wtedy po prostu rozwiązujemy strumień od nowa. Ale anulowanie
            // scope'u wywołującego musi lecieć dalej, inaczej startowalibyśmy nowe żądanie
            // sieciowe w już anulowanej korutynie.
            val resolution = try {
                cached.await()
            } catch (error: CancellationException) {
                if (!cached.isCancelled) throw error
                null
            } catch (_: Throwable) {
                null
            }
            if (resolution != null && resolution.isFresh()) {
                logger.info("Media3Player", "prefetch_hit", "Użyto rozwiązania z prefetchu", fields = mapOf("track" to track.title))
                return resolution
            }
            logger.info("Media3Player", "prefetch_expired", "Prefetch wygasł lub się nie udał — rozwiązuję od nowa", fields = mapOf("track" to track.title))
        } else {
            logger.info("Media3Player", "prefetch_miss", "Brak prefetchu dla utworu — rozwiązuję od zera", fields = mapOf("track" to track.title))
        }
        return youtube.resolve(track)
    }

    override suspend fun play() {
        pauseRequested = false
        startPlayback()
    }

    /** Play ze słuchawek, powiadomienia albo samochodu, gdy w playerze nie ma jeszcze strumienia. */
    suspend fun playFromSession() {
        if (awaitingStream) pauseRequested = false else play()
    }

    private suspend fun startPlayback() {
        val track = stateFlow.value.currentTrack ?: return
        if (stateFlow.value.status == PlayerStatus.PAUSED) {
            val resumed = withContext(Dispatchers.Main) { (player.mediaItemCount > 0).also { if (it) player.play() } }
            if (resumed) return
        }
        val job = synchronized(loadLock) {
            val generation = ++playbackGeneration
            loadJob?.cancel()
            scope.launch { loadTrack(track, generation) }.also { loadJob = it }
        }
        job.join()
    }

    private suspend fun loadTrack(track: Track, generation: Long) {
        try {
            val savedPosition = pendingResumePositionMs
            val resumeFromMs = (savedPosition.takeIf { it > 0 } ?: longTrackPositions.positionFor(track))
                ?.takeIf { track.durationMs <= 0 || it < track.durationMs }
            pendingResumePositionMs = 0
            if (!isCurrentLoad(generation, track.id)) return
            loudnessScanJob?.cancel()
            seekWhileLoadingMs = null
            awaitingStream = true
            stateFlow.update { it.copy(
                status = PlayerStatus.LOADING,
                positionMs = resumeFromMs ?: 0,
                errorMessage = null,
                streamBitrate = null,
                streamCodec = null,
            ) }
            // Chip Samsunga czyta MediaItem z sesji, a resolve YouTube trwa sekundy — bez tej
            // podmiany w pasku zostaje poprzedni utwór (ZZ Top przy Limahlu, 2026-10-03).
            withContext(Dispatchers.Main) {
                if (!isCurrentLoad(generation, track.id)) return@withContext
                publishSessionMetadata(track)
            }
            val resolution = resolveForPlayback(track)
            if (!isCurrentLoad(generation, track.id)) return
            val url = resolution.stream.url.use { it }
            currentStreamUrl = url
            currentStreamContentLength = resolution.stream.contentLength ?: 0L
            stateFlow.update { it.copy(
                streamBitrate = resolution.stream.bitrate,
                streamCodec = resolution.stream.codec,
            ).withResolvedDuration(track.id, resolution.match.candidate.durationMs) }
            withContext(Dispatchers.Main) {
                if (!isCurrentLoad(generation, track.id)) return@withContext
                val item = mediaItem(track, url)
                upNext = null
                // Pozycja w setMediaItem, nie seekTo po prepare: MediaController odrzuca seekTo bez
                // słowa, dopóki sesja nie potwierdzi COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM dla nowego
                // itemu — wznowienie po restarcie zaczynało od 0:00 (27.10.2026).
                val startMs = seekWhileLoadingMs ?: resumeFromMs
                awaitingStream = false
                if (startMs != null) player.setMediaItem(item, startMs) else player.setMediaItem(item)
                player.prepare()
                if (!pauseRequested) player.play()
            }
            logger.info("Media3Player", "playback_prepared", "Przekazano strumień YouTube do Media3", fields = mapOf(
                "codec" to resolution.stream.codec,
                "mimeType" to resolution.stream.mimeType,
                "bitrate" to resolution.stream.bitrate.toString(),
            ))
            preloadNextTrack()
            currentStreamDurationMs = stateFlow.value.durationMs.takeIf { it > 0L }
                ?: resolution.match.candidate.durationMs
                ?: 0L
            startLoudnessScan(
                track = track,
                url = url,
                durationMs = currentStreamDurationMs,
                contentLength = currentStreamContentLength,
            )
        } catch (_: CancellationException) {
            // Zmiana kolejki/utworu świadomie anuluje resolve; to nie jest błąd odtwarzania.
        } catch (error: Throwable) {
            if (!isCurrentLoad(generation, track.id)) return
            awaitingStream = false
            stateFlow.update { it.copy(status = PlayerStatus.ERROR, errorMessage = error.message) }
            logger.error("Media3Player", "resolution_failed", "Nie udało się przygotować strumienia YouTube", throwable = error)
            skipFailedTrack("resolution_failed")
        }
    }

    /**
     * Utwór, którego nie da się zagrać (po nieudanym ponowieniu albo błędzie rozwiązywania strumienia),
     * nie zatrzymuje słuchania: przeskakujemy do następnego. Po [MaxConsecutiveFailures] porażkach z rzędu
     * zostajemy w ERROR — przy braku sieci nie przelatujemy całej kolejki. Licznik zeruje stabilne granie.
     * Bez sieci od razu szukamy dalej w kolejce utworu pobranego na urządzenie.
     */
    private fun skipFailedTrack(reason: String) {
        val state = stateFlow.value
        if (pauseRequested) return
        val savedNext = if (isOnline()) null else state.nextIndexIn(offline.state.value.savedIds)
        if (savedNext == null && ++consecutiveFailures >= MaxConsecutiveFailures) return
        val target = savedNext ?: (state.currentIndex + 1)
        if (target !in state.queue.indices) return
        logger.warn("Media3Player", "track_skipped", "Pomijam utwór, którego nie da się zagrać", fields = mapOf(
            "reason" to reason, "track" to state.currentTrack?.title.orEmpty(), "failures" to consecutiveFailures.toString(),
        ))
        retryingAfterError = false
        scope.launch { playAt(target) }
    }

    private fun isCurrentLoad(generation: Long, trackId: String): Boolean =
        synchronized(loadLock) {
            generation == playbackGeneration && stateFlow.value.currentTrack?.id == trackId
        }

    /** Podmienia tylko metadane bieżącego itemu — strumień zostaje, chip w pasku już się zmienia. */
    private fun publishSessionMetadata(track: Track) {
        val metadata = NotificationArtwork.metadata(track, settingsStore.settings.value.loadCovers)
        dropUpNext()
        if (player.mediaItemCount > 0) {
            val index = player.currentMediaItemIndex.coerceAtLeast(0)
            val current = player.getMediaItemAt(index)
            player.replaceMediaItem(index, current.buildUpon().setMediaId(track.id).setMediaMetadata(metadata).build())
        } else {
            // Sesja odrzuca MediaItem bez URI (UnsupportedOperationException w MediaSessionStub,
            // potwierdzone logcatem 27.10.2026) — wtedy chip/powiadomienie zostawały przy starym
            // utworze aż do końca resolve. Atrapa nie jest ładowana: player stoi w IDLE do prepare()
            // z prawdziwym strumieniem w loadTrack.
            player.setMediaItem(MediaItem.Builder().setMediaId(track.id).setUri(PendingStreamUri).setMediaMetadata(metadata).build())
        }
    }

    private fun cancelLoad() {
        synchronized(loadLock) {
            playbackGeneration++
            loadJob?.cancel()
            loadJob = null
            awaitingStream = false
            loudnessScanJob?.cancel()
            currentStreamUrl = null
        }
    }

    override suspend fun pause() = withContext(Dispatchers.Main) {
        pauseRequested = true
        player.pause()
        // w trakcie ładowania player trzyma jeszcze poprzedni utwór — jego pozycja byłaby bzdurą
        if (stateFlow.value.status == PlayerStatus.LOADING || stateFlow.value.status == PlayerStatus.IDLE) return@withContext
        val position = player.currentPosition.coerceAtLeast(0)
        stateFlow.update { it.copy(positionMs = position) }
        savePlayingPosition(position)
    }
    override suspend fun stop() {
        cancelLoad()
        stopTicker()
        withContext(Dispatchers.Main) { player.stop() }
        savePosition(0)
        stateFlow.update { it.copy(status = PlayerStatus.IDLE, positionMs = 0) }
    }
    override suspend fun seekTo(positionMs: Long) {
        // durationMs bywa 0, gdy katalog źródła nie podał długości utworu (np. wynik
        // MusicBrainz z length=null, utwór z lb-radio bez pola duration) — przycinanie do
        // 0..0 zawsze wracałoby na początek, mimo że sam strumień faktycznie da się przewijać.
        val duration = stateFlow.value.durationMs
        val target = if (duration > 0) positionMs.coerceIn(0, duration) else positionMs.coerceAtLeast(0)
        withContext(Dispatchers.Main) {
            stateFlow.update { it.copy(positionMs = target) }
            when {
                awaitingStream -> seekWhileLoadingMs = target
                // Nic nie jest załadowane (np. po restarcie aplikacji) — pozycja czeka na play().
                player.playbackState == Player.STATE_IDLE -> pendingResumePositionMs = target
                else -> player.seekTo(target)
            }
        }
        savePlayingPosition(target)
    }
    override suspend fun next() { pauseRequested = false; move(stateFlow.value.currentIndex + 1) }
    override suspend fun previous() { pauseRequested = false; move(stateFlow.value.currentIndex - 1) }
    override suspend fun playAt(index: Int) { pauseRequested = false; move(index) }
    override suspend fun simulateError() { stateFlow.update { it.copy(status = PlayerStatus.ERROR, errorMessage = "Symulowany błąd") } }

    override suspend fun reloadTrack(trackId: String) {
        synchronized(prefetchLock) { prefetchCache.remove(trackId) }?.cancel()
        // Czekał strumień poprzedniej wersji.
        val rearm = withContext(Dispatchers.Main) { (upNext?.track?.id == trackId).also { if (it) dropUpNext() } }
        if (rearm) preloadNextTrack()
        val state = stateFlow.value
        // IDLE = nic nie jest wczytane, najbliższe play() i tak rozwiąże strumień od nowa.
        if (state.currentTrack?.id != trackId || state.status == PlayerStatus.IDLE) return
        // Pauza zostaje pauzą, także ta z powiadomienia czy słuchawek, która omija pause().
        if (state.status == PlayerStatus.PAUSED) pauseRequested = true
        move(state.currentIndex)
    }

    private suspend fun move(index: Int) {
        if (index !in stateFlow.value.queue.indices) return
        cancelLoad()
        pendingResumePositionMs = 0
        stateFlow.update { it.copy(currentIndex = index, status = PlayerStatus.IDLE, positionMs = 0, errorMessage = null, streamBitrate = null, streamCodec = null) }
        saveQueue()
        savePosition(0)
        // pause zamiast stop: stop przełącza sesję w IDLE i zwija powiadomienie/lock screen na czas rozwiązywania streamu
        withContext(Dispatchers.Main) { player.pause() }
        startPlayback()
    }

    private fun saveQueue() {
        val state = stateFlow.value
        val rows = state.queue.joinToString("\n") { t -> listOf(t.id, t.title, t.artists.joinToString("\u001f"), t.album, t.durationMs.toString(), t.imageUrl.orEmpty()).joinToString("\u001e") { Base64.encodeToString(it.toByteArray(), Base64.NO_WRAP) } }
        queuePreferences.edit().putString("tracks", rows).putInt("index", state.currentIndex).apply()
    }

    /** Pozycja grającego utworu: do wznowienia po restarcie, a w długich utworach także po powrocie do nich. */
    private fun savePlayingPosition(positionMs: Long) {
        savePosition(positionMs)
        val state = stateFlow.value
        state.currentTrack?.let { longTrackPositions.remember(it, positionMs, state.durationMs) }
    }

    private fun savePosition(positionMs: Long) {
        queuePreferences.edit().putLong("positionMs", positionMs.coerceAtLeast(0)).apply()
    }

    private fun restoreQueue(): PlayerState {
        val tracks = queuePreferences.getString("tracks", "").orEmpty().lineSequence().filter(String::isNotBlank).mapNotNull { row -> runCatching {
            val v = row.split("\u001e").map { String(Base64.decode(it, Base64.DEFAULT)) }
            Track(v[0], v[1], v[2].split("\u001f"), v[3], v[4].toLong(), v[5].ifBlank { null })
        }.getOrNull() }.toList()
        val index = queuePreferences.getInt("index", -1).coerceIn(-1, tracks.lastIndex)
        return PlayerState(
            queue = tracks,
            currentIndex = index,
            positionMs = if (index >= 0) pendingResumePositionMs else 0L,
        )
    }
    private suspend fun advanceAfterEnd() {
        stateFlow.value.currentTrack?.let(longTrackPositions::forget)
        val next = stateFlow.value.currentIndex + 1
        if (next in stateFlow.value.queue.indices) move(next) else {
            savePosition(stateFlow.value.positionMs)
            stateFlow.update { it.copy(status = PlayerStatus.ENDED) }
        }
    }
    /** Kończy ticker i unieważnia go, żeby korutyna w locie nie dokonała już zapisu. */
    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
        tickerGeneration++
    }

    /**
     * Ticker pozycji. Każdy start dostaje własny numer generacji, bo `ticker?.cancel()` **nie
     * czeka** na zakończenie poprzedniej korutyny: stara mogła już wisieć w
     * `withContext(Dispatchers.Main) { player.currentPosition }` i po powrocie nadpisywała
     * `positionMs` pozycją POPRZEDNIEGO utworu, wyzerowaną chwilę wcześniej przez [move].
     *
     * Skutek w praktyce (potwierdzony na prawdziwych danych z ListenBrainz 09.09.2026): utwór
     * „Chandelier" (215 s) dostał pozycję 241 s odziedziczoną po „United" (240 s), więc próg
     * scrobblowania (107 s) był spełniony natychmiast po starcie — odsłuchanie zgłoszono po
     * 0 sekundach faktycznego słuchania, z błędnym `listened_at` sprzed czterech minut.
     */
    private fun startTicker() {
        ticker?.cancel()
        val generation = ++tickerGeneration
        ticker = scope.launch {
            while (isActive) {
                delay(500)
                // Odczyt i zapis w jednym kroku wątku głównego: przejście bez przerwy też dzieje się
                // tam, więc nie wciśnie się między nie i nie dostanie pozycji poprzedniego utworu.
                val position = withContext(Dispatchers.Main) {
                    // Zapis tylko jeśli w trakcie oczekiwania nie wystartował nowszy ticker.
                    if (generation != tickerGeneration) return@withContext null
                    player.currentPosition.also { read -> stateFlow.update { it.copy(positionMs = read.coerceAtLeast(0)) } }
                } ?: return@launch
                val now = System.currentTimeMillis()
                if (now - lastPositionSaveMs > 5_000) { lastPositionSaveMs = now; savePlayingPosition(position) }
            }
        }
    }

    internal companion object {
        const val PREFETCH_LIMIT = 5
        /** ~13 s Opus przy 160 kb/s — z zapasem na start, zanim dociągnie się reszta z sieci. */
        const val PRELOAD_BYTES = 256 * 1024
        const val PREFETCH_CACHE_LIMIT = 40
        const val PREFETCH_EXPIRY_MARGIN_MS = 30_000L
        /** Drugi raz od razu (pierwszy wpis mógł być starą porażką), potem coraz rzadziej. */
        val PRELOAD_RETRY_DELAYS_MS = longArrayOf(0L, 0L, 10_000L, 30_000L)
        const val STABLE_PLAYBACK_MS = 8_000L
        const val WAKE_LOCK_GRACE_MS = 10_000L
        const val MaxConsecutiveFailures = 3
        /** Atrapa URI dla wczesnych metadanych — patrz publishSessionMetadata; nigdy nie ładowana. */
        const val PendingStreamUri = "nuta://pending-stream"
        val TERMINAL_STATUSES = setOf(PlayerStatus.IDLE, PlayerStatus.ENDED, PlayerStatus.ERROR)
    }
}
