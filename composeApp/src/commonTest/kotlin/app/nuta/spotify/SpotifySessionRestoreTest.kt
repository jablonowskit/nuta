package app.nuta.spotify

import app.nuta.core.security.SecretValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SpotifySessionRestoreTest {
    private val token = SpotifyWebToken(SecretValue.of("test"), 1L)

    @Test
    fun rejectedSessionAsksForLoginWithoutRetrying() = runBlocking<Unit> {
        var attempts = 0
        val result = restoreSpotifySession(
            fetch = { attempts++; throw SpotifySessionRejectedException("brak ciasteczka") },
            onUnavailable = { error("odrzucona sesja to nie brak sieci") },
            awaitRetry = { error("nie ma na co czekać") },
        )
        assertNull(result)
        assertEquals(1, attempts)
    }

    @Test
    fun networkFailureIsRetriedInsteadOfAskingForLogin() = runBlocking<Unit> {
        var attempts = 0
        var unavailable = 0
        val waits = mutableListOf<Long>()
        val result = restoreSpotifySession(
            fetch = { if (++attempts <= 7) throw IllegalStateException("brak sieci") else token },
            onUnavailable = { unavailable++ },
            awaitRetry = { waits += it },
        )
        assertEquals(token, result)
        assertEquals(7, unavailable)
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 240_000L, 480_000L, 900_000L, 900_000L), waits)
    }

    @Test
    fun cancellationIsNotRetried() = runBlocking<Unit> {
        assertFailsWith<CancellationException> {
            restoreSpotifySession(
                fetch = { throw CancellationException("koniec") },
                onUnavailable = { error("anulowanie to nie błąd sieci") },
                awaitRetry = { error("nie wolno ponawiać") },
            )
        }
    }
}
