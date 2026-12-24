package app.nuta.listenbrainz

import app.nuta.core.models.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlaylistPositionsTest {
    private fun entry(id: String, title: String? = id) =
        """{"identifier":["https://musicbrainz.org/recording/$id"]${title?.let { ""","title":"$it"""" }.orEmpty()}}"""

    private fun body(vararg entries: String) = """{"playlist":{"track":[${entries.joinToString(",")}]}}"""
    private fun shown(vararg ids: String) = ids.map { Track(it, it, emptyList(), "", 0) }

    @Test
    fun skippedEntriesShiftServerPositions() {
        val positions = ListenBrainzRepository.playlistPositions(body(entry("a"), entry("x", null), entry("b")), shown("a", "b"))
        assertEquals(listOf(0, 2), positions)
    }

    @Test
    fun repeatedTrackKeepsBothPositions() {
        val positions = ListenBrainzRepository.playlistPositions(body(entry("a"), entry("b"), entry("a")), shown("a", "b", "a"))
        assertEquals(listOf(0, 1, 2), positions)
    }

    @Test
    fun changedPlaylistIsRejected() {
        assertNull(ListenBrainzRepository.playlistPositions(body(entry("b"), entry("a")), shown("a", "b")))
        assertNull(ListenBrainzRepository.playlistPositions(body(entry("a")), shown("a", "b")))
    }
}
