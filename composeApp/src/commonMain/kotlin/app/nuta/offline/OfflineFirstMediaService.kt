package app.nuta.offline

import app.nuta.core.models.Track
import app.nuta.core.security.SecretValue
import app.nuta.youtube.AudioStreamSource
import app.nuta.youtube.YouTubeCandidate
import app.nuta.youtube.YouTubeMatch
import app.nuta.youtube.YouTubeMediaService
import app.nuta.youtube.YouTubeResolution

/**
 * Pobrany utwór gra z pliku, reszta z [online]. Player nie rozróżnia tych przypadków poza tym, że
 * adres zaczyna się od [FileUrlPrefix].
 */
class OfflineFirstMediaService(
    private val online: YouTubeMediaService,
    private val library: OfflineLibrary,
) : YouTubeMediaService {
    override suspend fun resolve(track: Track): YouTubeResolution {
        val saved = library.find(track.id) ?: return online.resolve(track)
        return YouTubeResolution(
            match = YouTubeMatch(
                candidate = YouTubeCandidate("offline", track.title, track.artists.joinToString(), saved.stream.durationMs, isOfficial = false),
                score = 0,
                reasons = listOf("offline"),
            ),
            alternatives = emptyList(),
            stream = AudioStreamSource(
                url = SecretValue.of(FileUrlPrefix + saved.file.absolutePath),
                mimeType = saved.stream.mimeType,
                container = saved.stream.mimeType.substringAfter('/').substringBefore(';'),
                codec = saved.stream.codec,
                bitrate = saved.stream.bitrate,
                contentLength = saved.sizeBytes,
                expiresAtMs = null,
            ),
        )
    }

    override suspend fun validate(stream: AudioStreamSource) {
        if (!stream.url.use { it.startsWith(FileUrlPrefix) }) online.validate(stream)
    }

    companion object {
        const val FileUrlPrefix = "file://"
    }
}
