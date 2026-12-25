package app.nuta.listenbrainz

import app.nuta.core.logging.NutaLogger
import app.nuta.core.models.Artist
import app.nuta.core.models.Playlist
import app.nuta.core.models.SearchResult
import app.nuta.core.models.Track
import app.nuta.data.EmptyLikedTracksCache
import app.nuta.data.LikedTracksCache
import app.nuta.domain.SpotifyRepository
import app.nuta.likes.ListenBrainzLikes
import app.nuta.musicbrainz.MusicBrainzRepository
import app.nuta.net.httpGet
import app.nuta.net.httpPost
import app.nuta.search.mergeSearchTracks
import app.nuta.settings.PlaybackSettingsStore
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Implementacja `SpotifyRepository` w oparciu o ListenBrainz (rekomendacje/playlisty/ulubione)
 * + MusicBrainz (wyszukiwanie, przez [musicBrainz]) — pełna symetria ze Spotify, żadnego
 * mergowania między serwisami. Nazwa użytkownika i token API czytane świeżo z [settingsStore]
 * przy każdym wywołaniu (ten sam wzorzec co inne resolvery czytające ustawienia na bieżąco).
 * Wszystkie endpointy zweryfikowane curlem 2026-08-23, patrz plan "ListenBrainz/MusicBrainz
 * jako alternatywne źródło danych".
 */
