package app.nuta.android

import app.nuta.core.logging.NutaLogger
import app.nuta.core.models.Playlist
import app.nuta.core.models.Artist
import app.nuta.core.models.SearchResult
import app.nuta.core.models.Track
import app.nuta.domain.SpotifyRepository
import app.nuta.spotify.SpotifyWebToken
import app.nuta.spotify.findWeeklyPlaylists
import app.nuta.spotify.orderHomePlaylists
import android.content.SharedPreferences
import android.util.Base64
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Android transport for the same private Spotify Web endpoints used on desktop. */
class SpotifyAndroidRepository(
    /** `null` = sesja jeszcze nieodtworzona (np. start bez sieci): działa sam cache, a zapytania zgłaszają błąd. */
    private val token: SpotifyWebToken?,
    private val logger: NutaLogger,
    private val cache: SharedPreferences,
    private val onSessionInvalid: () -> Unit = {},
) : SpotifyRepository {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun getPlaylists(): List<Playlist> = coroutineScope {
        val weekly = async { findWeeklyPlaylists(logger, ::searchPlaylists) }
        val root = query("home", HOME_HASH, JsonObject(mapOf(
            "homeEndUserIntegration" to JsonPrimitive("INTEGRATION_WEB_PLAYER"),
            "timeZone" to JsonPrimitive("Europe/Warsaw"),
            "sp_t" to JsonPrimitive(""), "facet" to JsonPrimitive(""),
            "sectionItemsLimit" to JsonPrimitive(20),
            "includeEpisodeContentRatingsV2" to JsonPrimitive(false),
        )))
        orderHomePlaylists(collectPlaylists(root), weekly.await())
    }

    override suspend fun getSavedPlaylists(): List<Playlist> = withContext(Dispatchers.IO) {
        val cached = readPlaylistCache()
        if (cached != null) return@withContext cached
        val root = query("libraryV3", LIBRARY_V3_HASH, JsonObject(mapOf(
            "order" to JsonNull,
            "textFilter" to JsonPrimitive(""),
            "features" to JsonArray(listOf(
                JsonPrimitive("LIKED_SONGS"), JsonPrimitive("YOUR_EPISODES_V2"),
                JsonPrimitive("PRERELEASES"), JsonPrimitive("PRERELEASES_V2"),
                JsonPrimitive("CLIPS"), JsonPrimitive("EVENTS"),
            )),
            "limit" to JsonPrimitive(50), "offset" to JsonPrimitive(0),
            "flatten" to JsonPrimitive(false),
            "expandedFolders" to JsonArray(emptyList()),
            "folderUri" to JsonNull,
            "includeFoldersWhenFlattening" to JsonPrimitive(true),
        )))
        val playlists = collectPlaylists(root).distinctBy(Playlist::id)
        writePlaylistCache(playlists)
        playlists
    }

    private fun readPlaylistCache(): List<Playlist>? {
        val savedAt = cache.getLong("savedPlaylistsAt", 0L)
        if (savedAt == 0L || System.currentTimeMillis() - savedAt > 10 * 60 * 1000) return null
        return cache.getString("savedPlaylists", null)?.lineSequence()?.filter(String::isNotBlank)?.mapNotNull { row -> runCatching {
            val v = row.split("\u001e").map { String(Base64.decode(it, Base64.DEFAULT)) }
            Playlist(v[0], v[1], v[2], emptyList(), v[3].ifBlank { null })
        }.getOrNull() }?.toList()
    }

    private fun writePlaylistCache(playlists: List<Playlist>) {
        val value = playlists.joinToString("\n") { p -> listOf(p.id, p.name, p.description, p.imageUrl.orEmpty()).joinToString("\u001e") { Base64.encodeToString(it.toByteArray(), Base64.NO_WRAP) } }
        cache.edit().putString("savedPlaylists", value).putLong("savedPlaylistsAt", System.currentTimeMillis()).apply()
    }

    override suspend fun getPlaylistTracks(playlistId: String): List<Track> {
        require(playlistId.matches(Regex("[A-Za-z0-9]+")))
        // Stronicowanie — wcześniej dłuższe playlisty urywały się na 50 utworach.
        val result = LinkedHashMap<String, Track>()
        var offset = 0
        while (offset < PLAYLIST_MAX_TRACKS) {
            val root = query("fetchPlaylistContents", PLAYLIST_HASH, JsonObject(mapOf(
                "uri" to JsonPrimitive("spotify:playlist:$playlistId"),
                "offset" to JsonPrimitive(offset), "limit" to JsonPrimitive(PLAYLIST_PAGE_SIZE),
                "includeEpisodeContentRatingsV2" to JsonPrimitive(false),
            )))
            val page = collectTracks(root)
            val before = result.size
            page.forEach { result.putIfAbsent(it.id, it) }
            // krótsza strona = koniec; brak nowych = serwer zignorował offset, nie kręcimy się w kółko
            if (page.size < PLAYLIST_PAGE_SIZE || result.size == before) break
            offset += PLAYLIST_PAGE_SIZE
        }
        return result.values.toList()
    }

    override suspend fun getLikedTracks(): List<Track> {
        val result = mutableListOf<Track>()
        var offset = 0
        var hasNext: Boolean
        do {
            val root = query("fetchLibraryTracks", LIBRARY_HASH, JsonObject(mapOf(
                "offset" to JsonPrimitive(offset), "limit" to JsonPrimitive(50),
            ))).jsonObject
            val page = root["data"]?.asObject()?.get("me")?.asObject()?.get("library")?.asObject()?.get("tracks")?.asObject()
            // Błąd zamiast urwanej listy: synchronizacja uznałaby brakujące utwory za usunięte.
            val items = page?.get("items") as? JsonArray ?: error("Spotify zwróciło niepełną listę ulubionych")
            result += items.mapNotNull { item ->
                val wrapper = item.asObject()?.get("track")?.asObject() ?: return@mapNotNull null
                val uri = wrapper["_uri"]?.asText() ?: return@mapNotNull null
                mapTrack(wrapper["data"]?.asObject() ?: return@mapNotNull null, uri)
            }
            offset += items.size
            val total = page["totalCount"]?.asText()?.toIntOrNull() ?: offset
            hasNext = items.isNotEmpty() && offset < total
        } while (hasNext)
        return result.distinctBy(Track::id).also(::writeLikedCache)
    }

    override suspend fun getCachedLikedTracks(): List<Track> =
        cache.getString("likedTracks", "").orEmpty().lineSequence().filter(String::isNotBlank).mapNotNull { row -> runCatching {
            val v = row.split("\u001e").map { String(Base64.decode(it, Base64.DEFAULT)) }
            Track(v[0], v[1], v[2].split("\u001f"), v[3], v[4].toLong(), v[5].ifBlank { null })
        }.getOrNull() }.toList()

    private fun writeLikedCache(tracks: List<Track>) {
        val value = tracks.joinToString("\n") { t -> listOf(t.id, t.title, t.artists.joinToString("\u001f"), t.album, t.durationMs.toString(), t.imageUrl.orEmpty()).joinToString("\u001e") { Base64.encodeToString(it.toByteArray(), Base64.NO_WRAP) } }
        cache.edit().putString("likedTracks", value).putLong("likedTracksAt", System.currentTimeMillis()).apply()
    }

    override suspend fun isTrackLiked(trackId: String): Boolean {
        // pathfinder (ten sam token co reszta appki), nie publiczny REST /v1/me/tracks —
        // ten drugi ma osobny, dużo bardziej agresywny rate limit (HTTP 429 przy częstym odpytywaniu
        // przy każdej zmianie utworu), a to samo zapytanie web-player wysyła przy sprawdzaniu serduszka
        val root = query("areEntitiesInLibrary", ARE_ENTITIES_IN_LIBRARY_HASH, JsonObject(mapOf(
            "uris" to JsonArray(listOf(JsonPrimitive("spotify:track:$trackId"))),
        )))
        val lookup = root.asObject()?.get("data")?.asObject()?.get("lookup") as? JsonArray
        return lookup?.firstOrNull()?.asObject()?.get("data")?.asObject()?.get("saved")?.asText()?.toBooleanStrictOrNull()
            ?: error("Spotify nie podało, czy utwór jest w ulubionych")
    }

    override suspend fun setTrackLiked(track: Track, liked: Boolean) {
        // ten sam hash dla add/remove — Spotify rozróżnia po operationName, nie po treści zapytania
        query(if (liked) "addToLibrary" else "removeFromLibrary", ADD_TO_LIBRARY_HASH, JsonObject(mapOf(
            "libraryItemUris" to JsonArray(listOf(JsonPrimitive("spotify:track:${track.id}"))),
        )))
    }

    override suspend fun search(query: String): SearchResult {
        if (query.isBlank()) return SearchResult(emptyList(), emptyList())
        val root = query("searchTracks", SEARCH_HASH, JsonObject(mapOf(
            "searchTerm" to JsonPrimitive(query), "offset" to JsonPrimitive(0), "limit" to JsonPrimitive(50),
            "numberOfTopResults" to JsonPrimitive(50), "includeAudiobooks" to JsonPrimitive(false),
            "includeArtistHasConcertsField" to JsonPrimitive(false), "includePreReleases" to JsonPrimitive(false),
            "includeLocalConcertsField" to JsonPrimitive(false), "includeAuthors" to JsonPrimitive(false),
        ))).jsonObject
        val searchRoot = root["data"]?.asObject()?.get("searchV2") ?: return SearchResult(emptyList(), emptyList())
        val items = searchRoot.asObject()?.get("tracksV2")?.asObject()?.get("items") as? JsonArray
        val tracks = items.orEmpty().mapNotNull { element ->
            val item = element.asObject()?.get("item")?.asObject()?.get("data")?.asObject() ?: return@mapNotNull null
            val uri = item["uri"]?.asText() ?: return@mapNotNull null
            mapTrack(item, uri)
        }.distinctBy(Track::id).take(50)
        logger.info("SpotifyAndroid", "search_completed", "Zakończono wyszukiwanie Spotify", fields = mapOf("count" to tracks.size.toString()))
        // searchTracks nie zwraca w ogóle sekcji playlist/artystów (potwierdzone: klucze searchV2 to
        // tylko "query, tracksV2") — trzeba osobnych zapytań pathfinder tym samym tokenem (nie
        // publicznego REST /v1/search, który wymaga innego flow OAuth i zawsze kończył się błędem
        // autoryzacji połykanym jako pusta lista).
        val playlists = searchPlaylists(query).distinctBy(Playlist::id).take(30)
        val artists = searchArtists(query).distinctBy(Artist::id).take(30)
        return SearchResult(tracks, playlists, artists)
    }

    private suspend fun searchPlaylists(searchTerm: String): List<Playlist> {
        val root = query("searchPlaylists", SEARCH_PLAYLISTS_HASH, JsonObject(mapOf(
            "searchTerm" to JsonPrimitive(searchTerm), "offset" to JsonPrimitive(0), "limit" to JsonPrimitive(30),
            "numberOfTopResults" to JsonPrimitive(20), "includeAudiobooks" to JsonPrimitive(true),
            "includeAuthors" to JsonPrimitive(false), "includePreReleases" to JsonPrimitive(false),
            "includeAlbumPreReleases" to JsonPrimitive(true), "includeEpisodeContentRatingsV2" to JsonPrimitive(true),
        )))
        return collectPlaylists(root)
    }

    private suspend fun searchArtists(searchTerm: String): List<Artist> {
        val root = query("searchArtists", SEARCH_ARTISTS_HASH, JsonObject(mapOf(
            "searchTerm" to JsonPrimitive(searchTerm), "offset" to JsonPrimitive(0), "limit" to JsonPrimitive(30),
            "numberOfTopResults" to JsonPrimitive(20), "includeAudiobooks" to JsonPrimitive(true),
            "includeAuthors" to JsonPrimitive(false), "includePreReleases" to JsonPrimitive(false),
            "includeAlbumPreReleases" to JsonPrimitive(true), "includeEpisodeContentRatingsV2" to JsonPrimitive(true),
        )))
        return collectArtists(root)
    }

    /**
     * Utwory wykonawcy przez wyszukiwanie po jego nazwie, zawężone do trafień, w których ten
     * wykonawca faktycznie występuje — pathfinder nie ma sprawdzonego zapytania „utwory
     * wykonawcy", a `searchTracks` jest już zweryfikowane i wystarcza do zbudowania kolejki.
     */
    override suspend fun getArtistTracks(artist: Artist, limit: Int): List<Track> {
        if (artist.name.isBlank()) return emptyList()
        val found = runCatching { search(artist.name).tracks }.getOrElse { error ->
            logger.warn("SpotifyAndroid", "artist_tracks_failed", "Nie udało się pobrać utworów wykonawcy", fields = mapOf("reason" to (error.message ?: "unknown")))
            emptyList()
        }
        val byArtist = found.filter { track -> track.artists.any { it.equals(artist.name, ignoreCase = true) } }
        // Gdy dokładne dopasowanie nazwy nic nie zostawi (inna pisownia, „feat."), pokazujemy
        // same wyniki wyszukiwania — lepsze niż pusty ekran.
        return (byArtist.ifEmpty(found::toList)).distinctBy(Track::id).take(limit)
    }

    override suspend fun getTrackRadio(seed: Track, limit: Int): List<Track> {
        val candidates = (seed.artists + seed.album + seed.title).filter(String::isNotBlank)
            .flatMap { search(it).tracks }
            .distinctBy(Track::id).filterNot { it.id == seed.id }.take(limit)
        require(candidates.isNotEmpty()) { "Spotify nie zwrócił podobnych utworów" }
        return candidates
    }

    override suspend fun createPlaylist(name: String, description: String): Playlist {
        require(name.isNotBlank()) { "Nazwa playlisty nie może być pusta" }
        val userId = currentUserId()
        val body = JsonObject(mapOf(
            "name" to JsonPrimitive(name),
            "description" to JsonPrimitive(description),
            "public" to JsonPrimitive(false),
        )).toString()
        val root = restRequest("POST", "https://api.spotify.com/v1/users/$userId/playlists", body).jsonObject
        val id = root["id"]?.asText() ?: error("Spotify nie zwrócił identyfikatora nowej playlisty")
        logger.info("SpotifyAndroid", "playlist_created", "Utworzono playlistę Spotify", fields = mapOf("playlistId" to id))
        return Playlist(id, name, description, emptyList())
    }

    override suspend fun addTracksToPlaylist(playlistId: String, tracks: List<Track>) {
        require(playlistId.matches(Regex("[A-Za-z0-9]+"))) { "Nieprawidłowy identyfikator playlisty" }
        val trackIds = tracks.map { it.id }
        if (trackIds.isEmpty()) return
        val body = JsonObject(mapOf(
            "uris" to JsonArray(trackIds.map { JsonPrimitive("spotify:track:$it") }),
        )).toString()
        restRequest("POST", "https://api.spotify.com/v1/playlists/$playlistId/tracks", body)
        logger.info("SpotifyAndroid", "tracks_added", "Dodano utwory do playlisty Spotify", fields = mapOf("playlistId" to playlistId, "count" to trackIds.size.toString()))
    }

    private var cachedUserId: String? = null

    private suspend fun currentUserId(): String = cachedUserId ?: restRequest("GET", "https://api.spotify.com/v1/me", null).jsonObject["id"]?.asText()
        ?.also { cachedUserId = it }
        ?: error("Nie udało się ustalić identyfikatora użytkownika Spotify")

    private fun activeToken(): SpotifyWebToken {
        // Inny tekst niż przy wygaśnięciu: App.kt po „Sesja Spotify wygasła” unieważnia sesję.
        val active = checkNotNull(token) { "Brak połączenia ze Spotify. Nuta spróbuje ponownie, gdy wróci sieć." }
        check(active.expiresAtMs > System.currentTimeMillis() + TokenExpiryMarginMs) { "Sesja Spotify wygasła. Zaloguj się ponownie." }
        return active
    }

    private suspend fun restRequest(method: String, url: String, body: String?): JsonElement {
        val token = activeToken()
        return withContext(Dispatchers.IO) {
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = method
                connection.connectTimeout = 15_000
                connection.readTimeout = 20_000
                connection.setRequestProperty("Accept", "application/json")
                token.value.use { connection.setRequestProperty("Authorization", "Bearer $it") }
                if (body != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.outputStream.use { it.write(body.toByteArray()) }
                }
                val status = connection.responseCode
                val response = (if (status in 200..299) connection.inputStream else connection.errorStream)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
                // Tylko 401 to martwy token. 403 = brak uprawnień do zasobu (np. dodawanie do
                // cudzej playlisty) — wylogowywanie wtedy zmuszało do logowania z ważnym tokenem.
                if (status == 401) {
                    onSessionInvalid()
                    error("Sesja Spotify wygasła. Zaloguj się ponownie.")
                }
                if (status == 403) error("Spotify odmówiło dostępu (HTTP 403).")
                require(status in 200..299) { "Spotify REST HTTP $status" }
                if (response.isBlank()) JsonObject(emptyMap()) else json.parseToJsonElement(response)
            } finally {
                connection.disconnect()
            }
        }
    }

    private suspend fun query(operation: String, hash: String, variables: JsonObject): JsonElement {
        val token = activeToken()
        val body = JsonObject(mapOf(
            "variables" to variables,
            "operationName" to JsonPrimitive(operation),
            "extensions" to JsonObject(mapOf("persistedQuery" to JsonObject(mapOf(
                "version" to JsonPrimitive(1), "sha256Hash" to JsonPrimitive(hash),
            )))),
        )).toString()
        return withContext(Dispatchers.IO) {
            val connection = URL("https://api-partner.spotify.com/pathfinder/v2/query").openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = 15_000
                connection.readTimeout = 20_000
                connection.doOutput = true
                connection.setRequestProperty("User-Agent", BROWSER_USER_AGENT)
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("App-Platform", "WebPlayer")
                connection.setRequestProperty("Origin", "https://open.spotify.com")
                connection.setRequestProperty("Referer", "https://open.spotify.com/")
                token.value.use { connection.setRequestProperty("Authorization", "Bearer $it") }
                connection.outputStream.use { it.write(body.toByteArray()) }
                val status = connection.responseCode
                val response = (if (status in 200..299) connection.inputStream else connection.errorStream)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
                // Tylko 401 to martwy token. 403 = brak uprawnień do zasobu (np. dodawanie do
                // cudzej playlisty) — wylogowywanie wtedy zmuszało do logowania z ważnym tokenem.
                if (status == 401) {
                    onSessionInvalid()
                    error("Sesja Spotify wygasła. Zaloguj się ponownie.")
                }
                if (status == 403) error("Spotify odmówiło dostępu (HTTP 403).")
                if (status !in 200..299) {
                    logger.warn(
                        "SpotifyAndroid",
                        "graphql_rejected",
                        "Spotify odrzuciło zapytanie GraphQL",
                        fields = mapOf("statusCode" to status.toString(), "operation" to operation),
                    )
                    error("Spotify GraphQL HTTP $status ($operation)")
                }
                val parsed = json.parseToJsonElement(response)
                val graphqlErrors = parsed.asObject()?.get("errors") as? JsonArray
                if (!graphqlErrors.isNullOrEmpty()) {
                    val message = graphqlErrors.firstOrNull()?.asObject()?.get("message")?.asText() ?: "unknown"
                    logger.warn(
                        "SpotifyAndroid",
                        "graphql_error",
                        "Spotify zwróciło błąd GraphQL mimo HTTP 200",
                        fields = mapOf("operation" to operation, "errorCode" to message.take(80)),
                    )
                    error("Spotify GraphQL error ($operation): $message")
                }
                parsed
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun collectPlaylists(element: JsonElement): List<Playlist> = when (element) {
        is JsonArray -> element.flatMap(::collectPlaylists)
        is JsonObject -> {
            val uri = element["uri"]?.asText()
            val current = if (uri?.startsWith("spotify:playlist:") == true) {
                (element["name"]?.asText() ?: element["title"]?.asObject()?.get("transformedLabel")?.asText())
                    ?.let { Playlist(uri.substringAfterLast(':'), it, "Rekomendacja Spotify", emptyList(), spotifyImageUrl(element)) }
            } else null
            listOfNotNull(current) + element.values.flatMap(::collectPlaylists)
        }
        else -> emptyList()
    }

    private fun collectArtists(element: JsonElement): List<Artist> = when (element) {
        is JsonArray -> element.flatMap(::collectArtists)
        is JsonObject -> {
            val uri = element["uri"]?.asText()
            val artist = if (uri?.startsWith("spotify:artist:") == true) {
                (element["name"]?.asText() ?: element["profile"]?.asObject()?.get("name")?.asText())
                    ?.let { Artist(uri.substringAfterLast(':'), it, spotifyImageUrl(element)) }
            } else null
            listOfNotNull(artist) + element.values.flatMap(::collectArtists)
        }
        else -> emptyList()
    }.distinctBy(Artist::id)

    private fun collectTracks(element: JsonElement): List<Track> = when (element) {
        is JsonArray -> element.flatMap(::collectTracks)
        is JsonObject -> {
            val uri = element["uri"]?.asText()
            listOfNotNull(if (uri?.startsWith("spotify:track:") == true) mapTrack(element, uri) else null) +
                element.values.flatMap(::collectTracks)
        }
        else -> emptyList()
    }

    private fun mapTrack(item: JsonObject, uri: String): Track? {
        val title = item["name"]?.asText() ?: return null
        val artists = (item["artists"]?.asObject()?.get("items") as? JsonArray).orEmpty().mapNotNull {
            it.asObject()?.get("profile")?.asObject()?.get("name")?.asText() ?: it.asObject()?.get("name")?.asText()
        }
        val duration = item["trackDuration"]?.asObject()?.get("totalMilliseconds")?.asText()?.toLongOrNull()
            ?: item["duration"]?.asObject()?.get("totalMilliseconds")?.asText()?.toLongOrNull()
            ?: item["durationMs"]?.asText()?.toLongOrNull() ?: 0L
        return Track(uri.substringAfterLast(':'), title, artists,
            item["albumOfTrack"]?.asObject()?.get("name")?.asText().orEmpty(), duration,
            spotifyImageUrl(item["albumOfTrack"] ?: item))
    }

    private fun spotifyImageUrl(element: JsonElement): String? = when (element) {
        is JsonPrimitive -> element.contentOrNull?.takeIf { it.startsWith("https://") && ("scdn.co" in it || "spotifycdn" in it) }
        is JsonArray -> element.firstNotNullOfOrNull(::spotifyImageUrl)
        is JsonObject -> {
            val priority = listOf("sources", "images", "coverArt", "image")
            priority.firstNotNullOfOrNull { key -> element[key]?.let(::spotifyImageUrl) }
                ?: element.values.firstNotNullOfOrNull(::spotifyImageUrl)
        }
        else -> null
    }

    private fun JsonElement.asObject() = this as? JsonObject
    private fun JsonElement.asText() = (this as? JsonPrimitive)?.contentOrNull

    companion object {
        /** Ten sam margines co MainActivity — API i UI zgadzają się co do „zaraz wygaśnie”. */
        const val TokenExpiryMarginMs = 60_000L
        private const val SEARCH_HASH = "bc1ca2fcd0ba1013a0fc88e6cc4f190af501851e3dafd3e1ef85840297694428"
        private const val HOME_HASH = "76243c78b0e20ecdbe41b794dec8cbe73f75e585b0a7201b8d2e84578412847a"
        private const val PLAYLIST_HASH = "a65e12194ed5fc443a1cdebed5fabe33ca5b07b987185d63c72483867ad13cb4"
        private const val PLAYLIST_PAGE_SIZE = 50
        /** Górna granica, żeby gigantyczna playlista nie ładowała się minutami. */
        private const val PLAYLIST_MAX_TRACKS = 1_000
        private const val SEARCH_PLAYLISTS_HASH = "af1730623dc1248b75a61a18bad1f47f1fc7eff802fb0676683de88815c958d8"
        private const val SEARCH_ARTISTS_HASH = "270905851ba5c7faca81cfe053c2dbd8ceb4f156a0e0ef4b385af75ab69ffd13"
        private const val ARE_ENTITIES_IN_LIBRARY_HASH = "134337999233cc6fdd6b1e6dbf94841409f04a946c5c7b744b09ba0dfe5a85ed"
        private const val ADD_TO_LIBRARY_HASH = "1ad0d40b3c09660d818b9e770eb1e84745dfbe941df159a64f8772b6fa2bfc3a"
        private const val LIBRARY_HASH = "087278b20b743578a6262c2b0b4bcd20d879c503cc359a2285baf083ef944240"
        private const val LIBRARY_V3_HASH = "390c78e5b951029bad359785e69b07b536a509c581cbcd0aded5e5067f187455"
        private const val BROWSER_USER_AGENT = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/128.0 Safari/537.36"
    }
}
