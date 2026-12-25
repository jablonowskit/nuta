package app.nuta.player

import app.nuta.core.logging.NutaLogger
import app.nuta.core.models.PlayerState
import app.nuta.core.models.Track
import app.nuta.domain.AudioPlayer
import app.nuta.domain.SpotifyRepository
import app.nuta.settings.DataSource
import app.nuta.settings.PlaybackSettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Stan przycisku ♬+. */
data class SimilarState(
    val active: Boolean = false,
    val loading: Boolean = false,
    /** Ile utworów przyniosła pierwsza porcja; null = jeszcze jej nie było. */
    val added: Int? = null,
    val error: String? = null,
)

/**
 * Tryb podobnych (♬+), jedyne miejsce, które samo dokłada utwory do kolejki: pierwszą porcję od
 * razu po włączeniu, następne przy ≤[Threshold] pozostałych. Podobne liczy się od kilku utworów
 * kolejki naraz (patrz [seeds]).
 *
 * Działa poza UI, tak jak [SleepTimer]: efekty Compose nie dostają klatek przy wygaszonym
 * ekranie, a szukanie bywa długie i nie może zginąć razem z ekranem.
 */
class QueueContinuation(
    private val settings: PlaybackSettingsStore,
    /** Getter, bo repozytorium zmienia się z sesją Spotify i źródłem danych. */
    private val repository: () -> SpotifyRepository?,
    private val logger: NutaLogger,
    private val finder: SimilarFinder = LabsSimilarFinder(),
) {
    private val similar = MutableStateFlow(SimilarState())
    val state: StateFlow<SimilarState> = similar.asStateFlow()

    /** Dołożone przez nas — nie mają pierwszeństwa jako wzór, żeby kolejka nie odpływała od wyboru użytkownika. */
    private var suggested = emptySet<String>()

    fun setSimilarMode(on: Boolean) {
        similar.value = if (on) SimilarState(active = true, loading = true) else SimilarState()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun attach(players: Flow<AudioPlayer?>, scope: CoroutineScope) {
        scope.launch {
            players.collectLatest { player ->
                player ?: return@collectLatest
                combine(player.state, similar) { state, mode ->
                    Trigger(state.currentIndex, state.queue.size, state.currentTrack?.id, mode.active, first = mode.active && mode.added == null)
                }
                    .distinctUntilChanged()
                    // conflate, nie collectLatest: przełączenie utworu nie przerywa trwającego szukania
                    .conflate()
                    .collect { extendIfNeeded(player) }
            }
        }
    }

    private data class Trigger(val index: Int, val size: Int, val trackId: String?, val active: Boolean, val first: Boolean)

    /** Czyta stan na żywo, nie z wyzwalacza: ten mógł powstać w połowie poprzedniego dokładania. */
    private suspend fun extendIfNeeded(player: AudioPlayer) {
        val mode = similar.value
        val before = player.state.value
        if (!mode.active) return
        if (before.queue.isEmpty()) {
            // pusta kolejka kończy tryb podobnych — nie ma od czego szukać
            similar.value = SimilarState()
            return
        }
        val current = before.currentTrack ?: return
        if (mode.added == null) suggested = emptySet()
        else if (before.queue.size - 1 - before.currentIndex > Threshold) return
        updateActive { it.copy(loading = true) }
        val found = try {
            findSimilar(seeds(before, suggested), before.queue)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logger.warn(
                "QueueContinuation", "similar_failed", "Nie udało się znaleźć podobnych utworów",
                fields = mapOf("reason" to (error.message ?: error::class.simpleName.orEmpty())),
            )
            similar.update {
                when {
                    !it.active -> it
                    it.added == null -> SimilarState(error = error.message.orEmpty())
                    else -> it.copy(loading = false)
                }
            }
            return
        }
        if (!similar.value.active) return
        val queue = player.state.value.queue
        // W międzyczasie włączono coś innego: ta porcja już nie pasuje, zmiana kolejki uruchomi następną.
        if (queue.none { it.id == current.id }) return
        val known = queue.mapTo(mutableSetOf()) { it.id }
        val additions = found.filter { known.add(it.id) }
        suggested = suggested + additions.map { it.id }
        if (additions.isNotEmpty()) player.appendToQueue(additions)
        updateActive { it.copy(loading = false, added = it.added ?: additions.size) }
        logger.info(
            "QueueContinuation", "similar_added", "Dołożono podobne utwory do kolejki",
            fields = mapOf("seed" to current.title, "added" to additions.size.toString()),
        )
    }

    private fun updateActive(change: (SimilarState) -> SimilarState) = similar.update { if (it.active) change(it) else it }

    /** Najpierw podobieństwo utworów; radio repozytorium dopełnia, gdy ListenBrainz ich nie zna albo nie odpowiada. */
    private suspend fun findSimilar(seeds: List<Track>, queue: List<Track>): List<Track> {
        val spotifyIds = settings.settings.value.dataSource != DataSource.LISTENBRAINZ
        val found = try {
            finder.find(seeds, queue, spotifyIds)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            logger.warn("QueueContinuation", "finder_failed", "Podobieństwo utworów niedostępne", fields = mapOf("reason" to (error.message ?: "unknown").take(200)))
            emptyList()
        }
        if (found.size >= EnoughFound) return found
        val known = (queue + found).mapTo(mutableSetOf()) { it.id }
        val radio = try {
            repository()?.getTrackRadio(seeds.first()).orEmpty().filter { known.add(it.id) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (found.isEmpty()) throw error
            emptyList()
        }
        return (found + radio).also { check(it.isNotEmpty()) { "brak podobnych do „${seeds.first().title}”" } }
    }

    internal companion object {
        const val Threshold = 3
        const val MaxSeeds = 5
        const val EnoughFound = 5

        /** Bieżący utwór i najbliższe mu w kolejce; najpierw te, które wybrał użytkownik. */
        fun seeds(state: PlayerState, suggested: Set<String>): List<Track> {
            val current = state.currentTrack ?: return emptyList()
            val others = state.queue.withIndex()
                .sortedWith(compareBy({ it.value.id in suggested }, { kotlin.math.abs(it.index - state.currentIndex) }))
                .map { it.value }
            return (listOf(current) + others).distinctBy { it.id }.take(MaxSeeds)
        }
    }
}
