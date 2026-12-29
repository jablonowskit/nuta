package app.nuta.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.material.Button
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nuta.AppContainer
import app.nuta.core.models.PlayerState
import app.nuta.core.models.PlayerStatus
import app.nuta.core.models.Playlist
import app.nuta.core.models.Track
import app.nuta.resources.*
import app.nuta.ui.DownloadAllButton
import app.nuta.ui.DownloadAllMenuItem
import app.nuta.ui.OverflowMenu
import app.nuta.ui.EmptyState
import app.nuta.ui.OfflinePlaylistId
import app.nuta.ui.OpenOfflineButton
import app.nuta.ui.GlyphButton
import app.nuta.ui.Heading
import app.nuta.ui.PlaylistCard
import app.nuta.ui.ReorderHandle
import app.nuta.ui.ScrollableLazyColumn
import app.nuta.ui.rememberListReorderState
import app.nuta.ui.reorderableRow
import app.nuta.ui.trackListKeys
import app.nuta.ui.theme.LocalNutaPalette
import app.nuta.ui.TrackPlayButton
import app.nuta.ui.TrackQueueButton
import app.nuta.ui.TrackRow
import app.nuta.ui.openMusicVideo
import app.nuta.ui.shareTrack
import app.nuta.ui.startTrackRadio
import app.nuta.ui.rememberPrefetchHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll

@Composable
internal fun PlaylistsScreen(playlists: List<Playlist>, onSelect: (Playlist) -> Unit, onCreatePlaylist: () -> Unit, onOpenOffline: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onCreatePlaylist) { Text(stringResource(Res.string.create_playlist_title), maxLines = 1, softWrap = false) }
            OpenOfflineButton(onOpenOffline)
        }
        Spacer(Modifier.height(12.dp))
        if (playlists.isEmpty()) EmptyState(stringResource(Res.string.no_playlists)) else ScrollableLazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(playlists, key = { it.id }) { playlist -> PlaylistCard(playlist) { onSelect(playlist) } }
        }
    }
}


@Composable
internal fun PlaylistDetails(
    playlist: Playlist,
    playerState: PlayerState,
    container: AppContainer,
    onAddToPlaylist: (Track) -> Unit,
    onBack: () -> Unit,
    onTracksChanged: (List<Track>) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var editing by remember(playlist.id) { mutableStateOf(false) }
    val backLabel = stringResource(Res.string.back)
    BoxWithConstraints(Modifier.fillMaxSize()) {
    val low = isLowPane(maxWidth, maxHeight)
    Column(Modifier.fillMaxSize()) {
        val canEdit = playlist.editable && (editing || playlist.tracks.isNotEmpty())
        if (low) {
            // Telefon w poziomie: pełny nagłówek zostawiał miejsce na jeden utwór.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack, modifier = Modifier.weight(1f), contentPadding = PaddingValues(0.dp)) {
                    Text("‹ ${playlist.name}", Modifier.fillMaxWidth().semantics { contentDescription = "$backLabel, ${playlist.name}" }, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.width(8.dp))
                PlaylistActions(playlist, container, compact = true, canEdit = canEdit, editing = editing, onEditing = { editing = it })
            }
            Spacer(Modifier.height(4.dp))
        } else {
            // Szczegóły playlisty przykrywają cały obszar treści, a wejście tutaj z Szukaj nie miało
            // wyjścia: jedyną drogą powrotu była zmiana zakładki, która kasowała wyniki wyszukiwania.
            TextButton(onClick = onBack, contentPadding = PaddingValues(0.dp)) {
                Text("‹ $backLabel", maxLines = 1, softWrap = false)
            }
            Heading(playlist.name, playlist.description)
            Spacer(Modifier.height(16.dp))
            PlaylistActions(playlist, container, compact = this@BoxWithConstraints.maxWidth < 520.dp, canEdit = canEdit, editing = editing, onEditing = { editing = it }, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(16.dp))
        }
        if (editing) {
            PlaylistEditor(playlist, container, onTracksChanged)
            return@Column
        }
        // Kolejka to cała playlista: po wybranym utworze grają następne, a poprzednie są pod „wstecz”.
        // Indeks, nie id — ten sam utwór może być na playliście dwa razy.
        val playFrom: (Int) -> Unit = { index ->
            scope.launch {
                container.audioPlayer.setQueue(playlist.tracks, index)
                container.audioPlayer.play()
            }
        }
        val trackKeys = remember(playlist.tracks) { trackListKeys(playlist.tracks) }
        val onVisibleRangeChanged = rememberPrefetchHandler(playlist.tracks, container)
        ScrollableLazyColumn(Modifier.fillMaxSize(), onVisibleRangeChanged = onVisibleRangeChanged) {
            itemsIndexed(playlist.tracks, key = { index, _ -> trackKeys[index] }) { index, track ->
                TrackRow(track, playerState.currentTrack?.id == track.id, loading = playerState.status == PlayerStatus.LOADING, onPlay = { playFrom(index) }, titleAction = {
                    TrackPlayButton { playFrom(index) }
                }, subtitleAction = {
                    TrackQueueButton { scope.launch { container.audioPlayer.appendToQueue(listOf(track)) } }
                }, onLongPress = { onAddToPlaylist(track) }, onPlayNext = { scope.launch { container.audioPlayer.insertNext(listOf(track)) } }, onRadio = { scope.launch { startTrackRadio(container, track) } }, onShare = { shareTrack(container, track) }, onVideo = { openMusicVideo(track) })
            }
        }
    }
    }
}

