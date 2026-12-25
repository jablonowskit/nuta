package app.nuta.player

import app.nuta.core.models.Track
import app.nuta.listenbrainz.ListenBrainzRepository
import app.nuta.net.httpGet
import app.nuta.net.httpPost
import app.nuta.youtube.normalizeForRanking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Szuka utworów podobnych do kilku naraz. */
fun interface SimilarFinder {
    /** [exclude] = kolejka; [spotifyIds] = wynik ma mieć identyfikatory Spotify zamiast MBID. */
    suspend fun find(seeds: List<Track>, exclude: List<Track>, spotifyIds: Boolean): List<Track>
}

/**
 * Podobieństwo utworów z ListenBrainz: co ludzie słuchają w tych samych sesjach. Publiczne
 * zapytania zbiorcze bez tokenu; wysyłany jest tylko tytuł, wykonawca i album. Sprawdzone
 * 25.12.2026: całość trwa 1–2 s, ale przy obciążeniu serwera nawet 20 s, a mało znane utwory
 * nie mają wyników — dlatego [QueueContinuation] ma jeszcze radio repozytorium.
 */
class LabsSimilarFinder(
    private val get: suspend (url: String) -> String = { httpGet(it, timeoutMs = TimeoutMs) },
    private val post: suspend (url: String, body: String) -> String = { url, body ->
        httpPost(url, body = body, timeoutMs = TimeoutMs)
    },
) : SimilarFinder {
    override suspend fun find(seeds: List<Track>, exclude: List<Track>, spotifyIds: Boolean): List<Track> {
        val mbids = resolve(seeds).ifEmpty { return emptyList() }
        val body = JsonArray(listOf(JsonObject(mapOf(
            "recording_mbids" to JsonArray(mbids.map(::JsonPrimitive)),
            "algorithm" to JsonPrimitive(Algorithm),
        ))))
        val found = rows(post("$Labs/similar-recordings/json", body.toString()))
        val picked = rank(found, exclude + seeds).ifEmpty { return emptyList() }
        // Długość i okładka; długość pomaga trafić we właściwy film na YouTube.
        val ids = picked.map { it.mbid }
        val tracks = ListenBrainzRepository.parseMetadataLookup(
            get("https://api.listenbrainz.org/1/metadata/recording/?recording_mbids=${ids.joinToString(",")}&inc=artist+release"), ids,
        )
        val result = if (spotifyIds) withSpotifyIds(tracks) else tracks
        val known = exclude.mapTo(mutableSetOf()) { it.id }
        return result.filter { known.add(it.id) }
    }

    /** MBID, pod którym ListenBrainz zlicza odsłuchania — inne nagranie tego samego utworu zwykle nie ma danych. */
    private suspend fun resolve(seeds: List<Track>): List<String> {
        val body = JsonArray(seeds.filter { it.artists.isNotEmpty() }.map {
            JsonObject(mapOf(
                "artist_credit_name" to JsonPrimitive(it.artists.first()),
                "recording_name" to JsonPrimitive(withoutEdition(it.title)),
            ))
        })
        if (body.isEmpty()) return emptyList()
        return rows(post("$Labs/acr-lookup/json", body.toString())).mapNotNull { it.text("recording_mbid") }.distinct()
    }

    private suspend fun withSpotifyIds(tracks: List<Track>): List<Track> {
        if (tracks.isEmpty()) return emptyList()
        val body = JsonArray(tracks.map {
            JsonObject(mapOf(
                "artist_name" to JsonPrimitive(it.artists.firstOrNull().orEmpty()),
                "release_name" to JsonPrimitive(it.album),
                "track_name" to JsonPrimitive(it.title),
            ))
        })
        val ids = rows(post("$Labs/spotify-id-from-metadata/json", body.toString())).associate { row ->
            (row.text("artist_name") to row.text("track_name")) to
                ((row["spotify_track_ids"] as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull
        }
        return tracks.mapNotNull { track ->
            ids[track.artists.firstOrNull().orEmpty() to track.title]?.let { track.copy(id = it) }
        }
    }

    internal class Similar(val mbid: String, val title: String, val artist: String, val seed: String)

    private fun rows(body: String): List<JsonObject> =
        (Json.parseToJsonElement(body) as? JsonArray ?: error("ListenBrainz zwrócił nieoczekiwaną odpowiedź")).filterIsInstance<JsonObject>()

    /**
     * Sumuje miejsca z list poszczególnych utworów: wygrywa to, co pasuje do kilku naraz,
     * a dalej listy się przeplatają. Najwyżej [PerArtist] utwory jednego wykonawcy.
     */
    private fun rank(rows: List<JsonObject>, exclude: List<Track>): List<Similar> {
        val similar = rows.mapNotNull { row ->
            Similar(
                mbid = row.text("recording_mbid") ?: return@mapNotNull null,
                title = row.text("recording_name") ?: return@mapNotNull null,
                artist = row.text("artist_credit_name") ?: return@mapNotNull null,
                seed = row.text("reference_mbid").orEmpty(),
            )
        }
        val scores = mutableMapOf<String, Double>()
        similar.groupBy { it.seed }.values.forEach { list ->
            list.forEachIndexed { place, item -> scores.merge(item.mbid, 1.0 / (place + RankOffset), Double::plus) }
        }
        val seen = exclude.mapTo(mutableSetOf()) { songKey(it.title, it.artists.firstOrNull().orEmpty()) }
        val perArtist = mutableMapOf<String, Int>()
        return similar.distinctBy { it.mbid }.sortedByDescending { scores.getValue(it.mbid) }
            .filter { seen.add(songKey(it.title, it.artist)) }
            .filter { perArtist.merge(normalizeForRanking(it.artist), 1, Int::plus)!! <= PerArtist }
            .take(BatchSize)
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.takeIf(String::isNotBlank)

    internal companion object {
        const val Labs = "https://labs.api.listenbrainz.org"
        const val Algorithm = "session_based_days_9000_session_300_contribution_5_threshold_15_limit_50_skip_30"
        const val TimeoutMs = 30_000
        const val BatchSize = 20
        const val PerArtist = 2
        const val RankOffset = 10

        private val Edition = Regex("\\s+-\\s+.*\\b(remaster(ed)?|version|edit|mono|stereo|mix)\\b.*$", RegexOption.IGNORE_CASE)
        private val Brackets = Regex("[(\\[].*?[)\\]]")

        /** „True Faith - 2011 Remaster” → „True Faith”: z dopiskiem wyszukiwarka nic nie znajduje. */
        fun withoutEdition(title: String): String = title.replace(Edition, "").trim().ifBlank { title }

        /** Ten sam utwór mimo innego wydania. */
        fun songKey(title: String, artist: String): String {
            val plain = withoutEdition(title).replace(Brackets, " ").ifBlank { title }
            return normalizeForRanking(plain) + "|" + normalizeForRanking(artist)
        }
    }
}
