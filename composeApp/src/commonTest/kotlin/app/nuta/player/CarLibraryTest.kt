package app.nuta.player

import app.nuta.core.models.Artist
import app.nuta.core.models.Playlist
import app.nuta.core.models.SearchResult
import app.nuta.core.models.Track
import app.nuta.domain.SpotifyRepository
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

class CarLibraryTest {
    private fun track(id: String) = Track(id, "Utwór $id", listOf("Wykonawca"), "", 1_000)

    private inner class Repository : SpotifyRepository {
        var playlistTracks = listOf(track("a"), track("b"), track("a"))
        var liked: () -> List<Track> = { listOf(track("l")) }
        var cachedLiked = emptyList<Track>()
        override suspend fun getPlaylists() = listOf(Playlist("mix", "Miks", "", emptyList()))
        override suspend fun getSavedPlaylists() = listOf(Playlist("x/y", "Moja", "", emptyList()))
        override suspend fun getPlaylistTracks(playlistId: String) = if (playlistId == "x/y") playlistTracks else emptyList()
        override suspend fun getLikedTracks() = liked()
        override suspend fun getCachedLikedTracks() = cachedLiked
        override suspend fun isTrackLiked(trackId: String) = false
        override suspend fun setTrackLiked(track: Track, liked: Boolean) = Unit
        override suspend fun search(query: String) = SearchResult(listOf(track(query)), emptyList())
        override suspend fun getArtistTracks(artist: Artist, limit: Int) = emptyList<Track>()
        override suspend fun getTrackRadio(seed: Track, limit: Int) = emptyList<Track>()
        override suspend fun createPlaylist(name: String, description: String) = error("nieużywane")
        override suspend fun addTracksToPlaylist(playlistId: String, tracks: List<Track>) = Unit
    }

    private val repository = Repository()
    private fun library() = CarLibrary({ repository }, { listOf(track("d")) }, { it })

    @Test
    fun songStartsWholePlaylistFromChosenRepeat() = runBlocking<Unit> {
        val library = library()
        val playlist = library.children(CarLibrary.PlaylistsId).single()
        val songs = library.children(playlist.id)
        assertEquals(3, songs.map { it.id }.distinct().size)
        assertEquals(repository.playlistTracks to 2, library.queueFor(songs[2].id))
    }

    @Test
    fun songIdWorksInNewProcessAndAfterReorder() = runBlocking<Unit> {
        val songs = library().run { children(children(CarLibrary.PlaylistsId).single().id) }
        repository.playlistTracks = listOf(track("c"), track("b"))
        assertEquals(repository.playlistTracks to 1, library().queueFor(songs[1].id))
        assertNull(library().queueFor(songs[0].id))
    }

    @Test
    fun likedFallsBackToCacheWithoutNetwork() = runBlocking<Unit> {
        repository.liked = { error("brak sieci") }
        assertFailsWith<IllegalStateException> { library().children(CarLibrary.LikedId) }
        repository.cachedLiked = listOf(track("k"))
        assertEquals("k", assertIs<CarItem.Song>(library().children(CarLibrary.LikedId).single()).track.id)
    }

    @Test
    fun searchResultsCanBePlayed() = runBlocking<Unit> {
        val library = library()
        val song = library.search("abba").single()
        assertEquals(listOf(track("abba")) to 0, library.queueFor(song.id))
        assertNull(library.queueFor("zwykłe-id"))
    }
}
