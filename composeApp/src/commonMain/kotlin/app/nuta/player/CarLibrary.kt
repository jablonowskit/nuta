package app.nuta.player

import app.nuta.core.models.Playlist
import app.nuta.core.models.Track
import app.nuta.domain.SpotifyRepository
import kotlinx.coroutines.CancellationException

/** Pozycja biblioteki pokazywanej w samochodzie: folder do otwarcia albo utwór do zagrania. */
sealed interface CarItem {
    val id: String

    data class Folder(override val id: String, val title: String, val imageUrl: String? = null) : CarItem
    data class Song(override val id: String, val track: Track) : CarItem
}

/**
 * Biblioteka dla Android Auto. Identyfikatory niosą całą drogę do utworu (folder i pozycję), bo
 * samochód oddaje sam identyfikator, czasem już po restarcie procesu — kolejkę trzeba wtedy umieć
 * odtworzyć od zera.
 */
class CarLibrary(
    private val repository: suspend () -> SpotifyRepository,
    private val downloaded: () -> List<Track>,
    private val folderTitle: suspend (folderId: String) -> String,
) {
    private val lock = Any()
    private val loadedTracks = LinkedHashMap<String, List<Track>>()

    suspend fun item(id: String): CarItem? = when {
        id in RootFolders || id == RootId -> CarItem.Folder(id, folderTitle(id))
        id.startsWith(SongPrefix) -> queueFor(id)?.let { (tracks, index) -> CarItem.Song(id, tracks[index]) }
        else -> null
    }

    /** Zawartość folderu; wyjątek = nie udało się pobrać. */
    suspend fun children(folderId: String): List<CarItem> = when (folderId) {
        RootId -> RootFolders.map { CarItem.Folder(it, folderTitle(it)) }
        PlaylistsId -> folders(repository().getSavedPlaylists())
        ForYouId -> folders(repository().getPlaylists())
        else -> loadTracks(folderId).take(MaxVisible).mapIndexed { index, track ->
            CarItem.Song("$SongPrefix$index/${track.id}/$folderId", track)
        }
    }

    suspend fun search(query: String): List<CarItem> = children(SearchPrefix + query)

    /** Cały folder jako kolejka, od wybranego utworu; `null`, gdy utworu już tam nie ma. */
    suspend fun queueFor(songId: String): Pair<List<Track>, Int>? {
        if (!songId.startsWith(SongPrefix)) return null
        val parts = songId.removePrefix(SongPrefix).split("/", limit = 3)
        if (parts.size != 3) return null
        val (position, trackId, folderId) = parts
        val tracks = synchronized(lock) { loadedTracks[folderId] } ?: loadTracks(folderId)
        val index = position.toIntOrNull()?.takeIf { tracks.getOrNull(it)?.id == trackId }
            ?: tracks.indexOfFirst { it.id == trackId }
        return if (index < 0) null else tracks to index
    }

    private suspend fun loadTracks(folderId: String): List<Track> {
        val tracks = when {
            folderId == DownloadedId -> downloaded()
            folderId == LikedId -> likedTracks()
            folderId.startsWith(PlaylistPrefix) -> repository().getPlaylistTracks(folderId.removePrefix(PlaylistPrefix))
            folderId.startsWith(SearchPrefix) -> repository().search(folderId.removePrefix(SearchPrefix)).tracks
            else -> emptyList()
        }
        synchronized(lock) {
            loadedTracks.remove(folderId)
            loadedTracks[folderId] = tracks
            while (loadedTracks.size > MaxCachedFolders) loadedTracks.remove(loadedTracks.keys.first())
        }
        return tracks
    }

    /** Bez sieci zostaje ostatnia znana lista — w samochodzie zasięg bywa różny. */
    private suspend fun likedTracks(): List<Track> {
        val source = repository()
        return try {
            source.getLikedTracks()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            source.getCachedLikedTracks().ifEmpty { throw error }
        }
    }

    private fun folders(playlists: List<Playlist>): List<CarItem> =
        playlists.take(MaxVisible).map { CarItem.Folder(PlaylistPrefix + it.id, it.name, it.imageUrl) }

    companion object {
        private const val Prefix = "nuta-car:"
        const val RootId = Prefix + "root"
        const val DownloadedId = Prefix + "downloaded"
        const val LikedId = Prefix + "liked"
        const val PlaylistsId = Prefix + "playlists"
        const val ForYouId = Prefix + "for-you"
        /** Android Auto pokazuje najwyżej cztery zakładki. */
        val RootFolders = listOf(ForYouId, PlaylistsId, LikedId, DownloadedId)
        private const val PlaylistPrefix = Prefix + "playlist:"
        private const val SearchPrefix = Prefix + "search:"
        private const val SongPrefix = Prefix + "song:"
        /** Lista w samochodzie; kolejka i tak dostaje cały folder. */
        private const val MaxVisible = 300
        private const val MaxCachedFolders = 20

        fun isSong(id: String): Boolean = id.startsWith(SongPrefix)
    }
}
