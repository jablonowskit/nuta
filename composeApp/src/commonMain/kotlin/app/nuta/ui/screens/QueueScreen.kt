package app.nuta.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.AlertDialog
import androidx.compose.material.Button
import androidx.compose.material.Icon
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nuta.AppContainer
import app.nuta.core.models.PlayerState
import app.nuta.core.models.PlayerStatus
import app.nuta.resources.*
import app.nuta.ui.Cover
import app.nuta.ui.EmptyState
import app.nuta.ui.GlyphButton
import app.nuta.ui.Heading
import app.nuta.ui.NutaIcons
import app.nuta.ui.ScrollableLazyColumn
import app.nuta.ui.SectionLabel
import app.nuta.ui.ReorderHandle
import app.nuta.ui.formatTrackLength
import app.nuta.ui.rememberListReorderState
import app.nuta.ui.reorderableRow
import app.nuta.ui.trackListKeys
import app.nuta.ui.theme.LocalNutaPalette
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import androidx.compose.material.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable

@Composable
internal fun QueueScreen(state: PlayerState, container: AppContainer) {
    val palette = LocalNutaPalette.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val reorder = rememberListReorderState(listState)
    // Jedno przypadkowe stuknięcie kasowało całą kolejkę bez możliwości cofnięcia.
    var confirmClear by remember { mutableStateOf(false) }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text(stringResource(Res.string.clear_queue_confirm)) },
        confirmButton = {
            Button(onClick = { confirmClear = false; scope.launch { container.audioPlayer.clearQueue() } }) { Text(stringResource(Res.string.clear_queue)) }
        },
        dismissButton = { OutlinedButton(onClick = { confirmClear = false }) { Text(stringResource(Res.string.cancel)) } },
    )
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            if (state.queue.isNotEmpty()) {
                OutlinedButton(onClick = { confirmClear = true }) {
                    Text(stringResource(Res.string.clear_queue))
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        if (state.queue.isEmpty()) {
            EmptyState(stringResource(Res.string.queue_empty))
        } else {
            val queueKeys = remember(state.queue) { trackListKeys(state.queue) }
            ScrollableLazyColumn(Modifier.fillMaxSize(), scrollToIndex = state.currentIndex, listState = listState) {
                    items(state.queue.indices.toList(), key = { index -> queueKeys[index] }) { index ->
                        val item = state.queue[index]
                        val active = index == state.currentIndex
                        val dragging = reorder.draggingIndex == index
                        Row(
                            Modifier.fillMaxWidth()
                                .reorderableRow(reorder, index)
                                .background(
                                    when {
                                        dragging -> MaterialTheme.colors.surface
                                        active -> palette.activeHighlight
                                        else -> Color.Transparent
                                    },
                                    RoundedCornerShape(8.dp),
                                )
                                .clickable {
                                    scope.launch { container.audioPlayer.playAt(index) }
                                }
                                .padding(start = 12.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (active && state.status == PlayerStatus.LOADING) Box(Modifier.width(38.dp)) {
                                Icon(NutaIcons.Loading, contentDescription = null, tint = MaterialTheme.colors.primary, modifier = Modifier.size(18.dp))
                            } else Text(
                                when {
                                    !active -> "${index + 1}."
                                    state.status == PlayerStatus.ERROR -> "⚠︎"
                                    else -> "▶"
                                },
                                color = when {
                                    !active -> palette.muted
                                    state.status == PlayerStatus.ERROR -> palette.danger
                                    else -> MaterialTheme.colors.primary
                                },
                                modifier = Modifier.width(38.dp),
                            )
                            Column(Modifier.weight(1f)) {
                                Text(item.title, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth())
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        buildString {
                                            append(item.artists.joinToString())
                                            // Utwory rozwiązywane z YouTube często nie mają prawdziwego albumu —
                                            // pole album bywa wtedy wypełnione tytułem utworu, co dawało widoczne powtórzenie.
                                            if (item.album.isNotBlank() && !item.album.equals(item.title, ignoreCase = true)) {
                                                append(" • ${item.album}")
                                            }
                                        },
                                        color = palette.muted,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(formatTrackLength(item.durationMs), color = palette.muted, fontSize = 12.sp)
                                }
                            }
                            ReorderHandle(reorder, index) { from, to -> scope.launch { container.audioPlayer.moveInQueue(from, to) } }
                            GlyphButton("✕", stringResource(Res.string.remove_from_list), palette.muted, 16.sp) {
                                scope.launch { container.audioPlayer.removeFromQueue(index) }
                            }
                        }
                    }
            }
        }
    }
}

// Cover/Heading/SectionLabel/EmptyState/ErrorState oraz formatery czasu i rozmiaru:
// patrz CommonComponents.kt
