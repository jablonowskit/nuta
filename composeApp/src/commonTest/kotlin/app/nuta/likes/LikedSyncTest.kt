package app.nuta.likes

import app.nuta.core.logging.MemoryLogger
import app.nuta.core.models.SearchResult
import app.nuta.core.models.Track
import app.nuta.data.fake.FakeSpotifyRepository
import app.nuta.domain.SpotifyRepository
import app.nuta.listenbrainz.ListenBrainzRepository
import app.nuta.settings.DataSource
import app.nuta.settings.InMemoryPlaybackSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LikedSyncTest {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val logger = MemoryLogger(now = { "" })
    private val settings = InMemoryPlaybackSettingsStore().apply {
        update { it.copy(listenBrainzUsername = "ala", listenBrainzApiToken = "t", dataSource = DataSource.SPOTIFY) }
    }
    private var stored = ""

    private fun song(id: String, title: String, artist: String = "Kult") = Track(id, title, listOf(artist), "", 1)
    /** MBID wyglądający prawdziwie: mirror rozpoznaje po nim pochodzenie utworu. */
    private fun mbid(n: Int) = "00000000-0000-0000-0000-%012d".format(n)

    private inner class Spotify : SpotifyRepository by FakeSpotifyRepository(logger) {
        val liked = LinkedHashMap<String, Track>()
        /** Polubione, ale brakuje ich na liście — jak przy niepełnej odpowiedzi serwera. */
        val hidden = mutableSetOf<String>()
        var failure: String? = null
        override suspend fun getLikedTracks() = liked.values.filter { it.id !in hidden }
        override suspend fun getCachedLikedTracks() = getLikedTracks()
        override suspend fun isTrackLiked(trackId: String) = trackId in liked
        override suspend fun search(query: String) = SearchResult(emptyList(), emptyList())
        override suspend fun setTrackLiked(track: Track, liked: Boolean) {
            failure?.let { error(it) }
            if (liked) this.liked[track.id] = track else this.liked.remove(track.id)
        }
    }

    private inner class ListenBrainz : ListenBrainzLikes {
        val liked = LinkedHashMap<String, Track>()
        override suspend fun getLikedTracks() = liked.values.toList()
        override suspend fun getCachedLikedTracks() = getLikedTracks()
        override suspend fun isLikedOnServer(id: String) = id in liked
        override suspend fun findRecording(track: Track): String? = null
        override suspend fun setTrackLiked(track: Track, liked: Boolean) {
            if (liked) this.liked[track.id] = track else this.liked.remove(track.id)
        }
    }

    private val spotify = Spotify()
    private val listenBrainz = ListenBrainz()
    private val mbids = mutableMapOf<String, String>()
    private val spotifyIds = mutableMapOf<String, String>()
    private fun links() = LikedLinks({ stored }, { stored = it })
    private var signedIn = true
    private fun sync() = LikedSync(
        scope, settings, links(), logger, listenBrainz,
        lookup = object : TrackLookup {
            override suspend fun recordingMbids(tracks: List<Track>) = mbids.filterKeys { id -> tracks.any { it.id == id } }
            override suspend fun spotifyIds(tracks: List<Track>) =
                spotifyIds.filterKeys { id -> tracks.any { it.id == id } }.mapValues { listOf(it.value) }
        },
        writeGapMs = 0, rateLimitWaitMs = 0,
    ) { spotify.takeIf { signedIn } }

    private fun like(vararg tracks: Track) = tracks.forEach { spotify.liked[it.id] = it }
    private fun likeInListenBrainz(vararg tracks: Track) = tracks.forEach { listenBrainz.liked[it.id] = it }

    private suspend fun LikedSync.plan(): LikedPlan = withTimeout(5_000) {
        check()
        assertIs<LikedSyncState.Preview>(state.first { it is LikedSyncState.Preview || it is LikedSyncState.Failed }).plan
    }

    private suspend fun LikedSync.run(removals: Boolean = true, mirror: Boolean = true): LikedSyncState = withTimeout(5_000) {
        plan()
        apply(removals, mirror)
        state.first { it is LikedSyncState.Done || it is LikedSyncState.Failed }.also { dismiss() }
    }

    private suspend fun eventually(condition: () -> Boolean) = withTimeout(5_000) { while (!condition()) delay(5) }

    @AfterTest
    fun tearDown() = scope.cancel()

    @Test
    fun missingSongsAreAddedBothWaysAndMatchingOnesLinked() = runBlocking {
        like(song("s1", "Arahja"), song("s2", "Baranek"))
        likeInListenBrainz(song(mbid(1), "Arahja (2010 Remaster)", "Kult feat. Kazik"), song(mbid(3), "Polska"))
        mbids["s2"] = mbid(2); spotifyIds[mbid(3)] = "s3"
        val sync = sync()
        val plan = sync.plan()
        assertEquals(listOf("s2") to listOf(mbid(3)), plan.addToListenBrainz.map { it.source.id } to plan.addToSpotify.map { it.source.id })
        assertEquals(2, spotify.liked.size, "samo sprawdzenie niczego nie zapisuje")
        assertEquals(LikedSyncState.Done(2, 0, 0), sync.run())
        assertEquals(setOf("s1", "s2", "s3"), spotify.liked.keys)
        assertEquals(setOf(mbid(1), mbid(2), mbid(3)), listenBrainz.liked.keys)
        assertEquals(0, sync().plan().let { it.additions + it.removals })
    }

    @Test
    fun removalIsCarriedOverOnlyAfterEarlierSync() = runBlocking {
        like(song("s1", "Arahja"), song("s2", "Polska"))
        likeInListenBrainz(song(mbid(1), "Arahja"), song(mbid(2), "Polska"))
        sync().run()
        spotify.liked.remove("s1"); listenBrainz.liked.remove(mbid(2))
        assertEquals(LikedSyncState.Done(0, 2, 0), sync().run())
        assertTrue(spotify.liked.isEmpty() && listenBrainz.liked.isEmpty())
    }

    @Test
    fun songMissingFromListButStillLikedIsNotRemoved() = runBlocking {
        like(song("s1", "Arahja")); likeInListenBrainz(song(mbid(1), "Arahja"))
        sync().run()
        spotify.hidden += "s1"
        assertEquals(LikedSyncState.Done(0, 0, 0), sync().run())
        assertTrue(mbid(1) in listenBrainz.liked)
    }

    @Test
    fun skippedRemovalsStayPendingAndSongDoesNotComeBack() = runBlocking {
        like(song("s1", "Arahja")); likeInListenBrainz(song(mbid(1), "Arahja"))
        sync().run()
        spotify.liked.clear(); spotifyIds[mbid(1)] = "s1"
        sync().run(removals = false)
        assertTrue(spotify.liked.isEmpty())
        assertEquals(1, sync().plan().removals)
    }

    @Test
    fun manyRemovalsAreSuspicious() = runBlocking {
        repeat(10) { like(song("s$it", "Piosenka $it")); likeInListenBrainz(song(mbid(it), "Piosenka $it")) }
        sync().run()
        spotify.liked.clear()
        assertTrue(sync().plan().removalsSuspicious)
    }

    @Test
    fun sameSongLikedOnTwoAlbumsSurvivesUnlikingOne() = runBlocking {
        like(song("s1", "Arahja"), song("s2", "Arahja")); likeInListenBrainz(song(mbid(1), "Arahja"))
        sync().run()
        spotify.liked.remove("s1")
        assertEquals(0, sync().plan().let { it.additions + it.removals })
    }

    @Test
    fun repeatedFailureStopsAndNextRunContinues() = runBlocking {
        repeat(5) { likeInListenBrainz(song(mbid(it), "Piosenka $it")); spotifyIds[mbid(it)] = "s$it" }
        spotify.failure = "Spotify GraphQL HTTP 500"
        assertIs<LikedSyncState.Failed>(sync().run())
        spotify.failure = null
        assertEquals(LikedSyncState.Done(5, 0, 0), sync().run())
    }

    @Test
    fun heartIsMirroredOnlyAfterSyncAndCanBeTurnedOff() = runBlocking {
        val sync = sync()
        mbids["s1"] = mbid(1)
        sync.mirror(song("s1", "Arahja"), true)
        delay(50)
        assertTrue(listenBrainz.liked.isEmpty())
        sync.run()
        like(song("s1", "Arahja"))
        sync.mirror(song("s1", "Arahja"), true)
        eventually { mbid(1) in listenBrainz.liked && "s1\t${mbid(1)}" in stored }
        spotify.liked.clear()
        sync.mirror(song("s1", "Arahja"), false)
        eventually { listenBrainz.liked.isEmpty() && "s1" !in stored }
        sync.run(mirror = false)
        sync.mirror(song("s1", "Arahja"), true)
        delay(50)
        assertTrue(listenBrainz.liked.isEmpty())
    }

    @Test
    fun failedMirroredUnlikeIsFinishedByNextSync() = runBlocking {
        settings.update { it.copy(dataSource = DataSource.LISTENBRAINZ) }
        like(song("s1", "Arahja")); likeInListenBrainz(song(mbid(1), "Arahja"))
        val sync = sync()
        sync.run()
        signedIn = false
        listenBrainz.liked.clear()
        sync.mirror(song(mbid(1), "Arahja"), false)
        delay(50)
        signedIn = true
        assertEquals(LikedSyncState.Done(0, 1, 0), sync.run())
        assertTrue(spotify.liked.isEmpty())
    }

    @Test
    fun missingLoginIsReported() = runBlocking {
        signedIn = false
        val sync = sync()
        sync.check()
        val state = withTimeout(5_000) { sync.state.first { it is LikedSyncState.Failed } }
        assertEquals(LikedSyncState.Failed(LikedSyncError.SPOTIFY_LOGIN), state)
    }

    @Test
    fun linksBelongToOneListenBrainzAccount() {
        links().update("ala", mirror = true) { setOf(LikedLink("s", "l")) }
        assertEquals(1, links().all("ala").size)
        assertTrue(links().all("ola").isEmpty())
        assertFalse(links().mirrors("ola"))
    }

    @Test
    fun titlesIgnoreEditionAndGuestsButNotVersion() {
        assertEquals("Get Lucky", plainTitle("Get Lucky (feat. Pharrell Williams and Nile Rodgers)"))
        assertEquals("Red Right Hand", plainTitle("Red Right Hand - 2011 Remastered Version"))
        assertEquals(titleKey("One - Live"), titleKey("One (Live)"))
        assertFalse(titleKey("One") == titleKey("One (Live)"))
        assertFalse(titleKey("Frozen") == titleKey("Frozen - Extended Club Mix"))
        assertTrue(sameSong(song("a", "Red Right Hand", "Nick Cave & The Bad Seeds"), song("b", "Red Right Hand", "Nick Cave and the Bad Seeds")))
    }

    /** Kształty odpowiedzi labs.api.listenbrainz.org sprawdzone 25.12.2026. */
    @Test
    fun labsResponsesAreMatchedByEchoedArguments() = runBlocking {
        val labs = LabsTrackLookup { url, _ ->
            if ("acr-lookup" in url) """[{"index":1,"artist_credit_arg":"Kult","recording_arg":"Polska","artist_credit_name":"Kult","recording_name":"Polska","recording_mbid":"m2"},
                {"index":0,"artist_credit_arg":"Kult","recording_arg":"Arahja","artist_credit_name":"Kult","recording_name":"Zupełnie inna","recording_mbid":"m1"}]"""
            else """[{"recording_mbid":null,"artist_name":"Kult","release_name":"","track_name":"Arahja","spotify_track_ids":["x","y"]},
                {"recording_mbid":null,"artist_name":"Kult","release_name":"","track_name":"Polska","spotify_track_ids":[]}]"""
        }
        val tracks = listOf(song("a", "Arahja"), song("b", "Polska"))
        assertEquals(mapOf("b" to "m2"), labs.recordingMbids(tracks))
        assertEquals(mapOf("a" to listOf("x", "y")), labs.spotifyIds(tracks))
    }

    @Test
    fun likedStateNeedsAnswerAboutThatRecording() {
        val body = """{"feedback":[{"created":null,"recording_mbid":"a","recording_msid":null,"score":1},{"created":null,"recording_mbid":"b","recording_msid":null,"score":-1}]}"""
        assertEquals(true, ListenBrainzRepository.parseLiked(body, "a"))
        assertEquals(false, ListenBrainzRepository.parseLiked(body, "b"))
        assertNull(ListenBrainzRepository.parseLiked(body, "c"))
    }
}
