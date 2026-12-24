package app.nuta.youtube

import app.nuta.core.models.Track

/** Ręczny wybór filmu YouTube dla utworu, gdy automatyczne dopasowanie trafiło w złą wersję. */
class TrackVersions(private val resolver: InnerTubeResolver, private val matches: VideoMatchCache) {
    suspend fun candidates(track: Track): List<YouTubeMatch> = resolver.search(track).take(MaxShown)

    fun current(track: Track): VideoMatchCache.Entry? = matches.find(track)

    /** `null` wraca do dopasowania automatycznego. */
    fun choose(track: Track, candidate: YouTubeCandidate?) = matches.pin(track, candidate)

    private companion object {
        const val MaxShown = 15
    }
}
