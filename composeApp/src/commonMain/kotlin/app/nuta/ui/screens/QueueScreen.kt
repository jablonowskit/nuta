package app.nuta.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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
import app.nuta.ui.Heading
import app.nuta.ui.ScrollableLazyColumn
import app.nuta.ui.SectionLabel
import app.nuta.ui.ReorderHandle
import app.nuta.ui.formatTime
import app.nuta.ui.rememberListReorderState
import app.nuta.ui.reorderableRow
import app.nuta.ui.trackListKeys
import app.nuta.ui.theme.LocalNutaPalette
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size

@Composable
internal fun QueueScreen(state: PlayerState, container: AppContainer) {
    val palette = LocalNutaPalette.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val reorder = rememberListReorderState(listState)
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            if (state.queue.isNotEmpty()) {
                OutlinedButton(onClick = { scope.launch { container.audioPlayer.clearQueue() } }) {
                    Text(stringResource(Res.string.clear_queue))
                }
            }
        }
        Spacer(Modifier.height(14.dp))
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
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                when {
                                    !active -> "${index + 1}."
                                    state.status == PlayerStatus.LOADING -> "⏳︎"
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
                                Text(item.title, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, maxLines = 3, overflow = TextOverflow.Clip, softWrap = true, modifier = Modifier.fillMaxWidth())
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
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(formatTime(item.durationMs), color = palette.muted, fontSize = 12.sp)
                                }
                            }
                            ReorderHandle(reorder, index) { from, to -> scope.launch { container.audioPlayer.moveInQueue(from, to) } }
                            Text(
                                "✕",
                                color = palette.muted,
                                modifier = Modifier.size(32.dp).clickable { scope.launch { container.audioPlayer.removeFromQueue(index) } },
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
            }
        }
    }
}

// Cover/Heading/SectionLabel/EmptyState/ErrorState oraz formatery czasu i rozmiaru:
// patrz CommonComponents.kt
