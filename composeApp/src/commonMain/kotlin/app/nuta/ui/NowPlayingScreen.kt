package app.nuta.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nuta.AppContainer
import app.nuta.core.models.PlayerState
import app.nuta.core.models.PlayerStatus
import app.nuta.player.SimilarState
import app.nuta.player.SleepTimerState
import app.nuta.resources.*
import app.nuta.ui.screens.QueueScreen
import app.nuta.ui.theme.LocalNutaPalette
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** Co zajmuje główne miejsce ekranu odtwarzania; sterowanie pod spodem zostaje bez zmian. */
internal enum class NowPlayingView { COVER, QUEUE, LYRICS }

/** Pełny ekran odtwarzania na telefonie. Przeciągnięcie kasety w dół zamyka, w bok zmienia utwór. */
@Composable
internal fun NowPlayingScreen(
    state: PlayerState,
    container: AppContainer,
    similar: SimilarState,
    onSimilarModeChange: (Boolean) -> Unit,
    isLiked: Boolean,
    favoriteLoading: Boolean,
    onToggleLiked: () -> Unit,
    view: NowPlayingView,
    onViewChange: (NowPlayingView) -> Unit,
    /** Ustawienie „Kaseta”; wyłączone pokazuje samą okładkę. */
    showCassette: Boolean,
    onClose: () -> Unit,
) {
    val palette = LocalNutaPalette.current
    val tint = rememberCoverColor(state.currentTrack?.imageUrl)?.let { lerp(palette.background, it, 0.35f) } ?: palette.surface
    PlatformBackHandler(enabled = true) { if (view != NowPlayingView.COVER) onViewChange(NowPlayingView.COVER) else onClose() }

    val header: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().height(TouchTarget), verticalAlignment = Alignment.CenterVertically) {
            IconAction(NutaIcons.Down, stringResource(Res.string.player_collapse), palette.onBackground, iconSize = 30.dp, onClick = onClose)
            Text(
                when (view) {
                    NowPlayingView.COVER -> ""
                    NowPlayingView.QUEUE -> stringResource(Res.string.nav_queue)
                    NowPlayingView.LYRICS -> stringResource(Res.string.player_lyrics)
                },
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
            CompactPlayerMenu(state, container, similar, onSimilarModeChange, onOpenQueue = { onViewChange(NowPlayingView.QUEUE) })
        }
    }
    val stage: @Composable (Modifier) -> Unit = { modifier ->
        Box(modifier, contentAlignment = Alignment.Center) {
            when (view) {
                NowPlayingView.COVER -> CoverStage(state, container, showCassette, onClose)
                NowPlayingView.QUEUE -> QueueScreen(state, container)
                NowPlayingView.LYRICS -> LyricsPanel(state.currentTrack, state.positionMs, Modifier.fillMaxSize())
            }
        }
    }
    val controls: @Composable () -> Unit = {
        TitleRow(state, container, similar, isLiked, favoriteLoading, onToggleLiked)
        Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(formatTime(state.positionMs), color = palette.muted, fontSize = 12.sp)
            PositionSlider(state, container, enabled = state.currentTrack != null, modifier = Modifier.weight(1f).padding(horizontal = 6.dp))
            Text(formatTime(state.durationMs), color = palette.muted, fontSize = 12.sp)
        }
        CompactTransportRow(state, container)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            ViewSwitch(stringResource(Res.string.nav_queue), NowPlayingView.QUEUE, view, onViewChange)
            ViewSwitch(stringResource(Res.string.player_lyrics), NowPlayingView.LYRICS, view, onViewChange)
        }
    }

    BoxWithConstraints(
        Modifier.fillMaxSize()
            .background(Brush.verticalGradient(listOf(palette.background, tint, palette.background)))
            // Ekran leży nad listami — dotknięcia pustych miejsc nie mogą do nich przechodzić.
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        if (maxWidth > maxHeight) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                stage(Modifier.weight(1f).fillMaxHeight().padding(vertical = 8.dp))
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    header()
                    Spacer(Modifier.weight(1f))
                    controls()
                    Spacer(Modifier.weight(1f))
                }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                header()
                stage(Modifier.weight(1f).fillMaxWidth().padding(vertical = 8.dp))
                controls()
            }
        }
    }
}

