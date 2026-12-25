package app.nuta.player

import app.nuta.core.models.Track
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Kształty odpowiedzi labs.api.listenbrainz.org i metadata/recording sprawdzone 25.12.2026. */
class LabsSimilarFinderTest {
    private val sent = mutableListOf<Pair<String, String>>()
    private val names = mapOf("m1" to "Lullaby", "m2" to "Lovesong", "m3" to "Close to Me", "m4" to "Disorder", "m5" to "True Faith (7″ version)")
    private val artists = mapOf("m1" to "The Cure", "m2" to "The Cure", "m3" to "The Cure", "m4" to "Joy Division", "m5" to "New Order")

    private fun similar(mbid: String, seed: String) =
        """{"recording_mbid":"$mbid","recording_name":"${names[mbid]}","artist_credit_name":"${artists[mbid]}","release_name":null,"score":9,"reference_mbid":"$seed"}"""

    private val finder = LabsSimilarFinder(
        get = { url ->
            url.substringAfter("recording_mbids=").substringBefore("&").split(",").joinToString(",", "{", "}") {
                """"$it":{"recording":{"name":"${names[it]}","length":200000},"artist":{"artists":[{"name":"${artists[it]}","artist_mbid":"x"}]},"release":{"name":"R"}}"""
            }
        },
        post = { url, body ->
            sent += url to body
            when {
                "acr-lookup" in url -> """[{"recording_mbid":"s1"},{"recording_mbid":"s2"}]"""
                "similar-recordings" in url -> listOf(
                    similar("m4", "s1"), similar("m1", "s1"), similar("m5", "s1"),
                    similar("m2", "s2"), similar("m1", "s2"), similar("m3", "s2"),
                ).joinToString(",", "[", "]")
                else -> """[{"artist_name":"The Cure","track_name":"Lullaby","spotify_track_ids":["sp1","sp9"]},{"artist_name":"Joy Division","track_name":"Disorder","spotify_track_ids":[]}]"""
            }
        },
    )
    private val seeds = listOf(
        Track("a", "True Faith - 2011 Remaster", listOf("New Order"), "", 1),
        Track("b", "Tainted Love", listOf("Soft Cell"), "", 1),
    )

    @Test
    fun trackMatchingSeveralSeedsWinsAndArtistsAreMixed() = runBlocking {
        val found = finder.find(seeds, seeds, spotifyIds = false)
        // m1 pasuje do obu; m3 to trzeci utwór The Cure; m5 to inne wydanie utworu z kolejki
        assertEquals(listOf("m1", "m4", "m2"), found.map { it.id })
        assertEquals(200_000, found.first().durationMs)
        assertTrue("\"True Faith\"" in sent.first().second, sent.first().second)
    }

    @Test
    fun spotifyModeReturnsOnlyTracksKnownToSpotify() = runBlocking {
        assertEquals(listOf("sp1"), finder.find(seeds, seeds, spotifyIds = true).map { it.id })
    }

    @Test
    fun editionSuffixIsRemovedButTitleStays() {
        assertEquals("Heroes", LabsSimilarFinder.withoutEdition("Heroes - 2017 Remaster"))
        assertEquals("Marsz - Marsz", LabsSimilarFinder.withoutEdition("Marsz - Marsz"))
        assertFalse(LabsSimilarFinder.songKey("(I Can't Get No)", "X").startsWith("|"))
    }
}
