package app.nuta.player

import app.nuta.core.logging.MemoryLogger
import app.nuta.core.models.PlayerState
import app.nuta.core.models.Track
import app.nuta.data.fake.FakeAudioPlayer
import app.nuta.data.fake.FakeSpotifyRepository
import app.nuta.domain.SpotifyRepository
import app.nuta.settings.InMemoryPlaybackSettingsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class QueueContinuationTest {
    private val logger = MemoryLogger(now = { "test" })
    private fun track(id: String) = Track(id, "T$id", listOf("A$id"), "", 100_000)
    private fun tracks(prefix: String, count: Int) = List(count) { track("$prefix$it") }

    private inner class Setup(
        radio: suspend () -> List<Track> = { emptyList() },
        find: suspend (seeds: List<Track>, call: Int) -> List<Track>,
    ) {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val player = FakeAudioPlayer(scope, logger)
        val calls = CopyOnWriteArrayList<List<String>>()
        private val repository = object : SpotifyRepository by FakeSpotifyRepository(logger) {
            override suspend fun getTrackRadio(seed: Track, limit: Int) = radio()
        }
        val continuation = QueueContinuation(InMemoryPlaybackSettingsStore(), { repository }, logger, { seeds, _, _ ->
            calls += seeds.map { it.id }
            find(seeds, calls.size)
        })

        fun run(test: suspend Setup.() -> Unit) = runBlocking {
            continuation.attach(flowOf(player), scope)
            try { withTimeout(5_000) { test() } } finally { scope.cancel() }
        }

        suspend fun settled() = continuation.state.first { !it.loading }
        fun queue() = player.state.value.queue.map { it.id }
    }

    @Test
    fun nothingIsAddedWhileButtonIsOff() = Setup { _, _ -> tracks("s", 10) }.run {
        player.setQueue(listOf(track("a")))
        player.play()
        delay(300)
        assertEquals(listOf("a"), queue())
        assertTrue(calls.isEmpty())
    }

    @Test
    fun turningOnAddsOnceEvenToLongQueue() = Setup { _, _ -> tracks("s", 10) }.run {
        player.setQueue(tracks("q", 8))
        continuation.setSimilarMode(true)
        assertEquals(10, settled().added)
        delay(200)
        assertEquals(18, queue().size)
        assertEquals(1, calls.size)
    }

    @Test
    fun nextBatchComesWhenQueueRunsOut() = Setup { _, call -> tracks("s$call-", 6) }.run {
        player.setQueue(listOf(track("a")))
        continuation.setSimilarMode(true)
        settled()
        player.playAt(4)
        player.state.first { it.queue.size == 13 }
        // wzorem jest bieżący i wybór użytkownika, dopiero potem nasze propozycje
        assertEquals(listOf("s1-3", "a"), calls[1].take(2))
    }

    @Test
    fun buttonGoesOffWithReasonWhenNothingWasFound() = Setup { _, _ -> emptyList() }.run {
        player.setQueue(listOf(track("a")))
        continuation.setSimilarMode(true)
        val state = settled()
        assertFalse(state.active)
        assertNotNull(state.error)
        assertEquals(listOf("a"), queue())
    }

    @Test
    fun radioHelpsWhenSimilarityIsUnavailable() = Setup(radio = { listOf(track("a"), track("r")) }) { _, _ -> error("HTTP 500") }.run {
        player.setQueue(listOf(track("a")))
        continuation.setSimilarMode(true)
        assertEquals(1, settled().added)
        assertEquals(listOf("a", "r"), queue())
    }

    @Test
    fun turningOffDuringSearchAddsNothing() {
        val answer = CompletableDeferred<List<Track>>()
        Setup { _, _ -> answer.await() }.run {
            player.setQueue(listOf(track("a")))
            continuation.setSimilarMode(true)
            while (calls.isEmpty()) delay(10)
            continuation.setSimilarMode(false)
            answer.complete(tracks("s", 10))
            delay(200)
            assertEquals(listOf("a"), queue())
        }
    }

    @Test
    fun resultForReplacedQueueIsDropped() {
        val answer = CompletableDeferred<List<Track>>()
        Setup { _, call -> if (call == 1) answer.await() else tracks("new", 6) }.run {
            player.setQueue(listOf(track("a")))
            continuation.setSimilarMode(true)
            while (calls.isEmpty()) delay(10)
            player.setQueue(listOf(track("b")))
            answer.complete(tracks("old", 6))
            settled()
            assertEquals(listOf("b") + tracks("new", 6).map { it.id }, queue())
        }
    }

    @Test
    fun emptyQueueTurnsSimilarModeOff() = Setup { _, _ -> tracks("s", 10) }.run {
        continuation.setSimilarMode(true)
        assertFalse(settled().active)
    }

    @Test
    fun seedsAreNearestTracksChosenByUser() {
        val state = PlayerState(queue = tracks("q", 9), currentIndex = 4)
        assertEquals(listOf("q4", "q3", "q5", "q2", "q6"), QueueContinuation.seeds(state, emptySet()).map { it.id })
        assertEquals(listOf("q4", "q0", "q3", "q5", "q2"), QueueContinuation.seeds(state, (1..8).map { "q$it" }.toSet()).map { it.id })
    }
}
