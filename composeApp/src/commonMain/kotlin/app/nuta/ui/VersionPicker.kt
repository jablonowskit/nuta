package app.nuta.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.AlertDialog
import androidx.compose.material.Button
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nuta.core.models.Track
import app.nuta.resources.*
import app.nuta.ui.theme.LocalNutaPalette
import app.nuta.youtube.TrackVersions
import app.nuta.youtube.YouTubeCandidate
import app.nuta.youtube.YouTubeMatch
import kotlinx.coroutines.CancellationException
import org.jetbrains.compose.resources.stringResource

/** Otwiera wybór wersji utworu; null, gdy dźwięk nie idzie z YouTube — kontrolki się wtedy nie pokazują. */
internal val LocalVersionPicker = staticCompositionLocalOf<((Track) -> Unit)?> { null }

@Composable
internal fun VersionMenuItem(track: Track, onDone: () -> Unit) {
    val open = LocalVersionPicker.current ?: return
    DropdownMenuItem(onClick = { onDone(); open(track) }) { Text(stringResource(Res.string.version_menu)) }
}

/** Napis zamiast znaku: „⇄” oznacza w playerze losową kolejność. */
@Composable
internal fun VersionButton(track: Track, modifier: Modifier = Modifier) {
    val open = LocalVersionPicker.current ?: return
    Text(
        stringResource(Res.string.version_button),
        color = MaterialTheme.colors.primary,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        maxLines = 1,
        modifier = Modifier.clickable { open(track) }.then(modifier),
    )
}

@Composable
internal fun VersionPickerDialog(
    track: Track,
    versions: TrackVersions,
    downloaded: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (YouTubeCandidate?) -> Unit,
) {
    val palette = LocalNutaPalette.current
    val current = remember(track.id) { versions.current(track) }
    var found by remember(track.id) { mutableStateOf<List<YouTubeMatch>?>(null) }
    var failed by remember(track.id) { mutableStateOf(false) }
    // null = automatycznie
    var selected by remember(track.id) { mutableStateOf(current?.takeIf { it.pinned }?.candidate) }
    LaunchedEffect(track.id) {
        try {
            found = versions.candidates(track)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            failed = true
        }
    }
    // wybrana wcześniej wersja mogła wypaść z wyników wyszukiwania
    val candidates = (listOfNotNull(current?.candidate) + found.orEmpty().map { it.candidate }).distinctBy { it.videoId }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.version_title, track.title)) },
        text = {
            Column(Modifier.fixedDialogBaseline()) {
                ScrollableLazyColumn(Modifier.fillMaxWidth().height(320.dp)) {
                    item {
                        VersionRow(selected == null, stringResource(Res.string.version_automatic), stringResource(Res.string.version_automatic_desc)) { selected = null }
                    }
                    items(candidates, key = { it.videoId }) { candidate ->
                        val details = listOfNotNull(
                            candidate.channel.ifBlank { null },
                            candidate.durationMs?.let(::formatTime),
                            if (candidate.videoId == current?.candidate?.videoId) stringResource(Res.string.version_current) else null,
                        ).joinToString(" · ")
                        VersionRow(selected?.videoId == candidate.videoId, candidate.title, details) { selected = candidate }
                    }
                }
                if (found == null) {
                    Spacer(Modifier.height(8.dp))
                    if (failed) Text(stringResource(Res.string.version_error), color = MaterialTheme.colors.error, fontSize = 13.sp)
                    else Text(stringResource(Res.string.version_loading), color = palette.muted, fontSize = 13.sp)
                }
                if (downloaded) {
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(Res.string.version_downloaded_note), color = palette.muted, fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(selected) }) {
                Text(stringResource(if (downloaded) Res.string.version_use_and_download else Res.string.version_use))
            }
        },
        dismissButton = { OutlinedButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}

@Composable
private fun VersionRow(selected: Boolean, title: String, details: String, onClick: () -> Unit) {
    val palette = LocalNutaPalette.current
    Row(
        Modifier.fillMaxWidth()
            .background(if (selected) palette.activeHighlight else Color.Transparent, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(if (selected) "●" else "○", color = if (selected) MaterialTheme.colors.primary else palette.muted, modifier = Modifier.width(24.dp))
        Column {
            Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
            Text(details, color = palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
        }
    }
}
