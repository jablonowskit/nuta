package app.nuta.spotify

import kotlinx.coroutines.CancellationException

/** Spotify odrzuciło sesję (brak ciasteczka albo sesja anonimowa) — pomoże tylko ponowne logowanie. */
class SpotifySessionRejectedException(message: String) : Exception(message)

/**
 * Ciche odtworzenie sesji z zapamiętanych ciasteczek. Zwraca `null` dopiero wtedy, gdy Spotify
 * odrzuciło sesję; każdy inny błąd (brak sieci, 5xx, limit) ponawiamy, bo ekran logowania i tak
 * by wtedy nie pomógł, a zasłaniałby całą aplikację razem z pobranymi utworami.
 *
 * @param onUnavailable wołane po każdej nieudanej próbie, która nie przesądza o sesji
 * @param awaitRetry czeka najwyżej podany czas; może wrócić wcześniej, np. po powrocie sieci
 */
suspend fun restoreSpotifySession(
    fetch: suspend () -> SpotifyWebToken,
    onUnavailable: (Throwable) -> Unit,
    awaitRetry: suspend (maxWaitMs: Long) -> Unit,
): SpotifyWebToken? {
    var waitMs = FirstRetryMs
    while (true) {
        try {
            return fetch()
        } catch (error: CancellationException) {
            throw error
        } catch (_: SpotifySessionRejectedException) {
            return null
        } catch (error: Exception) {
            onUnavailable(error)
        }
        awaitRetry(waitMs)
        waitMs = (waitMs * 2).coerceAtMost(MaxRetryMs)
    }
}

private const val FirstRetryMs = 30_000L
private const val MaxRetryMs = 15 * 60_000L
