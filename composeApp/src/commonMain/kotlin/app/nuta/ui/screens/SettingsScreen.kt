package app.nuta.ui.screens

import androidx.compose.material.Button
import androidx.compose.material.LinearProgressIndicator
import app.nuta.core.BuildInfo
import app.nuta.update.AppUpdater
import app.nuta.update.UpdateState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.Card
import androidx.compose.material.Divider
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedButton
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Slider
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nuta.AppContainer
import app.nuta.resources.*
import app.nuta.ui.trackTextInputFocus
import app.nuta.settings.AppTheme
import app.nuta.settings.AudioSource
import app.nuta.settings.BufferSize
import app.nuta.settings.CodecPreference
import app.nuta.settings.DataSource
import app.nuta.settings.EqualizerPreset
import app.nuta.settings.LoudnessNormalization
import app.nuta.settings.StreamQuality
import app.nuta.settings.YouTubeClientProfile
import app.nuta.ui.Heading
import app.nuta.ui.NutaIcons
import app.nuta.ui.ScrollableLazyColumn
import app.nuta.ui.openUrlInBrowser
import app.nuta.ui.theme.LocalNutaPalette
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** Grupy ustawień na telefonie. */
internal enum class SettingsSection(val title: StringResource, val summary: StringResource, val icon: ImageVector) {
    APPEARANCE(Res.string.settings_appearance, Res.string.settings_appearance_summary, NutaIcons.Palette),
    SOUND(Res.string.settings_sound, Res.string.settings_sound_summary, NutaIcons.Volume),
    SOURCES(Res.string.settings_sources, Res.string.settings_sources_summary, NutaIcons.Person),
    STORAGE(Res.string.settings_storage, Res.string.settings_storage_summary, NutaIcons.Download),
}

/** Telefon: menu grup, a po wybraniu sama grupa. „Wstecz” obsługuje NutaApp, bo zna też pasek tytułu. */
@Composable
internal fun CompactSettingsScreen(
    container: AppContainer,
    section: SettingsSection?,
    onSectionChange: (SettingsSection) -> Unit,
    authWarning: String? = null,
) {
    if (section != null) {
        // key: każda grupa zaczyna od góry, zamiast dziedziczyć przewinięcie poprzedniej.
        key(section) { SettingsScreen(container, authWarning, section) }
        return
    }
    val palette = LocalNutaPalette.current
    ScrollableLazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!authWarning.isNullOrBlank()) item { AuthWarningCard(authWarning) }
        item {
            Card(backgroundColor = MaterialTheme.colors.surface, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                Column {
                    SettingsSection.entries.forEachIndexed { index, item ->
                        if (index > 0) Divider(color = palette.divider)
                        Row(
                            Modifier.fillMaxWidth().clickable { onSectionChange(item) }.padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Icon(item.icon, contentDescription = null, tint = MaterialTheme.colors.primary)
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(item.title), fontWeight = FontWeight.Bold, fontSize = 16.sp)
                                Text(stringResource(item.summary), color = palette.muted, fontSize = 12.sp)
                            }
                            Icon(NutaIcons.Right, contentDescription = null, tint = palette.muted)
                        }
                    }
                }
            }
        }
        container.appUpdater?.let { updater -> item { UpdateGroup(updater) } }
        item { Text("Nuta • by jablonowskit", color = palette.muted, fontSize = 11.sp) }
    }
}

@Composable
private fun AuthWarningCard(text: String) {
    Card(backgroundColor = MaterialTheme.colors.surface, modifier = Modifier.fillMaxWidth()) {
        Text(text, color = LocalNutaPalette.current.danger, modifier = Modifier.padding(16.dp), fontWeight = FontWeight.Bold)
    }
}

