package app.nuta.likes

import app.nuta.core.logging.NutaLogger
import app.nuta.core.models.Track
import app.nuta.domain.SpotifyRepository
import app.nuta.listenbrainz.ListenBrainzRepository
import app.nuta.net.httpStatus
import app.nuta.settings.DataSource
import app.nuta.settings.PlaybackSettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Strona ListenBrainz; osobny interfejs, bo synchronizacja potrzebuje pytań, których Spotify nie ma. */
interface ListenBrainzLikes {
    suspend fun getLikedTracks(): List<Track>
    suspend fun getCachedLikedTracks(): List<Track>
    suspend fun setTrackLiked(track: Track, liked: Boolean)
    /** Świeżo z serwera, z pominięciem pamięci podręcznej. */
    suspend fun isLikedOnServer(id: String): Boolean
    suspend fun findRecording(track: Track): String?
}

sealed interface LikedSyncState {
    data object Idle : LikedSyncState
    data object Checking : LikedSyncState
    data class Preview(val plan: LikedPlan) : LikedSyncState
    data class Applying(val done: Int, val total: Int) : LikedSyncState
    data class Done(val added: Int, val removed: Int, val failed: Int) : LikedSyncState
    data class Failed(val reason: LikedSyncError, val message: String = "") : LikedSyncState
}

enum class LikedSyncError { SPOTIFY_LOGIN, LISTENBRAINZ_LOGIN, OTHER }

/**
 * Wyrównuje ulubione Spotify i ListenBrainz. [check] tylko czyta i układa plan, zapisuje dopiero
 * [apply] po zgodzie użytkownika. Żyje poza UI, więc zamknięcie okna nie przerywa zapisu, a każdy
 * krok od razu trafia do [links] — przerwaną synchronizację można po prostu uruchomić jeszcze raz.
 */