class ListenBrainzRepository(
    private val settingsStore: PlaybackSettingsStore,
    private val musicBrainz: MusicBrainzRepository,
    private val logger: NutaLogger,
    private val likedCache: LikedTracksCache = EmptyLikedTracksCache,
) : SpotifyRepository, ListenBrainzLikes {
    private val json = Json { ignoreUnknownKeys = true }
    private var cachedRecommendations: List<Track>? = null
    private var cachedLikedUser: String? = null
    private var cachedLikedTracks: List<Track>? = null

    // trim: klawiatura Androida dokleja spację po autouzupełnieniu, a nazwa idzie do ścieżki URL
    private fun username() = settingsStore.settings.value.listenBrainzUsername.trim()
    private fun apiToken() = settingsStore.settings.value.listenBrainzApiToken

    private fun requireToken(): String {
        val token = apiToken()
        check(token.isNotBlank()) { "Skonfiguruj token ListenBrainz w Ustawieniach" }
        return token
    }

    /**
     * `GET /1/validate-token` z nagłówkiem Authorization (wyższy rate limit niż ?token=).
     * Zweryfikowane w docs ListenBrainz; kształt odpowiedzi: `valid` bool.
     * Błąd sieci/HTTP → `null` (UI nie pokazuje „token nieprawidłowy”).
     */
    override suspend fun validateSession(): Boolean? {
        val token = apiToken()
        if (token.isBlank()) return false
        return runCatching {
            val response = httpGet(
                "https://api.listenbrainz.org/1/validate-token",
                headers = mapOf("Authorization" to "Token $token"),
            )
            parseValidateTokenValid(response)
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            logger.warn("ListenBrainz", "validate_token_failed", "Nie udało się zweryfikować tokenu", fields = mapOf("reason" to (error.message ?: "unknown")))
            null
        }
    }

    override suspend fun getCachedLikedTracks(): List<Track> {
        val user = username()
        val memory = cachedLikedTracks.takeIf { cachedLikedUser == user }
        if (memory != null) return memory
        val disk = likedCache.load(user)
        if (disk.isNotEmpty()) {
            cachedLikedUser = user
            cachedLikedTracks = disk
        }
        return disk
    }

    override suspend fun getPlaylists(): List<Playlist> {
        val user = username()
        val recommendations = fetchRecommendations(user)
        cachedRecommendations = recommendations
        val real = fetchUserPlaylists(user)
        val generated = fetchGeneratedPlaylists(user)
        val synthetic = if (recommendations.isNotEmpty()) {
            listOf(Playlist(id = SyntheticRecommendationsId, name = "Rekomendacje ListenBrainz", description = "", tracks = recommendations))
        } else emptyList()
        return synthetic + generated + real
    }

    override suspend fun getSavedPlaylists(): List<Playlist> = fetchUserPlaylists(username())

    override suspend fun getPlaylistTracks(playlistId: String): List<Track> {
        if (playlistId == SyntheticRecommendationsId) {
            cachedRecommendations?.let { return it }
            getPlaylists()
            return cachedRecommendations ?: emptyList()
        }
        val trackList = try {
            val response = httpGet("https://api.listenbrainz.org/1/playlist/$playlistId")
            check(response.isNotBlank()) { "ListenBrainz zwrócił pustą playlistę" }
            json.parseToJsonElement(response).jsonObject["playlist"]?.jsonObject?.get("track") as? JsonArray
                ?: error("Odpowiedź ListenBrainz nie zawiera listy utworów")
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            logger.warn("ListenBrainz", "playlist_tracks_failed", "Nie udało się pobrać playlisty ListenBrainz", fields = mapOf("playlistId" to playlistId, "reason" to (error.message ?: "unknown")))
            throw error
        }
        return trackList.mapNotNull(::trackFromJspf)
    }

    /** `metadata=true` zwraca tytuł/artystę wprost w odpowiedzi (dla wpisów z recording_mbid
        i recording_msid jednakowo) — jedno zapytanie na stronę, bez osobnego batch-lookupu.
        Endpoint domyślnie zwraca tylko pierwsze 25 wyników — trzeba paginować przez offset,
        żeby dostać wszystkie polubienia, nie tylko pierwszą stronę. Nie zawiera jednak długości
        utworu — bez niej `PlayerState.durationMs` wychodzi 0, a `seekTo()` (przycięte do
        `0..durationMs`) zawsze wraca na początek. Dlatego wpisy z `recording_mbid` dociągają
        prawdziwą długość przez [lookupMetadata] (batch `/metadata/recording/`, ma pole
        `length`); tylko wpisy z gołym `recording_msid` (bez MBID) zostają z durationMs=0. */
    override suspend fun getLikedTracks(): List<Track> {
        // Wcześniej pusty username dawał cicho emptyList() — nierozróżnialne od "naprawdę
        // brak polubień" w UI (LikedScreen pokazywał zwykłe "brak polubionych utworów", bez
        // podpowiedzi, że przyczyną jest brakująca konfiguracja). Zweryfikowane 12.09.2026:
        // desktop trzyma ustawienia w InMemoryPlaybackSettingsStore (Main.kt), więc username
        // jest pusty przy każdym uruchomieniu, niezależnie od tego, co skonfigurowano na
        // Androidzie — a to akurat cichy błąd konfiguracji, nie stan "brak polubień", więc
        // rzucamy zrozumiały wyjątek tak jak requireToken() robi to dla tokenu.
        val user = username()
        check(user.isNotBlank()) { "Skonfiguruj nazwę użytkownika ListenBrainz w Ustawieniach" }
        val inline = mutableListOf<FeedbackEntry>()
        var offset = 0
        var pageIndex = 0
        // Twardy limit stron — niespójny total_count z API (albo strona, która stale wraca
        // niepusta) zapętliłby pobieranie na zawsze.
        while (pageIndex++ < MAX_FEEDBACK_PAGES) {
            val response = try {
                httpGet("https://api.listenbrainz.org/1/feedback/user/${userPathSegment(user)}/get-feedback?score=1&metadata=true&count=100&offset=$offset")
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                logger.warn("ListenBrainz", "feedback_failed", "Nie udało się pobrać polubień ListenBrainz", fields = mapOf("reason" to (error.message ?: "unknown")))
                throw error
            }
            val page = parseFeedbackPage(response) ?: error("Nieprawidłowa odpowiedź polubień ListenBrainz")
            inline += page.entries
            offset += page.entriesOnPage
            if (page.entriesOnPage == 0 ||
                page.totalCount?.let { offset >= it } == true ||
                (page.totalCount == null && page.entriesOnPage < FEEDBACK_PAGE_SIZE)
            ) break
        }
        val metadataByMbid = lookupMetadata(inline.filter { it.hasMbid }.map(FeedbackEntry::id)).associateBy { it.id }
        return inline.map {
            val metadata = metadataByMbid[it.id]
            Track(
                // MSID to też UUID — bez prefiksu brany był za MBID: cofnięcie polubienia wysyłało
                // recording_mbid=<msid> (nic nie usuwało), a scrobble wiązał odsłuch z nieistniejącym nagraniem
                id = if (it.hasMbid) it.id else MsidIdPrefix + it.id,
                title = it.title,
                artists = listOfNotNull(it.artist.takeIf(String::isNotBlank)),
                album = it.album.ifBlank { metadata?.album.orEmpty() },
                durationMs = metadata?.durationMs ?: 0L,
                imageUrl = metadata?.imageUrl,
                artistMbid = it.artistMbid,
            )
        }.also {
            cachedLikedUser = user
            cachedLikedTracks = it
            likedCache.save(user, it)
        }
    }

    override suspend fun isTrackLiked(trackId: String): Boolean {
        val user = username()
        val liked = cachedLikedTracks.takeIf { cachedLikedUser == user } ?: getLikedTracks()
        return liked.any { it.id == trackId }
    }

    /** `get-feedback-for-recordings` odpowiada dla każdego podanego nagrania: 1 = polubione (sprawdzone curlem 25.12.2026). */
    override suspend fun isLikedOnServer(id: String): Boolean {
        val query = if (id.startsWith(MsidIdPrefix)) "recording_msids=${id.removePrefix(MsidIdPrefix)}" else "recording_mbids=$id"
        return checkNotNull(parseLiked(httpGet("https://api.listenbrainz.org/1/feedback/user/${userPathSegment(username())}/get-feedback-for-recordings?$query"), id)) {
            "ListenBrainz nie potwierdził stanu polubienia"
        }
    }

    override suspend fun findRecording(track: Track): String? = resolveMbid(track)

    override suspend fun setTrackLiked(track: Track, liked: Boolean) {
        if (track.id.startsWith(MsidIdPrefix)) {
            // Polubienie bez dopasowania w MusicBrainz — feedback API przyjmuje też samo MSID.
            val body = JsonObject(mapOf(
                "recording_msid" to JsonPrimitive(track.id.removePrefix(MsidIdPrefix)),
                "score" to JsonPrimitive(if (liked) 1 else 0),
            )).toString()
            httpPost("https://api.listenbrainz.org/1/feedback/recording-feedback", headers = mapOf("Authorization" to "Token ${requireToken()}"), body = body)
            if (cachedLikedUser == username()) {
                cachedLikedTracks = cachedLikedTracks.orEmpty().filterNot { it.id == track.id } + listOfNotNull(track.takeIf { liked })
                likedCache.save(username(), cachedLikedTracks.orEmpty())
            }
            return
        }
        val mbid = resolveMbid(track)
            ?: throw IllegalStateException("Nie znaleziono odpowiednika utworu '${track.title}' w MusicBrainz — nie można polubić")
        val token = requireToken()
        val body = JsonObject(mapOf(
            "recording_mbid" to JsonPrimitive(mbid),
            "score" to JsonPrimitive(if (liked) 1 else 0),
        )).toString()
        httpPost("https://api.listenbrainz.org/1/feedback/recording-feedback", headers = mapOf("Authorization" to "Token $token"), body = body)
        if (cachedLikedUser == username()) {
            cachedLikedTracks = if (liked) {
                cachedLikedTracks.orEmpty().filterNot { it.id == mbid } + track.copy(id = mbid)
            } else {
                cachedLikedTracks.orEmpty().filterNot { it.id == mbid || it.id == track.id }
            }
            likedCache.save(username(), cachedLikedTracks.orEmpty())
        }
        logger.info("ListenBrainz", "feedback_set", "Zapisano polubienie ListenBrainz", fields = mapOf("trackId" to mbid, "liked" to liked.toString()))
    }

    /** Identyfikatory utworów mogą pochodzić z innego źródła danych (np. Spotify, sprzed
        przełączenia na ListenBrainz) i wtedy nie są prawidłowymi MBID — w takim wypadku szukamy
        odpowiednika po tytule i wykonawcy w MusicBrainz. Zwraca null, jeśli nic nie pasuje. */
    private suspend fun resolveMbid(track: Track): String? {
        if (MbidRegex.matches(track.id)) return track.id
        val query = "${track.title} ${track.artists.firstOrNull().orEmpty()}".trim()
        val expectedTitle = normalizeMetadata(track.title)
        val expectedArtist = normalizeMetadata(track.artists.firstOrNull().orEmpty())
        val found = musicBrainz.search(query).tracks.firstOrNull { candidate ->
            normalizeMetadata(candidate.title) == expectedTitle &&
                candidate.artists.any { normalizeMetadata(it) == expectedArtist }
        }?.id
        if (found != null) {
            logger.info(
                "ListenBrainz", "mbid_resolved_via_search",
                "Rozwiązano MBID przez wyszukiwanie MusicBrainz (ID z innego źródła danych)",
                fields = mapOf("trackId" to track.id, "title" to track.title, "resolvedMbid" to found),
            )
        }
        return found
    }

    private fun normalizeMetadata(value: String): String =
        value.lowercase().filter(Char::isLetterOrDigit)

    /**
     * Utwory i wykonawcy z MusicBrainz (ListenBrainz nie ma własnego wyszukiwania katalogu),
     * playlisty z ListenBrainz (`playlist/search` — zweryfikowane 09.09.2026, 695 trafień dla
     * „dance"). Playlisty w wynikach przychodzą bez utworów; dociąga je [getPlaylistTracks]
     * przy otwarciu, tak samo jak dla Spotify.
     *
     * Oba żądania idą RÓWNOLEGLE (`async`), nie sekwencyjnie. Wcześniej `searchPlaylists`
     * czekał, aż `musicBrainz.search` się skończy, więc każda awaria/spowolnienie playlist
     * dokładała się w całości do czasu odpowiedzi wyszukiwania utworów — mimo że te dwa
     * zapytania nie mają ze sobą nic wspólnego. Znaleziony na żywo 19.09.2026: `playlist/search`
     * bywa martwy po stronie ListenBrainz (TCP/TLS łączy się, ale serwer nie odsyła ani bajtu —
     * zweryfikowane curlem `-v`, 0 danych po 10+ s), podczas gdy MusicBrainz odpowiadał w 1,5 s.
     */
    override suspend fun search(query: String): SearchResult = coroutineScope {
        val catalogDeferred = async { musicBrainz.search(query) }
        val playlistsDeferred = async { searchPlaylists(query) }
        val playlists = playlistsDeferred.await()
        catalogDeferred.await().copy(
            playlists = playlists.orEmpty(),
            playlistsUnavailable = playlists == null,
        )
    }

    /** null = wyszukiwanie playlist zawiodło (w odróżnieniu od pustej listy, czyli braku trafień). */
    /**
     * Dwa etapy: najpierw katalog MusicBrainz (utwory + wykonawcy), potem playlisty. Wcześniej
     * utwory czekały na playlisty, a `playlist/search` bywa martwy i zawsze dobija do 5-sekundowego
     * timeoutu — ekran pokazywał spinner przez całe 5 s, choć utwory były gotowe po ~1 s.
     */
    override fun searchProgressive(
        query: String,
        includeTracks: Boolean,
        includeArtists: Boolean,
        includePlaylists: Boolean,
    ): Flow<SearchResult> = channelFlow {
        // Utwory, wykonawcy i playlisty niezależnie — każda część trafia na ekran od razu po
        // zakończeniu. Wykonawcy dotąd czekali na utwory (limit MusicBrainz ~1 żądanie/s, więc
        // drugie żądanie to co najmniej +1,1 s), a wszystko razem czekało na playlisty.
        val lock = Mutex()
        var current = SearchResult(
            emptyList(),
            emptyList(),
            playlistsLoading = includePlaylists,
            tracksLoading = includeTracks,
        )
        suspend fun update(change: (SearchResult) -> SearchResult) = lock.withLock {
            current = change(current)
            send(current)
        }
        if (includePlaylists) {
            launch {
                val playlists = searchPlaylists(query)
                update { it.copy(playlists = playlists.orEmpty(), playlistsUnavailable = playlists == null, playlistsLoading = false) }
            }
        }
        if (includeTracks || includeArtists) {
            launch {
                if (includeTracks) {
                    // Utwory zawsze po tytule nagrania — checkbox Wykonawcy włącza osobną
                    // sekcję artystów, a nie dopasowanie utworów po nazwie zespołu
                    // („red right hand” vs zespół Red Right Hand, curl 19.12.2026).
                    // Drugie zapytanie „tytuł albo wykonawca” zostaje dla fraz typu
                    // „Haddaway What Is Love”: samo pole recording zwraca wtedy covery
                    // z Haddaway w tytule, a oryginał ma tytuł „What Is Love”.
                    val titleTracks = musicBrainz.searchTracks(query, titlesOnly = true)
                    // Puste tytuły + tracksLoading=false pokazałoby „brak wyników” zanim
                    // dojdzie drugie zapytanie (np. samo „Haddaway” rzadko jest tytułem).
                    update { it.copy(tracks = titleTracks, tracksLoading = titleTracks.isEmpty()) }
                    val mixedTracks = musicBrainz.searchTracks(query, titlesOnly = false)
                    update { it.copy(tracks = mergeSearchTracks(titleTracks, mixedTracks), tracksLoading = false) }
                }
                if (includeArtists) {
                    // Po utworach, nie równolegle: oba żądania i tak idą przez ten sam throttling
                    // MusicBrainz, a utwory są ważniejsze — mają dostać pierwszy slot.
                    val artists = musicBrainz.searchArtists(query)
                    update { it.copy(artists = artists) }
                }
            }
        }
        if (!includeTracks && !includeArtists && !includePlaylists) {
            send(current.copy(playlistsLoading = false, tracksLoading = false))
        }
    }

    private suspend fun searchPlaylists(query: String): List<Playlist>? {
        if (query.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(query, "UTF-8")
        return runCatching {
            // Timeout krótszy niż domyślne 20 s: zweryfikowane curlem 19.09.2026, gdy ten
            // endpoint w ogóle odpowiada, robi to w ~1-2 s (patrz getLikedTracks/lookupMetadata
            // na tym samym hoście) — długie oczekiwanie oznacza martwe połączenie, nie serwer
            // pracujący nad odpowiedzią, więc nie ma powodu czekać na to pełne 20 s.
            val response = httpGet(
                "https://api.listenbrainz.org/1/playlist/search?query=$encoded&count=20",
                timeoutMs = PlaylistSearchTimeoutMs,
            )
            if (response.isBlank()) return@runCatching emptyList()
            parsePlaylistSearch(response)
        }.getOrElse { error ->
            // CancellationException musi lecieć dalej — patrz analogiczny komentarz w
            // MusicBrainzRepository.searchArtists. Ważniejsze tutaj, bo od 19.09.2026 ta
            // funkcja biegnie równolegle z musicBrainz.search() w async {} — anulowanie
            // jednej gałęzi musi anulować całość, nie zostać zamienione w pustą listę.
            if (error is CancellationException) throw error
            logger.warn("ListenBrainz", "playlist_search_failed", "Nie udało się wyszukać playlist ListenBrainz", fields = mapOf("reason" to (error.message ?: "unknown")))
            null
        }
    }

    override suspend fun getArtistTracks(artist: Artist, limit: Int): List<Track> =
        musicBrainz.artistTracks(artist, limit)

    override suspend fun getTrackRadio(seed: Track, limit: Int): List<Track> {
        val token = requireToken()
        // seed.artistMbid bywa nieustawiony zależnie od tego, skąd Track trafił do kolejki
        // (np. lb-radio potrafi zwrócić JSPF bez additional_metadata/artist_identifiers,
        // mimo że ten sam parser dla zapisanych playlist ma je zawsze) — zamiast cicho
        // rezygnować, doszukujemy MBID artysty przez MusicBrainz po tytule/wykonawcy,
        // tak jak resolveMbid robi to już dla polubień.
        val artistMbid = seed.artistMbid ?: seed.artists.firstOrNull()?.takeIf(String::isNotBlank)?.let { artistName ->
            artistMbidFrom(musicBrainz.searchTracks("$artistName ${seed.title}"), artistName, seed.title)
        }
        if (artistMbid == null) {
            logger.warn("ListenBrainz", "missing_artist_mbid", "Brak MBID artysty w utworze-ziarnie — nie można zbudować promptu lb-radio", fields = mapOf("trackId" to seed.id))
            return emptyList()
        }
        val prompt = URLEncoder.encode("artist:($artistMbid)", "UTF-8")
        val trackList = try {
            val response = httpGet(
                "https://api.listenbrainz.org/1/explore/lb-radio?prompt=$prompt&mode=easy",
                headers = mapOf("Authorization" to "Token $token"),
            )
            check(response.isNotBlank()) { "ListenBrainz zwrócił pustą odpowiedź radia" }
            json.parseToJsonElement(response).jsonObject["payload"]?.jsonObject
                ?.get("jspf")?.jsonObject?.get("playlist")?.jsonObject?.get("track") as? JsonArray
                ?: error("Odpowiedź radia ListenBrainz nie zawiera utworów")
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            logger.warn("ListenBrainz", "lb_radio_failed", "Nie udało się pobrać lb-radio", fields = mapOf("reason" to (error.message ?: "unknown")))
            throw error
        }
        return trackList.mapNotNull(::trackFromJspf).take(limit)
    }

    override suspend fun createPlaylist(name: String, description: String): Playlist {
        val token = requireToken()
        val body = JsonObject(mapOf(
            "playlist" to JsonObject(mapOf(
                "title" to JsonPrimitive(name),
                "annotation" to JsonPrimitive(description),
                "extension" to JsonObject(mapOf(
                    "https://musicbrainz.org/doc/jspf#playlist" to JsonObject(mapOf("public" to JsonPrimitive(true))),
                )),
            )),
        )).toString()
        val response = httpPost("https://api.listenbrainz.org/1/playlist/create", headers = mapOf("Authorization" to "Token $token"), body = body)
        val playlistMbid = response.takeIf(String::isNotBlank)?.let { json.parseToJsonElement(it).jsonObject["playlist_mbid"]?.jsonPrimitive?.contentOrNull }
            ?: error("ListenBrainz nie zwrócił identyfikatora nowej playlisty")
        logger.info("ListenBrainz", "playlist_created", "Utworzono playlistę ListenBrainz", fields = mapOf("playlistId" to playlistMbid))
        return Playlist(id = playlistMbid, name = name, description = description, tracks = emptyList(), editable = true)
    }

    override suspend fun addTracksToPlaylist(playlistId: String, tracks: List<Track>) {
        if (tracks.isEmpty()) return
        val unresolved = mutableListOf<Track>()
        val mbids = tracks.mapNotNull { track ->
            val mbid = resolveMbid(track)
            if (mbid == null) {
                unresolved += track
                logger.warn("ListenBrainz", "mbid_resolution_failed", "Pominięto utwór bez odpowiednika w MusicBrainz", fields = mapOf("trackId" to track.id, "title" to track.title))
            }
            mbid
        }
        check(unresolved.isEmpty()) {
            "Nie znaleziono odpowiedników MusicBrainz dla ${unresolved.size} z ${tracks.size} utworów; playlista nie została zmieniona"
        }
        val token = requireToken()
        val body = JsonObject(mapOf(
            "playlist" to JsonObject(mapOf(
                "track" to JsonArray(mbids.map { mbid ->
                    JsonObject(mapOf("identifier" to JsonArray(listOf(JsonPrimitive("https://musicbrainz.org/recording/$mbid")))))
                }),
            )),
        )).toString()
        httpPost("https://api.listenbrainz.org/1/playlist/$playlistId/item/add", headers = mapOf("Authorization" to "Token $token"), body = body)
        logger.info("ListenBrainz", "tracks_added", "Dodano utwory do playlisty ListenBrainz", fields = mapOf("playlistId" to playlistId, "count" to mbids.size.toString()))
    }

    override suspend fun removeFromPlaylist(playlistId: String, shown: List<Track>, index: Int) {
        val position = serverPositions(playlistId, shown)[index]
        editPlaylist(playlistId, "delete", mapOf("index" to position, "count" to 1))
        logger.info("ListenBrainz", "playlist_track_removed", "Usunięto utwór z playlisty ListenBrainz", fields = mapOf("playlistId" to playlistId))
    }

    /** `to` to pozycja docelowa po wyjęciu utworu — jak w `move_recordings` serwera (kod sprawdzony 2026-12-24). */
    override suspend fun moveInPlaylist(playlistId: String, shown: List<Track>, from: Int, to: Int) {
        val positions = serverPositions(playlistId, shown)
        editPlaylist(playlistId, "move", mapOf("from" to positions[from], "to" to positions[to], "count" to 1))
        logger.info("ListenBrainz", "playlist_track_moved", "Zmieniono kolejność playlisty ListenBrainz", fields = mapOf("playlistId" to playlistId))
    }

    private suspend fun serverPositions(playlistId: String, shown: List<Track>): List<Int> {
        val response = httpGet("https://api.listenbrainz.org/1/playlist/$playlistId", headers = mapOf("Authorization" to "Token ${requireToken()}"))
        return checkNotNull(playlistPositions(response, shown)) { "Playlista zmieniła się na serwerze. Otwórz ją ponownie." }
    }

    private suspend fun editPlaylist(playlistId: String, operation: String, body: Map<String, Int>) {
        httpPost(
            "https://api.listenbrainz.org/1/playlist/$playlistId/item/$operation",
            headers = mapOf("Authorization" to "Token ${requireToken()}"),
            body = JsonObject(body.mapValues { JsonPrimitive(it.value) }).toString(),
        )
    }

    private suspend fun fetchRecommendations(user: String): List<Track> {
        if (user.isBlank()) return emptyList()
        val mbidsArray = runCatching {
            val response = httpGet("https://api.listenbrainz.org/1/cf/recommendation/user/${userPathSegment(user)}/recording?count=60")
            if (response.isBlank()) return@runCatching null
            val root = json.parseToJsonElement(response).jsonObject
            root["payload"]?.jsonObject?.get("mbids") as? JsonArray ?: root["mbids"] as? JsonArray
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            logger.info("ListenBrainz", "no_recommendations_model", "Brak wyliczonego modelu rekomendacji ListenBrainz", fields = mapOf("reason" to (error.message ?: "unknown")))
            if (error.message?.contains("HTTP 404") == true) null else throw error
        } ?: return emptyList()
        val mbids = mbidsArray.mapNotNull { it.jsonObject["recording_mbid"]?.jsonPrimitive?.contentOrNull }
        return lookupMetadata(mbids)
    }

    private suspend fun fetchUserPlaylists(user: String): List<Playlist> {
        if (user.isBlank()) return emptyList()
        val playlists = fetchPlaylistsJson(user, "https://api.listenbrainz.org/1/user/${userPathSegment(user)}/playlists") ?: return emptyList()
        return playlists.mapNotNull { item ->
            val playlist = item.jsonObject["playlist"]?.jsonObject ?: return@mapNotNull null
            val identifier = playlist["identifier"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val mbid = identifier.substringAfterLast('/')
            val title = playlist["title"]?.jsonPrimitive?.contentOrNull ?: "Playlista"
            Playlist(id = mbid, name = title, description = "", tracks = emptyList(), editable = apiToken().isNotBlank())
        }
    }

    /** Automatycznie generowane przez ListenBrainz playlisty ("troi-bot") — odpowiednik
        Spotify Daily Mix/Discover Weekly/Year in Review. Endpoint zwraca też dziesiątki
        historycznych wpisów (poprzednie tygodnie, roczne podsumowania) — nie ucinamy ich, tylko
        sortujemy od najnowszych; Home ujawnia je stopniowo przy przewijaniu tym samym
        mechanizmem, który już działa dla playlist Spotify (INITIAL_RECOMMENDATIONS_COUNT /
        RECOMMENDATIONS_PAGE_SIZE), więc świeże playlisty są widoczne od razu, a starsze —
        dalej na liście. */
    private suspend fun fetchGeneratedPlaylists(user: String): List<Playlist> {
        if (user.isBlank()) return emptyList()
        val playlists = fetchPlaylistsJson(user, "https://api.listenbrainz.org/1/user/${userPathSegment(user)}/playlists/createdfor?count=100") ?: return emptyList()
        return playlists.mapNotNull { item ->
            val playlist = item.jsonObject["playlist"]?.jsonObject ?: return@mapNotNull null
            val identifier = playlist["identifier"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val mbid = identifier.substringAfterLast('/')
            val title = playlist["title"]?.jsonPrimitive?.contentOrNull ?: "Playlista"
            val date = playlist["date"]?.jsonPrimitive?.contentOrNull ?: ""
            date to Playlist(id = mbid, name = title, description = "", tracks = emptyList())
        }.sortedByDescending { it.first }.map { it.second }
    }

    private suspend fun fetchPlaylistsJson(user: String, url: String): JsonArray? = runCatching {
        val response = httpGet(url)
        check(response.isNotBlank()) { "ListenBrainz zwrócił pustą odpowiedź playlist" }
        json.parseToJsonElement(response).jsonObject["playlists"] as? JsonArray
            ?: error("Odpowiedź ListenBrainz nie zawiera listy playlist")
    }.getOrElse { error ->
        if (error is CancellationException) throw error
        logger.warn("ListenBrainz", "playlists_unavailable", "Nie udało się pobrać playlist ListenBrainz", fields = mapOf("user" to user, "reason" to (error.message ?: "unknown")))
        throw error
    }

    /** Batch lookup metadanych po MBID nagrania — kształt odpowiedzi ListenBrainz różni się od
        MusicBrainz search (`artist.artists[].name`, nie `artist-credit[].artist.name`), więc ten
        parser jest specyficzny dla ListenBrainz i nie jest dzielony z [MusicBrainzRepository]. */
    private suspend fun lookupMetadata(mbids: List<String>): List<Track> {
        if (mbids.isEmpty()) return emptyList()
        val tracks = mutableListOf<Track>()
        mbids.distinct().chunked(50).forEach { chunk ->
            val response = try {
                httpGet("https://api.listenbrainz.org/1/metadata/recording/?recording_mbids=${chunk.joinToString(",")}&inc=artist+release")
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                logger.warn("ListenBrainz", "metadata_lookup_failed", "Nie udało się dociągnąć metadanych nagrań", fields = mapOf("reason" to (error.message ?: "unknown")))
                throw error
            }
            tracks += parseMetadataLookup(response, chunk)
        }
        return tracks
    }

    /** Jeden wpis polubienia sparsowany z `get-feedback`, przed dociągnięciem czasu trwania. */
    internal data class FeedbackEntry(
        val id: String,
        /** true = `id` to MBID (można dociągnąć metadane); false = tylko MSID z MessyBrainz. */
        val hasMbid: Boolean,
        val title: String,
        val artist: String,
        val album: String,
        val artistMbid: String?,
    )

    /** Jedna strona `get-feedback`: wpisy + dane potrzebne do decyzji o kolejnej stronie. */
    internal data class FeedbackPage(
        val entries: List<FeedbackEntry>,
        /** Liczba elementów w tablicy `feedback` — także tych pominiętych przy parsowaniu,
            bo offset kolejnej strony musi się zgadzać z tym, co zwróciło API. */
        val entriesOnPage: Int,
        val totalCount: Int?,
    )

    internal companion object {
        /**
         * MBID wykonawcy z wyników wyszukiwania. Sam wykonawca wystarcza: tytuły bywają inne
         * („- Remastered”, „(feat. …)”), a radio i tak liczy się od wykonawcy. Zgodny sam tytuł
         * to ostateczność, bo może należeć do kogoś innego.
         */
        fun artistMbidFrom(found: List<Track>, artist: String, title: String): String? {
            val known = found.filter { it.artistMbid != null }
            fun Track.byArtist() = artists.firstOrNull().equals(artist, ignoreCase = true)
            fun Track.sameTitle() = this.title.equals(title, ignoreCase = true)
            return (known.firstOrNull { it.byArtist() && it.sameTitle() }
                ?: known.firstOrNull { it.byArtist() }
                ?: known.firstOrNull { it.sameTitle() })?.artistMbid
        }

        const val SyntheticRecommendationsId = "listenbrainz-recommendations"
        /** 100 wpisów na stronę — 200 stron to 20 000 polubień, znacznie powyżej realnych bibliotek. */
        const val MAX_FEEDBACK_PAGES = 200
        const val FEEDBACK_PAGE_SIZE = 100

        /** Timeout dla `playlist/search` — zweryfikowane curlem 19.09.2026: gdy ten endpoint
            odpowiada, robi to w 1-2 s; długie oczekiwanie oznacza martwe połączenie. */
        const val PlaylistSearchTimeoutMs = 5_000
        /** Prefiks `Track.id` polubień, które mają tylko MSID (MessyBrainz), nie MBID. */
        const val MsidIdPrefix = "msid:"
        val MbidRegex = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        private val parserJson = Json { ignoreUnknownKeys = true }

        /** `null`, gdy odpowiedź nie dotyczy [id] — wtedy nie wiadomo, czy utwór jest polubiony. */
        fun parseLiked(body: String, id: String): Boolean? {
            val feedback = (parserJson.parseToJsonElement(body) as? JsonObject)?.get("feedback") as? JsonArray ?: return null
            val field = if (id.startsWith(MsidIdPrefix)) "recording_msid" else "recording_mbid"
            return feedback.filterIsInstance<JsonObject>()
                .firstOrNull { it[field]?.jsonPrimitive?.contentOrNull == id.removePrefix(MsidIdPrefix) }
                ?.get("score")?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.let { it == 1 }
        }

        /**
         * Parser `playlist/search`. Kształt jest ten sam co w `user/{u}/playlists`
         * (`playlists[].playlist` z `identifier`/`title`), więc mbid wyciągamy z końca URI.
         * Utwory (`track`) w wynikach wyszukiwania przychodzą puste — playlista dociąga je
         * przy otwarciu.
         */
        fun parsePlaylistSearch(body: String): List<Playlist> {
            if (body.isBlank()) return emptyList()
            val root = runCatching { parserJson.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return emptyList()
            val playlists = (root["playlists"] as? JsonArray).orEmpty()
            return playlists.mapNotNull { item ->
                val playlist = (item as? JsonObject)?.get("playlist") as? JsonObject ?: return@mapNotNull null
                val identifier = playlist["identifier"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val title = playlist["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val creator = playlist["creator"]?.jsonPrimitive?.contentOrNull.orEmpty()
                Playlist(
                    id = identifier.substringAfterLast('/'),
                    name = title,
                    description = creator,
                    tracks = emptyList(),
                )
            }
        }

        /**
         * Parsuje jedną stronę `feedback/user/{u}/get-feedback?metadata=true`.
         * Zwraca null, gdy odpowiedzi nie da się użyć (pusta, niepoprawna, bez tablicy
         * `feedback`) — wywołujący przerywa wtedy paginację.
         *
         * Wydzielone z [getLikedTracks], bo właśnie tu wystąpiły wszystkie trzy realne awarie:
         * pusta odpowiedź (204) wysypywała parsowanie, `mbid_mapping` jako jawny JSON null
         * rzucał wyjątek na `.jsonObject`, a wpisy mające tylko `recording_msid` były gubione.
         */
        fun parseFeedbackPage(body: String): FeedbackPage? {
            if (body.isBlank()) return null
            val page = runCatching { parserJson.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
            val feedback = page["feedback"] as? JsonArray ?: return null
            val entries = feedback.mapNotNull { item ->
                val entry = item as? JsonObject ?: return@mapNotNull null
                val mbid = entry["recording_mbid"]?.jsonPrimitive?.contentOrNull
                // Wpisy bez dopasowania w MusicBrainz mają tylko MSID (MessyBrainz) — też są
                // prawidłowymi polubieniami i muszą się pokazać na liście Ulubionych.
                val id = mbid ?: entry["recording_msid"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val metadata = entry["track_metadata"] as? JsonObject ?: return@mapNotNull null
                val title = metadata["track_name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                // mbid_mapping bywa jawnym JSON null (nie brakującym polem) dla wpisów bez
                // dopasowania — .jsonObject rzuca na JsonNull zamiast zwrócić null, stąd `as?`.
                val artistMbid = (metadata["mbid_mapping"] as? JsonObject)?.get("artist_mbids")?.let { it as? JsonArray }
                    ?.firstOrNull()?.jsonPrimitive?.contentOrNull
                FeedbackEntry(
                    id = id,
                    hasMbid = mbid != null,
                    title = title,
                    artist = metadata["artist_name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    album = metadata["release_name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    artistMbid = artistMbid,
                )
            }
            return FeedbackPage(
                entries = entries,
                entriesOnPage = feedback.size,
                totalCount = page["total_count"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(),
            )
        }

        /**
         * Parsuje odpowiedź `metadata/recording/` (batch lookup). Kształt różni się od
         * MusicBrainz search (`artist.artists[].name`, nie `artist-credit[].artist.name`),
         * dlatego to osobny parser. Nieznane MBID-y API po prostu pomija, więc brak klucza
         * jest normalną ścieżką, nie błędem.
         */
        /** Wspólny parser dla JSPF-podobnych odpowiedzi ListenBrainz (`playlist.track[]` i
            `payload.jspf.playlist.track[]` z lb-radio) — obie mają ten sam kształt pojedynczego
            elementu (`identifier`, `title`, `creator`, `duration`), więc wystarczy jeden parser.
            Bez `artistMbid` przycisk "podobne utwory" (getTrackRadio) milczy dla każdego utworu
            z playlisty/radia ListenBrainz — MBID artysty trzeba więc wyciągnąć z rozszerzenia
            `extension["…jspf#track"].additional_metadata.artists[0].artist_mbid`, z fallbackiem
            na `artist_identifiers[0]` (URL `.../artist/<mbid>`). */
        /**
         * Pozycje na serwerze kolejnych utworów z [shown]. [trackFromJspf] pomija wpisy bez tytułu,
         * więc numer wiersza na ekranie bywa mniejszy niż pozycja w playliście. `null`, gdy lista
         * na serwerze jest już inna niż na ekranie.
         */
        fun playlistPositions(body: String, shown: List<Track>): List<Int>? {
            val root = parserJson.parseToJsonElement(body) as? JsonObject ?: return null
            val raw = (root["playlist"] as? JsonObject)?.get("track") as? JsonArray ?: return null
            val visible = raw.mapIndexedNotNull { position, element -> trackFromJspf(element)?.let { position to it.id } }
            return visible.map { it.first }.takeIf { visible.map { it.second } == shown.map(Track::id) }
        }

        fun trackFromJspf(element: kotlinx.serialization.json.JsonElement): Track? {
            val obj = element.jsonObject
            val identifier = (obj["identifier"] as? JsonArray)?.firstOrNull()?.jsonPrimitive?.contentOrNull
                ?: obj["identifier"]?.jsonPrimitive?.contentOrNull
                ?: return null
            val mbid = identifier.substringAfterLast('/')
            val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: return null
            val creator = obj["creator"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val duration = obj["duration"]?.jsonPrimitive?.longOrNull ?: 0L
            val trackExtension = obj["extension"]?.jsonObject
                ?.get("https://musicbrainz.org/doc/jspf#track")?.jsonObject
            val additional = trackExtension?.get("additional_metadata") as? JsonObject
            val artistMbid = additional
                ?.get("artists")?.let { it as? JsonArray }?.firstOrNull()?.jsonObject
                ?.get("artist_mbid")?.jsonPrimitive?.contentOrNull
                ?: (trackExtension?.get("artist_identifiers") as? JsonArray)?.firstOrNull()?.jsonPrimitive?.contentOrNull
                    ?.substringAfterLast('/')
            return Track(
                id = mbid,
                title = title,
                artists = listOfNotNull(creator.takeIf(String::isNotBlank)),
                album = obj["album"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                durationMs = duration,
                imageUrl = coverArtUrl(
                    additional?.get("caa_release_mbid")?.jsonPrimitive?.contentOrNull,
                    additional?.get("caa_id")?.jsonPrimitive?.contentOrNull,
                ),
                artistMbid = artistMbid,
            )
        }

        /**
         * Miniatura 250 px z Cover Art Archive. ListenBrainz podaje `caa_id` tylko wtedy, gdy
         * okładka istnieje, więc tu (inaczej niż w MusicBrainz) nie trafiamy w 404.
         */
        fun coverArtUrl(releaseMbid: String?, caaId: String?): String? =
            if (releaseMbid.isNullOrBlank() || caaId.isNullOrBlank()) null
            else "https://coverartarchive.org/release/$releaseMbid/$caaId-250.jpg"

        fun parseMetadataLookup(body: String, mbids: List<String>): List<Track> {
            if (body.isBlank()) return emptyList()
            val root = runCatching { parserJson.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return emptyList()
            return mbids.mapNotNull { mbid ->
                val entry = root[mbid] as? JsonObject ?: return@mapNotNull null
                val recording = entry["recording"] as? JsonObject ?: return@mapNotNull null
                val name = recording["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val artists = ((entry["artist"] as? JsonObject)?.get("artists") as? JsonArray).orEmpty()
                val release = entry["release"] as? JsonObject
                Track(
                    id = mbid,
                    title = name,
                    artists = artists.mapNotNull { (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull },
                    album = release?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty(),
                    imageUrl = coverArtUrl(
                        release?.get("caa_release_mbid")?.jsonPrimitive?.contentOrNull,
                        release?.get("caa_id")?.jsonPrimitive?.contentOrNull,
                    ),
                    durationMs = recording["length"]?.jsonPrimitive?.longOrNull ?: 0L,
                    artistMbid = (artists.firstOrNull() as? JsonObject)?.get("artist_mbid")?.jsonPrimitive?.contentOrNull,
                )
            }
        }
    }
}

/**
 * Parsuje pole `valid` z `/1/validate-token`. `null` gdy brak pola lub nieparsowalny JSON —
 * to nie jest „token nieprawidłowy” (to byłoby `valid: false`).
 */
internal fun parseValidateTokenValid(body: String): Boolean? =
    runCatching {
        Json { ignoreUnknownKeys = true }
            .parseToJsonElement(body)
            .jsonObject["valid"]
            ?.jsonPrimitive
            ?.booleanOrNull
    }.getOrNull()

