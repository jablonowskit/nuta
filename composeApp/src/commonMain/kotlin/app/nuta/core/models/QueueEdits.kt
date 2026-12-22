package app.nuta.core.models

/**
 * Edycje kolejki wspólne dla wszystkich playerów (Media3, mpv, fake) — każdy tylko podmienia
 * swój stan i zapisuje kolejkę. Bieżący utwór nigdy się nie zmienia: przesuwa się najwyżej jego
 * indeks, więc odtwarzanie leci dalej bez przeładowania strumienia.
 */

/** Wstawia [tracks] zaraz za bieżącym utworem („Odtwórz jako następny”). */
fun PlayerState.withInsertedNext(tracks: List<Track>): PlayerState {
    if (tracks.isEmpty()) return this
    val at = (currentIndex + 1).coerceIn(0, queue.size)
    return copy(queue = queue.toMutableList().apply { addAll(at, tracks) })
}

/** Przenosi utwór z [from] na [to] (przeciąganie w kolejce). */
fun PlayerState.withMoved(from: Int, to: Int): PlayerState {
    if (from !in queue.indices || to !in queue.indices || from == to) return this
    val newQueue = queue.toMutableList().apply { add(to, removeAt(from)) }
    val newCurrent = when {
        currentIndex == from -> to
        from < currentIndex && to >= currentIndex -> currentIndex - 1
        from > currentIndex && to <= currentIndex -> currentIndex + 1
        else -> currentIndex
    }
    return copy(queue = newQueue, currentIndex = newCurrent)
}

/** Dopisuje [tracks] na koniec kolejki. */
fun PlayerState.withAppended(tracks: List<Track>): PlayerState = copy(queue = queue + tracks)

/**
 * Usuwa utwór [trackId] spod [index], o ile nadal tam jest i nie jest bieżący — kolejka mogła się
 * zmienić między odczytem a zapisem. Usunięcie bieżącego utworu wymaga zatrzymania playera.
 */
fun PlayerState.withRemovedOther(index: Int, trackId: String): PlayerState {
    if (index == currentIndex || queue.getOrNull(index)?.id != trackId) return this
    return copy(
        queue = queue.toMutableList().apply { removeAt(index) },
        currentIndex = if (index < currentIndex) currentIndex - 1 else currentIndex,
    )
}

/** Najbliższy utwór za bieżącym, którego id jest w [trackIds] (bez sieci: pobrane na urządzenie). */
fun PlayerState.nextIndexIn(trackIds: Set<String>): Int? =
    (currentIndex + 1..queue.lastIndex).firstOrNull { queue[it].id in trackIds }

/** Tasuje utwory za bieżącym; zagrane i bieżący zostają na miejscu. */
fun PlayerState.withShuffledUpcoming(): PlayerState {
    if (currentIndex !in queue.indices) return this
    return copy(queue = queue.take(currentIndex + 1) + queue.drop(currentIndex + 1).shuffled(), shuffleEnabled = true)
}