/** Wszystkie ustawienia na jednej liście (komputer) albo tylko z grupy [section] (telefon). */
@Composable
internal fun SettingsScreen(container: AppContainer, authWarning: String? = null, section: SettingsSection? = null) {
    val settings by container.playbackSettings.settings.collectAsState()
    ScrollableLazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        fun entry(group: SettingsSection, content: @Composable () -> Unit) {
            if (section == null || section == group) item { content() }
        }
        if (!authWarning.isNullOrBlank() && (section == null || section == SettingsSection.SOURCES)) {
            item {
                AuthWarningCard(authWarning)
            }
        }
        if (section == null) container.appUpdater?.let { updater -> item { UpdateGroup(updater) } }
        entry(SettingsSection.APPEARANCE) {
            SettingsGroup(stringResource(Res.string.font_size_title), stringResource(Res.string.font_size_desc)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${(settings.fontScale * 100).toInt()}%", modifier = Modifier.width(48.dp))
                    Slider(
                        value = settings.fontScale,
                        onValueChange = { value -> container.playbackSettings.update { it.copy(fontScale = value.coerceIn(0.5f, 1f)) } },
                        valueRange = 0.5f..1f,
                        steps = 4,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        entry(SettingsSection.SOUND) {
            SettingsGroup(stringResource(Res.string.quality_title), stringResource(Res.string.quality_desc)) {
                SettingOptions(
                    options = listOf(
                        StreamQuality.AUTO to stringResource(Res.string.option_auto),
                        StreamQuality.DATA_SAVER to stringResource(Res.string.quality_data_saver),
                        StreamQuality.STANDARD to stringResource(Res.string.option_standard),
                        StreamQuality.BEST to stringResource(Res.string.quality_best),
                    ),
                    selected = settings.quality,
                ) { value -> container.playbackSettings.update { it.copy(quality = value) } }
            }
        }
        entry(SettingsSection.SOUND) {
            SettingsGroup(stringResource(Res.string.codec_title), stringResource(Res.string.codec_desc)) {
                SettingOptions(
                    options = listOf(CodecPreference.AUTO to stringResource(Res.string.option_auto), CodecPreference.AAC to "AAC", CodecPreference.OPUS to "Opus"),
                    selected = settings.codec,
                ) { value -> container.playbackSettings.update { it.copy(codec = value) } }
            }
        }
        entry(SettingsSection.STORAGE) {
            SettingsGroup(stringResource(Res.string.buffer_title), stringResource(Res.string.buffer_desc)) {
                SettingOptions(
                    options = listOf(BufferSize.SMALL to stringResource(Res.string.buffer_small), BufferSize.STANDARD to stringResource(Res.string.option_standard), BufferSize.LARGE to stringResource(Res.string.buffer_large)),
                    selected = settings.bufferSize,
                ) { value -> container.playbackSettings.update { it.copy(bufferSize = value) } }
            }
        }
        entry(SettingsSection.SOUND) {
            SettingsGroup(stringResource(Res.string.loudness_title), stringResource(Res.string.loudness_desc)) {
                SettingOptions(
                    options = listOf(
                        LoudnessNormalization.OFF to stringResource(Res.string.loudness_off),
                        LoudnessNormalization.GENTLE to stringResource(Res.string.loudness_gentle),
                        LoudnessNormalization.NORMAL to stringResource(Res.string.loudness_normal),
                    ),
                    selected = settings.loudnessNormalization,
                ) { value -> container.playbackSettings.update { it.copy(loudnessNormalization = value) } }
            }
        }
        entry(SettingsSection.SOUND) {
            SettingsGroup(stringResource(Res.string.equalizer_title), stringResource(Res.string.equalizer_desc)) {
                SettingOptions(
                    options = listOf(
                        EqualizerPreset.OFF to stringResource(Res.string.equalizer_off),
                        EqualizerPreset.BASS to stringResource(Res.string.equalizer_bass),
                        EqualizerPreset.VOCAL to stringResource(Res.string.equalizer_vocal),
                        EqualizerPreset.BRIGHT to stringResource(Res.string.equalizer_bright),
                        EqualizerPreset.NIGHT to stringResource(Res.string.equalizer_night),
                    ),
                    selected = settings.equalizer,
                ) { value -> container.playbackSettings.update { it.copy(equalizer = value) } }
            }
        }
        entry(SettingsSection.SOURCES) {
            SettingsGroup(
                "Źródło audio",
                "Skąd rozwiązywać strumień audio dla utworów. Automatycznie próbuje YouTube, a przy błędzie samo przełącza się na SoundCloud dla tego utworu. SoundCloud ma mniejszą bibliotekę i niższą jakość (128kbps mp3), ale nie podlega tym samym ograniczeniom co YouTube.",
            ) {
                SettingOptions(
                    options = listOf(
                        AudioSource.AUTO to "AUTO",
                        AudioSource.YOUTUBE to "YouTube",
                        AudioSource.SOUNDCLOUD to "SoundCloud",
                    ),
                    selected = settings.audioSource,
                ) { value -> container.playbackSettings.update { it.copy(audioSource = value) } }
            }
        }
        entry(SettingsSection.SOURCES) {
            SettingsGroup(
                "Źródło danych",
                "Skąd brać wyszukiwanie, playlisty, ulubione i rekomendacje. ListenBrainz całkowicie zastępuje Spotify (wyszukiwanie przez MusicBrainz, reszta przez ListenBrainz) — audio nadal leci z YouTube/SoundCloud jak dziś.",
            ) {
                SettingOptions(
                    options = listOf(
                        DataSource.LISTENBRAINZ to "ListenBrainz",
                        DataSource.SPOTIFY to "Spotify",
                    ),
                    selected = settings.dataSource,
                ) { value -> container.playbackSettings.update { it.copy(dataSource = value) } }
                if (settings.dataSource == DataSource.LISTENBRAINZ) {
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = settings.listenBrainzUsername,
                        onValueChange = { value -> container.playbackSettings.update { it.copy(listenBrainzUsername = value) } },
                        label = { Text("Nazwa użytkownika ListenBrainz") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().trackTextInputFocus(),
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = settings.listenBrainzApiToken,
                        onValueChange = { value -> container.playbackSettings.update { it.copy(listenBrainzApiToken = value) } },
                        label = { Text("Token API ListenBrainz") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth().trackTextInputFocus(),
                    )
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(onClick = { openUrlInBrowser("https://listenbrainz.org/settings/") }) {
                        Text("Wygeneruj token")
                    }
                }
            }
        }
        entry(SettingsSection.SOURCES) {
            SettingsGroup(
                "Profil klienta YouTube",
                "Profil używany do rozwiązywania strumienia YouTube. AUTO wybiera aktualnie wspierany profil VISIONOS; przełączenie na SoundCloud realizuje ustawienie Źródło audio = AUTO.",
            ) {
                SettingOptions(
                    options = listOf(
                        YouTubeClientProfile.AUTO to "AUTO",
                        YouTubeClientProfile.VISIONOS to "VISIONOS",
                    ),
                    selected = settings.youtubeClientProfile,
                ) { value -> container.playbackSettings.update { it.copy(youtubeClientProfile = value) } }
            }
        }
        entry(SettingsSection.STORAGE) {
            SettingsGroup(stringResource(Res.string.prefetch_title), stringResource(Res.string.prefetch_desc)) {
                SettingOptions(
                    options = listOf(false to stringResource(Res.string.loudness_off), true to stringResource(Res.string.option_enabled)),
                    selected = settings.prefetchEnabled,
                ) { value -> container.playbackSettings.update { it.copy(prefetchEnabled = value) } }
            }
        }
        entry(SettingsSection.APPEARANCE) {
            SettingsGroup(stringResource(Res.string.theme_title), stringResource(Res.string.theme_desc)) {
                SettingOptions(
                    options = listOf(
                        AppTheme.FOREST to stringResource(Res.string.theme_forest),
                        AppTheme.MIDNIGHT to stringResource(Res.string.theme_midnight),
                        AppTheme.VINYL to stringResource(Res.string.theme_vinyl),
                        AppTheme.EMBER to stringResource(Res.string.theme_ember),
                    ),
                    selected = settings.theme,
                ) { value -> container.playbackSettings.update { it.copy(theme = value) } }
            }
        }
        entry(SettingsSection.APPEARANCE) {
            SettingsGroup(stringResource(Res.string.cassette_background_title), stringResource(Res.string.cassette_background_desc)) {
                SettingOptions(
                    options = listOf(false to stringResource(Res.string.loudness_off), true to stringResource(Res.string.option_enabled)),
                    selected = settings.cassetteBackground,
                ) { value -> container.playbackSettings.update { it.copy(cassetteBackground = value) } }
            }
        }
        entry(SettingsSection.APPEARANCE) {
            SettingsGroup(stringResource(Res.string.load_covers_title), stringResource(Res.string.load_covers_desc)) {
                SettingOptions(
                    options = listOf(false to stringResource(Res.string.loudness_off), true to stringResource(Res.string.option_enabled)),
                    selected = settings.loadCovers,
                ) { value -> container.playbackSettings.update { it.copy(loadCovers = value) } }
            }
        }
        container.offline?.let { library ->
            entry(SettingsSection.STORAGE) {
                val offline by library.state.collectAsState()
                var confirmRemove by remember { mutableStateOf(false) }
                val palette = LocalNutaPalette.current
                SettingsGroup(stringResource(Res.string.offline_title), stringResource(Res.string.offline_desc)) {
                    Text(stringResource(Res.string.offline_saved_summary, offline.saved.size, formatBytes(offline.sizeBytes)), color = palette.muted)
                    if (offline.pending.isNotEmpty()) {
                        Text(
                            stringResource(if (offline.waitingForNetwork) Res.string.offline_waiting else Res.string.offline_pending, offline.pending.size),
                            color = palette.muted,
                            fontSize = 12.sp,
                        )
                    }
                    if (offline.failed.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(stringResource(Res.string.offline_failed, offline.failed.size), color = MaterialTheme.colors.error, fontSize = 12.sp, modifier = Modifier.weight(1f))
                            OutlinedButton(onClick = library::retryFailed) { Text(stringResource(Res.string.retry)) }
                        }
                    }
                    if (offline.saved.isNotEmpty() || offline.pending.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        // Drugie kliknięcie potwierdza: ponowne pobranie setek utworów to długa zabawa.
                        OutlinedButton(onClick = {
                            if (confirmRemove) library.removeAll()
                            confirmRemove = !confirmRemove
                        }) { Text(stringResource(if (confirmRemove) Res.string.offline_remove_all_confirm else Res.string.offline_remove_all)) }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(stringResource(Res.string.offline_wifi_only), fontSize = 12.sp)
                    SettingOptions(
                        options = listOf(false to stringResource(Res.string.loudness_off), true to stringResource(Res.string.option_enabled)),
                        selected = settings.downloadOnWifiOnly,
                    ) { value ->
                        container.playbackSettings.update { it.copy(downloadOnWifiOnly = value) }
                        library.resume()
                    }
                }
            }
        }
        entry(SettingsSection.STORAGE) {
            var cacheBytes by remember { mutableStateOf<Long?>(null) }
            var clearedJustNow by remember { mutableStateOf(false) }
            var refreshTrigger by remember { mutableStateOf(0) }
            val scope = rememberCoroutineScope()
            val cacheSizeUnknownLabel = stringResource(Res.string.cache_size_unknown)
            LaunchedEffect(refreshTrigger) {
                cacheBytes = null
                cacheBytes = container.audioPlayer.cacheSizeBytes()
            }
            val palette = LocalNutaPalette.current
            SettingsGroup(stringResource(Res.string.cache_title), stringResource(Res.string.cache_desc)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        cacheBytes?.let(::formatBytes) ?: cacheSizeUnknownLabel,
                        color = palette.muted,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(onClick = {
                        scope.launch {
                            container.audioPlayer.clearCache()
                            clearedJustNow = true
                            refreshTrigger += 1
                        }
                    }) { Text(stringResource(Res.string.cache_clear_button)) }
                }
                if (clearedJustNow) {
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(Res.string.cache_cleared), color = palette.success, fontSize = 12.sp)
                }
                Spacer(Modifier.height(10.dp))
                Text(stringResource(Res.string.cache_limit_label), fontSize = 12.sp)
                SettingOptions(
                    options = listOf(50 to "50 MB", 100 to "100 MB", 150 to "150 MB", 300 to "300 MB"),
                    selected = settings.cacheSizeMb,
                ) { value -> container.playbackSettings.update { it.copy(cacheSizeMb = value) } }
                Text(stringResource(Res.string.cache_limit_restart_note), color = palette.muted, fontSize = 11.sp)
            }
        }
        if (section == null) item {
            val palette = LocalNutaPalette.current
            Text(
                stringResource(Res.string.settings_footer),
                color = palette.muted,
                fontSize = 12.sp,
                modifier = Modifier.padding(vertical = 8.dp),
            )
            Text(
                "Nuta • by jablonowskit",
                color = palette.onMuted,
                fontSize = 11.sp,
            )
        }
    }
}

@Composable
private fun UpdateGroup(updater: AppUpdater) {
    val state by updater.state.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(updater) { if (state == UpdateState.Idle) updater.check() }
    SettingsGroup(stringResource(Res.string.update_title), stringResource(Res.string.update_desc, BuildInfo.GIT_SHA)) {
        when (val s = state) {
            is UpdateState.Downloading -> {
                Text(stringResource(Res.string.update_downloading, s.version, "${(s.progress * 100).toInt()}%"), fontSize = 13.sp)
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(progress = s.progress, modifier = Modifier.fillMaxWidth())
            }
            is UpdateState.Available -> Button(onClick = { scope.launch { updater.downloadAndInstall() } }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(Res.string.update_install, s.version))
            }
            else -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when (s) {
                        UpdateState.Checking -> stringResource(Res.string.update_checking)
                        UpdateState.UpToDate -> stringResource(Res.string.update_up_to_date)
                        is UpdateState.Failed -> stringResource(Res.string.update_failed, s.reason)
                        else -> ""
                    },
                    color = if (s is UpdateState.Failed) LocalNutaPalette.current.danger else LocalNutaPalette.current.muted,
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = { scope.launch { updater.check() } }, enabled = s != UpdateState.Checking) {
                    Text(stringResource(Res.string.update_check))
                }
            }
        }
    }
}

