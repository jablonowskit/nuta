package app.nuta.android

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import app.nuta.audio.Equalizer
import app.nuta.audio.TrackLoudnessScan
import app.nuta.offline.OfflineFirstMediaService
import app.nuta.settings.EqualizerPreset
import app.nuta.youtube.InnerTubeResolver
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Cichy odczyt 9 fragmentów utworu (10%…90%) poza ExoPlayerem. Nie przewija słuchanego
 * strumienia: osobny [MediaExtractor] skacze po tych samych bajtach Range.
 *
 * Zwraca najgłośniejsze RMS albo null, gdy skan się nie udał — wtedy zostaje korekta na żywo.
 */
internal object TrackLoudnessScanner {
    suspend fun scanLoudestRms(
        url: String,
        durationHintMs: Long,
        contentLength: Long,
        equalizerPreset: EqualizerPreset,
    ): Double? = withContext(Dispatchers.IO) {
        val userAgent = InnerTubeResolver.VISIONOS_AGENT.takeIf { "googlevideo.com" in url }
        val savedPath = url.takeIf { it.startsWith(OfflineFirstMediaService.FileUrlPrefix) }?.removePrefix(OfflineFirstMediaService.FileUrlPrefix)
        val source = if (savedPath == null) HttpMediaDataSource(url, userAgent, contentLength) else null
        val extractor = MediaExtractor()
        try {
            if (savedPath != null) extractor.setDataSource(savedPath) else extractor.setDataSource(checkNotNull(source))
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return@withContext null
            extractor.selectTrack(trackIndex)
            val format = extractor.getTrackFormat(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return@withContext null
            val durationUs = when {
                format.containsKey(MediaFormat.KEY_DURATION) -> format.getLong(MediaFormat.KEY_DURATION)
                durationHintMs > 0L -> durationHintMs * 1_000L
                else -> return@withContext null
            }
            if (durationUs <= 0L) return@withContext null
            val positionsUs = TrackLoudnessScan.positionsMs(durationUs / 1_000L).map { it * 1_000L }
            if (positionsUs.isEmpty()) return@withContext null

            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                val measured = ArrayList<Double>(positionsUs.size)
                for (positionUs in positionsUs) {
                    coroutineContext.ensureActive()
                    fragmentRms(extractor, codec, positionUs, equalizerPreset)?.let(measured::add)
                }
                TrackLoudnessScan.loudestRms(measured)
            } finally {
                runCatching { codec.stop() }
                codec.release()
            }
        } finally {
            extractor.release()
            source?.close()
        }
    }

    private suspend fun fragmentRms(
        extractor: MediaExtractor,
        codec: MediaCodec,
        targetUs: Long,
        equalizerPreset: EqualizerPreset,
    ): Double? {
        extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        codec.flush()
        var sampleRate = 48_000
        var channelCount = 2
        var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
        var equalizer = Equalizer(sampleRate, channelCount, equalizerPreset)
        var need = windowSamples(sampleRate, channelCount)
        var collected = 0
        var sumSquares = 0.0
        var inputDone = false
        val info = MediaCodec.BufferInfo()
        val deadlineNs = System.nanoTime() + FragmentTimeoutNs

        while (collected < need && System.nanoTime() < deadlineNs) {
            coroutineContext.ensureActive()
            if (!inputDone) {
                val inIndex = codec.dequeueInputBuffer(TimeoutUs)
                if (inIndex >= 0) {
                    val input = codec.getInputBuffer(inIndex)
                    val size = if (input == null) -1 else extractor.readSampleData(input, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            when (val outIndex = codec.dequeueOutputBuffer(info, TimeoutUs)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val output = codec.outputFormat
                    sampleRate = output.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channelCount = output.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                    pcmEncoding = if (output.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        output.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    } else {
                        AudioFormat.ENCODING_PCM_16BIT
                    }
                    if (pcmEncoding != AudioFormat.ENCODING_PCM_16BIT && pcmEncoding != AudioFormat.ENCODING_PCM_FLOAT) return null
                    equalizer = Equalizer(sampleRate, channelCount, equalizerPreset)
                    need = windowSamples(sampleRate, channelCount)
                    collected = 0
                    sumSquares = 0.0
                }
                MediaCodec.INFO_TRY_AGAIN_LATER, MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                else -> if (outIndex >= 0) {
                    val include = info.size > 0 && info.presentationTimeUs + SyncSlackUs >= targetUs
                    if (include) {
                        val output = codec.getOutputBuffer(outIndex)
                        if (output != null) {
                            output.position(info.offset)
                            output.limit(info.offset + info.size)
                            output.order(ByteOrder.nativeOrder())
                            if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                val floats = output.asFloatBuffer()
                                while (floats.hasRemaining() && collected < need) {
                                    collected = accumulate(floats.get(), collected, channelCount, equalizer) { sumSquares += it }
                                }
                            } else if (pcmEncoding == AudioFormat.ENCODING_PCM_16BIT) {
                                val shorts = output.asShortBuffer()
                                while (shorts.hasRemaining() && collected < need) {
                                    val raw = shorts.get().toFloat() / Short.MAX_VALUE
                                    collected = accumulate(raw, collected, channelCount, equalizer) { sumSquares += it }
                                }
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        }
        if (collected <= 0) return null
        return kotlin.math.sqrt(sumSquares / collected)
    }

    private inline fun accumulate(
        raw: Float,
        collected: Int,
        channelCount: Int,
        equalizer: Equalizer,
        addSquare: (Double) -> Unit,
    ): Int {
        val sample = equalizer.processSample(raw, collected % channelCount)
        addSquare(sample.toDouble() * sample.toDouble())
        return collected + 1
    }

    private fun windowSamples(sampleRate: Int, channelCount: Int): Int =
        (sampleRate * TrackLoudnessScan.WindowMs / 1_000).coerceAtLeast(1) * channelCount

    private const val TimeoutUs = 10_000L
    private const val FragmentTimeoutNs = 4_000_000_000L
    /** Seek idzie do najbliższej klatki kluczowej, która może wypaść trochę przed celem. */
    private const val SyncSlackUs = 40_000L
}
