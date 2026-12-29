package app.nuta.spotify

import app.nuta.core.logging.MemoryLogger
import app.nuta.core.models.Playlist
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

class HomePlaylistOrderTest {
    private val logger = MemoryLogger(now = { "" })
    private fun playlist(id: String, name: String = id) = Playlist(id, name, "", emptyList())

    @Test
    fun `cotygodniowe i miksy są pierwsze a reszta zachowuje kolejność`() {
        val radio = "37i9dQZF1E4aaaaaaaaaaa"
        val editorial = "37i9dQZF1DXaaaaaaaaaaa"
        val mix = "37i9dQZF1EIaaaaaaaaaaa"
        val chart = "37i9dQZEVXbaaaaaaaaaaa"
        val weekly = "37i9dQZEVXcaaaaaaaaaaa"
        val result = orderHomePlaylists(listOf(radio, editorial, chart, mix, radio, weekly).map(::playlist), listOf(playlist(weekly)))
        assertEquals(listOf(weekly, mix, radio, editorial, chart), result.map(Playlist::id))
    }

    @Test
    fun `limit nie ucina miksów z końca odpowiedzi`() {
        val editorial = List(HomePlaylistLimit + 10) { playlist("37i9dQZF1DX$it") }
        val result = orderHomePlaylists(editorial + playlist("37i9dQZF1EImix"))
        assertEquals(HomePlaylistLimit, result.size)
        assertEquals("37i9dQZF1EImix", result.first().id)
    }

    @Test
    fun `cudza playlista o tej samej nazwie jest pomijana`() = runBlocking<Unit> {
        val result = findWeeklyPlaylists(logger) { name ->
            listOf(playlist("cudza$name", name), playlist("37i9dQZF1E4$name", "$name Radio"), playlist("37i9dQZEVX$name", name))
        }
        assertEquals(listOf("37i9dQZEVXDiscover Weekly", "37i9dQZEVXRelease Radar"), result.map(Playlist::id))
    }

    @Test
    fun `błąd wyszukiwania jednej playlisty nie zabiera drugiej`() = runBlocking<Unit> {
        val result = findWeeklyPlaylists(logger) { name ->
            if (name == "Discover Weekly") error("HTTP 429") else listOf(playlist("37i9dQZEVXb", name))
        }
        assertEquals(listOf("37i9dQZEVXb"), result.map(Playlist::id))
    }
}
