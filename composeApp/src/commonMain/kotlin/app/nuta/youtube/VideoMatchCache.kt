package app.nuta.youtube

import app.nuta.core.models.Track

/**
 * Który film YouTube odpowiada utworowi — żeby przy kolejnym odtworzeniu pominąć wyszukiwanie.
 * Adresów strumieni tu nie ma: wygasają po kilku godzinach.
 *
 * Wpis [Entry.pinned] to ręczny wybór użytkownika i nie wypada sam. Zapis jako tekst (linia na
 * wpis) przez [load]/[save], jak w [app.nuta.player.LongTrackPositions].
 */
class VideoMatchCache(private val load: () -> String = { "" }, private val save: (String) -> Unit = {}) {
    data class Entry(val candidate: YouTubeCandidate, val pinned: Boolean)

    private val lock = Any()
    private val entries: LinkedHashMap<String, Entry> by lazy {
        runCatching { decode(load()) }.getOrDefault(LinkedHashMap())
    }

    fun find(track: Track): Entry? = synchronized(lock) { entries[track.id] }

    /** Automatyczne dopasowanie; nigdy nie nadpisuje ręcznego wyboru. */
    fun remember(track: Track, candidate: YouTubeCandidate) = synchronized(lock) {
        val current = entries[track.id]
        if (track.id.isBlank() || current?.pinned == true || current?.candidate == candidate) return@synchronized
        put(track.id, Entry(candidate, pinned = false))
    }

    /** Ręczny wybór wersji; `null` wraca do dopasowania automatycznego. */
    fun pin(track: Track, candidate: YouTubeCandidate?) = synchronized(lock) {
        if (track.id.isBlank()) return@synchronized
        if (candidate == null) { entries.remove(track.id); persist() } else put(track.id, Entry(candidate, pinned = true))
    }

    /** Film przestał działać; ręczny wybór zostaje, bo awaria bywa przejściowa. */
    fun forget(track: Track) = synchronized(lock) {
        if (entries[track.id]?.pinned != false) return@synchronized
        entries.remove(track.id)
        persist()
    }

    private fun put(id: String, entry: Entry) {
        entries.remove(id)
        entries[id] = entry
        while (entries.size > MaxEntries) {
            val oldest = entries.entries.firstOrNull { !it.value.pinned }?.key ?: entries.keys.first()
            entries.remove(oldest)
        }
        persist()
    }

    private fun persist() { runCatching { save(encode(entries)) } }

    internal companion object {
        const val MaxEntries = 1_000
        private fun clean(value: String) = value.replace(Regex("\\s+"), " ")

        fun encode(entries: Map<String, Entry>): String = entries.entries.joinToString("\n") { (id, entry) ->
            val c = entry.candidate
            listOf(id, c.videoId, c.durationMs?.toString().orEmpty(), c.isOfficial.toString(), entry.pinned.toString(), clean(c.title), clean(c.channel))
                .joinToString("\t")
        }

        fun decode(text: String): LinkedHashMap<String, Entry> = LinkedHashMap<String, Entry>().apply {
            text.lineSequence().map { it.split('\t') }.filter { it.size == 7 && it[0].isNotBlank() && it[1].isNotBlank() }.forEach { v ->
                put(v[0], Entry(YouTubeCandidate(v[1], v[5], v[6], v[2].toLongOrNull(), v[3].toBoolean()), v[4].toBoolean()))
            }
        }
    }
}
