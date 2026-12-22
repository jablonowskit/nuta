package app.nuta.offline

import app.nuta.core.logging.NutaLogger
import app.nuta.core.models.Track
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Parametry pobranego strumienia — do etykiety jakości w playerze. */
data class DownloadedStream(val codec: String, val mimeType: String, val bitrate: Int, val durationMs: Long?)

data class OfflineTrack(val track: Track, val file: File, val sizeBytes: Long, val stream: DownloadedStream)

data class OfflineState(
    /** Od najnowszych. */
    val saved: List<OfflineTrack> = emptyList(),
    /** Pierwszy z listy jest właśnie pobierany (o ile nie [waitingForNetwork]). */
    val pending: List<Track> = emptyList(),
    val failed: List<Track> = emptyList(),
    /** Kolejka stoi: brak sieci albo tylko sieć limitowana przy włączonym „tylko Wi-Fi”. */
    val waitingForNetwork: Boolean = false,
) {
    val savedIds: Set<String> = saved.mapTo(HashSet()) { it.track.id }
    val pendingIds: Set<String> = pending.mapTo(HashSet()) { it.id }
    val sizeBytes: Long get() = saved.sumOf { it.sizeBytes }
}

/** Zapisuje cały strumień utworu do pliku; wyjątek = nieudane pobranie. */
fun interface StreamDownloader {
    suspend fun download(track: Track, target: File): DownloadedStream
}

/**
 * Utwory zapisane na stałe do słuchania bez sieci.
 *
 * Zwykłe pliki, a nie przypięte wpisy `SimpleCache`: kluczem tamtego cache'u jest adres strumienia,
 * który po kilku godzinach wygasa i przy następnym rozwiązaniu jest inny, a do tego wpisy wypycha
 * limit rozmiaru i kasuje „Wyczyść cache”.
 *
 * Kolejka idzie po jednym utworze (równoległe pobieranie prosi się o throttling YouTube) i jest
 * zapisywana razem z indeksem, więc po ubiciu procesu rusza dalej przy następnym starcie.
 */
