package app.nuta.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.Button
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Slider
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nuta.AppContainer
import app.nuta.core.models.PlayerState
import app.nuta.core.models.PlayerStatus
import app.nuta.core.models.Track
import app.nuta.player.SimilarState
import app.nuta.resources.*
import app.nuta.ui.theme.LocalNutaPalette
import androidx.compose.material.DropdownMenu
import androidx.compose.material.DropdownMenuItem
import androidx.compose.runtime.collectAsState
import app.nuta.player.SleepTimerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** Znak ze znacznikiem U+FE0E: bez niego telefon rysuje serce jako kolorowe emoji. */
internal const val HeartGlyph = "♥\uFE0E"

@Composable
private fun CompactPlayButton(state: PlayerState, container: AppContainer, prominent: Boolean) {
    val scope = rememberCoroutineScope()
    val playing = state.status == PlayerStatus.PLAYING
    val loading = state.status == PlayerStatus.LOADING
    val enabled = state.currentTrack != null && !loading
    val primary = MaterialTheme.colors.primary
    IconAction(
        icon = if (loading) NutaIcons.Loading else if (playing) NutaIcons.Pause else NutaIcons.Play,
        label = stringResource(if (loading) Res.string.status_buffering else if (playing) Res.string.player_pause else Res.string.player_play),
        color = if (prominent) LocalNutaPalette.current.onPrimary else primary,
        iconSize = if (prominent) 36.dp else 30.dp,
        enabled = enabled,
        size = if (prominent) 56.dp else TouchTarget,
        background = if (prominent) primary else Color.Transparent,
    ) { scope.launch { if (playing) container.audioPlayer.pause() else container.audioPlayer.play() } }
}

@Composable
internal fun CompactTransportRow(state: PlayerState, container: AppContainer) {
    val scope = rememberCoroutineScope()
    val enabled = state.currentTrack != null
    val color = if (enabled) Color.White else LocalNutaPalette.current.onMuted
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        IconAction(NutaIcons.Previous, stringResource(Res.string.player_previous), color, 36.dp, enabled) { scope.launch { container.audioPlayer.previous() } }
        IconAction(NutaIcons.Rewind, stringResource(Res.string.player_back_10), color, 28.dp, enabled) {
            scope.launch { container.audioPlayer.seekTo((state.positionMs - 10_000).coerceAtLeast(0)) }
        }
        CompactPlayButton(state, container, prominent = true)
        IconAction(NutaIcons.Forward, stringResource(Res.string.player_forward_10), color, 28.dp, enabled) {
            scope.launch {
                val target = state.positionMs + 10_000
                container.audioPlayer.seekTo(if (state.durationMs > 0) target.coerceAtMost(state.durationMs) else target)
            }
        }
        IconAction(NutaIcons.Next, stringResource(Res.string.player_next), color, 36.dp, enabled) { scope.launch { container.audioPlayer.next() } }
    }
}

/** Rzadziej używane akcje ekranu odtwarzania na telefonie — z nazwami zamiast samych znaków. */
@Composable
internal fun CompactPlayerMenu(
    state: PlayerState,
    container: AppContainer,
    similar: SimilarState,
    onSimilarModeChange: (Boolean) -> Unit,
    onOpenQueue: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val timer by container.sleepTimer.state.collectAsState()
    var timerOpen by remember { mutableStateOf(false) }
    val track = state.currentTrack
    val anyActive = similar.active || timer != SleepTimerState.Off
    Box {
        OverflowMenu(stringResource(Res.string.more_actions), if (anyActive) MaterialTheme.colors.primary else Color.White) { close ->
            if (track != null) {
                VersionMenuItem(track, close)
                DropdownMenuItem(onClick = { close(); openMusicVideo(track) }) { Text(stringResource(Res.string.music_video)) }
                DropdownMenuItem(onClick = {
                    close()
                    onSimilarModeChange(!similar.active)
                    if (!similar.active) onOpenQueue()
                }) { Text(stringResource(if (similar.active) Res.string.similar_mode_off else Res.string.similar_mode_on)) }
            }
            if (state.queue.size > 1) {
                DropdownMenuItem(onClick = { close(); scope.launch { container.audioPlayer.shuffleUpcoming(); onOpenQueue() } }) {
                    Text(stringResource(Res.string.shuffle_queue))
                }
            }
            DropdownMenuItem(onClick = { close(); timerOpen = true }) { Text(stringResource(Res.string.sleep_timer)) }
        }
        SleepTimerMenu(container, timerOpen) { timerOpen = false }
    }
}

