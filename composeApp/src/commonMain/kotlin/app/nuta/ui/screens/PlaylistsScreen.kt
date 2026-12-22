package app.nuta.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.items
import androidx.compose.material.Button
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.nuta.AppContainer
import app.nuta.core.models.PlayerState
import app.nuta.core.models.PlayerStatus
import app.nuta.core.models.Playlist
import app.nuta.core.models.Track
import app.nuta.resources.*
import app.nuta.ui.DownloadAllButton
import app.nuta.ui.EmptyState
import app.nuta.ui.OfflinePlaylistId
import app.nuta.ui.OpenOfflineButton
import app.nuta.ui.Heading
import app.nuta.ui.PlaylistCard
import app.nuta.ui.ScrollableLazyColumn
import app.nuta.ui.TrackPlayButton
import app.nuta.ui.TrackQueueButton
import app.nuta.ui.TrackRow
import app.nuta.ui.openMusicVideo
import app.nuta.ui.shareTrack
import app.nuta.ui.startTrackRadio
import app.nuta.ui.rememberPrefetchHandler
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
) {
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize()) {
        // Szczegóły playlisty przykrywają cały obszar treści, a wejście tutaj z Szukaj nie miało
        // wyjścia: jedyną drogą powrotu była zmiana zakładki, która kasowała wyniki wyszukiwania.
        TextButton(onClick = onBack, contentPadding = PaddingValues(0.dp)) {
            Text("‹ ${stringResource(Res.string.back)}", maxLines = 1, softWrap = false)
        }
        Heading(playlist.name, playlist.description)
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { scope.launch { container.audioPlayer.setQueue(playlist.tracks); container.audioPlayer.play() } }) { Text(stringResource(Res.string.play_all), maxLines = 1, softWrap = false) }
            OutlinedButton(onClick = { scope.launch { container.audioPlayer.appendToQueue(playlist.tracks) } }) { Text(stringResource(Res.string.add_all_to_queue), maxLines = 1, softWrap = false) }
            if (playlist.id != OfflinePlaylistId) DownloadAllButton(playlist.tracks)
        }
        Spacer(Modifier.height(16.dp))
        val onVisibleRangeChanged = rememberPrefetchHandler(playlist.tracks, container)
        ScrollableLazyColumn(Modifier.fillMaxSize(), onVisibleRangeChanged = onVisibleRangeChanged) {
            items(playlist.tracks, key = { it.id }) { track ->
                TrackRow(track, playerState.currentTrack?.id == track.id, loading = playerState.status == PlayerStatus.LOADING, onPlay = {
                    scope.launch {
                        container.audioPlayer.setQueue(listOf(track), 0)
                        container.audioPlayer.play()
                    }
                }, titleAction = {
                    TrackPlayButton { scope.launch {
                        container.audioPlayer.setQueue(listOf(track), 0)
                        container.audioPlayer.play()
                    } }
                }, subtitleAction = {
                    TrackQueueButton { scope.launch { container.audioPlayer.appendToQueue(listOf(track)) } }
                }, onLongPress = { onAddToPlaylist(track) }, onPlayNext = { scope.launch { container.audioPlayer.insertNext(listOf(track)) } }, onRadio = { scope.launch { startTrackRadio(container, track) } }, onShare = { shareTrack(container, track) }, onVideo = { openMusicVideo(track) })
            }
        }
    }
}