@Composable
private fun CoverStage(state: PlayerState, container: AppContainer, showCassette: Boolean, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val close by rememberUpdatedState(onClose)
    val track = state.currentTrack
    Box(
        Modifier.fillMaxSize()
            .pointerInput(Unit) {
                var dragged = 0f
                detectVerticalDragGestures(
                    onDragStart = { dragged = 0f },
                    onDragEnd = { if (dragged > 64.dp.toPx()) close() },
                ) { _, dy -> dragged += dy }
            }
            .pointerInput(Unit) {
                var dragged = 0f
                detectHorizontalDragGestures(
                    onDragStart = { dragged = 0f },
                    onDragEnd = {
                        if (dragged < -64.dp.toPx()) scope.launch { container.audioPlayer.next() }
                        else if (dragged > 64.dp.toPx()) scope.launch { container.audioPlayer.previous() }
                    },
                ) { _, dx -> dragged += dx }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (showCassette) {
            CassetteDeck(
                playing = state.status == PlayerStatus.PLAYING,
                progress = if (state.durationMs > 0) state.positionMs.toFloat() / state.durationMs else 0f,
                coverUrl = track?.imageUrl,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Cover(track?.title ?: "N", track?.imageUrl, Modifier.aspectRatio(1f).fillMaxSize(), zoomable = true)
        }
    }
}

@Composable
private fun TitleRow(
    state: PlayerState,
    container: AppContainer,
    similar: SimilarState,
    isLiked: Boolean,
    favoriteLoading: Boolean,
    onToggleLiked: () -> Unit,
) {
    val palette = LocalNutaPalette.current
    val track = state.currentTrack
    val openVersions = LocalVersionPicker.current
    val timer by container.sleepTimer.state.collectAsState()
    // Tryby włączone w menu „⋯” muszą być widoczne bez jego otwierania.
    val details = listOfNotNull(
        streamDescription(state).takeIf(String::isNotBlank),
        sleepTimerLabel(timer).takeIf { timer != SleepTimerState.Off },
        if (similar.active) (if (similar.loading) "♬+ …" else "♬+") else null,
    ).joinToString(" • ")
    val problem = when {
        state.status == PlayerStatus.ERROR -> state.errorMessage ?: stringResource(Res.string.status_error)
        similar.error != null -> "${stringResource(Res.string.radio_failed_prefix)} ${similar.error}"
        else -> null
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(
            Modifier.weight(1f).combinedClickable(
                enabled = track != null && openVersions != null,
                onLongClick = { if (track != null) openVersions?.invoke(track) },
                onClick = {},
            ),
        ) {
            Text(track?.title ?: stringResource(Res.string.nothing_playing), maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold, fontSize = 20.sp)
            Text(track?.artists?.joinToString() ?: stringResource(Res.string.choose_track), color = palette.muted, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            (problem ?: details.takeIf(String::isNotEmpty))?.let {
                Text(it, color = if (problem != null) palette.danger else palette.muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        GlyphButton(
            if (favoriteLoading) "…" else if (isLiked) HeartGlyph else "♡",
            stringResource(if (isLiked) Res.string.player_unlike else Res.string.player_like),
            if (isLiked) Color(0xFFFF4D67) else if (track != null) Color.White else palette.onMuted,
            28.sp,
            enabled = track != null && !favoriteLoading,
            onClick = onToggleLiked,
        )
    }
}

/** Ponowne dotknięcie wybranego wraca do kasety. */
@Composable
private fun ViewSwitch(label: String, target: NowPlayingView, current: NowPlayingView, onSelect: (NowPlayingView) -> Unit) {
    val palette = LocalNutaPalette.current
    val active = target == current
    Box(
        Modifier.height(TouchTarget).clip(RoundedCornerShape(24.dp))
            .selectable(active, role = Role.Tab) { onSelect(if (active) NowPlayingView.COVER else target) }
            .padding(horizontal = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (active) MaterialTheme.colors.primary else palette.onBackground, fontWeight = FontWeight.Bold, fontSize = 14.sp)
    }
}
