package app.nuta.android

import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.C
import app.nuta.audio.Equalizer
import app.nuta.audio.LoudnessNormalizer
import app.nuta.settings.EqualizerPreset
import app.nuta.settings.LoudnessNormalization
import app.nuta.settings.PlaybackSettingsStore
import java.nio.ByteBuffer

/**
 * Normalizacja głośności wpleciona w łańcuch audio ExoPlayera — softwarowo, na próbkach PCM.
 *
 * Zastępuje `android.media.audiofx.LoudnessEnhancer`, który miał dwie wady:
 * potrafił tylko **wzmacniać** (nigdy nie ściszał głośnych utworów, więc nie wyrównywał
 * głośności między nimi), a na części urządzeń — w tym Galaxy A55 użytkownika — nie
 * inicjalizował się wcale (`Cannot initialize effect engine ... Error: -3`), bo zależał od
 * sprzętowego efektu. Ten procesor działa na każdym urządzeniu, bo liczy wszystko sam.
 *
 * Cała logika DSP siedzi we wspólnym [LoudnessNormalizer] (przetestowanym jednostkowo);
 * ta klasa tylko rozpakowuje bufor PCM 16-bit na próbki i pakuje wynik z powrotem.
 */
class LoudnessAudioProcessor(
    private val settingsStore: PlaybackSettingsStore,
) : BaseAudioProcessor() {
    private var normalizer: LoudnessNormalizer? = null
    private var activeMode: LoudnessNormalization? = null
    // Korektor siedzi w tym samym procesorze (przed normalizacją, żeby ta mierzyła już
    // skorygowany dźwięk) — osobny procesor wymagałby drugiego miejsca w potoku Media3.
    private var equalizer: Equalizer? = null
    private var activePreset: EqualizerPreset? = null

    @Throws(AudioProcessor.UnhandledAudioFormatException::class)
    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        // Umiemy przetwarzać tylko 16-bitowe PCM. Kontrakt BaseAudioProcessor każe w takim
        // wypadku rzucić UnhandledAudioFormatException (NOT_SET oznaczałby "procesor nieaktywny",
        // a nie "nie obsługuję tego formatu") — Media3 wybierze wtedy inną ścieżkę.
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        rebuildNormalizer(inputAudioFormat)
        rebuildEqualizer(inputAudioFormat)
        return inputAudioFormat
    }

    private fun rebuildEqualizer(format: AudioProcessor.AudioFormat) {
        val preset = settingsStore.settings.value.equalizer
        activePreset = preset
        equalizer = Equalizer(format.sampleRate, format.channelCount, preset)
    }

    private fun rebuildNormalizer(format: AudioProcessor.AudioFormat) {
        val mode = settingsStore.settings.value.loudnessNormalization
        activeMode = mode
        normalizer = LoudnessNormalizer(format.sampleRate, format.channelCount, mode)
        if (!lastScanRms.isNaN()) normalizer?.applyTrackScan(lastScanRms)
    }

    /**
     * Celowo NIE uwzględniamy tu aktualnego trybu. `DefaultAudioSink` buduje potok procesorów
     * raz, przy `configure()`, i nie przebudowuje go przy zmianie ustawień — gdyby `isActive()`
     * zwróciło false dla OFF, procesor zostałby wypięty z potoku na cały utwór i późniejsze
     * włączenie normalizacji nie zadziałałoby do zmiany utworu. Dlatego jesteśmy zawsze aktywni
     * (o ile format jest obsłużony), a tryb OFF obsługujemy przepisując próbki 1:1 w [queueInput].
     */
    override fun isActive(): Boolean = super.isActive()

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        // Zmiana ustawienia w trakcie odtwarzania: budujemy normalizer od nowa, żeby od razu
        // liczył według nowego celu (bez tego trzeba by restartować odtwarzanie).
        val mode = settingsStore.settings.value.loudnessNormalization
        if (mode != activeMode) rebuildNormalizer(inputAudioFormat)
        if (settingsStore.settings.value.equalizer != activePreset) rebuildEqualizer(inputAudioFormat)
        consumeNewTrack()
        consumeScan()
        val current = normalizer
        val eq = equalizer

        // Liczymy w pełnych próbkach 16-bit, nie w bajtach: gdyby bufor miał nieparzystą liczbę
        // bajtów, asShortBuffer() zobaczyłby o jedną próbkę mniej, a konsumpcja całego `remaining`
        // zgubiłaby ostatni bajt — przy stereo trwale zamieniłoby to kanały L/R w reszcie strumienia.
        val size = inputBuffer.remaining() / BytesPerSample * BytesPerSample
        val output = replaceOutputBuffer(size)
        if ((current == null || !current.active) && (eq == null || !eq.active)) {
            // Tryb OFF: przepisujemy bajty bez zmian (procesor zostaje w potoku — patrz isActive).
            val limit = inputBuffer.limit()
            inputBuffer.limit(inputBuffer.position() + size)
            output.put(inputBuffer)
            inputBuffer.limit(limit)
            output.flip()
            return
        }
        // Kolejności bajtów NIE ustawiamy jawnie na żadnym z buforów: replaceOutputBuffer daje
        // bufor w nativeOrder(), a wejściowy przychodzi w tej samej kolejności — dokładnie tak
        // samo robi wbudowany SonicAudioProcessor (asShortBuffer bez własnego order()).
        val input = inputBuffer.asShortBuffer()
        val out = output.asShortBuffer()
        val samples = size / BytesPerSample
        val channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        repeat(samples) { index ->
            val sample = input.get().toFloat() / Short.MAX_VALUE
            // Bufor zaczyna się zawsze od pełnej ramki, więc kanał to indeks modulo liczba kanałów.
            val equalized = eq?.processSample(sample, index % channels) ?: sample
            val processed = current?.processSample(equalized) ?: equalized
            out.put((processed * Short.MAX_VALUE).toInt().coerceIn(MinPcm, MaxPcm).toShort())
        }
        // Przesuwamy pozycje: widoki ShortBuffer nie ruszają pozycji buforów bazowych.
        inputBuffer.position(inputBuffer.position() + size)
        output.position(out.position() * BytesPerSample)
        output.flip()
    }

    /** Ustawiane z wątku aplikacji ([markNewTrack]), konsumowane na wątku audio w [onFlush]/[queueInput]. */
    @Volatile
    private var newTrackPending = false

    /** Rośnie przy każdym nowym utworze. Spóźniony skan poprzedniego utworu jest ignorowany. */
    @Volatile
    private var scanGeneration = 0

    @Volatile
    private var pendingScanRms = Double.NaN

    /** Ostatni udany skan bieżącego utworu — odtwarzany po przebudowie normalizera (zmiana trybu). */
    private var lastScanRms = Double.NaN

    /**
     * Sygnał "zaczął się nowy utwór" — wołany z `onMediaItemTransition`. Tylko wtedy zerujemy
     * tłumienie: normalizer w obrębie utworu wyłącznie ścisza (zapadka), więc reset przy seeku
     * dawałby skok głośności w górę w środku utworu.
     */
    fun markNewTrack() {
        newTrackPending = true
        scanGeneration++
        pendingScanRms = Double.NaN
        lastScanRms = Double.NaN
    }

    /** Numer bieżącego utworu — skan startuje z tym biletem i oddaje wynik tylko wtedy, gdy utwór się nie zmienił. */
    fun scanTicket(): Int = scanGeneration

    /**
     * Wynik skanu 9 fragmentów. Wołane z wątku IO; zastosowanie dzieje się na wątku audio
     * w [queueInput], żeby nie ruszać stanu DSP równolegle z [processSample].
     */
    fun applyScan(ticket: Int, loudestRms: Double) {
        if (ticket != scanGeneration) return
        if (settingsStore.settings.value.loudnessNormalization == LoudnessNormalization.OFF) return
        pendingScanRms = loudestRms
    }

    /**
     * Media3 woła `flush()` zarówno przy seeku, jak i przy zmianie utworu — sam flush nie
     * resetuje więc stanu, robi to dopiero oczekujący [markNewTrack].
     */
    override fun onFlush() {
        if (newTrackPending) {
            newTrackPending = false
            normalizer?.reset()
        } else {
            // Seek: pomiar od nowa, ściszenie zostaje.
            normalizer?.clearDelay()
        }
        consumeScan()
        equalizer?.reset()
    }

    /** Przejście bez flush() (gapless): reset ściszenia przy pierwszym buforze nowego utworu. */
    private fun consumeNewTrack() {
        if (!newTrackPending) return
        newTrackPending = false
        normalizer?.reset()
    }

    private fun consumeScan() {
        val rms = pendingScanRms
        if (rms.isNaN()) return
        pendingScanRms = Double.NaN
        if (settingsStore.settings.value.loudnessNormalization == LoudnessNormalization.OFF) return
        lastScanRms = rms
        normalizer?.applyTrackScan(rms)
    }

    override fun onReset() {
        normalizer = null
        activeMode = null
        equalizer = null
        activePreset = null
        newTrackPending = false
        pendingScanRms = Double.NaN
        lastScanRms = Double.NaN
    }

    private companion object {
        const val MinPcm = -32768
        const val MaxPcm = 32767
        /** PCM 16-bit — jedyny format, który przepuszcza onConfigure. */
        const val BytesPerSample = 2
    }
}