/** Panel szeroki, ale niski — telefon w poziomie. */
internal fun isLowPane(width: Dp, height: Dp) = width >= 400.dp && height < 320.dp

@Composable
private fun PlaylistActions(
    playlist: Playlist,
    container: AppContainer,
    compact: Boolean,
    canEdit: Boolean,
    editing: Boolean,
    onEditing: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = { scope.launch { container.audioPlayer.setQueue(playlist.tracks); container.audioPlayer.play() } }) { Text(stringResource(Res.string.play_all), maxLines = 1, softWrap = false) }
        if (compact) {
            // W trakcie edycji wyjście z niej musi być na wierzchu, nie w menu.
            if (editing) OutlinedButton(onClick = { onEditing(false) }) { Text(stringResource(Res.string.playlist_edit_done), maxLines = 1, softWrap = false) }
            OverflowMenu(stringResource(Res.string.more_actions), MaterialTheme.colors.primary) { close ->
                DropdownMenuItem(onClick = { close(); scope.launch { container.audioPlayer.appendToQueue(playlist.tracks) } }) { Text(stringResource(Res.string.add_all_to_queue)) }
                if (playlist.id != OfflinePlaylistId) DownloadAllMenuItem(playlist.tracks, close)
                if (canEdit && !editing) DropdownMenuItem(onClick = { close(); onEditing(true) }) { Text(stringResource(Res.string.playlist_edit)) }
            }
            return@Row
        }
        OutlinedButton(onClick = { scope.launch { container.audioPlayer.appendToQueue(playlist.tracks) } }) { Text(stringResource(Res.string.add_all_to_queue), maxLines = 1, softWrap = false) }
        if (playlist.id != OfflinePlaylistId) DownloadAllButton(playlist.tracks)
        if (canEdit) OutlinedButton(onClick = { onEditing(!editing) }) {
            Text(stringResource(if (editing) Res.string.playlist_edit_done else Res.string.playlist_edit), maxLines = 1, softWrap = false)
        }
    }
}

/**
 * Usuwanie i zmiana kolejności. Każda zmiana idzie od razu na serwer, a lista zmienia się dopiero
 * po jego potwierdzeniu. Jedna operacja naraz: serwis adresuje utwory pozycją, więc dwie równoległe
 * trafiłyby w nie te wiersze.
 */
@Composable
private fun PlaylistEditor(playlist: Playlist, container: AppContainer, onTracksChanged: (List<Track>) -> Unit) {
    val palette = LocalNutaPalette.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val reorder = rememberListReorderState(listState)
    val tracks = playlist.tracks
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val unknownError = stringResource(Res.string.unknown_error)
    fun save(changed: List<Track>, request: suspend () -> Unit) {
        if (saving) return
        saving = true
        error = null
        scope.launch {
            try {
                request()
                onTracksChanged(changed)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                error = failure.message ?: unknownError
                container.logger.warn("PlaylistEditor", "playlist_edit_failed", "Nie udało się zmienić playlisty", fields = mapOf("reason" to (failure.message ?: "unknown")))
            } finally {
                saving = false
            }
        }
    }
    Text(
        error ?: stringResource(if (saving) Res.string.playlist_edit_saving else Res.string.playlist_edit_hint),
        color = if (error != null) palette.danger else palette.muted,
        fontSize = 13.sp,
    )
    Spacer(Modifier.height(10.dp))
    val keys = remember(tracks) { trackListKeys(tracks) }
    ScrollableLazyColumn(Modifier.fillMaxSize(), listState = listState) {
        itemsIndexed(tracks, key = { index, _ -> keys[index] }) { index, track ->
            Row(
                Modifier.fillMaxWidth()
                    .reorderableRow(reorder, index)
                    .background(if (reorder.draggingIndex == index) MaterialTheme.colors.surface else Color.Transparent)
                    .padding(start = 12.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(track.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(track.artists.joinToString(), color = palette.muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                ReorderHandle(reorder, index) { from, to ->
                    if (from in tracks.indices && to in tracks.indices) save(tracks.toMutableList().apply { add(to, removeAt(from)) }) {
                        container.spotifyRepository.moveInPlaylist(playlist.id, tracks, from, to)
                    }
                }
                GlyphButton("✕", stringResource(Res.string.remove_from_list), palette.muted, 16.sp, enabled = !saving) {
                    save(tracks.filterIndexed { i, _ -> i != index }) {
                        container.spotifyRepository.removeFromPlaylist(playlist.id, tracks, index)
                    }
                }
            }
        }
    }
}
