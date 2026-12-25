package app.nuta.likes

/** Ten sam utwór w obu usługach, polubiony po obu stronach przy ostatniej synchronizacji. */
data class LikedLink(val spotifyId: String, val listenBrainzId: String)

/**
 * Pary zapamiętane po synchronizacji. Bez nich nie da się odróżnić „usunięte w jednej usłudze”
 * od „jeszcze niedodane do drugiej”. Należą do konta ListenBrainz: po jego zmianie zaczynamy od zera.
 */
class LikedLinks(private val load: () -> String, private val save: (String) -> Unit) {
    private val lock = Any()
    private var user = ""
    private var links: Set<LikedLink> = emptySet()
    private var mirror = false

    init {
        runCatching {
            val lines = load().lines()
            val header = lines.first().split('\t')
            if (header.size == 2) {
                user = header[0]
                mirror = header[1].toBoolean()
                links = lines.drop(1).map { it.split('\t') }.filter { it.size == 2 }.mapTo(LinkedHashSet()) { LikedLink(it[0], it[1]) }
            }
        }
    }

    fun all(username: String): Set<LikedLink> = synchronized(lock) { if (username == user) links else emptySet() }

    /** Czy serduszko zapisuje w obu usługach. Włącza to dopiero pierwsza synchronizacja. */
    fun mirrors(username: String): Boolean = synchronized(lock) { username == user && mirror }

    fun update(username: String, mirror: Boolean? = null, change: (Set<LikedLink>) -> Set<LikedLink> = { it }) = synchronized(lock) {
        if (username.isBlank()) return@synchronized
        if (username != user) { user = username; links = emptySet(); this.mirror = false }
        links = change(links)
        mirror?.let { this.mirror = it }
        save((listOf("$user\t${this.mirror}") + links.map { "${it.spotifyId}\t${it.listenBrainzId}" }).joinToString("\n"))
    }
}