/** Pasek z utworem nad zakładkami telefonu. Dotknięcie albo przeciągnięcie w górę otwiera [NowPlayingScreen]. */
@Composable
internal fun MiniPlayerBar(state: PlayerState, container: AppContainer, onOpen: () -> Unit) {
    val palette = LocalNutaPalette.current
    val scope = rememberCoroutineScope()
    val track = state.currentTrack
    val open by rememberUpdatedState(onOpen)
    val dragThresholdPx = with(LocalDensity.current) { 24.dp.toPx() }
    Column(
        Modifier.fillMaxWidth()
            .background(palette.chrome)
            .pointerInput(Unit) {
                var dragged = 0f
                // Pasek leży poza LazyColumn treści, więc gest nie konkuruje ze scrollem listy.
                detectVerticalDragGestures(
                    onDragStart = { dragged = 0f },
                    onDragEnd = { if (dragged < -dragThresholdPx) open() },
                ) { _, dy -> dragged += dy }
            },
    ) {
    // Mini-player jak Spotify/YT Music: cienki postęp + jedna linia
    // [okładka | tytuł/artysta | ▶ ⏭]. Reszta na pełnym ekranie, po dotknięciu.
    val progress = if (state.durationMs > 0) {
        (state.positionMs.toFloat() / state.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f
    Box(Modifier.fillMaxWidth().height(2.dp).background(palette.divider)) {
        Box(
            Modifier.fillMaxWidth(progress).height(2.dp)
                .background(MaterialTheme.colors.primary),
        )
    }
    var swipeAccumulated by remember { mutableStateOf(0f) }
    val swipeThresholdPx = with(LocalDensity.current) { 64.dp.toPx() }
    Row(
        Modifier.fillMaxWidth().height(52.dp)
            .pointerInput(Unit) {
                // Przesunięcie w lewo = następny, w prawo = poprzedni (jak Spotify).
                detectHorizontalDragGestures(
                    onDragStart = { swipeAccumulated = 0f },
                    onDragEnd = {
                        if (swipeAccumulated < -swipeThresholdPx) scope.launch { container.audioPlayer.next() }
                        else if (swipeAccumulated > swipeThresholdPx) scope.launch { container.audioPlayer.previous() }
                        swipeAccumulated = 0f
                    },
                ) { _, dx -> swipeAccumulated += dx }
            }
            .padding(start = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(
            track?.title ?: "N",
            track?.imageUrl,
            Modifier.size(40.dp).clickable { onOpen() },
        )
        // weight(1f) zabiera całą wolną szerokość — po prawej zostają tylko dwa małe przyciski.
        Column(
            Modifier.weight(1f).padding(start = 10.dp, end = 4.dp).clickable { onOpen() },
        ) {
            Text(
                track?.title ?: stringResource(Res.string.nothing_playing),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                softWrap = false,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
            )
            Text(
                track?.artists?.joinToString() ?: stringResource(Res.string.choose_track),
                color = palette.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                softWrap = false,
                fontSize = 11.sp,
            )
        }
        CompactPlayButton(state, container, prominent = false)
        IconAction(NutaIcons.Next, stringResource(Res.string.player_next), if (track != null) Color.White else palette.onMuted, 28.dp, enabled = track != null) {
            scope.launch { container.audioPlayer.next() }
        }
    }
    }
}

/**
 * Suwak pozycji, który podczas przeciągania rysuje się z lokalnego stanu, a nie z
 * `state.positionMs`. Bez tego uchwyt wracał pod palec i ruszał dopiero, gdy player
 * faktycznie przeskoczył i zaraportował nową pozycję — czyli po dociągnięciu bufora.
 * `seekTo` leci raz, po puszczeniu palca, zamiast przy każdej klatce przeciągania.
 */
@Composable
internal fun PositionSlider(
    state: PlayerState,
    container: AppContainer,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var scrubbingMs by remember { mutableStateOf<Float?>(null) }
    // Po puszczeniu palca player przez chwilę raportuje jeszcze starą pozycję, więc trzymamy
    // docelową wartość aż do momentu, gdy faktycznie do niej dojedzie — inaczej uchwyt mrugnąłby
    // z powrotem na poprzednie miejsce.
    var pendingSeekMs by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(state.currentTrack?.id) {
        scrubbingMs = null
        pendingSeekMs = null
    }
    LaunchedEffect(state.positionMs, pendingSeekMs) {
        val pending = pendingSeekMs ?: return@LaunchedEffect
        if (kotlin.math.abs(state.positionMs - pending) < SeekSettledToleranceMs) pendingSeekMs = null
    }
    // Seek, który nie dojechał (⏪/⏩ zaraz po przeciągnięciu, błąd, przeładowanie strumienia),
    // trzymałby uchwyt w miejscu aż do naturalnego dojścia odtwarzania do celu.
    LaunchedEffect(pendingSeekMs) {
        if (pendingSeekMs == null) return@LaunchedEffect
        delay(SeekSettleTimeoutMs)
        pendingSeekMs = null
    }
    val displayedMs = scrubbingMs ?: pendingSeekMs?.toFloat() ?: state.positionMs.toFloat()
    val durationMs = state.durationMs.coerceAtLeast(1).toFloat()
    Slider(
        value = displayedMs.coerceIn(0f, durationMs),
        onValueChange = { scrubbingMs = it },
        onValueChangeFinished = {
            val target = scrubbingMs?.toLong()
            scrubbingMs = null
            if (target != null) {
                pendingSeekMs = target
                scope.launch { container.audioPlayer.seekTo(target) }
            }
        },
        valueRange = 0f..durationMs,
        enabled = enabled && state.durationMs > 0,
        modifier = modifier,
    )
}

internal fun sleepTimerLabel(timer: SleepTimerState): String = when (timer) {
    is SleepTimerState.Countdown -> "☾ ${(timer.remainingMs + 59_999) / 60_000}′"
    SleepTimerState.EndOfTrack -> "☾ ⇥"
    SleepTimerState.Off -> "☾"
}

/** ☾ z menu; aktywny pokazuje pozostałe minuty. */
@Composable
private fun SleepTimerButton(container: AppContainer) {
    val timer by container.sleepTimer.state.collectAsState()
    var open by remember { mutableStateOf(false) }
    Box {
        Text(
            sleepTimerLabel(timer),
            color = if (timer != SleepTimerState.Off) MaterialTheme.colors.primary else LocalNutaPalette.current.muted,
            fontSize = 16.sp,
            maxLines = 1,
            modifier = Modifier.clickable { open = true }.padding(PlayerIconPadding),
        )
        SleepTimerMenu(container, open) { open = false }
    }
}

/** 15/30/45/60 min, do końca utworu, wyłącz. */
@Composable
private fun SleepTimerMenu(container: AppContainer, open: Boolean, onClose: () -> Unit) {
    val timer by container.sleepTimer.state.collectAsState()
    DropdownMenu(expanded = open, onDismissRequest = onClose) {
        Text(stringResource(Res.string.sleep_timer), fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
        listOf(15, 30, 45, 60).forEach { minutes ->
            DropdownMenuItem(onClick = { container.sleepTimer.startMinutes(minutes); onClose() }) {
                Text(stringResource(Res.string.sleep_minutes, minutes))
            }
        }
        DropdownMenuItem(onClick = { container.sleepTimer.startEndOfTrack(); onClose() }) {
            Text(stringResource(Res.string.sleep_end_of_track))
        }
        if (timer != SleepTimerState.Off) {
            DropdownMenuItem(onClick = { container.sleepTimer.cancel(); onClose() }) {
                Text(stringResource(Res.string.sleep_off))
            }
        }
    }
}

/** Na tyle blisko celu, że uznajemy seek za wykonany (player raportuje pozycję skokowo). */
private const val SeekSettledToleranceMs = 1_500L
private const val SeekSettleTimeoutMs = 3_000L

private fun playerSubtitle(track: Track, state: PlayerState): String {
    val stream = streamDescription(state).takeIf(String::isNotBlank)
    return listOfNotNull(track.artists.joinToString().takeIf(String::isNotBlank), stream).joinToString(" • ")
}

internal fun streamDescription(state: PlayerState): String = state.streamBitrate?.takeIf { it > 0 }?.let { bitrate ->
    val codec = when {
        state.streamCodec.orEmpty().contains("mp4a", ignoreCase = true) -> "AAC"
        state.streamCodec.orEmpty().contains("opus", ignoreCase = true) -> "Opus"
        state.streamCodec.isNullOrBlank() -> null
        else -> state.streamCodec
    }
    listOfNotNull(codec, "${(bitrate + 500) / 1_000} kb/s").joinToString(" • ")
}.orEmpty()

@Composable
internal fun PlayerBar(
    state: PlayerState,
    container: AppContainer,
    similar: SimilarState,
    onSimilarModeChange: (Boolean) -> Unit,
    onOpenQueue: () -> Unit,
    isLiked: Boolean,
    favoriteLoading: Boolean,
    onToggleLiked: () -> Unit,
    collapsed: Boolean,
    onCollapsedChange: (Boolean) -> Unit,
    lyricsVisible: Boolean = false,
    onLyricsVisibleChange: (Boolean) -> Unit = {},
) {
    val palette = LocalNutaPalette.current
    val scope = rememberCoroutineScope()
    val track = state.currentTrack
    if (collapsed) {
        // Na desktopie gest przeciągania nie ma sensu — zwijanie/rozwijanie idzie przyciskiem ▴/▾.
        Row(
            Modifier.fillMaxWidth().height(40.dp).background(palette.chrome).padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                track?.title ?: stringResource(Res.string.nothing_playing),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f).clickable { onOpenQueue() },
            )
            Text(
                if (state.status == PlayerStatus.LOADING) "⏳︎" else if (state.status == PlayerStatus.PLAYING) "⏸" else "▶",
                color = MaterialTheme.colors.primary,
                fontSize = 20.sp,
                modifier = Modifier.padding(horizontal = 12.dp)
                    .clickable(enabled = track != null && state.status != PlayerStatus.LOADING) {
                        scope.launch { if (state.status == PlayerStatus.PLAYING) container.audioPlayer.pause() else container.audioPlayer.play() }
                    },
            )
            Text("▴", fontSize = 18.sp, modifier = Modifier.clickable { onCollapsedChange(false) })
        }
        return
    }
    Row(
        Modifier.fillMaxWidth().height(82.dp).background(palette.chrome).padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(track?.title ?: "N", track?.imageUrl, zoomable = true)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.width(230.dp)) {
            Text(track?.title ?: stringResource(Res.string.nothing_playing), maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold, lineHeight = 16.sp)
            Text(track?.let { playerSubtitle(it, state) } ?: stringResource(Res.string.choose_track), color = palette.muted, fontSize = 12.sp, maxLines = 1, lineHeight = 14.sp)
        }
        Text("▾", fontSize = 18.sp, modifier = Modifier.padding(start = 4.dp).clickable { onCollapsedChange(true) })
        Spacer(Modifier.width(14.dp))
        OutlinedButton(onClick = { scope.launch { container.audioPlayer.previous() } }, enabled = track != null, modifier = Modifier.size(74.dp), contentPadding = PaddingValues(0.dp)) { Text("⏮", fontSize = 28.sp) }
        Spacer(Modifier.width(6.dp))
        Button(onClick = { scope.launch { if (state.status == PlayerStatus.PLAYING) container.audioPlayer.pause() else container.audioPlayer.play() } }, enabled = track != null && state.status != PlayerStatus.LOADING, modifier = Modifier.size(74.dp), contentPadding = PaddingValues(0.dp)) {
            if (state.status == PlayerStatus.LOADING) Text("⏳︎", fontSize = 28.sp)
            else Text(if (state.status == PlayerStatus.PLAYING) "⏸" else "▶", fontSize = 28.sp)
        }
        Spacer(Modifier.width(6.dp))
        OutlinedButton(onClick = { scope.launch { container.audioPlayer.stop() } }, enabled = track != null && state.status != PlayerStatus.IDLE, modifier = Modifier.size(74.dp), contentPadding = PaddingValues(0.dp)) { Text("⏹", fontSize = 28.sp) }
        Spacer(Modifier.width(6.dp))
        OutlinedButton(onClick = { scope.launch { container.audioPlayer.next() } }, enabled = track != null, modifier = Modifier.size(74.dp), contentPadding = PaddingValues(0.dp)) { Text("⏭", fontSize = 28.sp) }
        Spacer(Modifier.width(6.dp))
        OutlinedButton(
            onClick = onToggleLiked,
            enabled = track != null && !favoriteLoading,
            modifier = Modifier.size(74.dp),
            contentPadding = PaddingValues(0.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = if (isLiked) Color(0xFFFF4D67) else Color.White),
        ) { Text(if (favoriteLoading) "…" else if (isLiked) "♥" else "♡", fontSize = 30.sp) }
        Spacer(Modifier.width(6.dp))
        OutlinedButton(
            onClick = { scope.launch { container.audioPlayer.shuffleUpcoming(); onOpenQueue() } },
            enabled = state.queue.size > 1,
            modifier = Modifier.size(74.dp),
            contentPadding = PaddingValues(0.dp),
            colors = ButtonDefaults.outlinedButtonColors(
                backgroundColor = if (state.shuffleEnabled) palette.primaryVariant else Color.Transparent,
                contentColor = if (state.shuffleEnabled) Color.White else MaterialTheme.colors.primary,
            ),
        ) { Text("⇄", fontWeight = FontWeight.Bold, fontSize = 28.sp) }
        Spacer(Modifier.width(6.dp))
        OutlinedButton(
            onClick = {
                onSimilarModeChange(!similar.active)
                if (!similar.active) onOpenQueue()
            },
            enabled = track != null,
            modifier = Modifier.size(74.dp),
            contentPadding = PaddingValues(0.dp),
            colors = ButtonDefaults.outlinedButtonColors(
                backgroundColor = if (similar.active) palette.primaryVariant else Color.Transparent,
                contentColor = if (similar.active) Color.White else MaterialTheme.colors.primary,
            ),
        ) { Text(if (similar.loading) "…" else "♬+", fontSize = 22.sp) }
        Spacer(Modifier.width(18.dp))
        Text(formatTime(state.positionMs), color = palette.muted, fontSize = 11.sp)
        PositionSlider(
            state = state,
            container = container,
            enabled = track != null,
            modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
        )
        Text(formatTime(state.durationMs), color = palette.muted, fontSize = 11.sp)
        Spacer(Modifier.width(8.dp))
        MusicVideoButton(track)
        track?.let { VersionButton(it, Modifier.padding(PlayerIconPadding)) }
        LyricsToggleButton(lyricsVisible, onLyricsVisibleChange)
        SleepTimerButton(container)
        Spacer(Modifier.width(6.dp))
        Text(
            when (state.status) {
                PlayerStatus.LOADING -> stringResource(Res.string.status_buffering)
                PlayerStatus.PLAYING -> stringResource(Res.string.status_playing)
                PlayerStatus.PAUSED -> stringResource(Res.string.status_paused)
                PlayerStatus.ERROR -> stringResource(Res.string.status_error)
                else -> state.status.name.lowercase()
            },
            color = if (state.status == PlayerStatus.ERROR) palette.danger else MaterialTheme.colors.primary,
            fontSize = 11.sp,
        )
        val similarMessage = when {
            similar.error != null -> "${stringResource(Res.string.radio_failed_prefix)} ${similar.error}"
            similar.added != null -> "${stringResource(Res.string.radio_added_prefix)} ${similar.added}"
            else -> null
        }
        similarMessage?.let {
            Spacer(Modifier.width(8.dp))
            Text(it, color = if (similar.error != null) palette.danger else palette.success, fontSize = 11.sp, maxLines = 1)
        }
    }
}
