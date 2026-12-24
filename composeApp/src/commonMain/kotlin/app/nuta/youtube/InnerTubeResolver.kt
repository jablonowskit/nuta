package app.nuta.youtube

import app.nuta.core.logging.NutaLogger
import app.nuta.core.models.Track
import app.nuta.core.security.SecretValue
import app.nuta.net.httpGet
import app.nuta.net.httpPost
import app.nuta.net.httpStatus
import java.net.URLDecoder
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Rozwiązuje wyzwania „n” i „sig” z base.js. Wynik: wyzwanie → rozwiązanie. */
fun interface ChallengeSolver {
    suspend fun solve(playerJs: String, nChallenges: List<String>, sigChallenges: List<String>): Map<String, String>
}

/** Ten jeden film się nie nadaje — warto spróbować innego kandydata. Inne błędy dotyczą całego serwisu. */
class YouTubeUnplayableException(message: String) : Exception(message)

/**
 * Wyszukiwanie i strumienie YouTube wspólne dla Androida i desktopu.
 *
 * Jedyny działający profil to VISIONOS (curl 2026-12-24: WEB → UNPLAYABLE, WEB_EMBEDDED_PLAYER → ERROR).
 *
 * **`visitorData` decyduje o dostępie do bajtów.** Sprawdzone 2026-12-24 na kilkudziesięciu
 * identyfikatorach: część z nich dostaje normalną odpowiedź `/player`, ale CDN oddaje tylko
 * początek pliku, a resztę odrzuca z HTTP 403. Wynik jest stały dla identyfikatora — nowy adres,
 * czekanie, User-Agent ani sposób podania zakresu go nie zmieniają; pomaga tylko inny identyfikator.
 * Dlatego trzymamy działający, a każdy adres sprawdzamy dwoma ostatnimi bajtami pliku (ten test
 * zgodził się z pełnym pobraniem w 32 na 32 przypadkach).
 */
