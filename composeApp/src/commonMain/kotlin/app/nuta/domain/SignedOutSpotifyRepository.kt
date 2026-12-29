package app.nuta.domain

import app.nuta.core.models.Artist
import app.nuta.core.models.Playlist
import app.nuta.core.models.SearchResult
import app.nuta.core.models.Track

/**
 * Stoi w miejscu Spotify, dopóki nie ma sesji: nic nie zmyśla, każda operacja kończy się czytelnym
 * błędem. Ekrany zależne od Spotify pokazują wtedy zaproszenie do logowania
 * (`AppContainer.onSpotifyLogin`), więc ten błąd widać tylko w akcjach poza nimi.
 */
class SignedOutSpotifyRepository : SpotifyRepository {
    private fun signedOut(): Nothing = error("Nie zalogowano do Spotify")

    override suspend fun getPlaylists(): List<Playlist> = signedOut()
    override suspend fun getSavedPlaylists(): List<Playlist> = signedOut()
    override suspend fun getPlaylistTracks(playlistId: String): List<Track> = signedOut()
    override suspend fun getLikedTracks(): List<Track> = signedOut()
    /** Bez wyjątku: pytane w tle przy każdej zmianie utworu. */
    override suspend fun isTrackLiked(trackId: String): Boolean = false
    override suspend fun setTrackLiked(track: Track, liked: Boolean): Unit = signedOut()
    override suspend fun search(query: String): SearchResult = signedOut()
    override suspend fun getArtistTracks(artist: Artist, limit: Int): List<Track> = signedOut()
    override suspend fun getTrackRadio(seed: Track, limit: Int): List<Track> = signedOut()
    override suspend fun createPlaylist(name: String, description: String): Playlist = signedOut()
    override suspend fun addTracksToPlaylist(playlistId: String, tracks: List<Track>): Unit = signedOut()
}