class OfflineLibrary(
    private val directory: File,
    private val scope: CoroutineScope,
    private val downloader: StreamDownloader,
    private val networkAllowed: () -> Boolean,
    private val logger: NutaLogger,
    private val retryDelayMs: Long = 5_000,
) {
    private val indexFile = File(directory, "index.json")
    private val fileLock = Any()
    private val stateFlow = MutableStateFlow(load())
    val state: StateFlow<OfflineState> = stateFlow.asStateFlow()

    /** CONFLATED: sygnał wysłany w trakcie pracy nie ginie, a kilka naraz to nadal jeden przebieg. */
    private val wakeUp = Channel<Unit>(Channel.CONFLATED)
    private class ActiveDownload(val trackId: String, val job: Deferred<DownloadedStream>)
    @Volatile private var active: ActiveDownload? = null

    init {
        scope.launch(Dispatchers.IO) { for (signal in wakeUp) processQueue() }
        resume()
    }

    /** Plik mógł zniknąć (np. czyszczenie danych) — wtedy utwór gra normalnie, z sieci. */
    fun find(trackId: String): OfflineTrack? =
        stateFlow.value.saved.firstOrNull { it.track.id == trackId }?.takeIf { it.file.isFile }

    /** Dopisuje do kolejki pobierania; zapisane i już czekające pomija, nieudane próbuje od nowa. */
    fun download(tracks: List<Track>) {
        stateFlow.update { current ->
            val known = current.savedIds + current.pendingIds
            val added = tracks.distinctBy(Track::id).filter { it.id !in known }
            val addedIds = added.mapTo(HashSet(), Track::id)
            current.copy(pending = current.pending + added, failed = current.failed.filter { it.id !in addedIds })
        }
        persistLater()
        resume()
    }

    fun retryFailed() = download(stateFlow.value.failed)

    /** Usuwa zapisany plik albo wycofuje utwór z kolejki pobierania. */
    fun remove(trackIds: Set<String>) {
        val files = stateFlow.value.saved.filter { it.track.id in trackIds }.map { it.file }
        stateFlow.update { current ->
            current.copy(
                saved = current.saved.filter { it.track.id !in trackIds },
                pending = current.pending.filter { it.id !in trackIds },
                failed = current.failed.filter { it.id !in trackIds },
            )
        }
        active?.takeIf { it.trackId in trackIds }?.job?.cancel()
        scope.launch(Dispatchers.IO) {
            files.forEach { it.delete() }
            persist()
        }
    }

    fun removeAll() {
        val current = stateFlow.value
        remove(current.savedIds + current.pendingIds + current.failed.map { it.id })
    }

    /** Rusza kolejkę, jeśli stoi — start aplikacji, powrót sieci, zmiana ustawienia „tylko Wi-Fi”. */
    fun resume() { wakeUp.trySend(Unit) }

    private suspend fun processQueue() {
        var attempts = 0
        var attemptedId: String? = null
        while (true) {
            val track = stateFlow.value.pending.firstOrNull() ?: break
            if (!networkAllowed()) {
                stateFlow.update { it.copy(waitingForNetwork = true) }
                return
            }
            stateFlow.update { it.copy(waitingForNetwork = false) }
            if (track.id != attemptedId) { attemptedId = track.id; attempts = 0 }
            attempts++
            val error = downloadOne(track)
            if (track.id !in stateFlow.value.pendingIds) continue
            if (error == null) continue
            logger.warn("Offline", "download_failed", "Nie udało się pobrać utworu", fields = mapOf(
                "track" to track.title, "attempt" to attempts.toString(), "reason" to (error.message ?: error::class.simpleName.orEmpty()),
            ))
            if (attempts < MaxAttempts) {
                // po przerwie pętla sprawdzi sieć: jeśli to ona zniknęła, utwór zostaje w kolejce
                delay(retryDelayMs)
                continue
            }
            stateFlow.update { current ->
                if (track.id !in current.pendingIds) current
                else current.copy(pending = current.pending.filter { it.id != track.id }, failed = current.failed + track)
            }
            persist()
        }
        stateFlow.update { it.copy(waitingForNetwork = false) }
    }

    /** null = zapisano albo utwór w międzyczasie wycofano z kolejki. */
    private suspend fun downloadOne(track: Track): Throwable? {
        val target = File(directory, fileNameFor(track.id))
        val part = File(directory, target.name + PartSuffix)
        val job = scope.async(Dispatchers.IO) {
            directory.mkdirs()
            downloader.download(track, part)
        }
        active = ActiveDownload(track.id, job)
        // usunięcie z kolejki mogło trafić między jej odczyt a ustawienie active
        if (track.id !in stateFlow.value.pendingIds) job.cancel()
        return try {
            val stream = job.await()
            if (part.length() <= 0L) error("Pusty plik")
            target.delete()
            if (!part.renameTo(target)) error("Nie udało się zapisać pliku")
            val saved = OfflineTrack(track, target, target.length(), stream)
            stateFlow.update { current ->
                if (track.id !in current.pendingIds) current
                else current.copy(saved = listOf(saved) + current.saved, pending = current.pending.filter { it.id != track.id })
            }
            if (track.id !in stateFlow.value.savedIds) target.delete()
            persist()
            logger.info("Offline", "download_saved", "Zapisano utwór na urządzeniu", fields = mapOf(
                "track" to track.title, "bytes" to saved.sizeBytes.toString(), "codec" to stream.codec,
            ))
            null
        } catch (error: Throwable) {
            part.delete()
            // anulowanie samego pobierania (usunięcie z kolejki) to nie koniec pracy całej kolejki
            if (error is CancellationException) currentCoroutineContext().ensureActive()
            error
        } finally {
            active = null
        }
    }

    private fun persistLater() { scope.launch(Dispatchers.IO) { persist() } }

    /** Zapisuje zawsze stan bieżący (nie migawkę z chwili zlecenia), więc kolejność zapisów nie gra roli. */
    private fun persist() = synchronized(fileLock) {
        runCatching {
            directory.mkdirs()
            val current = stateFlow.value
            val root = buildJsonObject {
                put("saved", JsonArray(current.saved.map(::savedToJson)))
                // nieudane też wracają do kolejki po restarcie — zwykle padły przez sieć
                put("pending", JsonArray((current.pending + current.failed).map { track -> buildJsonObject { putTrack(track) } }))
            }
            val temporary = File(directory, indexFile.name + ".tmp")
            temporary.writeText(root.toString())
            replaceIndex(temporary)
        }.onFailure { error ->
            logger.warn("Offline", "index_save_failed", "Nie udało się zapisać listy pobranych", fields = mapOf("reason" to (error.message ?: "unknown")))
        }
        Unit
    }

    /**
     * Stary indeks znika dopiero razem z pojawieniem się nowego. Windows odmawia podmiany pliku,
     * który ktoś akurat czyta (antywirus, test w CI 2026-12-22) — to trwa chwilę, więc ponawiamy.
     */
    private fun replaceIndex(temporary: File) {
        repeat(ReplaceAttempts - 1) {
            try {
                Files.move(temporary.toPath(), indexFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                return
            } catch (_: IOException) {
                Thread.sleep(ReplaceRetryMs)
            }
        }
        Files.move(temporary.toPath(), indexFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun load(): OfflineState {
        if (!indexFile.isFile) return OfflineState()
        return runCatching {
            val root = Json.parseToJsonElement(indexFile.readText()).jsonObject
            val files = directory.listFiles().orEmpty().associateBy { it.name }
            val saved = (root["saved"] as? JsonArray).orEmpty().mapNotNull { savedFromJson(it, files) }
            val known = saved.mapTo(HashSet()) { it.track.id }
            val pending = (root["pending"] as? JsonArray).orEmpty().mapNotNull(::trackFromJson).filter { it.id !in known }
            // Resztki po przerwanym pobieraniu i pliki spoza indeksu tylko zajmowałyby miejsce.
            val keep = saved.mapTo(HashSet()) { it.file.name } + indexFile.name
            files.values.filter { it.name !in keep && (it.name.endsWith(AudioSuffix) || it.name.endsWith(PartSuffix)) }.forEach { it.delete() }
            OfflineState(saved = saved, pending = pending)
        }.getOrElse { error ->
            logger.warn("Offline", "index_load_failed", "Nie udało się odczytać listy pobranych", fields = mapOf("reason" to (error.message ?: "unknown")))
            OfflineState()
        }
    }

    private fun JsonObjectBuilder.putTrack(track: Track) {
        put("id", track.id)
        put("title", track.title)
        put("artists", JsonArray(track.artists.map(::JsonPrimitive)))
        put("album", track.album)
        put("durationMs", track.durationMs)
        put("imageUrl", track.imageUrl)
        put("artistMbid", track.artistMbid)
    }

    private fun savedToJson(item: OfflineTrack): JsonObject = buildJsonObject {
        putTrack(item.track)
        put("file", item.file.name)
        put("codec", item.stream.codec)
        put("mimeType", item.stream.mimeType)
        put("bitrate", item.stream.bitrate)
        put("streamDurationMs", item.stream.durationMs)
    }

    private fun trackFromJson(element: JsonElement): Track? {
        val row = element as? JsonObject ?: return null
        return Track(
            id = row.text("id") ?: return null,
            title = row.text("title").orEmpty(),
            artists = (row["artists"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull },
            album = row.text("album").orEmpty(),
            durationMs = row["durationMs"]?.jsonPrimitive?.longOrNull ?: 0L,
            imageUrl = row.text("imageUrl"),
            artistMbid = row.text("artistMbid"),
        )
    }

    private fun savedFromJson(element: JsonElement, files: Map<String, File>): OfflineTrack? {
        val track = trackFromJson(element) ?: return null
        val row = element.jsonObject
        val file = files[row.text("file")]?.takeIf { it.length() > 0L } ?: return null
        val stream = DownloadedStream(
            codec = row.text("codec").orEmpty(),
            mimeType = row.text("mimeType").orEmpty(),
            bitrate = row["bitrate"]?.jsonPrimitive?.intOrNull ?: 0,
            durationMs = row["streamDurationMs"]?.jsonPrimitive?.longOrNull,
        )
        return OfflineTrack(track, file, file.length(), stream)
    }

    private fun JsonObject.text(key: String): String? =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull

    private companion object {
        const val MaxAttempts = 2
        const val ReplaceAttempts = 10
        const val ReplaceRetryMs = 30L
        const val AudioSuffix = ".audio"
        const val PartSuffix = ".part"

        /** Id bywa dowolnym tekstem z serwisu, więc do nazwy pliku idzie skrót. */
        fun fileNameFor(trackId: String): String =
            MessageDigest.getInstance("SHA-256").digest(trackId.toByteArray())
                .joinToString("") { "%02x".format(it) }.take(40) + AudioSuffix
    }
}
