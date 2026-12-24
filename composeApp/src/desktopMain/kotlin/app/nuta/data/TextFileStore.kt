package app.nuta.data

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Mały plik tekstowy w katalogu danych aplikacji; zapis przez plik tymczasowy, żeby awaria go nie ucięła. */
class TextFileStore(private val path: Path) {
    constructor(fileName: String) : this(FileLikedTracksCache.defaultPath().resolveSibling(fileName))

    fun load(): String = if (Files.isRegularFile(path)) Files.readString(path) else ""

    @Synchronized
    fun save(text: String) {
        Files.createDirectories(path.parent)
        val tmp = path.resolveSibling("${path.fileName}.tmp")
        Files.writeString(tmp, text)
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
}
