package app.nuta.player

import app.nuta.core.logging.NutaLogger
import app.nuta.audio.Equalizer
import app.nuta.settings.YouTubePlaybackSettings
import app.nuta.core.models.PlayerState
import app.nuta.core.models.PlayerStatus
import app.nuta.core.models.Track
import app.nuta.core.models.withAppended
import app.nuta.core.models.withInsertedNext
import app.nuta.core.models.withMoved
import app.nuta.core.models.withRemovedOther
import app.nuta.core.models.withResolvedDuration
import app.nuta.core.models.withShuffledUpcoming
import app.nuta.domain.AudioPlayer
import app.nuta.settings.LoudnessNormalization
import app.nuta.settings.PlaybackSettingsStore
import app.nuta.youtube.YouTubeMediaService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class MpvAudioPlayer(
    private val scope: CoroutineScope,
    private val youtube: YouTubeMediaService,
    private val logger: NutaLogger,
    private val settingsStore: PlaybackSettingsStore,
    private val queueStore: FilePlaybackQueueStore = FilePlaybackQueueStore(),
    private val longTrackPositions: LongTrackPositions = fileLongTrackPositions(),
) : AudioPlayer {
    private val _state = MutableStateFlow(queueStore.load())
    override val state: StateFlow<PlayerState> = _state.asStateFlow()
    private val loadMutex = Mutex()
    private val ipc = MpvIpc()
    /** Pozycja do użycia przy najbliższym załadowaniu: z poprzedniej sesji albo przewinięta przed startem. */
    private var pendingResumeMs: Long? = _state.value.positionMs.takeIf { it > 0 }
    private var process: Process? = null
    private var ticker: Job? = null
    private var processLogReader: Job? = null
    private var commandId = 0L
    private var lastPositionSaveMs = 0L
    // Rośnie przy każdej zmianie utworu/zatrzymaniu. Automatyczne przejście na koniec
    // utworu porównuje swój znacznik po zdobyciu loadMutex, żeby nie nadpisać wyboru
    // użytkownika, który w tym samym momencie kliknął next/stop.
    private var playbackGeneration = 0L

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion { shutdown() }
        scope.launch {
            settingsStore.settings.collect { settings ->
                if (process?.isAlive == true) runCatching { sendCommand("set_property", "af", audioFilter(settings)) }
            }
        }
        if (_state.value.queue.isNotEmpty()) {
            logger.info(
                "MpvPlayer",
                "queue_restored",
                "Przywrócono kolejkę z dysku",
                fields = mapOf(
                    "count" to _state.value.queue.size.toString(),
                    "index" to _state.value.currentIndex.toString(),
                ),
            )
        }
    }

    private fun persistQueue() {
        runCatching { queueStore.save(_state.value) }
            .onFailure { logger.warn("MpvPlayer", "queue_save_failed", "Nie zapisano kolejki", fields = mapOf("reason" to (it.message ?: "unknown"))) }
    }

    override suspend fun setQueue(tracks: List<Track>, startIndex: Int) {
        require(startIndex in tracks.indices || tracks.isEmpty()) { "Nieprawidłowy indeks kolejki" }
        loadMutex.withLock {
            stopPlaybackLocked()
            _state.value = PlayerState(queue = tracks, currentIndex = if (tracks.isEmpty()) -1 else startIndex)
        }
        persistQueue()
        logger.info("MpvPlayer", "queue_set", "Ustawiono kolejkę playera", fields = mapOf("count" to tracks.size.toString()))
    }

    override suspend fun insertNext(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        _state.update { it.withInsertedNext(tracks) }
        persistQueue()
    }

    override suspend fun moveInQueue(from: Int, to: Int) {
        _state.update { it.withMoved(from, to) }
        persistQueue()
    }

    override suspend fun appendToQueue(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        _state.update { it.withAppended(tracks) }
        persistQueue()
        logger.info("MpvPlayer", "queue_appended", "Dopisano utwory do kolejki", fields = mapOf("count" to tracks.size.toString(), "queueSize" to _state.value.queue.size.toString()))
    }

    override suspend fun shuffleUpcoming() {
        val state = _state.value
        if (state.currentIndex !in state.queue.indices) return
        _state.update { it.withShuffledUpcoming() }
        persistQueue()
        logger.info("MpvAudioPlayer", "queue_shuffled", "Przetasowano pozostałe utwory kolejki")
    }

    override suspend fun removeFromQueue(index: Int): Unit = loadMutex.withLock {
        val state = _state.value
        if (index !in state.queue.indices) return@withLock
        val newQueue = state.queue.toMutableList().apply { removeAt(index) }
        if (newQueue.isEmpty()) { clearQueueLocked(); return@withLock }
        when {
            index < state.currentIndex -> {
                _state.update { it.withRemovedOther(index, state.queue[index].id) }
            }
            index == state.currentIndex -> {
                val wasPlaying = state.status == PlayerStatus.PLAYING || state.status == PlayerStatus.LOADING
                stopPlaybackLocked()
                _state.update { it.copy(queue = newQueue, currentIndex = index.coerceAtMost(newQueue.lastIndex), positionMs = 0, status = PlayerStatus.IDLE, errorMessage = null) }
                if (wasPlaying) loadCurrentLocked()
            }
            else -> {
                _state.update { it.withRemovedOther(index, state.queue[index].id) }
            }
        }
        persistQueue()
        logger.info("MpvPlayer", "queue_item_removed", "Usunięto utwór z kolejki")
    }

    override suspend fun clearQueue(): Unit = loadMutex.withLock { clearQueueLocked() }

    override suspend fun play() {
        if (_state.value.status == PlayerStatus.PAUSED) {
            loadMutex.withLock {
                // Ponowne sprawdzenie pod blokadą — inna operacja mogła w tym czasie
                // zmienić utwór albo zatrzymać odtwarzanie.
                if (_state.value.status != PlayerStatus.PAUSED) return@withLock
                sendCommand("set_property", "pause", false)
                _state.update { it.copy(status = PlayerStatus.PLAYING) }
                startTicker()
            }
            return
        }
        loadMutex.withLock { loadCurrentLocked() }
    }

    override suspend fun pause(): Unit = loadMutex.withLock {
        if (_state.value.status != PlayerStatus.PLAYING) return@withLock
        sendCommand("set_property", "pause", true)
        ticker?.cancel()
        _state.update { it.copy(status = PlayerStatus.PAUSED) }
    }

    override suspend fun stop(): Unit = loadMutex.withLock {
        stopPlaybackLocked()
        _state.update { it.copy(status = PlayerStatus.IDLE, positionMs = 0, errorMessage = null) }
        logger.info("MpvPlayer", "playback_stopped", "Zatrzymano odtwarzanie audio")
    }

    /** Wymaga trzymania [loadMutex]. */
    private suspend fun loadCurrentLocked() {
        val current = _state.value.currentTrack ?: return
        playbackGeneration++
        val resumeMs = (pendingResumeMs ?: longTrackPositions.positionFor(current))
            ?.takeIf { current.durationMs <= 0 || it < current.durationMs - 5_000 } // przy samym końcu: od początku
        pendingResumeMs = null
        _state.update { it.copy(status = PlayerStatus.LOADING, positionMs = resumeMs ?: 0, errorMessage = null) }
        logger.info("MpvPlayer", "track_resolving", "Rozpoczęto przygotowanie źródła audio")
        try {
            val resolution = youtube.resolve(current)
            youtube.validate(resolution.stream)
            ensureProcess()
            // `start` dotyczy następnego loadfile — ustawiany zawsze, żeby nie przeszedł na kolejny utwór
            // pendingResumeMs: użytkownik mógł przewinąć w trakcie rozwiązywania strumienia
            val startMs = pendingResumeMs ?: resumeMs
            pendingResumeMs = null
            sendCommand("set_property", "start", startMs?.let { (it / 1_000.0).toString() } ?: "none")
            val loadCommand = resolution.stream.url.use { url -> arrayOf("loadfile", url, "replace") }
            sendCommand(*loadCommand)
            sendCommand("set_property", "af", audioFilter(settingsStore.settings.value))
            sendCommand("set_property", "pause", false)
            _state.update { it.copy(status = PlayerStatus.PLAYING)
                .withResolvedDuration(current.id, resolution.match.candidate.durationMs) }
            logger.info("MpvPlayer", "playback_started", "Rozpoczęto odtwarzanie audio", fields = mapOf("codec" to resolution.stream.codec, "container" to resolution.stream.container))
            startTicker()
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            // Nieudany start zostawiłby proces mpv w niespójnym stanie — sprzątamy,
            // żeby kolejne play() nie uznało półmartwego procesu za gotowy.
            shutdownLocked()
            // ponowne play() ma zacząć tam, gdzie miało to
            pendingResumeMs = _state.value.positionMs.takeIf { it > 0 }
            _state.update { it.copy(status = PlayerStatus.ERROR, errorMessage = error.message) }
            logger.error("MpvPlayer", "playback_failed", "Nie udało się uruchomić odtwarzania", throwable = error)
        }
    }

    /** Wymaga trzymania [loadMutex]. */
    private suspend fun stopPlaybackLocked() {
        playbackGeneration++
        pendingResumeMs = null
        ticker?.cancel()
        if (process?.isAlive == true) runCatching { sendCommand("stop") }
    }

    /** Wymaga trzymania [loadMutex]. */
    private suspend fun clearQueueLocked() {
        stopPlaybackLocked()
        _state.value = PlayerState()
        persistQueue()
        logger.info("MpvPlayer", "queue_cleared", "Wyczyszczono kolejkę")
    }

    override suspend fun seekTo(positionMs: Long) {
        // durationMs bywa 0, gdy katalog źródła nie podał długości utworu (np. wynik
        // MusicBrainz z length=null, utwór z lb-radio bez pola duration) — przycinanie do
        // 0..0 zawsze wracałoby na początek, mimo że sam strumień faktycznie da się przewijać.
        val duration = _state.value.durationMs
        val bounded = if (duration > 0) positionMs.coerceIn(0, duration) else positionMs.coerceAtLeast(0)
        if (_state.value.status == PlayerStatus.PLAYING || _state.value.status == PlayerStatus.PAUSED) {
            sendCommand("seek", bounded / 1_000.0, "absolute", "exact")
        } else {
            // mpv nic nie odtwarza (albo jeszcze nie działa) — komenda skończyłaby się wyjątkiem
            pendingResumeMs = bounded
        }
        _state.update { it.copy(positionMs = bounded) }
        persistQueue()
        _state.value.currentTrack?.let { longTrackPositions.remember(it, bounded, duration) }
    }

    override suspend fun next() = moveTo(_state.value.currentIndex + 1)
    override suspend fun previous() = moveTo(_state.value.currentIndex - 1)
    override suspend fun playAt(index: Int) = moveTo(index)
    override suspend fun simulateError() { ticker?.cancel(); _state.update { it.copy(status = PlayerStatus.ERROR, errorMessage = "Symulowany błąd playera") } }

    override suspend fun reloadTrack(trackId: String) {
        val state = _state.value
        if (state.currentTrack?.id != trackId) return
        when (state.status) {
            PlayerStatus.PAUSED -> loadMutex.withLock {
                stopPlaybackLocked()
                _state.update { it.copy(status = PlayerStatus.IDLE, positionMs = 0) }
            }
            PlayerStatus.IDLE -> Unit
            else -> moveTo(state.currentIndex)
        }
    }

    private suspend fun moveTo(index: Int): Unit = loadMutex.withLock {
        if (index !in _state.value.queue.indices) return@withLock
        stopPlaybackLocked()
        _state.update { it.copy(currentIndex = index, status = PlayerStatus.IDLE, positionMs = 0, errorMessage = null) }
        persistQueue()
        loadCurrentLocked()
    }

    private suspend fun ensureProcess() {
        if (process?.isAlive == true) return
        shutdownLocked()
        val output = System.getenv("NUTA_MPV_AUDIO_OUTPUT")?.takeIf(String::isNotBlank) ?: "auto"
        logger.debug("MpvPlayer", "process_starting", "Uruchamianie procesu mpv", fields = mapOf("audioOutput" to output))
        process = ProcessBuilder(
            "mpv", "--idle=yes", "--no-video", "--audio-display=no", "--no-terminal",
            "--msg-level=all=warn", "--ao=$output", "--input-ipc-server=${ipc.address}",
        ).redirectErrorStream(true).start()
        processLogReader = scope.launch(Dispatchers.IO) {
            process?.inputStream?.bufferedReader()?.useLines { lines ->
                lines.forEach { line ->
                    logger.trace("MpvPlayer", "mpv_output", "Komunikat procesu mpv", fields = mapOf("output" to sanitizeMpvOutput(line)))
                }
            }
        }
        repeat(50) {
            if (withContext(Dispatchers.IO) { ipc.isReady() }) {
                logger.info("MpvPlayer", "process_started", "Proces mpv jest gotowy", fields = mapOf("pid" to (process?.pid()?.toString() ?: "unknown")))
                return
            }
            if (process?.isAlive != true) error("Proces mpv zakończył się podczas uruchamiania")
            delay(100)
        }
        error("Nie powstał kanał IPC mpv")
    }

    // Blokujący odczyt z socketu mpv potrafi nigdy nie wrócić, gdy proces zawiesi się
    // (np. po awarii urządzenia audio) — bez limitu czasu zablokowałby cały ticker.
    private suspend fun sendCommand(vararg values: Any): JsonObject = withTimeout(IPC_TIMEOUT_MS) {
        sendCommandInternal(*values)
    }

    private suspend fun sendCommandInternal(vararg values: Any): JsonObject = withContext(Dispatchers.IO) {
        val requestId = synchronized(this@MpvAudioPlayer) { ++commandId }
        val command = JsonArray(values.map { if (it is Boolean) JsonPrimitive(it) else if (it is Number) JsonPrimitive(it) else JsonPrimitive(it.toString()) })
        val commandName = values.firstOrNull()?.toString() ?: "unknown"
        logger.trace("MpvPlayer", "ipc_command_sent", "Wysyłanie komendy IPC", fields = mapOf("command" to commandName, "requestId" to requestId.toString()))
        val payload = "{\"command\":$command,\"request_id\":$requestId}\n".toByteArray(StandardCharsets.UTF_8)
        val response = ipc.exchange(payload, requestId)
            ?: error("Brak odpowiedzi mpv dla komendy $commandName (requestId=$requestId)")
        val error = response["error"]?.jsonPrimitive?.content ?: "missing"
        logger.trace("MpvPlayer", "ipc_response_received", "Odebrano odpowiedź IPC", fields = mapOf("command" to commandName, "requestId" to requestId.toString(), "result" to error))
        // At EOF some properties disappear before idle-active becomes true.
        // Keep polling so the queue can advance on that reliable signal.
        if (error != "success" && !(commandName == "get_property" && error == "property unavailable")) {
            error("mpv odrzucił komendę $commandName: $error")
        }
        response
    }

    private fun startTicker() {
        ticker?.cancel()
        val generation = playbackGeneration
        ticker = scope.launch {
            while (isActive && _state.value.status == PlayerStatus.PLAYING) {
                delay(1_000)
                try {
                    if (process?.isAlive != true) error("Proces mpv nie działa")
                    val position = property("time-pos").asNumberOrNull()?.times(1_000)?.toLong()
                    val paused = property("pause").asBooleanOrNull()
                    val eof = property("eof-reached").asBooleanOrNull() == true
                    val idle = property("idle-active").asBooleanOrNull() == true
                    logger.trace(
                        "MpvPlayer", "playback_state_polled", "Odczytano stan odtwarzania z mpv",
                        fields = mapOf(
                            "positionMs" to (position?.toString() ?: "unavailable"),
                            "paused" to (paused?.toString() ?: "unavailable"),
                            "eof" to eof.toString(), "idle" to idle.toString(),
                        ),
                    )
                    // Strażnik generacji jak niżej przy utracie audio: odczyt `time-pos` idzie
                    // przez IPC, więc po powrocie utwór mógł już się zmienić (auto-przejście
                    // kolejki zeruje positionMs). Bez tego stara pozycja nadpisywała nową i
                    // scrobbler widział pozycję z POPRZEDNIEGO utworu — ten sam błąd, który na
                    // Androidzie dał błędny wpis w ListenBrainz (patrz Media3AudioPlayer.startTicker).
                    if (generation != playbackGeneration) return@launch
                    if (position != null) {
                        _state.update { it.copy(positionMs = position.coerceAtLeast(0)) }
                        val now = System.currentTimeMillis()
                        if (now - lastPositionSaveMs > 5_000) {
                            lastPositionSaveMs = now
                            persistQueue()
                            _state.value.currentTrack?.let { longTrackPositions.remember(it, position, _state.value.durationMs) }
                        }
                    }
                    // Odpowiednik ACTION_AUDIO_BECOMING_NOISY z Androida: gdy zniknie
                    // urządzenie wyjściowe (Bluetooth/słuchawki), mpv zwalnia AO i dalej
                    // "odtwarza" w ciszę. Pauzujemy, zamiast gubić pozycję w utworze.
                    if (!eof && !idle && audioOutputLost()) {
                        logger.info("MpvPlayer", "audio_output_lost", "Utracono urządzenie audio — pauzuję odtwarzanie")
                        scope.launch {
                            loadMutex.withLock {
                                if (generation != playbackGeneration) return@withLock
                                if (_state.value.status != PlayerStatus.PLAYING) return@withLock
                                runCatching { sendCommand("set_property", "pause", true) }
                                _state.update { it.copy(status = PlayerStatus.PAUSED) }
                            }
                        }
                        break
                    }
                    if (eof || idle) {
                        scope.launch {
                            loadMutex.withLock {
                                // Użytkownik mógł w tym czasie przełączyć utwór lub zatrzymać
                                // odtwarzanie — wtedy to auto-przejście jest już nieaktualne.
                                if (generation != playbackGeneration) return@withLock
                                _state.value.currentTrack?.let(longTrackPositions::forget)
                                val nextIndex = _state.value.currentIndex + 1
                                if (nextIndex in _state.value.queue.indices) {
                                    _state.update { it.copy(
                                        currentIndex = nextIndex,
                                        status = PlayerStatus.IDLE,
                                        positionMs = 0,
                                        errorMessage = null,
                                    ) }
                                    logger.info(
                                        "MpvPlayer",
                                        "queue_auto_advance",
                                        "Automatyczne przejście do następnego utworu",
                                        fields = mapOf(
                                            "nextIndex" to nextIndex.toString(),
                                            "queueSize" to _state.value.queue.size.toString(),
                                        ),
                                    )
                                    loadCurrentLocked()
                                } else {
                                    _state.update { it.copy(status = PlayerStatus.ENDED) }
                                    logger.info("MpvPlayer", "playback_ended", "MPV zakończył ostatni utwór kolejki")
                                }
                            }
                        }
                        break
                    }
                    if (paused == true) _state.update { it.copy(status = PlayerStatus.PAUSED) }
                } catch (error: Throwable) {
                    // ticker.cancel() z pause()/stop w trakcie zapytania IPC to nie błąd mpv — bez tego
                    // ERROR nadpisywał PAUSED i play() ładował utwór od 0. Timeout (żywa korutyna) już tak.
                    if (error is CancellationException && !currentCoroutineContext().isActive) throw error
                    _state.update { it.copy(status = PlayerStatus.ERROR, errorMessage = error.message) }
                    logger.error("MpvPlayer", "playback_monitor_failed", "Utracono kontakt z procesem mpv", throwable = error)
                    break
                }
            }
        }
    }

    private suspend fun property(name: String): JsonElement = sendCommand("get_property", name)["data"] ?: JsonNull

    /**
     * Wykrywa zniknięcie wyjścia audio. Przy aktywnym odtwarzaniu mpv zawsze ma
     * zainicjowane AO — jego brak oznacza, że urządzenie zostało odłączone.
     */
    private suspend fun audioOutputLost(): Boolean {
        val response = try {
            sendCommand("get_property", "current-ao")
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            // Nie potrafimy odczytać właściwości — nie zgadujemy utraty urządzenia,
            // bo błąd IPC obsługuje już nadrzędny catch tickera.
            return false
        }
        // Brak pola "data" to odpowiedź "property unavailable" (mpv nie zdążył jeszcze
        // zainicjować AO po loadfile) — to nie to samo co zniknięcie urządzenia.
        val data = response["data"] ?: return false
        return data is JsonNull || (data as? JsonPrimitive)?.content.isNullOrBlank()
    }

    private fun JsonElement.asNumberOrNull(): Double? = (this as? JsonPrimitive)?.doubleOrNull

    private fun JsonElement.asBooleanOrNull(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull

    private fun sanitizeMpvOutput(line: String): String = line.replace(Regex("https?://\\S+"), "[STREAM_URL_REDACTED]").take(2_000)

    private companion object {
        const val IPC_TIMEOUT_MS = 5_000L
    }

    /** Jeden graf lavfi: najpierw korektor, potem loudnorm (jak na Androidzie: normalizacja mierzy skorygowany dźwięk). */
    private fun audioFilter(settings: YouTubePlaybackSettings): String {
        val loudnorm = when (settings.loudnessNormalization) {
            LoudnessNormalization.OFF -> null
            LoudnessNormalization.GENTLE -> "loudnorm=I=-20:TP=-1.5:LRA=20"
            LoudnessNormalization.NORMAL -> "loudnorm=I=-16:TP=-1.5:LRA=11"
        }
        val chain = Equalizer.ffmpegFilters(settings.equalizer) + listOfNotNull(loudnorm)
        return if (chain.isEmpty()) "" else "lavfi=[${chain.joinToString(",")}]"
    }

    /**
     * Wywoływane z [invokeOnCompletion] na dowolnym wątku, gdy scope aplikacji już nie żyje —
     * nie da się tu zaczekać na [loadMutex], więc sprzątamy bez blokady. To bezpieczne,
     * bo po anulowaniu scope żadne nowe play() nie wystartuje.
     */
    private fun shutdown() = shutdownLocked()

    /** Wymaga trzymania [loadMutex] (albo martwego scope — patrz [shutdown]). */
    private fun shutdownLocked() {
        ticker?.cancel()
        processLogReader?.cancel()
        // Cancel korutyny nie przerywa blokującego readLine() — zamknięcie strumienia tak.
        runCatching { process?.inputStream?.close() }
        runCatching { process?.destroyForcibly() }
        process = null
        ipc.cleanup()
    }
}

private fun fileLongTrackPositions(): LongTrackPositions {
    val path = FilePlaybackQueueStore.defaultPath().resolveSibling("long-track-positions.txt")
    return LongTrackPositions(
        load = { runCatching { Files.readString(path) }.getOrDefault("") },
        save = { text -> runCatching { Files.createDirectories(path.parent); Files.writeString(path, text) } },
    )
}
