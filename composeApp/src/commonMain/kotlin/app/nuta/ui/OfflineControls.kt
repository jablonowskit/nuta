package app.nuta.ui

import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import app.nuta.core.models.Track
import app.nuta.offline.OfflineLibrary
import app.nuta.resources.*
import app.nuta.ui.theme.LocalNutaPalette
import org.jetbrains.compose.resources.stringResource

/** Pobrane utwory; null na platformie bez trybu offline (desktop) — kontrolki się wtedy nie pokazują. */
internal val LocalOfflineLibrary = staticCompositionLocalOf<OfflineLibrary?> { null }

/** Id syntetycznej playlisty z pobranymi — nie istnieje w żadnym serwisie. */
internal const val OfflinePlaylistId = "nuta-offline"

/** „Pobierz” / „Anuluj pobieranie” / „Usuń pobrane” w menu utworu. */
@Composable
internal fun OfflineMenuItem(track: Track, onDone: () -> Unit) {
    val library = LocalOfflineLibrary.current ?: return
    val state by library.state.collectAsState()
    val stored = track.id in state.savedIds
    val pending = track.id in state.pendingIds
    DropdownMenuItem(onClick = {
        onDone()
        if (stored || pending) library.remove(setOf(track.id)) else library.download(listOf(track))
    }) {
        Text(stringResource(when {
            stored -> Res.string.offline_remove
            pending -> Res.string.offline_cancel
            else -> Res.string.offline_download
        }))
    }
}

/** Znacznik przy wykonawcy: ↓ = zapisany na urządzeniu, … = czeka na pobranie. */
@Composable
internal fun OfflineBadge(trackId: String) {
    val library = LocalOfflineLibrary.current ?: return
    val state by library.state.collectAsState()
    when (trackId) {
        in state.savedIds -> Text("↓ ", color = MaterialTheme.colors.primary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        in state.pendingIds -> Text("… ", color = LocalNutaPalette.current.muted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        else -> Unit
    }
}

@Composable
internal fun DownloadAllButton(tracks: List<Track>) {
    DownloadAll(tracks) { label, enabled, download ->
        OutlinedButton(enabled = enabled, onClick = download) { Text(label, maxLines = 1, softWrap = false) }
    }
}

/** To samo co [DownloadAllButton], w menu „⋯” na telefonie. */
@Composable
internal fun DownloadAllMenuItem(tracks: List<Track>, onDone: () -> Unit) {
    DownloadAll(tracks) { label, enabled, download ->
        DropdownMenuItem(enabled = enabled, onClick = { onDone(); download() }) { Text(label) }
    }
}

@Composable
private fun DownloadAll(tracks: List<Track>, content: @Composable (label: String, enabled: Boolean, download: () -> Unit) -> Unit) {
    val library = LocalOfflineLibrary.current ?: return
    val state by library.state.collectAsState()
    val stored = tracks.count { it.id in state.savedIds }
    val pending = tracks.count { it.id in state.pendingIds }
    val missing = tracks.size - stored - pending
    val label = when {
        missing > 0 || tracks.isEmpty() -> stringResource(Res.string.offline_download_all)
        pending > 0 -> stringResource(Res.string.offline_downloading, stored, tracks.size)
        else -> stringResource(Res.string.offline_all_saved)
    }
    content(label, missing > 0) { library.download(tracks) }
}

/** Wejście do listy pobranych; nic nie rysuje, dopóki nie ma czego pokazać. */
@Composable
internal fun OpenOfflineButton(onClick: () -> Unit) {
    val library = LocalOfflineLibrary.current ?: return
    val state by library.state.collectAsState()
    if (state.saved.isEmpty()) return
    OutlinedButton(onClick = onClick) {
        Text(stringResource(Res.string.offline_open, state.saved.size), maxLines = 1, softWrap = false)
    }
}
