package app.nuta.domain

import app.nuta.core.models.Artist
import app.nuta.core.models.PlayerState
import app.nuta.core.models.Playlist
import app.nuta.core.models.SearchResult
import app.nuta.core.models.Track
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow

interface SpotifyRepository {
    suspend fun getPlaylists(): List<Playlist>
    suspend fun getSavedPlaylists(): List<Playlist>
    suspend fun getPlaylistTracks(playlistId: String): List<Track>
    suspend fun getLikedTracks(): List<Track>
    /** Ostatnia znana lista ulubionych bez sięgania do sieci — do natychmiastowego stanu serduszka po starcie. */
    suspend fun getCachedLikedTracks(): List<Track> = emptyList()
    /**
     * Walidacja sesji źródła danych.
     * - `true`/`false` — tylko z pola `valid` odpowiedzi (ListenBrainz `/validate-token`)
     * - `null` — nie dotyczy (Spotify) albo błąd sieci/HTTP (nie mylić z nieważnym tokenem)
     */
    suspend fun validateSession(): Boolean? = null
    suspend fun isTrackLiked(trackId: String): Boolean
    suspend fun setTrackLiked(track: Track, liked: Boolean)
    suspend fun search(query: String): SearchResult
    /**
     * Wyniki wyszukiwania dostarczane etapami — każdy element to pełniejszy stan niż
     * poprzedni. Domyślnie jeden etap (zwykłe [search]); źródło z wolniejszą częścią wyników
     * (ListenBrainz: playlisty) nadpisuje to, żeby utwory nie czekały na playlisty.
     */
    fun searchProgressive(
        query: String,
        includeTracks: Boolean = true,
        includeArtists: Boolean = true,
        includePlaylists: Boolean = true,
    ): Flow<SearchResult> = flow { emit(search(query)) }
    /**
     * Utwory danego wykonawcy, dociągane z serwisu — nie tylko te, które akurat wpadły
     * w wyniki wyszukiwania. Używane po wejściu w wykonawcę z ekranu Szukaj.
     */
    suspend fun getArtistTracks(artist: Artist, limit: Int = 50): List<Track>
    suspend fun getTrackRadio(seed: Track, limit: Int = 20): List<Track>
    suspend fun createPlaylist(name: String, description: String = ""): Playlist
    suspend fun addTracksToPlaylist(playlistId: String, tracks: List<Track>)
    /**
     * Usuwa utwór spod [index]. [shown] to lista widoczna na ekranie: serwis adresuje utwory
     * pozycją, więc przy innej zawartości po stronie serwera operacja ma się nie udać,
     * zamiast usunąć cudzy wiersz. Tylko dla [Playlist.editable].
     */
    suspend fun removeFromPlaylist(playlistId: String, shown: List<Track>, index: Int): Unit =
        throw UnsupportedOperationException("To źródło nie obsługuje edycji playlist")
    /** Przenosi utwór z [from] na [to]; [shown] jak w [removeFromPlaylist]. */
    suspend fun moveInPlaylist(playlistId: String, shown: List<Track>, from: Int, to: Int): Unit =
        throw UnsupportedOperationException("To źródło nie obsługuje edycji playlist")
}

interface AudioPlayer {
    val state: StateFlow<PlayerState>
    suspend fun setQueue(tracks: List<Track>, startIndex: Int = 0)
    suspend fun appendToQueue(tracks: List<Track>)
    /** Wstawia utwory zaraz za bieżącym („Odtwórz jako następny”). */
    suspend fun insertNext(tracks: List<Track>)
    /** Przenosi utwór w kolejce (przeciąganie); bieżący utwór gra dalej. */
    suspend fun moveInQueue(from: Int, to: Int)
    suspend fun removeFromQueue(index: Int)
    suspend fun clearQueue()
    suspend fun shuffleUpcoming()
    suspend fun play()
    suspend fun pause()
    suspend fun stop()
    suspend fun seekTo(positionMs: Long)
    suspend fun next()
    suspend fun previous()
    suspend fun playAt(index: Int)
    suspend fun simulateError()
    /** Eksperymentalne: z góry rozwiąż strumień dla podanych utworów, żeby kliknięcie play było natychmiastowe. No-op domyślnie. */
    suspend fun prefetch(tracks: List<Track>) {}
    /** Utwór ma teraz inne źródło dźwięku: zapomnij przygotowany strumień, a jeśli właśnie gra — wczytaj go od nowa. */
    suspend fun reloadTrack(trackId: String) {}
    /** Rozmiar cache'u zbuforowanych strumieni w bajtach (0 jeśli platforma go nie ma). */
    suspend fun cacheSizeBytes(): Long = 0L
    /** Czyści cache zbuforowanych strumieni. No-op domyślnie. */
    suspend fun clearCache() {}
}
