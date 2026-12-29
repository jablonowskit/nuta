package app.nuta.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.nuta.core.models.Playlist
import app.nuta.resources.*
import app.nuta.ui.EmptyState
import app.nuta.ui.PlaylistCard
import app.nuta.ui.ScrollableLazyColumn
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun HomeScreen(
    playlists: List<Playlist>,
    onSelectPlaylist: (Playlist) -> Unit,
    onOpenStats: () -> Unit = {},
    onOpenHistory: () -> Unit = {},
) {
    // Zamiast stałej liczby z ustawień: pokazuj stopniowo więcej rekomendacji w miarę
    // przewijania listy w dół, dociągając kolejne partie z już pobranej puli.
    var revealedCount by remember { mutableStateOf(INITIAL_RECOMMENDATIONS_COUNT) }
    val recommendations = playlists.take(revealedCount)
    val onVisibleRangeChanged: (IntRange) -> Unit = { range ->
        // +1 bo pozycja 0 to nagłówek, utwory zaczynają się od indeksu 1
        if (range.last >= revealedCount && revealedCount < playlists.size) {
            revealedCount = (revealedCount + RECOMMENDATIONS_PAGE_SIZE).coerceAtMost(playlists.size)
        }
    }
    ScrollableLazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp), onVisibleRangeChanged = onVisibleRangeChanged) {
        item {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            androidx.compose.material.OutlinedButton(onClick = onOpenStats) { androidx.compose.material.Text(stringResource(Res.string.home_open_stats)) }
            androidx.compose.material.OutlinedButton(onClick = onOpenHistory) { androidx.compose.material.Text(stringResource(Res.string.home_open_history)) }
        }
        }
        if (recommendations.isEmpty()) item { EmptyState(stringResource(Res.string.home_no_recommendations)) }
        items(recommendations, key = { "home-${it.id}" }) { playlist ->
            PlaylistCard(playlist) { onSelectPlaylist(playlist) }
        }
    }
}

private const val INITIAL_RECOMMENDATIONS_COUNT = 10
private const val RECOMMENDATIONS_PAGE_SIZE = 10
