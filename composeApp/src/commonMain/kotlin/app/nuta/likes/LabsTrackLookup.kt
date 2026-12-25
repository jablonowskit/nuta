package app.nuta.likes

import app.nuta.core.models.Track
import app.nuta.net.httpPost
import app.nuta.player.LabsSimilarFinder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Odpowiedniki utworów w drugiej usłudze; klucz wyniku to `Track.id` z wejścia. */
interface TrackLookup {
    suspend fun recordingMbids(tracks: List<Track>): Map<String, String>
    suspend fun spotifyIds(tracks: List<Track>): Map<String, List<String>>
}

/**
 * Zbiorcze mapowanie z labs.api.listenbrainz.org, bez tokenu; wysyła tytuły i wykonawców.
 * Sprawdzone 25.12.2026: 100 utworów trwa poniżej sekundy; `acr-lookup` pomija nieznane,
 * a `spotify-id-from-metadata` zwraca dla nich pustą listę.
 */
class LabsTrackLookup(
    private val post: suspend (url: String, body: String) -> String = { url, body ->
        httpPost(url, body = body, timeoutMs = LabsSimilarFinder.TimeoutMs)
    },
) : TrackLookup {
    override suspend fun recordingMbids(tracks: List<Track>): Map<String, String> = batches(tracks) { batch ->
        val rows = rows("acr-lookup", batch) { artist, title -> mapOf("artist_credit_name" to artist, "recording_name" to title) }
            .associateBy { it.text("artist_credit_arg") to it.text("recording_arg") }
        batch.mapNotNull { track ->
            val row = rows[artist(track) to plainTitle(track.title)] ?: return@mapNotNull null
            val found = Track(row.text("recording_mbid") ?: return@mapNotNull null, row.text("recording_name").orEmpty(), listOf(row.text("artist_credit_name").orEmpty()), "", 0)
            // wyszukiwarka zgaduje; inny utwór jest gorszy niż brak
            if (sameSong(track, found)) track.id to found.id else null
        }
    }

    override suspend fun spotifyIds(tracks: List<Track>): Map<String, List<String>> = batches(tracks) { batch ->
        val rows = rows("spotify-id-from-metadata", batch) { artist, title -> mapOf("artist_name" to artist, "release_name" to "", "track_name" to title) }
            .associateBy { it.text("artist_name") to it.text("track_name") }
        batch.mapNotNull { track ->
            val ids = (rows[artist(track) to plainTitle(track.title)]?.get("spotify_track_ids") as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            if (ids.isEmpty()) null else track.id to ids
        }
    }

    private fun artist(track: Track) = track.artists.first()

    private suspend fun <T> batches(tracks: List<Track>, load: suspend (List<Track>) -> List<Pair<String, T>>): Map<String, T> =
        tracks.filter { it.artists.firstOrNull()?.isNotBlank() == true }.chunked(BatchSize).flatMap { load(it) }.toMap()

    private suspend fun rows(endpoint: String, tracks: List<Track>, row: (String, String) -> Map<String, String>): List<JsonObject> {
        val body = JsonArray(tracks.map { track -> JsonObject(row(artist(track), plainTitle(track.title)).mapValues { JsonPrimitive(it.value) }) })
        val response = Json.parseToJsonElement(post("${LabsSimilarFinder.Labs}/$endpoint/json", body.toString()))
        return (response as? JsonArray ?: error("ListenBrainz zwrócił nieoczekiwaną odpowiedź")).filterIsInstance<JsonObject>()
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private companion object { const val BatchSize = 100 }
}
