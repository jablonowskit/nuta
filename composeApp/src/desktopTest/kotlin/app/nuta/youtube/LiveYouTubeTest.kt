package app.nuta.youtube

import app.nuta.core.logging.MemoryLogger
import app.nuta.core.models.Track
import app.nuta.net.httpGet
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.fail

/**
 * Prawdziwy YouTube — tylko z `NUTA_LIVE_YOUTUBE=1` (codzienny workflow `youtube-canary`), zwykłe
 * testy nie mogą zależeć od sieci. Pada dopiero, gdy nie zadziała żaden utwór.
 */
class LiveYouTubeTest {
    private val tracks = listOf(
        Track("1", "Africa", listOf("Toto"), "", 272_000),
        Track("2", "Despacito", listOf("Luis Fonsi"), "", 229_000),
        Track("3", "Billie Jean", listOf("Michael Jackson"), "", 294_000),
    )

    @Test
    fun resolvesAndReadsAudio() = runBlocking {
        if (System.getenv("NUTA_LIVE_YOUTUBE") != "1") return@runBlocking
        val logger = MemoryLogger(now = { "" })
        val resolver = InnerTubeResolver(logger, VideoMatchCache()) { formats -> formats.maxByOrNull { it.bitrate } }
        // drugi przebieg idzie z zapamiętanych dopasowań
        val results = (tracks + tracks).map { track ->
            val startedAtMs = System.currentTimeMillis()
            val result = runCatching {
                val stream = resolver.resolve(track)
                val middle = stream.stream.contentLength!! / 2
                // tak przedstawia się mpv; zakres od środka = przewijanie
                httpGet(stream.stream.url.use { it }, mapOf("User-Agent" to "libmpv", "Range" to "bytes=$middle-${middle + 1_000}"))
                stream.match.candidate.title
            }
            println("${track.title}: ${result.getOrElse { "BŁĄD ${it.message?.take(200)}" }} (${System.currentTimeMillis() - startedAtMs} ms)")
            result
        }
        logger.events.value.forEach { event -> println("${event.event} ${event.fields}") }
        if (results.none { it.isSuccess }) {
            val reasons = results.map { it.exceptionOrNull()?.message.orEmpty().take(200) }
            val blocked = reasons.all { "LOGIN_REQUIRED" in it || "429" in it }
            fail((if (blocked) "YouTube blokuje ten adres IP (nie dowodzi awarii aplikacji): " else "YouTube nie działa: ") + reasons)
        }
    }
}
