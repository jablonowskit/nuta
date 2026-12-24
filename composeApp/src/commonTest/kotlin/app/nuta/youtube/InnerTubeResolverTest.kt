package app.nuta.youtube

import app.nuta.core.logging.MemoryLogger
import app.nuta.core.models.Track
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Kształty odpowiedzi: YouTube, curl 2026-12-24, przycięte; adresy i visitorData zmyślone. */
class InnerTubeResolverTest {
    private val track = Track("mbid", "Africa", listOf("Toto"), "Toto IV", 272_000)
    private val searches = mutableListOf<String>()
    private val players = mutableListOf<String>()
    private var visitorsServed = 0
    private val badVisitors = mutableSetOf<String>()
    private var searchFailure: (String) -> String? = { null }
    private var playerResponse: (videoId: String) -> String = { ok(it) }
    private var disk = ""

    private fun video(id: String, title: String, channel: String, length: String? = "4:32") =
        """"videoRenderer":{"videoId":"$id","title":{"runs":[{"text":"$title"}],"accessibility":{"accessibilityData":{"label":"x } \" {"}}},""" +
            (length?.let { """"lengthText":{"accessibility":{"accessibilityData":{"label":"4 minutes"}},"simpleText":"$it"},""" } ?: "") +
            """"ownerText":{"runs":[{"text":"$channel"}]}}"""

    private var results = listOf(
        video("best", "Toto - Africa (Official Audio)", "TOTO"),
        video("second", "Toto - Africa", "TOTO"),
        video("live", "Toto - Africa (stream)", "TOTO", length = null),
        video("other", "Cooking show", "Kitchen", "1:00"),
    )

    private fun ok(id: String, query: String = "") = """{"playabilityStatus":{"status":"OK"},"streamingData":{"adaptiveFormats":[
        {"itag":137,"mimeType":"video/mp4; codecs=\"avc1\"","url":"https://r1.googlevideo.com/videoplayback?v=1"},
        {"itag":251,"mimeType":"audio/webm; codecs=\"opus\"","bitrate":140000,"contentLength":"5000000","url":"https://r1.googlevideo.com/videoplayback?id=$id&expire=1798000000$query"}]}}"""

    private fun status(value: String) = """{"playabilityStatus":{"status":"$value"}}"""

    private fun resolver(solver: ChallengeSolver? = null) = InnerTubeResolver(
        logger = MemoryLogger(now = { "test" }),
        matches = VideoMatchCache({ disk }, { disk = it }),
        solver = solver,
        get = { url, headers ->
            when {
                "/results" in url -> {
                    synchronized(searches) { searches += url }
                    searchFailure(url)?.let { error(it) }
                    """<html>"VISITOR_DATA":"szukaj",${results.joinToString(",")}</html>"""
                }
                "/watch" in url -> """"VISITOR_DATA":"strona${++visitorsServed}","jsUrl":"/s/player/abc/base.js""""
                "base.js" in url -> "js"
                "googlevideo" in url -> {
                    assertEquals("bytes=4999998-4999999", headers["Range"])
                    if (lastVisitor in badVisitors) error("HTTP 403: ") else "xx"
                }
                else -> error("nieznany adres $url")
            }
        },
        post = { url, _, body ->
            lastVisitor = Regex("\"visitorData\":\"([^\"]+)\"").find(body)!!.groupValues[1]
            val id = url.substringAfter("&id=")
            players += id
            playerResponse(id)
        },
        selectFormat = { it.firstOrNull() },
    )
    private var lastVisitor = ""

    @Test
    fun picksBestCandidateAndParsesStream() = runBlocking {
        val result = resolver().resolve(track)
        assertEquals("best", result.match.candidate.videoId)
        assertEquals(272_000, result.match.candidate.durationMs)
        assertEquals(listOf("second", "other"), result.alternatives.map { it.candidate.videoId })
        assertEquals("opus", result.stream.codec)
        assertEquals("webm", result.stream.container)
        assertEquals(5_000_000, result.stream.contentLength)
        assertEquals(1_798_000_000_000, result.stream.expiresAtMs)
        assertEquals(2, searches.size)
    }

