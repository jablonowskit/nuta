package app.nuta.android

import android.media.MediaDataSource
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Losowy odczyt strumienia dla [android.media.MediaExtractor] przy skanie głośności.
 *
 * YouTube: ten sam User-Agent co player. Pierwsze żądanie od bajtu 0 idzie bez `Range`
 * (Range od zera dawał 403). Odczyt od pozycji > 0 dostaje ograniczony zakres do `clen`.
 * Sprawdzone curlem 2026-12-19: Range na 10/50/90% oraz drugie połączenie równolegle
 * z pobieraniem początku zwracają HTTP 206 dla itag 140 (AAC/mp4) i 251 (Opus/webm).
 */
internal class HttpMediaDataSource(
    private val url: String,
    private val userAgent: String?,
    contentLength: Long,
) : MediaDataSource() {
    private val length: Long = contentLength.takeIf { it > 0L }
        ?: Regex("[?&]clen=(\\d+)").find(url)?.groupValues?.get(1)?.toLongOrNull()
        ?: -1L

    private var connection: HttpURLConnection? = null
    private var input: InputStream? = null
    private var nextPosition = -1L

    override fun getSize(): Long = length

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (position < 0L) return -1
        if (length > 0L && position >= length) return -1
        if (input == null || position != nextPosition) openAt(position)
        val stream = input ?: return -1
        val limit = if (length > 0L) minOf(size.toLong(), length - position).toInt() else size
        var total = 0
        while (total < limit) {
            val read = stream.read(buffer, offset + total, limit - total)
            if (read < 0) break
            total += read
        }
        nextPosition = position + total
        return if (total == 0) -1 else total
    }

    @Synchronized
    override fun close() {
        closeConnection()
    }

    private fun openAt(position: Long) {
        closeConnection()
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            userAgent?.let { setRequestProperty("User-Agent", it) }
            // Pozycja 0 bez Range — tak samo jak pierwsze żądanie playera.
            // Dalej zawsze z górną granicą: otwarty `bytes=X-` bywał odrzucany przez CDN.
            if (position > 0L) {
                val end = if (length > 0L) length - 1 else position + 256 * 1024 - 1
                setRequestProperty("Range", "bytes=$position-$end")
            }
        }
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            error("HTTP $code przy odczycie fragmentu strumienia")
        }
        val stream = conn.inputStream
        // Serwer zignorował Range i przysłał cały plik od zera — doskocz do żądanej pozycji.
        if (position > 0L && code == HttpURLConnection.HTTP_OK) {
            var skipped = 0L
            while (skipped < position) {
                val n = stream.skip(position - skipped)
                if (n <= 0L) break
                skipped += n
            }
            if (skipped < position) {
                stream.close()
                conn.disconnect()
                error("Nie udało się przeskoczyć do pozycji $position")
            }
        }
        connection = conn
        input = stream
        nextPosition = position
    }

    private fun closeConnection() {
        runCatching { input?.close() }
        input = null
        runCatching { connection?.disconnect() }
        connection = null
        nextPosition = -1L
    }
}
