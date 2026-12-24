package app.nuta.listenbrainz

import app.nuta.core.logging.NutaLogger
import app.nuta.net.httpPost
import app.nuta.settings.DataSource
import app.nuta.settings.PlaybackSettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Odsłuchanie czekające na wysłanie. [body] to gotowe żądanie `submit-listens`, bez tokenu. */
internal data class PendingListen(val listenedAt: Long, val username: String, val body: String)

/**
 * Trwała kolejka odsłuchań: wpis najpierw trafia na dysk, dopiero potem do sieci. Bez tego
 * utwory słuchane offline (albo w trakcie awarii ListenBrainz) znikały z historii na zawsze.
 * ListenBrainz przyjmuje wpisy z przeszłości, bo o czasie decyduje `listened_at`.
 *
 * Musi żyć tyle co proces, nie tyle co scrobbler — ten na Androidzie powstaje od nowa przy każdym
 * połączeniu z usługą odtwarzania. Zapis jako tekst (linia na wpis) przez [load]/[save], jak w
 * [app.nuta.player.LongTrackPositions].
 */
class PendingListens(
    private val settingsStore: PlaybackSettingsStore,
    private val logger: NutaLogger,
    private val scope: CoroutineScope,
    private val load: () -> String,
    private val save: (String) -> Unit,
    private val submitRequest: suspend (String, Map<String, String>, String) -> String =
        { url, headers, body -> httpPost(url, headers = headers, body = body) },
) {
    private val lock = Any()
    private val entries: ArrayDeque<PendingListen> by lazy {
        ArrayDeque(runCatching { decode(load()) }.getOrDefault(emptyList()))
    }
    private val sendMutex = Mutex()
    /** Token odrzucony przez serwis (401/403) — do jego zmiany nie ma sensu próbować. */
    @Volatile private var rejectedToken: String? = null

    val size: Int get() = synchronized(lock) { entries.size }

    /** Wysyła zaległości po starcie i po każdej zmianie konta albo źródła danych. */
    fun attach() {
        scope.launch {
            settingsStore.settings
                .map { Triple(it.dataSource, it.listenBrainzUsername, it.listenBrainzApiToken) }
                .distinctUntilChanged()
                .collect { flushAsync() }
        }
    }

    internal fun enqueue(listenedAt: Long, body: String) {
        val username = settingsStore.settings.value.listenBrainzUsername
        synchronized(lock) {
            entries.addLast(PendingListen(listenedAt, username, body))
            while (entries.size > MaxEntries) entries.removeFirst()
            persistLocked()
        }
        flushAsync()
    }

    fun flushAsync() { scope.launch { flush() } }

    /** Po kolei, od najstarszych; pierwszy przejściowy błąd kończy przebieg, a wpisy zostają. */
    suspend fun flush() = sendMutex.withLock {
        while (true) {
            val settings = settingsStore.settings.value
            val token = settings.listenBrainzApiToken
            if (settings.dataSource != DataSource.LISTENBRAINZ || token.isBlank() || token == rejectedToken) return@withLock
            val entry = synchronized(lock) {
                // pusta nazwa = zapisano, zanim użytkownik ją podał; wtedy decyduje token
                entries.firstOrNull { it.username.isBlank() || it.username == settings.listenBrainzUsername }
            } ?: return@withLock
            when (val error = submitListens(submitRequest, token, entry.body)) {
                null -> {
                    remove(entry)
                    logger.info("ListenBrainz", "scrobble_listen", "Zgłoszono odsłuchanie do ListenBrainz", fields = mapOf(
                        "listenedAt" to entry.listenedAt.toString(), "waiting" to size.toString(),
                    ))
                }
                else -> {
                    val status = httpStatus(error)
                    val rejected = status != null && status in 400..499 && status !in KeepStatuses
                    // jeden wadliwy wpis nie może na zawsze zablokować reszty
                    if (rejected) remove(entry)
                    if (status == 401 || status == 403) rejectedToken = token
                    logger.warn("ListenBrainz", "scrobble_failed", "Nie udało się zgłosić odsłuchania do ListenBrainz", fields = mapOf(
                        "listenedAt" to entry.listenedAt.toString(),
                        "waiting" to size.toString(),
                        "dropped" to rejected.toString(),
                        "reason" to (error.message ?: "unknown").take(200),
                    ))
                    if (!rejected) return@withLock
                }
            }
        }
    }

    private fun remove(entry: PendingListen) = synchronized(lock) {
        entries.remove(entry)
        persistLocked()
    }

    /** Błąd zapisu nie może zatrzymać odtwarzania — wpis zostaje w pamięci i nadal próbujemy go wysłać. */
    private fun persistLocked() {
        runCatching { save(encode(entries)) }.onFailure {
            logger.warn("ListenBrainz", "pending_save_failed", "Nie zapisano kolejki odsłuchań", fields = mapOf("reason" to (it.message ?: "unknown")))
        }
    }

    internal companion object {
        const val MaxEntries = 1_000
        private val KeepStatuses = setOf(401, 403, 408, 429)

        /** Body to JSON bez surowych tabulatorów i nowych linii (są w nim escapowane). */
        fun encode(entries: Collection<PendingListen>): String =
            entries.joinToString("\n") { "${it.listenedAt}\t${it.username.replace(Regex("\\s"), " ")}\t${it.body}" }

        fun decode(text: String): List<PendingListen> = text.lineSequence().mapNotNull { line ->
            val parts = line.split('\t', limit = 3)
            val listenedAt = parts[0].toLongOrNull()
            if (parts.size == 3 && listenedAt != null) PendingListen(listenedAt, parts[1], parts[2]) else null
        }.toList()
    }
}

private const val SubmitListensUrl = "https://api.listenbrainz.org/1/submit-listens"
private const val MaxAttempts = 3
private const val RetryBaseMs = 500L

internal fun httpStatus(error: Throwable): Int? =
    error.message?.let { Regex("HTTP (\\d{3})").find(it) }?.groupValues?.get(1)?.toInt()

/** `null` = przyjęte. Krótkie ponowienia tylko dla awarii przejściowych: 5xx i błędów połączenia. */
internal suspend fun submitListens(
    request: suspend (String, Map<String, String>, String) -> String,
    token: String,
    body: String,
): Throwable? {
    var attempt = 0
    while (true) {
        try {
            request(SubmitListensUrl, mapOf("Authorization" to "Token $token", "Content-Type" to "application/json"), body)
            return null
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            val status = httpStatus(error)
            if (status != null && status < 500 || ++attempt >= MaxAttempts) return error
            delay(RetryBaseMs * (1L shl (attempt - 1)))
        }
    }
}
