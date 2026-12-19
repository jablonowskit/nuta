package app.nuta.search

import app.nuta.core.models.Track
import kotlin.test.Test
import kotlin.test.assertEquals

class TrackSearchFilterTest {
    private fun track(id: String, title: String, artist: String) = Track(
        id = id,
        title = title,
        artists = listOf(artist),
        album = "",
        durationMs = 0L,
    )

    private val bandTrack = track("1", "Aghast I Stare", "Red Right Hand")
    private val song = track("2", "Red Right Hand", "Nick Cave & the Bad Seeds")
    private val haddaway = track("3", "What Is Love", "Haddaway")
    private val coverWithArtistInTitle = track("4", "What Is Love (Haddaway)", "Dharma Bum")

    @Test
    fun tracksOnlyHidesArtistNameHitsWhenTitlesMatch() {
        // Zgłoszenie 19.12.2026: sekcja Utwory dla „red right hand” ma pokazywać
        // utwory o tym tytule, a nie nagrania zespołu o tej samej nazwie.
        val filtered = filterSearchTracks(
            listOf(bandTrack, song),
            "red right hand",
            matchArtistNames = false,
        )
        assertEquals(listOf(song), filtered)
    }

    @Test
    fun tracksOnlyKeepsArtistTitleQueries() {
        // „Haddaway What Is Love”: tytuł oryginału nie zawiera wszystkich słów,
        // ale nie wolno go wyrzucić na rzecz coverów z Haddaway w tytule.
        val filtered = filterSearchTracks(
            listOf(coverWithArtistInTitle, haddaway),
            "Haddaway What Is Love",
            matchArtistNames = false,
        )
        assertEquals(listOf(coverWithArtistInTitle, haddaway), filtered)
    }

    @Test
    fun tracksOnlyFallsBackToArtistWhenNoTitleMatches() {
        val filtered = filterSearchTracks(
            listOf(haddaway),
            "Haddaway",
            matchArtistNames = false,
        )
        assertEquals(listOf(haddaway), filtered)
    }

    @Test
    fun trackSectionDoesNotDependOnArtistCheckbox() {
        // Checkbox Wykonawcy dokłada karty artystów, ale nie przywraca w Utworach
        // nagrań trafionych tylko po nazwie zespołu.
        val filtered = filterSearchTracks(
            listOf(bandTrack, song),
            "red right hand",
            matchArtistNames = false,
        )
        assertEquals(listOf(song), filtered)
    }
}
