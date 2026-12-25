package app.nuta.likes

import app.nuta.core.models.Track
import app.nuta.search.foldDiacritics
import app.nuta.youtube.normalizeForRanking

/** Dopisek o wydaniu, nie o innej wersji: „- 2011 Remaster”, „(Remastered 2009)”. Live, remix i mix zostają. */
private const val EditionWords = "\\b(remaster(ed)?|mono|stereo|single version|album version|\\d{4} version)\\b"
private val EditionSuffix = Regex("\\s+-\\s+[^-]*$EditionWords.*$", RegexOption.IGNORE_CASE)
private val EditionBrackets = Regex("[(\\[][^)\\]]*$EditionWords[^)\\]]*[)\\]]", RegexOption.IGNORE_CASE)
private val GuestBrackets = Regex("[(\\[]\\s*(feat\\.?|ft\\.?|featuring|with)\\s[^)\\]]*[)\\]]", RegexOption.IGNORE_CASE)
private val GuestSuffix = Regex("\\s(feat\\.?|ft\\.?|featuring)\\s.*$", RegexOption.IGNORE_CASE)

/** Tytuł do wyszukiwania: z „(feat. …)” i „- Remastered” mapowanie ListenBrainz nic nie znajduje (sprawdzone 25.12.2026). */
internal fun plainTitle(title: String): String = title
    .replace(GuestBrackets, " ").replace(EditionBrackets, " ").replace(EditionSuffix, "").replace(GuestSuffix, "")
    .replace(Regex("\\s+"), " ").trim().ifBlank { title }

internal fun titleKey(title: String): String = plainTitle(title).let { plain -> key(plain).ifBlank { plain.lowercase() } }

private fun key(value: String) = normalizeForRanking(value.replace("&", " and ").foldDiacritics())

/** Spotify podaje wykonawców osobno, ListenBrainz jednym napisem („Daft Punk feat. Pharrell Williams”). */
internal fun sameArtist(first: List<String>, second: List<String>): Boolean {
    val a = key(first.firstOrNull().orEmpty())
    val b = key(second.firstOrNull().orEmpty())
    return a.isNotBlank() && b.isNotBlank() && (" $a " in " $b " || " $b " in " $a ")
}

internal fun sameSong(first: Track, second: Track): Boolean =
    titleKey(first.title) == titleKey(second.title) && sameArtist(first.artists, second.artists)
