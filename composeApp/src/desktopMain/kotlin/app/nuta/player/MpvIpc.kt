package app.nuta.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Kanał JSON IPC do mpv: gniazdo Unix na Linuksie/macOS, potok nazwany na Windows — tam mpv nie
 * tworzy gniazd, więc czekanie na plik w `/tmp` zawsze kończyło się „Nie powstał socket IPC mpv”.
 * Każda komenda to osobne połączenie. Wywołania blokują wątek.
 */
internal class MpvIpc(
    private val windows: Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true),
) {
    private val name = "nuta-mpv-${UUID.randomUUID()}"

    /** Wartość dla `--input-ipc-server`. */
    val address: String = if (windows) """\\.\pipe\$name""" else "/tmp/$name.sock"

    /** Na Windows próbne otwarcie: potoku nie widać jako zwykłego pliku. */
    fun isReady(): Boolean =
        if (windows) runCatching { RandomAccessFile(address, "rw").close() }.isSuccess else Files.exists(Path.of(address))

    /** Wysyła [payload] i zwraca odpowiedź o podanym [requestId]; zdarzenia mpv po drodze pomija. */
    fun exchange(payload: ByteArray, requestId: Long): JsonObject? =
        if (windows) {
            openPipe().use { pipe ->
                pipe.write(payload)
                readResponse(requestId) { pipe.read(it) }
            }
        } else {
            SocketChannel.open(StandardProtocolFamily.UNIX).use { socket ->
                socket.connect(UnixDomainSocketAddress.of(address))
                val out = ByteBuffer.wrap(payload)
                while (out.hasRemaining()) socket.write(out)
                readResponse(requestId) { socket.read(ByteBuffer.wrap(it)) }
            }
        }

    fun cleanup() {
        if (!windows) runCatching { Files.deleteIfExists(Path.of(address)) }
    }

    /** Między klientami mpv przez moment nie ma wolnej instancji potoku — stąd kilka prób. */
    private fun openPipe(): RandomAccessFile {
        var last: IOException? = null
        repeat(PipeOpenAttempts) {
            try {
                return RandomAccessFile(address, "rw")
            } catch (error: IOException) {
                last = error
                Thread.sleep(PipeRetryMs)
            }
        }
        throw last ?: IOException("Nie udało się otworzyć potoku mpv")
    }

    internal companion object {
        private const val PipeOpenAttempts = 20
        private const val PipeRetryMs = 25L

        /** Czyta linie do odpowiedzi na [requestId]; null, gdy mpv zamknął połączenie bez niej. */
        fun readResponse(requestId: Long, read: (ByteArray) -> Int): JsonObject? {
            val chunk = ByteArray(8 * 1024)
            val line = ByteArrayOutputStream()
            while (true) {
                val count = read(chunk)
                if (count < 0) return null
                for (i in 0 until count) {
                    if (chunk[i] != '\n'.code.toByte()) {
                        line.write(chunk[i].toInt())
                        continue
                    }
                    val text = line.toString(Charsets.UTF_8)
                    line.reset()
                    val response = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: continue
                    if (response["request_id"]?.jsonPrimitive?.content == requestId.toString()) return response
                }
            }
        }
    }
}