class LikedSync(
    private val scope: CoroutineScope,
    private val settings: PlaybackSettingsStore,
    private val links: LikedLinks,
    private val logger: NutaLogger,
    private val listenBrainz: ListenBrainzLikes,
    private val lookup: TrackLookup = LabsTrackLookup(),
    /** Odstęp między zapisami: ListenBrainz pozwala na 30 żądań w 10 s. */
    private val writeGapMs: Long = 400,
    private val rateLimitWaitMs: Long = 10_000,
    /** `null` = brak sesji Spotify. */
    private val spotify: suspend () -> SpotifyRepository?,
) {
    private val _state = MutableStateFlow<LikedSyncState>(LikedSyncState.Idle)
    val state: StateFlow<LikedSyncState> = _state.asStateFlow()
    /** Serduszko i synchronizacja nie mogą zmieniać tych samych list naraz. */
    private val writes = Mutex()
    private var checking: Job? = null

    private fun username() = settings.settings.value.listenBrainzUsername.trim()

    /** Czy serduszko zapisuje w obu usługach; przed pierwszą synchronizacją proponujemy „tak”. */
    fun mirrorChoice(): Boolean = links.all(username()).isEmpty() || links.mirrors(username())

    fun check() {
        if (_state.value is LikedSyncState.Applying || _state.value is LikedSyncState.Checking) return
        _state.value = LikedSyncState.Checking
        checking = scope.launch {
            _state.value = try {
                buildPlan()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failed("check_failed", error)
            }
        }
    }

    /** Zamknięcie okna: przerywa sprawdzanie i porzuca plan, ale nie trwający zapis. */
    fun dismiss() {
        if (_state.value is LikedSyncState.Applying) return
        checking?.cancel()
        _state.value = LikedSyncState.Idle
    }

    private suspend fun buildPlan(): LikedSyncState {
        val user = username()
        if (user.isBlank() || settings.settings.value.listenBrainzApiToken.isBlank()) return LikedSyncState.Failed(LikedSyncError.LISTENBRAINZ_LOGIN)
        val spotify = spotify() ?: return LikedSyncState.Failed(LikedSyncError.SPOTIFY_LOGIN)
        val (inSpotify, inListenBrainz) = coroutineScope {
            val first = async { spotify.getLikedTracks() }
            val second = async { listenBrainz.getLikedTracks() }
            first.await() to second.await()
        }
        val known = links.all(user)
        val diff = diffLikes(inSpotify, inListenBrainz, known)
        val (mbids, spotifyIds) = coroutineScope {
            val first = async {
                resolve(diff.onlySpotify, lookup.recordingMbids(diff.onlySpotify)) { listenBrainz.findRecording(it.copy(title = plainTitle(it.title))) }
            }
            val second = async {
                resolve(diff.onlyListenBrainz, lookup.spotifyIds(diff.onlyListenBrainz)) { findInSpotify(spotify, it)?.let(::listOf) }
            }
            first.await() to second.await()
        }
        // Zapisane inaczej w obu usługach, ale wyszukiwanie wskazało wpis, który już tam jest.
        val spotifyLiked = inSpotify.mapTo(HashSet()) { it.id }
        val listenBrainzLiked = inListenBrainz.mapTo(HashSet()) { it.id }
        val found = mbids.filterValues { it in listenBrainzLiked }.mapTo(LinkedHashSet()) { LikedLink(it.key, it.value) }
        spotifyIds.forEach { (mbid, ids) -> ids.firstOrNull { it in spotifyLiked }?.let { found += LikedLink(it, mbid) } }
        val pairedSpotify = found.mapTo(HashSet()) { it.spotifyId }
        val pairedListenBrainz = found.mapTo(HashSet()) { it.listenBrainzId }
        val onlySpotify = diff.onlySpotify.filter { it.id !in pairedSpotify }
        val onlyListenBrainz = diff.onlyListenBrainz.filter { it.id !in pairedListenBrainz }
        val plan = LikedPlan(
            links = diff.links + found,
            addToSpotify = onlyListenBrainz.mapNotNull { track -> spotifyIds[track.id]?.let { LikedAddition(track, track.copy(id = it.first())) } },
            addToListenBrainz = onlySpotify.mapNotNull { track -> mbids[track.id]?.let { LikedAddition(track, track.copy(id = it)) } },
            removeFromSpotify = diff.removeFromSpotify.filter { it.track.id !in pairedSpotify },
            removeFromListenBrainz = diff.removeFromListenBrainz.filter { it.track.id !in pairedListenBrainz },
            unmatched = onlySpotify.filter { it.id !in mbids } + onlyListenBrainz.filter { it.id !in spotifyIds },
        )
        logger.info("LikedSync", "plan_ready", "Porównano ulubione", fields = mapOf(
            "spotify" to inSpotify.size.toString(), "listenBrainz" to inListenBrainz.size.toString(),
            "addToSpotify" to plan.addToSpotify.size.toString(), "addToListenBrainz" to plan.addToListenBrainz.size.toString(),
            "removals" to plan.removals.toString(), "unmatched" to plan.unmatched.size.toString(),
        ))
        return LikedSyncState.Preview(plan.copy(removalsSuspicious = plan.removals > maxOf(MinRemovalLimit, known.size / 10)))
    }

    /** Czego nie ma w mapowaniu zbiorczym, tego szukamy pojedynczo — z limitem, bo każde trwa sekundę lub dwie. */
    private suspend fun <T : Any> resolve(tracks: List<Track>, bulk: Map<String, T>, single: suspend (Track) -> T?): Map<String, T> {
        val result = bulk.toMutableMap()
        for (track in tracks.filter { it.id !in bulk && it.artists.isNotEmpty() }.take(MaxSingleLookups)) {
            try {
                single(track)?.let { result[track.id] = it }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn("LikedSync", "lookup_failed", "Nie udało się wyszukać utworu", fields = mapOf("reason" to (error.message ?: "unknown").take(120)))
                break
            }
        }
        return result
    }

    private suspend fun findInSpotify(spotify: SpotifyRepository, track: Track): String? =
        spotify.search("${plainTitle(track.title)} ${track.artists.first()}").tracks.firstOrNull { sameSong(track, it) }?.id

    /** [withRemovals] = false zostawia usunięcia do następnego razu; te utwory nie wracają też na drugą stronę. */
    fun apply(withRemovals: Boolean, mirror: Boolean) {
        val plan = (_state.value as? LikedSyncState.Preview)?.plan ?: return
        val total = plan.additions + if (withRemovals) plan.removals else 0
        _state.value = LikedSyncState.Applying(0, total)
        scope.launch {
            _state.value = try {
                writes.withLock { write(plan, withRemovals, mirror, total) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failed("apply_failed", error)
            }
        }
    }

    private suspend fun write(plan: LikedPlan, withRemovals: Boolean, mirror: Boolean, total: Int): LikedSyncState {
        val user = username()
        val spotify = spotify() ?: return LikedSyncState.Failed(LikedSyncError.SPOTIFY_LOGIN)
        // Nieprzeniesione usunięcia muszą zostać zapamiętane, inaczej następnym razem wyglądałyby na nowe polubienia.
        val pending = plan.removeFromSpotify.flatMap { r -> r.counterparts.map { LikedLink(r.track.id, it) } } +
            plan.removeFromListenBrainz.flatMap { r -> r.counterparts.map { LikedLink(it, r.track.id) } }
        links.update(user, mirror) { plan.links + pending }
        var done = 0; var added = 0; var removed = 0; var failed = 0; var failuresInRow = 0
        suspend fun step(action: suspend () -> Unit): Boolean {
            val ok = try {
                patiently(action)
                failuresInRow = 0
                true
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failed++
                logger.warn("LikedSync", "write_failed", "Nie udało się zapisać ulubionego", fields = mapOf("reason" to (error.message ?: "unknown").take(120)))
                // Brak sieci albo odrzucona sesja: reszta też się nie uda.
                if (++failuresInRow >= MaxFailuresInRow) throw error
                false
            }
            _state.value = LikedSyncState.Applying(++done, total)
            delay(writeGapMs)
            return ok
        }
        if (withRemovals) {
            // Lista z serwera bywa niepełna, więc przed usunięciem pytamy wprost, czy polubienia naprawdę nie ma.
            plan.removeFromSpotify.forEach { removal ->
                step {
                    if (removal.counterparts.none { listenBrainz.isLikedOnServer(it) }) {
                        spotify.setTrackLiked(removal.track, false)
                        links.update(user) { all -> all.filterTo(LinkedHashSet()) { it.spotifyId != removal.track.id } }
                        removed++
                    }
                }
            }
            plan.removeFromListenBrainz.forEach { removal ->
                step {
                    if (removal.counterparts.none { spotify.isTrackLiked(it) }) {
                        listenBrainz.setTrackLiked(removal.track, false)
                        links.update(user) { all -> all.filterTo(LinkedHashSet()) { it.listenBrainzId != removal.track.id } }
                        removed++
                    }
                }
            }
        }
        // Obie listy są od najnowszych — dodajemy od najstarszych, żeby kolejność się zgadzała.
        plan.addToSpotify.asReversed().forEach { addition ->
            if (step { spotify.setTrackLiked(addition.target, true) }) {
                added++
                links.update(user) { it + LikedLink(addition.target.id, addition.source.id) }
            }
        }
        plan.addToListenBrainz.asReversed().forEach { addition ->
            if (step { listenBrainz.setTrackLiked(addition.target, true) }) {
                added++
                links.update(user) { it + LikedLink(addition.source.id, addition.target.id) }
            }
        }
        logger.info("LikedSync", "sync_completed", "Zsynchronizowano ulubione", fields = mapOf("added" to added.toString(), "removed" to removed.toString(), "failed" to failed.toString()))
        return LikedSyncState.Done(added, removed, failed)
    }

    private suspend fun patiently(action: suspend () -> Unit) {
        repeat(RateLimitRetries) {
            try {
                return action()
            } catch (error: Exception) {
                if (error is CancellationException || httpStatus(error) != 429) throw error
                delay(rateLimitWaitMs)
            }
        }
        action()
    }

    /**
     * Serduszko kliknięte w aktywnej usłudze — to samo w drugiej, w tle. Nieudane polubienie
     * dogoni następna synchronizacja, a nieudane cofnięcie też, bo para zostaje w [links].
     */
    fun mirror(track: Track, liked: Boolean) {
        val user = username()
        if (!links.mirrors(user)) return
        val toSpotify = settings.settings.value.dataSource == DataSource.LISTENBRAINZ
        scope.launch {
            try {
                writes.withLock { mirrorNow(user, track, liked, toSpotify) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logger.warn("LikedSync", "mirror_failed", "Nie zapisano serduszka w drugiej usłudze", fields = mapOf("reason" to (error.message ?: "unknown").take(120)))
            }
        }
    }

    private suspend fun mirrorNow(user: String, track: Track, liked: Boolean, toSpotify: Boolean) {
        val spotify = spotify() ?: error("Brak sesji Spotify")
        val fromListenBrainz = track.id.startsWith(ListenBrainzRepository.MsidIdPrefix) || ListenBrainzRepository.MbidRegex.matches(track.id)
        // Kolejka sprzed zmiany źródła: utwór ma jeszcze identyfikator Spotify.
        if (toSpotify && !fromListenBrainz) return patiently { spotify.setTrackLiked(track, liked) }
        fun link(other: String) = if (toSpotify) LikedLink(other, track.id) else LikedLink(track.id, other)
        fun LikedLink.mine() = if (toSpotify) listenBrainzId else spotifyId
        fun LikedLink.other() = if (toSpotify) spotifyId else listenBrainzId
        val cached = if (toSpotify) spotify.getCachedLikedTracks() else listenBrainz.getCachedLikedTracks()
        val known = links.all(user).filter { it.mine() == track.id }.map { it.other() } + cached.filter { sameSong(track, it) }.map { it.id }
        val others = known.distinct().ifEmpty {
            listOfNotNull(
                if (toSpotify) lookup.spotifyIds(listOf(track))[track.id]?.first() ?: findInSpotify(spotify, track)
                else lookup.recordingMbids(listOf(track))[track.id] ?: listenBrainz.findRecording(track.copy(title = plainTitle(track.title))),
            )
        }.ifEmpty { error("Brak odpowiednika w drugiej usłudze") }
        // Przy polubieniu zapomina dawną parę (nieudany zapis ma wyglądać na nowe polubienie, nie na usunięcie),
        // a przy cofaniu odwrotnie: zapamiętuje ją przed próbą.
        links.update(user) { all ->
            val rest = all.filterTo(LinkedHashSet()) { it.mine() != track.id }
            if (liked) rest else rest + others.map(::link)
        }
        suspend fun set(id: String) = patiently {
            if (toSpotify) spotify.setTrackLiked(track.copy(id = id), liked) else listenBrainz.setTrackLiked(track.copy(id = id), liked)
        }
        if (liked) {
            set(others.first())
            links.update(user) { it + link(others.first()) }
        } else {
            others.forEach { set(it) }
            links.update(user) { all -> all.filterTo(LinkedHashSet()) { it.mine() != track.id && it.other() !in others } }
        }
        logger.info("LikedSync", "mirror_completed", "Zapisano serduszko w obu usługach", fields = mapOf("liked" to liked.toString()))
    }

    private fun failed(event: String, error: Exception): LikedSyncState {
        logger.warn("LikedSync", event, "Synchronizacja ulubionych nie powiodła się", fields = mapOf("reason" to (error.message ?: "unknown").take(120)))
        return LikedSyncState.Failed(LikedSyncError.OTHER, error.message.orEmpty().take(200))
    }

    private companion object {
        const val MaxSingleLookups = 40
        const val MinRemovalLimit = 3
        const val MaxFailuresInRow = 3
        const val RateLimitRetries = 3
    }
}
