package app.nuta.search

import app.nuta.core.models.Track

/**
 * Grupy OR (`|`), w każdej słowa AND (`&` albo spacja) — ta sama składnia co pole Szukaj.
 */
internal fun searchQueryGroups(query: String): List<List<String>> =
    query.split("|").map { group ->
        group.trim().split(Regex("[&\\s]+")).filter(String::isNotBlank)
    }.filter(List<String>::isNotEmpty)

/**
 * Lokalny filtr wyników utworów.
 *
 * [matchArtistNames] = true: słowo może trafić w tytuł albo w wykonawcę.
 *
 * [matchArtistNames] = false: sekcja Utwory. Gdy któreś nagranie ma w tytule wszystkie
 * słowa zapytania, odrzucamy trafienia wyłącznie po nazwie wykonawcy — inaczej zespół
 * „Red Right Hand” zasypuje listę utworami „Aghast I Stare” itd. (zgłoszone 19.12.2026).
 * Gdy żaden tytuł nie pokrywa całego zapytania, zostaje dopasowanie po wykonawcy,
 * żeby „Haddaway” nadal pokazywało jego utwory. Wykonawcy mają osobną sekcję.
 */
internal fun filterSearchTracks(
    tracks: List<Track>,
    query: String,
    matchArtistNames: Boolean,
): List<Track> {
    val groups = searchQueryGroups(query)
    val looselyMatched = tracks.filter { track -> trackMatchesTitleOrArtist(track, groups) }
    if (matchArtistNames || groups.isEmpty()) return looselyMatched

    val hasFullTitleMatch = looselyMatched.any { track ->
        groups.any { andWords -> andWords.all { track.title.matchesLoosely(it) } }
    }
    val kept = if (!hasFullTitleMatch) {
        looselyMatched
    } else {
        looselyMatched.filter { track ->
            groups.any { andWords -> andWords.any { track.title.matchesLoosely(it) } }
        }
    }
    return kept.sortedByDescending { track ->
        groups.maxOf { andWords -> andWords.count { track.title.matchesLoosely(it) } }
    }
}

internal fun mergeSearchTracks(primary: List<Track>, secondary: List<Track>): List<Track> =
    (primary + secondary).distinctBy(Track::id)

private fun trackMatchesTitleOrArtist(track: Track, groups: List<List<String>>): Boolean {
    if (groups.isEmpty()) return true
    return groups.any { andWords ->
        andWords.all { word ->
            track.title.matchesLoosely(word) || track.artists.any { it.matchesLoosely(word) }
        }
    }
}