    @Test
    fun rejectedVisitorIsReplacedAndGoodOneIsKept() = runBlocking {
        badVisitors += listOf("szukaj", "strona1")
        val resolver = resolver()
        resolver.resolve(track)
        assertEquals("strona2", lastVisitor)
        resolver.resolve(track.copy(id = "inny"))
        assertEquals(2, visitorsServed)
    }

    @Test
    fun givesUpWhenEveryVisitorIsRejected() = runBlocking {
        badVisitors += listOf("szukaj") + (1..20).map { "strona$it" }
        val error = assertFailsWith<IllegalStateException> { resolver().resolve(track) }
        assertTrue("403" in error.message!!)
        assertEquals(5, players.size)
        assertEquals("", disk)
    }

    @Test
    fun unplayableVideoFallsBackToNextCandidate() = runBlocking {
        playerResponse = { if (it == "best") status("UNPLAYABLE") else ok(it) }
        assertEquals("second", resolver().resolve(track).match.candidate.videoId)
        assertTrue("\tsecond\t" in disk)
    }

    @Test
    fun loginRequiredTriesOneNewVisitorThenNextCandidate() = runBlocking {
        playerResponse = { if (it == "best") status("LOGIN_REQUIRED") else ok(it) }
        assertEquals("second", resolver().resolve(track).match.candidate.videoId)
        assertEquals(listOf("best", "best", "second"), players)
    }

    @Test
    fun poorMatchesAreNeverTried() = runBlocking {
        playerResponse = { status("UNPLAYABLE") }
        assertFailsWith<YouTubeUnplayableException> { resolver().resolve(track) }
        assertEquals(listOf("best", "second"), players)
    }

    @Test
    fun rateLimitStopsImmediatelyWithShortMessage() = runBlocking {
        playerResponse = { error("HTTP 429: " + "x".repeat(10_000)) }
        val error = assertFailsWith<IllegalStateException> { resolver().resolve(track) }
        assertEquals("YouTube HTTP 429", error.message)
        assertEquals(1, players.size)
    }

    @Test
    fun oneFailedSearchIsEnough() = runBlocking {
        searchFailure = { if ("lyrics" in it) "timeout" else null }
        assertEquals("best", resolver().resolve(track).match.candidate.videoId)
    }

    @Test
    fun rememberedMatchSkipsSearchAlsoAfterRestart() = runBlocking {
        resolver().resolve(track)
        searches.clear()
        assertEquals("best", resolver().resolve(track).match.candidate.videoId)
        assertTrue(searches.isEmpty())
        assertFalse("googlevideo" in disk)
    }

    @Test
    fun deadRememberedMatchIsReplaced() = runBlocking {
        resolver().resolve(track)
        playerResponse = { if (it == "best") status("ERROR") else ok(it) }
        assertEquals("second", resolver().resolve(track).match.candidate.videoId)
        assertTrue("\tsecond\t" in disk && "\tbest\t" !in disk)
    }

    @Test
    fun pinnedVersionWinsAndSurvivesFailure() = runBlocking {
        VideoMatchCache({ disk }, { disk = it }).pin(track, YouTubeCandidate("reczny", "Coś innego", "Ktoś", 100_000, false))
        assertEquals("reczny", resolver().resolve(track).match.candidate.videoId)
        playerResponse = { if (it == "reczny") status("ERROR") else ok(it) }
        assertEquals("best", resolver().resolve(track).match.candidate.videoId)
        assertTrue("\treczny\t" in disk)
    }

    @Test
    fun throttledFormatNeedsSolver() = runBlocking {
        playerResponse = { ok(it, "&n=zagadka") }
        assertFailsWith<YouTubeUnplayableException> { resolver().resolve(track) }
        val solved = resolver { _, n, _ -> n.associateWith { "wynik" } }.resolve(track)
        assertTrue(solved.stream.url.use { "&n=wynik" in it })
    }
}
