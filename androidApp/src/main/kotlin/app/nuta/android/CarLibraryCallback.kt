package app.nuta.android

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionError
import app.nuta.player.CarItem
import app.nuta.player.CarLibrary
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Biblioteka i wyszukiwanie dla Android Auto. Zawartość daje [CarLibrary]; wybrany utwór gra przez
 * kolejkę aplikacji ([Media3AudioPlayer]), a nie wprost w sesji — inaczej telefon pokazywałby co
 * innego niż samochód.
 */
internal open class CarLibraryCallback(
    private val scope: CoroutineScope,
    private val library: CarLibrary,
) : MediaLibrarySession.Callback {

    /**
     * Usługa jest eksportowana, więc połączyć się może każda aplikacja. Playlisty i polubione
     * dostaje tylko samochód; pozostali, jak dotąd, samo sterowanie odtwarzaniem.
     */
    protected fun sessionCommandsFor(session: MediaSession, controller: MediaSession.ControllerInfo): SessionCommands =
        if (session.isAutoCompanionController(controller) || session.isAutomotiveController(controller)) {
            MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
        } else {
            MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
        }

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> =
        Futures.immediateFuture(LibraryResult.ofItem(mediaItem(CarItem.Folder(CarLibrary.RootId, "Nuta")), params))

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> = result("item") {
        library.item(mediaId)?.let { LibraryResult.ofItem(mediaItem(it), null) }
            ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
    }

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = result("children") {
        LibraryResult.ofItemList(library.children(parentId).page(page, pageSize), params)
    }

    override fun onSearch(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> {
        scope.launch {
            val count = runCatching { library.search(query).size }.onFailure { logFailure("search", it) }.getOrDefault(0)
            launch(Dispatchers.Main) { session.notifySearchResultChanged(browser, query, count, params) }
        }
        return Futures.immediateFuture(LibraryResult.ofVoid(params))
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = result("search_result") {
        LibraryResult.ofItemList(library.search(query).page(page, pageSize), params)
    }

    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val item = mediaItems.singleOrNull()
        val query = item?.requestMetadata?.searchQuery
        val songId = item?.mediaId?.takeIf(CarLibrary::isSong)
        if (songId == null && query == null) {
            return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
        }
        scope.launch {
            runCatching { if (songId != null) playSong(songId) else playQuery(query.orEmpty()) }
                .onFailure { logFailure("play", it) }
        }
        // Celowo „nieudane”: sesja ma nie podmieniać utworu sama, zrobi to kolejka aplikacji.
        return Futures.immediateFailedFuture(UnsupportedOperationException("Odtwarza kolejka Nuty"))
    }

    private suspend fun playSong(songId: String) {
        val (tracks, index) = library.queueFor(songId) ?: error("Utworu nie ma już na liście")
        val player = AppServices.awaitPlayer()
        player.setQueue(tracks, index)
        player.play()
    }

    /** „Włącz …” głosem; samo „włącz muzykę” (puste zapytanie) wznawia kolejkę. */
    private suspend fun playQuery(query: String) {
        val player = AppServices.awaitPlayer()
        if (query.isNotBlank()) {
            val songId = library.search(query).firstOrNull()?.id ?: error("Brak wyników wyszukiwania")
            return playSong(songId)
        }
        player.play()
    }

    private fun <T : Any> result(operation: String, block: suspend () -> LibraryResult<T>): ListenableFuture<LibraryResult<T>> {
        val future = SettableFuture.create<LibraryResult<T>>()
        scope.launch {
            future.set(runCatching { block() }.getOrElse { error ->
                logFailure(operation, error)
                LibraryResult.ofError(SessionError.ERROR_IO)
            })
        }
        return future
    }

    private fun logFailure(operation: String, error: Throwable) = AppServices.logger.warn(
        "CarLibrary", "car_request_failed", "Nie udało się obsłużyć żądania z samochodu",
        fields = mapOf("operation" to operation, "reason" to (error.message ?: error::class.simpleName.orEmpty())),
    )

    private fun List<CarItem>.page(page: Int, pageSize: Int): List<MediaItem> {
        val from = page.toLong() * pageSize
        if (from >= size) return emptyList()
        return subList(from.toInt(), minOf(size.toLong(), from + pageSize).toInt()).map(::mediaItem)
    }

    private fun mediaItem(item: CarItem): MediaItem {
        val metadata = MediaMetadata.Builder()
        val imageUrl = when (item) {
            is CarItem.Folder -> {
                metadata.setTitle(item.title).setIsBrowsable(true).setIsPlayable(false)
                item.imageUrl
            }
            is CarItem.Song -> {
                metadata.setTitle(item.track.title).setArtist(item.track.artists.joinToString()).setAlbumTitle(item.track.album)
                    .setIsBrowsable(false).setIsPlayable(true)
                item.track.imageUrl
            }
        }
        if (AppServices.playbackSettings.settings.value.loadCovers && !imageUrl.isNullOrBlank()) metadata.setArtworkUri(Uri.parse(imageUrl))
        return MediaItem.Builder().setMediaId(item.id).setMediaMetadata(metadata.build()).build()
    }
}
