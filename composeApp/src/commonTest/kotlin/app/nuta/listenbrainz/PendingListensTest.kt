package app.nuta.listenbrainz

import app.nuta.core.logging.MemoryLogger
import app.nuta.settings.DataSource
import app.nuta.settings.InMemoryPlaybackSettingsStore
import app.nuta.settings.YouTubePlaybackSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class PendingListensTest {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val settings = InMemoryPlaybackSettingsStore(YouTubePlaybackSettings(
        dataSource = DataSource.LISTENBRAINZ, listenBrainzUsername = "ala", listenBrainzApiToken = "sekret",
    ))
    private var disk = ""
    private val sent = mutableListOf<String>()
    private var calls = 0
    private var failure: (String) -> String? = { null }

    private fun queue() = PendingListens(
        settings, MemoryLogger(now = { "test" }), scope, load = { disk }, save = { disk = it },
        submitRequest = { _, _, body ->
            calls++
            failure(body)?.let { error(it) }
            sent += body
            "{}"
        },
    )

    /** Kolejka zapisana na dysku przez poprzednie uruchomienie. */
    private fun stored(vararg bodies: String, username: String = "ala") {
        disk = PendingListens.encode(bodies.mapIndexed { i, body -> PendingListen(100L + i, username, body) })
    }

    @AfterTest
    fun tearDown() = scope.cancel()

    @Test
    fun offlineListenSurvivesRestartAndIsSentUnchanged() = runBlocking {
        stored("""{"listened_at":100}""", """{"listened_at":101}""")
        val before = disk
        failure = { "Unable to resolve host" }
        queue().flush()
        assertEquals(before, disk)
        failure = { null }
        val restarted = queue()
        restarted.flush()
        restarted.flush()
        assertEquals(listOf("""{"listened_at":100}""", """{"listened_at":101}"""), sent)
        assertEquals("", disk)
    }

    @Test
    fun rateLimitStopsRunAndKeepsEverything() = runBlocking {
        stored("a", "b")
        failure = { "HTTP 429: slow down" }
        val queue = queue()
        queue.flush()
        assertEquals(1, calls)
        assertEquals(2, queue.size)
    }

    @Test
    fun malformedListenIsDroppedAndDoesNotBlockOthers() = runBlocking {
        stored("zly", "dobry")
        failure = { body -> if (body == "zly") "HTTP 400: bad" else null }
        val queue = queue()
        queue.flush()
        assertEquals(listOf("dobry"), sent)
        assertEquals(0, queue.size)
    }

    @Test
    fun rejectedTokenWaitsForNewOne() = runBlocking {
        stored("a")
        failure = { "HTTP 401: invalid" }
        val queue = queue()
        queue.flush()
        queue.flush()
        assertEquals(1, calls)
        failure = { null }
        settings.update { it.copy(listenBrainzApiToken = "nowy") }
        queue.flush()
        assertEquals(listOf("a"), sent)
    }

    @Test
    fun otherAccountAndSpotifyModeSendNothing() = runBlocking {
        stored("a", username = "ola")
        val queue = queue()
        queue.flush()
        settings.update { it.copy(listenBrainzUsername = "ola", dataSource = DataSource.SPOTIFY) }
        queue.flush()
        assertEquals(0, calls)
        settings.update { it.copy(dataSource = DataSource.LISTENBRAINZ) }
        queue.flush()
        assertEquals(listOf("a"), sent)
    }

    @Test
    fun queueIsBoundedAndNeverStoresToken() {
        settings.update { it.copy(dataSource = DataSource.SPOTIFY) }
        val queue = queue()
        repeat(PendingListens.MaxEntries + 1) { queue.enqueue(it.toLong(), "b$it") }
        assertEquals(PendingListens.MaxEntries, queue.size)
        assertEquals("b1", PendingListens.decode(disk).first().body)
        assertFalse("sekret" in disk)
    }
}
