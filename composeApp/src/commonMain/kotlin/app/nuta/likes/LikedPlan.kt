package app.nuta.likes

import app.nuta.core.models.Track

/** Utwór do usunięcia w jednej usłudze; [counterparts] to jego identyfikatory w drugiej, gdzie zniknął. */
data class LikedRemoval(val track: Track, val counterparts: List<String>)

/** [source] jest polubiony w jednej usłudze, [target] to ten sam utwór z identyfikatorem drugiej. */
data class LikedAddition(val source: Track, val target: Track)

data class LikedPlan(
    val links: Set<LikedLink>,
    val addToSpotify: List<LikedAddition> = emptyList(),
    val addToListenBrainz: List<LikedAddition> = emptyList(),
    val removeFromSpotify: List<LikedRemoval> = emptyList(),
    val removeFromListenBrainz: List<LikedRemoval> = emptyList(),
    /** Nie znaleziono odpowiednika w drugiej usłudze. */
    val unmatched: List<Track> = emptyList(),
    /** Dużo usunięć naraz to raczej inne konto albo awaria usługi niż decyzja użytkownika. */
    val removalsSuspicious: Boolean = false,
) {
    val additions: Int get() = addToSpotify.size + addToListenBrainz.size
    val removals: Int get() = removeFromSpotify.size + removeFromListenBrainz.size
}

/** Porównanie samych list, bez sieci. */
internal class LikedDiff(
    val links: Set<LikedLink>,
    val onlySpotify: List<Track>,
    val onlyListenBrainz: List<Track>,
    val removeFromSpotify: List<LikedRemoval>,
    val removeFromListenBrainz: List<LikedRemoval>,
)

internal fun diffLikes(spotify: List<Track>, listenBrainz: List<Track>, known: Set<LikedLink>): LikedDiff {
    val spotifyIds = spotify.mapTo(HashSet()) { it.id }
    val listenBrainzIds = listenBrainz.mapTo(HashSet()) { it.id }
    val links = known.filterTo(LinkedHashSet()) { it.spotifyId in spotifyIds && it.listenBrainzId in listenBrainzIds }
    val linkedSpotify = links.mapTo(HashSet()) { it.spotifyId }
    val linkedListenBrainz = links.mapTo(HashSet()) { it.listenBrainzId }
    // Ten sam utwór bywa polubiony na dwóch albumach naraz, więc szukamy wśród wszystkich, nie tylko wolnych.
    val spotifyByTitle = spotify.groupBy { titleKey(it.title) }
    val listenBrainzByTitle = listenBrainz.groupBy { titleKey(it.title) }
    fun link(first: Track, second: Track) {
        links += LikedLink(first.id, second.id)
        linkedSpotify += first.id
        linkedListenBrainz += second.id
    }
    spotify.filter { it.id !in linkedSpotify }.forEach { track ->
        listenBrainzByTitle[titleKey(track.title)]?.firstOrNull { sameArtist(track.artists, it.artists) }?.let { link(track, it) }
    }
    listenBrainz.filter { it.id !in linkedListenBrainz }.forEach { track ->
        spotifyByTitle[titleKey(track.title)]?.firstOrNull { sameArtist(track.artists, it.artists) }?.let { link(it, track) }
    }
    val bySpotify = known.groupBy({ it.spotifyId }, { it.listenBrainzId })
    val byListenBrainz = known.groupBy({ it.listenBrainzId }, { it.spotifyId })
    val (goneFromListenBrainz, onlySpotify) = spotify.filter { it.id !in linkedSpotify }.partition { it.id in bySpotify }
    val (goneFromSpotify, onlyListenBrainz) = listenBrainz.filter { it.id !in linkedListenBrainz }.partition { it.id in byListenBrainz }
    return LikedDiff(
        links, onlySpotify, onlyListenBrainz,
        removeFromSpotify = goneFromListenBrainz.map { LikedRemoval(it, bySpotify.getValue(it.id)) },
        removeFromListenBrainz = goneFromSpotify.map { LikedRemoval(it, byListenBrainz.getValue(it.id)) },
    )
}
