package app.nuta.spotify

import app.nuta.core.logging.NutaLogger
import app.nuta.core.models.Playlist
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** Ile playlist ze strony głównej Spotify pokazujemy. */
const val HomePlaylistLimit = 60

/** Odpowiedź `home` web-playera nie zawiera tych playlist (aplikacja mobilna je ma), ale wyszukiwarka je zwraca. */
private val WeeklyPlaylistNames = listOf("Discover Weekly", "Release Radar")

/**
 * „Odkryj w tym tygodniu” i „Radar premier” użytkownika. To dodatek do strony głównej: błąd
 * wyszukiwania nie może zabrać reszty rekomendacji, więc brakująca playlista jest tylko logowana.
 */
suspend fun findWeeklyPlaylists(
    logger: NutaLogger,
    search: suspend (String) -> List<Playlist>,
): List<Playlist> = coroutineScope {
    WeeklyPlaylistNames.map { name ->
        async {
            try {
                val found = search(name).firstOrNull { isSpotifyOwned(it.id) && it.name.equals(name, ignoreCase = true) }
                logger.info("SpotifyHome", "weekly_playlist", "Wyszukano cotygodniową playlistę", fields = mapOf("name" to name, "found" to (found != null).toString()))
                found
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn("SpotifyHome", "weekly_playlist_failed", "Nie udało się wyszukać cotygodniowej playlisty", fields = mapOf("name" to name, "reason" to (error.message ?: "unknown")))
                null
            }
        }
    }.awaitAll().filterNotNull()
}

/**
 * Najpierw cotygodniowe playlisty i miksy użytkownika (daylist, Daily Mix), potem reszta w kolejności
 * Spotify — `home` ma miksy daleko za radiami i składankami redakcyjnymi, więc ginęły na końcu listy.
 */
fun orderHomePlaylists(home: List<Playlist>, weekly: List<Playlist> = emptyList()): List<Playlist> =
    (weekly + home.sortedByDescending { isUserMix(it.id) }).distinctBy(Playlist::id).take(HomePlaylistLimit)

/** Playlisty konta Spotify mają ten początek id; cudze o tej samej nazwie — nie. */
private fun isSpotifyOwned(playlistId: String) = playlistId.startsWith("37i9dQZ")

/** Rozpoznanie po stałych prefiksach id Spotify — nazwy miksów zależą od gustu i języka konta. */
private fun isUserMix(playlistId: String): Boolean =
    playlistId.startsWith("37i9dQZF1E") && RadioPrefixes.none(playlistId::startsWith)

/** Radia wykonawcy i utworu mają ten sam początek id, ale nie są miksem użytkownika. */
private val RadioPrefixes = listOf("37i9dQZF1E4", "37i9dQZF1E8")
