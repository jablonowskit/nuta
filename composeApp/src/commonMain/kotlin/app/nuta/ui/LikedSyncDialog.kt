package app.nuta.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.AlertDialog
import androidx.compose.material.Button
import androidx.compose.material.Checkbox
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nuta.core.models.Track
import app.nuta.likes.LikedSync
import app.nuta.likes.LikedSyncError
import app.nuta.likes.LikedSyncState
import app.nuta.resources.*
import app.nuta.ui.theme.LocalNutaPalette
import org.jetbrains.compose.resources.stringResource

/** [onClose] z `true`, gdy ulubione mogły się zmienić i lista na ekranie wymaga odświeżenia. */
@Composable
internal fun LikedSyncDialog(sync: LikedSync, onClose: (Boolean) -> Unit) {
    val state by sync.state.collectAsState()
    val plan = (state as? LikedSyncState.Preview)?.plan
    var mirror by remember { mutableStateOf(sync.mirrorChoice()) }
    var removals by remember(plan) { mutableStateOf(plan != null && plan.removals > 0 && !plan.removalsSuspicious) }
    LaunchedEffect(sync) { if (sync.state.value == LikedSyncState.Idle) sync.check() }
    val close = {
        val changed = state !is LikedSyncState.Checking && state !is LikedSyncState.Preview
        sync.dismiss()
        onClose(changed)
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(Res.string.likes_sync_title)) },
        text = {
            Column(Modifier.fillMaxWidth().fixedDialogBaseline()) {
                when (val current = state) {
                    LikedSyncState.Idle, LikedSyncState.Checking -> Progress(stringResource(Res.string.likes_sync_checking), null)
                    is LikedSyncState.Applying -> Progress(
                        stringResource(Res.string.likes_sync_progress, current.done, current.total),
                        if (current.total == 0) null else current.done.toFloat() / current.total,
                    )
                    is LikedSyncState.Done -> Text(stringResource(Res.string.likes_sync_done, current.added, current.removed, current.failed))
                    is LikedSyncState.Failed -> {
                        val text = when (current.reason) {
                            LikedSyncError.SPOTIFY_LOGIN -> Res.string.likes_sync_need_spotify
                            LikedSyncError.LISTENBRAINZ_LOGIN -> Res.string.likes_sync_need_lb
                            LikedSyncError.OTHER -> Res.string.likes_sync_failed
                        }
                        Text(stringResource(text), color = MaterialTheme.colors.error)
                        if (current.message.isNotBlank()) Text(current.message, color = LocalNutaPalette.current.muted, fontSize = 12.sp)
                    }
                    is LikedSyncState.Preview -> {
                        val shown = current.plan
                        if (shown.additions + shown.removals == 0) Text(stringResource(Res.string.likes_sync_same))
                        if (shown.additions + shown.removals + shown.unmatched.size > 0) {
                            val removeSpotify = stringResource(Res.string.likes_sync_remove_spotify, shown.removeFromSpotify.size)
                            val removeListenBrainz = stringResource(Res.string.likes_sync_remove_lb, shown.removeFromListenBrainz.size)
                            val addSpotify = stringResource(Res.string.likes_sync_add_spotify, shown.addToSpotify.size)
                            val addListenBrainz = stringResource(Res.string.likes_sync_add_lb, shown.addToListenBrainz.size)
                            val unmatched = stringResource(Res.string.likes_sync_unmatched, shown.unmatched.size)
                            ScrollableLazyColumn(Modifier.fillMaxWidth().height(240.dp)) {
                                section(removeSpotify, shown.removeFromSpotify.map { it.track })
                                section(removeListenBrainz, shown.removeFromListenBrainz.map { it.track })
                                section(addSpotify, shown.addToSpotify.map { it.source })
                                section(addListenBrainz, shown.addToListenBrainz.map { it.source })
                                section(unmatched, shown.unmatched)
                            }
                        }
                        if (shown.removals > 0) CheckRow(removals, stringResource(Res.string.likes_sync_removals, shown.removals)) { removals = it }
                        if (shown.removalsSuspicious) Text(stringResource(Res.string.likes_sync_suspicious), color = MaterialTheme.colors.error, fontSize = 13.sp)
                        CheckRow(mirror, stringResource(Res.string.likes_sync_mirror)) { mirror = it }
                    }
                }
            }
        },
        confirmButton = {
            when (state) {
                is LikedSyncState.Preview -> Button(onClick = { sync.apply(removals, mirror) }) { Text(stringResource(Res.string.likes_sync_apply)) }
                is LikedSyncState.Failed -> Button(onClick = sync::check) { Text(stringResource(Res.string.retry)) }
                else -> Unit
            }
        },
        dismissButton = { OutlinedButton(onClick = close) { Text(stringResource(if (plan != null) Res.string.cancel else Res.string.close)) } },
    )
}

@Composable
private fun Progress(text: String, value: Float?) {
    Text(text)
    Spacer(Modifier.height(12.dp))
    if (value == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else LinearProgressIndicator(value, Modifier.fillMaxWidth())
}

private fun LazyListScope.section(title: String, tracks: List<Track>) {
    if (tracks.isEmpty()) return
    item { Text(title, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)) }
    items(tracks) { track ->
        Text(
            listOfNotNull(track.artists.firstOrNull(), track.title).joinToString(" — "),
            color = LocalNutaPalette.current.muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CheckRow(checked: Boolean, text: String, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = onChange)
        Text(text, fontSize = 14.sp)
    }
}
