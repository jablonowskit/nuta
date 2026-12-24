package app.nuta.android

import app.nuta.core.models.Track
import app.nuta.offline.DownloadedStream
import app.nuta.offline.StreamDownloader
import app.nuta.youtube.YouTubeMediaService
import app.nuta.youtube.InnerTubeResolver
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Pobiera cały strumień do pliku. Te same reguły co player i [HttpMediaDataSource]: User-Agent
 * profilu, dla którego podpisano adres, pierwsze żądanie bez `Range`, kontynuacja tylko z górną
 * granicą zakresu (inaczej googlevideo odpowiada 403).
 */
internal class AndroidStreamDownloader(private val media: YouTubeMediaService) : StreamDownloader {
    override suspend fun download(track: Track, target: File): DownloadedStream = withContext(Dispatchers.IO) {
        val resolution = media.resolve(track)
        val url = resolution.stream.url.use { it }
        var total = resolution.stream.contentLength?.takeIf { it > 0L }
            ?: Regex("[?&]clen=(\\d+)").find(url)?.groupValues?.get(1)?.toLongOrNull()
        target.delete()
        var withoutProgress = 0
        while (true) {
            ensureActive()
            val before = target.length()
            val reachedEnd = try {
                total = fetch(url, target, total)
                true
            } catch (error: HttpStatusException) {
                throw error
            } catch (error: IOException) {
                // zerwane połączenie: dociągamy resztę od miejsca, w którym stanęło
                if (total == null) throw error
                false
            }
            val length = target.length()
            val expected = total
            if (reachedEnd && expected == null || expected != null && length == expected) break
            if (expected != null && length > expected) error("Pobrano za dużo danych")
            withoutProgress = if (length > before) 0 else withoutProgress + 1
            if (withoutProgress >= MaxAttemptsWithoutProgress) throw IOException("Pobieranie stanęło na $length z $expected bajtów")
        }
        DownloadedStream(
            codec = resolution.stream.codec,
            mimeType = resolution.stream.mimeType,
            bitrate = resolution.stream.bitrate,
            durationMs = resolution.match.candidate.durationMs,
        )
    }

    /** Dopisuje do [target] od jego obecnego końca. Zwraca pełną długość strumienia, jeśli jest znana. */
    private suspend fun fetch(url: String, target: File, knownTotal: Long?): Long? = withContext(Dispatchers.IO) {
        val position = target.length()
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.instanceFollowRedirects = true
            // bez tego Android sam prosi o gzip i nie podaje długości
            connection.setRequestProperty("Accept-Encoding", "identity")
            if ("googlevideo.com" in url) connection.setRequestProperty("User-Agent", InnerTubeResolver.VISIONOS_AGENT)
            if (position > 0L && knownTotal != null) connection.setRequestProperty("Range", "bytes=$position-${knownTotal - 1}")
            val status = connection.responseCode
            val append = position > 0L && status == HttpURLConnection.HTTP_PARTIAL
            if (!append && status != HttpURLConnection.HTTP_OK) throw HttpStatusException(status)
            val total = knownTotal ?: connection.contentLengthLong.takeIf { it > 0L }
            connection.inputStream.use { input ->
                FileOutputStream(target, append).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
            }
            total
        } finally {
            connection.disconnect()
        }
    }

    /** Osobno od [IOException] z sieci: po odmowie serwera trzeba nowego adresu, a nie dociągania. */
    private class HttpStatusException(status: Int) : IOException("HTTP $status")

    private companion object {
        const val MaxAttemptsWithoutProgress = 3
    }
}