@Composable
private fun SettingsGroup(title: String, description: String, content: @Composable () -> Unit) {
    val palette = LocalNutaPalette.current
    Card(backgroundColor = MaterialTheme.colors.surface, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text(description, color = palette.muted, fontSize = 12.sp)
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun <T> SettingOptions(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    val palette = LocalNutaPalette.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Cztery etykiety w jednym rzędzie na telefonie były ucinane („Oszczędn”, „Najwyższ”).
        val perRow = if (maxWidth < 420.dp && options.size > 3) 2 else options.size
        Column {
            options.chunked(perRow.coerceAtLeast(1)).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    row.forEach { (value, label) ->
                        val active = value == selected
                        OutlinedButton(
                            onClick = { onSelect(value) },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.outlinedButtonColors(
                                backgroundColor = if (active) palette.primaryVariant else Color.Transparent,
                                contentColor = if (active) Color.White else palette.onBackground,
                            ),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                        ) { Text(label, fontSize = 11.sp, maxLines = 1) }
                    }
                    repeat(perRow - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

// Integer arithmetic zamiast String.format: to (JVM-only) rozszerzenie stdlib nie istnieje
// we wspólnym kodzie KMP — commonMain kompiluje się też pod cele nie-JVM.
private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_073_741_824L -> "${scaledOneDecimal(bytes, 1_073_741_824L)} GB"
    bytes >= 1_048_576L -> "${scaledOneDecimal(bytes, 1_048_576L)} MB"
    bytes >= 1_024L -> "${bytes / 1_024L} KB"
    else -> "$bytes B"
}

private fun scaledOneDecimal(value: Long, unit: Long): String {
    val tenths = value * 10 / unit
    return "${tenths / 10}.${tenths % 10}"
}