class InnerTubeResolver(
    private val logger: NutaLogger,
    private val matches: VideoMatchCache,
    private val solver: ChallengeSolver? = null,
    private val get: suspend (String, Map<String, String>) -> String = { url, headers -> httpGet(url, headers) },
    private val post: suspend (String, Map<String, String>, String) -> String = { url, headers, body -> httpPost(url, headers, body) },
    private val selectFormat: (List<AudioStreamSource>) -> AudioStreamSource?,
) : YouTubeMediaService {
    private val json = Json { ignoreUnknownKeys = true }
    private val visitorMutex = Mutex()
    @Volatile private var visitor: String? = null
    /** base.js zmienia się tylko z wersją odtwarzacza YouTube, a waży kilkaset KB. */
    @Volatile private var cachedPlayerJs: Pair<String, String>? = null

    override suspend fun resolve(track: Track): YouTubeResolution {
        matches.find(track)?.let { entry ->
            val match = rank(track, entry.candidate)
            // ocena mogła się zmienić z wersją aplikacji; ręcznego wyboru nie oceniamy
            if (entry.pinned || match.score >= MinAcceptableMatchScore) try {
                return resolved(track, match, emptyList(), if (entry.pinned) "pinned" else "cache")
            } catch (error: YouTubeUnplayableException) {
                logger.warn(Module, "cached_match_failed", "Zapamiętany film nie działa — szukam od nowa", fields = mapOf(
                    "track" to track.title, "reason" to error.message.orEmpty(),
                ))
            }
            matches.forget(track)
        }
        val found = search(track)
        selectBestMatch(found, "YouTube")
        var failure: YouTubeUnplayableException? = null
        for (match in found.filter { it.score >= MinAcceptableMatchScore }.take(MaxCandidates)) {
            try {
                return resolved(track, match, found - match, "search").also { matches.remember(track, match.candidate) }
            } catch (error: YouTubeUnplayableException) {
                failure = error
                logger.warn(Module, "candidate_failed", "Kandydat nie nadaje się do odtworzenia — próbuję następnego", fields = mapOf(
                    "track" to track.title, "matchedTitle" to match.candidate.title, "reason" to error.message.orEmpty(),
                ))
            }
        }
        throw failure ?: YouTubeUnplayableException("YouTube: brak kandydatów")
    }

    private suspend fun resolved(track: Track, match: YouTubeMatch, alternatives: List<YouTubeMatch>, source: String): YouTubeResolution {
        val startedAtMs = System.currentTimeMillis()
        val stream = resolveStream(match.candidate.videoId)
        logger.info(Module, "stream_resolved", "Wybrano strumień audio YouTube", fields = mapOf(
            "codec" to stream.codec,
            "mimeType" to stream.mimeType,
            "bitrate" to stream.bitrate.toString(),
            "score" to match.score.toString(),
            // Bez tytułu i kanału nie dało się sprawdzić, CO faktycznie gra — zły dopasowany
            // utwór był wykrywalny tylko uchem.
            "track" to track.title,
            "matchedTitle" to match.candidate.title,
            "matchedChannel" to match.candidate.channel,
            "reasons" to match.reasons.joinToString(","),
            "source" to source,
            "ms" to (System.currentTimeMillis() - startedAtMs).toString(),
        ))
        return YouTubeResolution(match, alternatives, stream)
    }

    override suspend fun validate(stream: AudioStreamSource) {
        stream.url.use { it }.let { request { get(it, mapOf("User-Agent" to VISIONOS_AGENT, "Range" to "bytes=0-4095")) } }
    }

    /** Kandydaci od najlepszego. Dwa zapytania naraz; wystarczy, że uda się jedno. */
    suspend fun search(track: Track): List<YouTubeMatch> {
        val startedAtMs = System.currentTimeMillis()
        val base = listOf(track.artists.firstOrNull().orEmpty(), track.title).filter(String::isNotBlank).joinToString(" ")
        val pages = coroutineScope {
            listOf("$base official audio", "$base lyrics").map { query ->
                async {
                    try {
                        Result.success(page("https://www.youtube.com/results?search_query=${URLEncoder.encode(query, "UTF-8")}&hl=en&gl=US"))
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Throwable) {
                        Result.failure(error)
                    }
                }
            }.awaitAll()
        }
        val html = pages.mapNotNull { it.getOrNull() }
        if (html.isEmpty()) throw pages.first().exceptionOrNull()!!
        if (visitor == null) html.firstNotNullOfOrNull(::visitorData)?.let { visitor = it }
        val found = html.flatMap { extractObjects(it, "\"videoRenderer\":").mapNotNull(::parseCandidate) }
            .distinctBy(YouTubeCandidate::videoId)
            .take(30)
            .map { rank(track, it) }
            .sortedByDescending(YouTubeMatch::score)
        logger.info(Module, "search_completed", "Zakończono wyszukiwanie kandydatów", fields = mapOf(
            "candidates" to found.size.toString(), "ms" to (System.currentTimeMillis() - startedAtMs).toString(),
        ))
        return found
    }

    private fun rank(track: Track, candidate: YouTubeCandidate): YouTubeMatch {
        val (score, reasons) = rankCandidate(track, candidate.title, candidate.channel, candidate.durationMs, candidate.isOfficial)
        return YouTubeMatch(candidate, score, reasons)
    }

    internal suspend fun resolveStream(videoId: String): AudioStreamSource {
        var loginRequired = 0
        repeat(MaxVisitors) {
            val current = currentVisitor()
            val player = requestPlayer(videoId, current)
            val status = player["playabilityStatus"]?.jsonObject?.get("status")?.jsonPrimitive?.contentOrNull ?: "UNKNOWN"
            if (status == "LOGIN_REQUIRED") {
                // „Potwierdź, że nie jesteś botem” (zły visitorData) albo ograniczenie wiekowe — rozróżni druga próba
                if (++loginRequired >= 2) throw YouTubeUnplayableException("YouTube playability: $status")
                dropVisitor(current, status)
                return@repeat
            }
            if (status != "OK") throw YouTubeUnplayableException("YouTube playability: $status")
            val items = (player["streamingData"]?.jsonObject?.get("adaptiveFormats") as? JsonArray).orEmpty()
                .map(JsonElement::jsonObject)
                .filter { it["mimeType"]?.jsonPrimitive?.contentOrNull?.startsWith("audio/") == true }
            val stream = selectFormat(resolveFormats(items, videoId)) ?: throw YouTubeUnplayableException("YouTube: brak formatu audio")
            if (isAccessible(stream)) return stream
            dropVisitor(current, "HTTP 403")
        }
        error("YouTube odrzuca pobieranie dźwięku (HTTP 403)")
    }

    private suspend fun currentVisitor(): String = visitor ?: visitorMutex.withLock {
        visitor ?: run {
            val html = page("https://www.youtube.com/watch?v=$VisitorPageVideoId&hl=en&gl=US")
            checkNotNull(visitorData(html)) { "YouTube: strona bez visitorData" }.also { visitor = it }
        }
    }

    /** Równoległy prefetch mógł już wymienić identyfikator — wtedy nowego nie ruszamy. */
    private suspend fun dropVisitor(rejected: String, reason: String) = visitorMutex.withLock {
        if (visitor == rejected) visitor = null
        logger.warn(Module, "visitor_rejected", "YouTube odrzucił visitorData — biorę nowy", fields = mapOf("reason" to reason))
    }

    private suspend fun isAccessible(stream: AudioStreamSource): Boolean {
        val length = stream.contentLength?.takeIf { it > 1 } ?: return true
        return try {
            get(stream.url.use { it }, mapOf("User-Agent" to VISIONOS_AGENT, "Range" to "bytes=${length - 2}-${length - 1}"))
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            // inna awaria niczego nie dowodzi — niech rozstrzygnie player
            httpStatus(error) != 403
        }
    }

    /** Kształt żądania sprawdzony w źródłach NewPipeExtractor: bez klucza API, losowy „t”, minimum nagłówków. */
    private suspend fun requestPlayer(videoId: String, visitor: String): JsonObject {
        val client = mapOf(
            "clientName" to "VISIONOS",
            "clientVersion" to "1.04",
            "platform" to "MOBILE",
            "deviceMake" to "Apple",
            "deviceModel" to "RealityDevice17,1",
            "osName" to "visionOS",
            "osVersion" to "26.6.0.23O770",
            "clientScreen" to "WATCH",
            "hl" to "en",
            "gl" to "US",
            "visitorData" to visitor,
        ).mapValues { JsonPrimitive(it.value) }
        val body = JsonObject(mapOf(
            "videoId" to JsonPrimitive(videoId),
            "contentCheckOk" to JsonPrimitive(true),
            "racyCheckOk" to JsonPrimitive(true),
            "context" to JsonObject(mapOf("client" to JsonObject(client))),
        )).toString()
        val token = (1..12).map { TokenChars.random() }.joinToString("")
        val response = request {
            post(
                "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false&t=$token&id=$videoId",
                mapOf(
                    "User-Agent" to VISIONOS_AGENT,
                    "Content-Type" to "application/json",
                    "Origin" to "https://www.youtube.com",
                    "X-Goog-Api-Format-Version" to "2",
                ),
                body,
            )
        }
        return json.parseToJsonElement(response).jsonObject
    }

    /**
     * Gotowy `url` wymaga najwyżej odblokowania throttlingu „n”, `signatureCipher` także podpisu „s”.
     * VISIONOS dziś nie zwraca ani jednego, ani drugiego (2026-12-24), ale YouTube zmienia to bez
     * zapowiedzi. Wszystkie wyzwania idą w jednym wywołaniu solvera; bez niego takie formaty odpadają.
     */
    private suspend fun resolveFormats(items: List<JsonObject>, videoId: String): List<AudioStreamSource> {
        class Pending(val item: JsonObject, val url: String, val n: String?, val sig: String?, val sigParam: String)
        val pending = items.mapNotNull { item ->
            val direct = item["url"]?.jsonPrimitive?.contentOrNull
            if (direct != null) return@mapNotNull Pending(item, direct, queryParam(direct, "n"), null, "")
            val fields = parseQuery(item["signatureCipher"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null)
            val url = fields["url"] ?: return@mapNotNull null
            Pending(item, url, queryParam(url, "n"), fields["s"] ?: return@mapNotNull null, fields["sp"] ?: "signature")
        }
        if (pending.isEmpty() && items.isNotEmpty()) {
            logger.warn(Module, "no_direct_formats", "Żaden format audio nie ma adresu (SABR?)", fields = mapOf(
                "items" to items.size.toString(), "keys" to items.first().keys.joinToString(","),
            ))
        }
        val n = pending.mapNotNull { it.n }.distinct()
        val sig = pending.mapNotNull { it.sig }.distinct()
        val solutions = if (n.isEmpty() && sig.isEmpty()) emptyMap() else {
            val playerJs = if (solver == null) null else playerJs(videoId)
            (if (solver == null || playerJs == null) emptyMap() else solver.solve(playerJs, n, sig)).also {
                logger.info(Module, "challenges_solved", "Wyzwania YouTube", fields = mapOf(
                    "n" to n.size.toString(), "sig" to sig.size.toString(), "solutions" to it.size.toString(),
                ))
            }
        }
        return pending.mapNotNull { p ->
            var url = p.url
            p.n?.let { url = replaceQueryParam(url, "n", solutions[it] ?: return@mapNotNull null) }
            p.sig?.let { url = "$url&${p.sigParam}=${URLEncoder.encode(solutions[it] ?: return@mapNotNull null, "UTF-8")}" }
            parseFormat(p.item, url)
        }
    }

    private suspend fun playerJs(videoId: String): String? {
        val path = Regex("\"jsUrl\":\"([^\"]+)\"").find(page("https://www.youtube.com/watch?v=$videoId&hl=en&gl=US"))?.groupValues?.get(1) ?: return null
        val url = if (path.startsWith("http")) path else "https://www.youtube.com$path"
        cachedPlayerJs?.let { (cachedUrl, content) -> if (cachedUrl == url) return content }
        return page(url).also { cachedPlayerJs = url to it }
    }

    private suspend fun page(url: String): String = request { get(url, mapOf("User-Agent" to BrowserAgent)) }

    /** Komunikat z [httpGet] zawiera całą odpowiedź — tu byłby to HTML wielkości megabajta w logach. */
    private suspend fun request(block: suspend () -> String): String = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        val status = httpStatus(error) ?: throw error
        throw IllegalStateException("YouTube HTTP $status")
    }

    private fun parseCandidate(raw: String): YouTubeCandidate? = runCatching {
        val item = json.parseToJsonElement(raw).jsonObject
        val title = text(item["title"]) ?: return null
        val channel = text(item["ownerText"]).orEmpty()
        YouTubeCandidate(
            videoId = item["videoId"]?.jsonPrimitive?.contentOrNull ?: return null,
            title = title,
            channel = channel,
            // brak długości = transmisja na żywo
            durationMs = text(item["lengthText"])?.let(::parseDuration) ?: return null,
            isOfficial = channel.lowercase().endsWith(" - topic") || "official audio" in title.lowercase(),
        )
    }.getOrNull()

    private fun parseFormat(item: JsonObject, url: String): AudioStreamSource {
        val mime = item["mimeType"]!!.jsonPrimitive.content
        return AudioStreamSource(
            url = SecretValue.of(url),
            mimeType = mime,
            container = mime.substringAfter("audio/").substringBefore(';'),
            codec = Regex("codecs=\"([^\"]+)\"").find(mime)?.groupValues?.get(1).orEmpty(),
            bitrate = item["bitrate"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
            contentLength = item["contentLength"]?.jsonPrimitive?.contentOrNull?.toLongOrNull(),
            expiresAtMs = queryParam(url, "expire")?.toLongOrNull()?.times(1_000),
        )
    }

    companion object {
        /** Klient, dla którego podpisane są adresy strumieni; tym samym przedstawia się player. */
        const val VISIONOS_AGENT = "com.google.visionos.youtube/1.04(RealityDevice17,1; U; CPU visionOS 26_6_0 like Mac OS X; US)"
        private const val Module = "YouTube"
        private const val BrowserAgent = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/128.0 Safari/537.36"
        private const val TokenChars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        /** Dowolny istniejący film: z tej strony bierzemy tylko visitorData. */
        private const val VisitorPageVideoId = "dQw4w9WgXcQ"
        private const val MaxCandidates = 3
        private const val MaxVisitors = 5

        private fun visitorData(html: String): String? = Regex("\"VISITOR_DATA\":\"([^\"]+)\"").find(html)?.groupValues?.get(1)

        private fun queryParam(url: String, name: String): String? = Regex("[?&]$name=([^&]+)").find(url)?.groupValues?.get(1)

        private fun replaceQueryParam(url: String, name: String, value: String): String =
            Regex("([?&]$name=)[^&]*").replace(url) { it.groupValues[1] + URLEncoder.encode(value, "UTF-8") }

        private fun parseQuery(query: String): Map<String, String> = query.split('&').filter { '=' in it }.associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }

        private fun text(value: JsonElement?): String? {
            val node = value as? JsonObject ?: return null
            return node["simpleText"]?.jsonPrimitive?.contentOrNull
                ?: (node["runs"] as? JsonArray)?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
        }

        private fun parseDuration(value: String): Long? = value.split(':').mapNotNull(String::toLongOrNull)
            .takeIf(List<Long>::isNotEmpty)?.fold(0L) { total, part -> total * 60 + part }?.times(1_000)

        /** Wycina ze strony obiekty JSON stojące po [marker], licząc klamry poza napisami. */
        private fun extractObjects(source: String, marker: String): List<String> {
            val output = mutableListOf<String>()
            var searchFrom = 0
            while (output.size < 40) {
                val markerIndex = source.indexOf(marker, searchFrom)
                if (markerIndex < 0) break
                val start = source.indexOf('{', markerIndex + marker.length)
                if (start < 0) break
                var depth = 0
                var quoted = false
                var escaped = false
                var end = -1
                for (index in start until source.length) {
                    val char = source[index]
                    if (quoted) {
                        if (escaped) escaped = false else if (char == '\\') escaped = true else if (char == '"') quoted = false
                    } else if (char == '"') quoted = true
                    else if (char == '{') depth++
                    else if (char == '}' && --depth == 0) { end = index + 1; break }
                }
                if (end < 0) break
                output += source.substring(start, end)
                searchFrom = end
            }
            return output
        }
    }
}
