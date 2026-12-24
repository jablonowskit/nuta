package app.nuta.android

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import app.nuta.settings.BufferSize
import app.nuta.youtube.InnerTubeResolver
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class PlaybackService : MediaLibraryService() {
    private var mediaSession: MediaLibrarySession? = null
    private val carScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var streamCache: SimpleCache? = null
    /** Kiedy ExoPlayer spauzował przez odłączenie słuchawek (0 = nie z tego powodu). */
    private var pausedByNoisyAtMs = 0L
    private var deviceCallback: AudioDeviceCallback? = null

    override fun onCreate() {
        super.onCreate()
        AppServices.start(this)
        val settingsStore = AppServices.playbackSettings
        val upstreamFactory = ClientAwareDataSourceFactory(DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true), AppServices.logger)
        // SimpleCache skanuje przy tworzeniu indeks na dysku (do cacheSizeMb, domyślnie 150 MB),
        // a onCreate() usługi pierwszoplanowej ma na Androidzie 12+ twardy limit 5 s na
        // startForeground. Dlatego cache powstaje leniwie, przy pierwszym faktycznym otwarciu
        // strumienia — ExoPlayer woła createDataSource() dopiero wtedy, czyli już poza ścieżką
        // startu usługi. Zmierzone na Galaxy A55: onCreate ~90 ms przy małym cache'u, ale rośnie
        // z jego zapełnieniem, a przekroczenie limitu kończy się zabiciem usługi przez system.
        val cacheSizeBytes = settingsStore.settings.value.cacheSizeMb.toLong() * 1024 * 1024
        val cacheDirectory = File(cacheDir, "stream-cache")
        val databaseProvider = StandaloneDatabaseProvider(this)
        val cacheFactory = LazyCacheDataSourceFactory(upstreamFactory) {
            SimpleCache(cacheDirectory, LeastRecentlyUsedCacheEvictor(cacheSizeBytes), databaseProvider).also {
                streamCache = it
                PlaybackQueueBridge.streamCache = it
            }
        }
        PlaybackQueueBridge.cachingDataSourceFactory = cacheFactory
        val loudnessProcessor = LoudnessAudioProcessor(settingsStore)
        PlaybackQueueBridge.loudnessProcessor = loudnessProcessor
        val player = ExoPlayer.Builder(this)
            // DefaultDataSource dokłada obsługę file:// (utwory pobrane); http idzie dalej przez cache
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(this, cacheFactory)))
            .setLoadControl(loadControl(settingsStore.settings.value.bufferSize))
            .setRenderersFactory(loudnessAwareRenderersFactory(loudnessProcessor))
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            // Bez tego odtwarzanie kontynuowało przez głośnik telefonu po utracie połączenia
            // Bluetooth/odłączeniu słuchawek (ACTION_AUDIO_BECOMING_NOISY) zamiast pauzować —
            // ExoPlayer sam nasłuchuje tego broadcastu, gdy ta flaga jest włączona.
            .setHandleAudioBecomingNoisy(true)
            // handleAudioFocus = true: pauza na czas rozmowy i gdy zaczyna grać inna aplikacja,
            // ściszenie pod komunikaty nawigacji. Bez tego Nuta grała równolegle ze wszystkim.
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            )
            .build()
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                PlaybackQueueBridge.buffering.value = playbackState == Player.STATE_BUFFERING
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                loudnessProcessor.markNewTrack()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                // Tylko pauza z odłączenia słuchawek uprawnia do auto-wznowienia; każda inna zmiana
                // (pauza/play użytkownika, koniec kolejki) je kasuje.
                pausedByNoisyAtMs = if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY) {
                    System.currentTimeMillis()
                } else 0L
            }
        })
        player.addAnalyticsListener(TrackGapMeter())
        registerHeadsetReconnect(player)
        // Normalizacja głośności siedzi teraz w łańcuchu audio (LoudnessAudioProcessor wpięty
        // przez loudnessAwareRenderersFactory), a nie w systemowym efekcie audio — procesor sam
        // czyta aktualny tryb z ustawień przy każdym buforze, więc nie ma tu czego subskrybować
        // ani zwalniać przy zmianie sesji audio.
        // ±10s jako CUSTOM SessionCommand: system Android 13+ renderuje w powiadomieniu tylko
        // standardowe prev/play/next + custom actions — player command SEEK_BACK/FORWARD ląduje
        // jako REWIND/FAST_FORWARD, których systemowe kontrolki nie pokazują wcale
        // SLOT_OVERFLOW (nie SECONDARY): tylko overflow eksportuje się jako custom actions
        // do sesji platformowej, z której czyta panel multimediów Samsunga
        val seekBackButton = CommandButton.Builder(CommandButton.ICON_SKIP_BACK_10)
            .setDisplayName("Cofnij 10 sekund")
            .setSessionCommand(SessionCommand(COMMAND_SEEK_BACK_10, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build()
        val seekForwardButton = CommandButton.Builder(CommandButton.ICON_SKIP_FORWARD_10)
            .setDisplayName("Przewiń 10 sekund")
            .setSessionCommand(SessionCommand(COMMAND_SEEK_FORWARD_10, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build()
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val callback = object : CarLibraryCallback(carScope, AppServices.carLibrary) {
            override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult =
                MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(
                        sessionCommandsFor(session, controller).buildUpon()
                            .add(SessionCommand(COMMAND_SEEK_BACK_10, Bundle.EMPTY))
                            .add(SessionCommand(COMMAND_SEEK_FORWARD_10, Bundle.EMPTY))
                            .build(),
                    )
                    .build()

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle,
            ): ListenableFuture<SessionResult> {
                when (customCommand.customAction) {
                    COMMAND_SEEK_BACK_10 -> session.player.seekBack()
                    COMMAND_SEEK_FORWARD_10 -> session.player.seekForward()
                    else -> return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED))
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
        }
        mediaSession = MediaLibrarySession.Builder(this, QueueAwarePlayer(player, ::playFromQueue), callback)
            .setBitmapLoader(CacheBitmapLoader(DataSourceBitmapLoader(this)))
            .setSessionActivity(openAppIntent)
            .build()
        mediaSession?.setMediaButtonPreferences(listOf(seekBackButton, seekForwardButton))
    }

    /**
     * Google CDN odrzuca (HTTP 403) pobranie bajtów audio, jeśli User-Agent żądania danych nie
     * zgadza się z UA klienta, dla którego URL został podpisany — a różne profile YouTube
     * Profil VISIONOS wymaga zgodnego User-Agent przy pobieraniu podpisanego URL-a.
     *
     * Druga, ważniejsza sprawa: lokalny węzeł CDN (Google Global Cache) u tego ISP akceptuje
     * OGRANICZONE zakresy bajtów ("Range: bytes=X-Y"), ale odrzuca (HTTP 403) KONTYNUACJĘ otwartym
     * zakresem ("Range: bytes=X-", bez górnej granicy) — potwierdzone curlem: pierwszy ograniczony
     * zakres działa, kolejny otwarty od tego miejsca pada natychmiast. ExoPlayer po wyczerpaniu
     * pierwszego bufora domyślnie właśnie tak kontynuuje odtwarzanie, stąd stały ~3.4s cutoff
     * niezależny od profilu klienta, User-Agenta, telefonu czy sieci. Fix: zawsze dopisujemy
     * górną granicę zakresu na podstawie parametru "clen" (długość treści), który Google umieszcza
     * w samym URL-u — więc żadne żądanie nigdy nie jest "otwarte".
     */
    private class ClientAwareDataSourceFactory(
        private val upstream: DefaultHttpDataSource.Factory,
        private val logger: app.nuta.core.logging.NutaLogger,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource {
            val inner = upstream.createDataSource()
            return object : DataSource by inner {
                override fun open(dataSpec: DataSpec): Long {
                    val url = dataSpec.uri.toString()
                    val itag = Regex("[?&]itag=(\\d+)").find(url)?.groupValues?.get(1)
                    // UA-spoofing dotyczy tylko YouTube (googlevideo.com wymaga zgodności UA z
                    // klientem, dla którego URL został podpisany) — inne źródła (np. SoundCloud CDN)
                    // dostają domyślny UA skonfigurowany na DefaultHttpDataSource.Factory.
                    val youtubeAgent = InnerTubeResolver.VISIONOS_AGENT.takeIf { "googlevideo.com" in url }
                    youtubeAgent?.let { inner.setRequestProperty("User-Agent", it) }
                    val contentLength = Regex("[?&]clen=(\\d+)").find(url)?.groupValues?.get(1)?.toLongOrNull()
                    // Tylko prawdziwe kontynuacje (position > 0) dostają wymuszony górny limit z "clen".
                    // Pierwsze żądanie (position == 0) zostaje bez jawnego Range, tak jak wcześniej —
                    // dodanie Range od bajtu 0 samo w sobie okazało się powodować natychmiastowe 403,
                    // czego nie było, gdy pierwsze żądanie szło bez nagłówka Range wcale.
                    val boundedSpec = if (contentLength != null && dataSpec.position > 0 && dataSpec.length == androidx.media3.common.C.LENGTH_UNSET.toLong()) {
                        dataSpec.buildUpon().setLength((contentLength - dataSpec.position).coerceAtLeast(0)).build()
                    } else dataSpec
                    logger.debug("PlaybackHttp", "range_open", "Otwieram żądanie bajtów", fields = mapOf(
                        "itag" to (itag ?: "?"),
                        "position" to dataSpec.position.toString(),
                        "requestedLength" to dataSpec.length.toString(),
                        "clen" to (contentLength?.toString() ?: "null"),
                        "boundedLength" to boundedSpec.length.toString(),
                    ))
                    return try {
                        inner.open(boundedSpec)
                    } catch (e: HttpDataSource.InvalidResponseCodeException) {
                        logger.error("PlaybackHttp", "range_open_failed", "HTTP błąd przy otwieraniu zakresu bajtów", fields = mapOf(
                            "itag" to (itag ?: "?"),
                            "responseCode" to e.responseCode.toString(),
                            "position" to dataSpec.position.toString(),
                            "requestedLength" to dataSpec.length.toString(),
                            "clen" to (contentLength?.toString() ?: "null"),
                            "boundedLength" to boundedSpec.length.toString(),
                            "responseMessage" to (e.responseMessage ?: ""),
                        ))
                        throw e
                    }
                }
            }
        }
    }

    /**
     * Tworzy `CacheDataSource.Factory` (a z nią sam `SimpleCache`) dopiero przy pierwszym
     * `createDataSource()`, czyli przy pierwszym faktycznym otwarciu strumienia — poza ścieżką
     * `onCreate()` usługi, gdzie skanowanie indeksu cache'u zjadałoby budżet na `startForeground`.
     */
    private class LazyCacheDataSourceFactory(
        private val upstream: DataSource.Factory,
        private val createCache: () -> SimpleCache,
    ) : DataSource.Factory {
        private val delegate: CacheDataSource.Factory by lazy {
            CacheDataSource.Factory()
                .setCache(createCache())
                .setUpstreamDataSourceFactory(upstream)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        }

        override fun createDataSource(): DataSource = delegate.createDataSource()
    }

    /**
     * Mierzy ciszę między utworami: od końca dźwięku poprzedniego do chwili, gdy głośnik faktycznie
     * zaczyna grać następny. Od tego zależy, czy warto robić pełny gapless (docs/POMYSLY.md).
     */
    private class TrackGapMeter : AnalyticsListener {
        private var endedAtMs = 0L
        private var readyAtMs = 0L

        override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
            when (state) {
                Player.STATE_ENDED -> { endedAtMs = System.currentTimeMillis(); readyAtMs = 0L }
                Player.STATE_READY -> if (endedAtMs != 0L) readyAtMs = System.currentTimeMillis()
            }
        }

        override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
            val endedAt = endedAtMs
            endedAtMs = 0L
            val gapMs = playoutStartSystemTimeMs - endedAt
            // dłuższa przerwa to ponowne włączenie muzyki po końcu kolejki, nie przejście
            if (endedAt == 0L || gapMs > MAX_GAP_MS) return
            AppServices.logger.info("Playback", "track_gap", "Cisza między utworami", fields = mapOf(
                "ms" to gapMs.toString(),
                "readyAfterMs" to (readyAtMs - endedAt).toString(),
            ))
        }

        private companion object {
            const val MAX_GAP_MS = 30_000L
        }
    }

    private fun playFromQueue() {
        carScope.launch {
            runCatching { AppServices.awaitPlayer().playFromSession() }.onFailure { error ->
                AppServices.logger.warn("Playback", "session_play_failed", "Nie udało się wznowić kolejki przyciskiem", fields = mapOf(
                    "reason" to (error.message ?: error::class.simpleName.orEmpty()),
                ))
            }
        }
    }

    private class QueueAwarePlayer(player: Player, private val playFromQueue: () -> Unit) : ForwardingPlayer(player) {
        /**
         * Po starcie aplikacji player jest pusty (albo trzyma atrapę na czas szukania strumienia), a
         * kolejkę zna tylko [Media3AudioPlayer]. Zwykłe prepare() + play() z przycisku słuchawek
         * kończyło się wtedy stanem ENDED, czyli przeskokiem na następny utwór, i błędem odczytu
         * atrapy; dźwięk ruszał po ~6 s (24.12.2026).
         */
        private fun hasStream(): Boolean =
            mediaItemCount > 0 && currentMediaItem?.localConfiguration?.uri?.toString() != Media3AudioPlayer.PendingStreamUri

        override fun prepare() { if (hasStream()) super.prepare() }
        override fun play() { if (hasStream()) super.play() else playFromQueue() }

        override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
            .addAll(
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            )
            .build()

        override fun isCommandAvailable(command: Int): Boolean = getAvailableCommands().contains(command)
        override fun hasNextMediaItem(): Boolean = PlaybackQueueBridge.hasNext.value
        override fun hasPreviousMediaItem(): Boolean = PlaybackQueueBridge.hasPrevious.value
        // maskujemy BUFFERING jako READY: system zamienia play/pause na wskaźnik ładowania, a chcemy stałe przyciski
        override fun getPlaybackState(): Int = when (val state = super.getPlaybackState()) {
            Player.STATE_BUFFERING -> Player.STATE_READY
            else -> state
        }
        override fun isPlaying(): Boolean = playWhenReady &&
            playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
            super.getPlaybackState().let { it == Player.STATE_READY || it == Player.STATE_BUFFERING }
        override fun seekToNext() { PlaybackQueueBridge.onNext?.invoke() }
        override fun seekToNextMediaItem() { PlaybackQueueBridge.onNext?.invoke() }
        override fun seekToPrevious() { PlaybackQueueBridge.onPrevious?.invoke() }
        override fun seekToPreviousMediaItem() { PlaybackQueueBridge.onPrevious?.invoke() }
        // Media3 scala metadane itemu z tagami ze streamu. Chip Samsunga bierze tę scaloną
        // wersję — stąd w pasku ZZ Top przy Limahlu w apce. Zostajemy przy tytule z itemu.
        override fun getMediaMetadata(): MediaMetadata {
            val item = currentMediaItem?.mediaMetadata
            return if (item != null && !item.title.isNullOrBlank()) item else super.getMediaMetadata()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaSession

    /**
     * Wpina [LoudnessAudioProcessor] w łańcuch audio ExoPlayera.
     *
     * Zastępuje wcześniejszy `android.media.audiofx.LoudnessEnhancer`, który miał dwa problemy:
     * potrafił tylko wzmacniać (nigdy nie ściszał głośnych utworów, więc nie wyrównywał
     * głośności między nimi — a o to w tej funkcji chodzi), i zależał od sprzętowego efektu,
     * którego część urządzeń nie ma (Galaxy A55: `Cannot initialize effect engine ... Error: -3`).
     * Procesor liczy wszystko softwarowo, więc działa na każdym urządzeniu.
     *
     * Lista procesorów jest ustalana raz, przy budowie sinka — dlatego procesor jest zawsze
     * wpięty, a tryb (w tym OFF) rozstrzyga sam, czytając ustawienia przy każdym buforze.
     */
    private fun loudnessAwareRenderersFactory(loudnessProcessor: LoudnessAudioProcessor) =
        object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                .setAudioProcessors(arrayOf(loudnessProcessor))
                .build()
        }

    /**
     * MediaSessionService sam z siebie NIE zatrzymuje się po zamknięciu apki z ekranu ostatnich
     * aplikacji. Przy wstrzymanym odtwarzaniu zostawał więc żywy ExoPlayer, SimpleCache i sesja,
     * a powiadomienie było już zwinięte — usługi nie dało się ubić inaczej niż zabiciem procesu.
     * Gdy coś gra, zostawiamy ją w spokoju: to normalne odtwarzanie w tle.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            // najpierw odpiąć własny kontroler apki — z nim stopSelf() był no-opem
            AppServices.releaseForShutdown()
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    /**
     * Drugi kierunek do setHandleAudioBecomingNoisy: po ponownym podłączeniu słuchawek/BT wracamy
     * do grania — ale tylko po pauzie z odłączenia i najwyżej [HEADSET_RESUME_WINDOW_MS] później,
     * żeby słuchawki podłączone godzinę później nie odpaliły muzyki niespodziewanie.
     * Callback przy rejestracji zgłasza już podłączone urządzenia — wtedy znacznik jest pusty.
     */
    private fun registerHeadsetReconnect(player: Player) {
        val audioManager = getSystemService(AudioManager::class.java) ?: return
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                val pausedAt = pausedByNoisyAtMs
                if (pausedAt == 0L || System.currentTimeMillis() - pausedAt > HEADSET_RESUME_WINDOW_MS) return
                if (addedDevices.none { it.isSink && it.type in headsetTypes() }) return
                pausedByNoisyAtMs = 0L
                player.play()
            }
        }
        audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        deviceCallback = callback
    }

    private fun headsetTypes(): Set<Int> = buildSet {
        add(AudioDeviceInfo.TYPE_WIRED_HEADSET)
        add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
        add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        add(AudioDeviceInfo.TYPE_USB_HEADSET)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(AudioDeviceInfo.TYPE_BLE_HEADSET)
    }

    override fun onDestroy() {
        carScope.cancel()
        PlaybackQueueBridge.cachingDataSourceFactory = null
        PlaybackQueueBridge.loudnessProcessor = null
        deviceCallback?.let { getSystemService(AudioManager::class.java)?.unregisterAudioDeviceCallback(it) }
        deviceCallback = null
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        PlaybackQueueBridge.streamCache = null
        // null, jeśli nic nie zdążyło zagrać — cache powstaje leniwie (LazyCacheDataSourceFactory).
        streamCache?.release()
        streamCache = null
        super.onDestroy()
    }

    companion object {
        private const val COMMAND_SEEK_BACK_10 = "app.nuta.SEEK_BACK_10"
        private const val HEADSET_RESUME_WINDOW_MS = 10 * 60_000L
        private const val COMMAND_SEEK_FORWARD_10 = "app.nuta.SEEK_FORWARD_10"

        private fun loadControl(size: BufferSize): DefaultLoadControl {
            // Trzeci próg (bufor przed startem) to cisza między utworami: przy 1500 ms przejście
            // trwało ~1 s nawet na światłowodzie i z trafionym prefetchem (zmierzone 27.10.2026).
            // Ochronę przed zacinaniem daje czwarty próg (po rebuforze), którego nie ruszamy.
            val values = when (size) {
                BufferSize.SMALL -> intArrayOf(5_000, 15_000, 500, 1_000)
                BufferSize.STANDARD -> intArrayOf(15_000, 50_000, 500, 3_000)
                BufferSize.LARGE -> intArrayOf(30_000, 120_000, 1_000, 5_000)
            }
            return DefaultLoadControl.Builder().setBufferDurationsMs(values[0], values[1], values[2], values[3]).build()
        }
    }
}
