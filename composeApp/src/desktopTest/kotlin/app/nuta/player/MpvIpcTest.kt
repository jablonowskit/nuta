package app.nuta.player

import java.io.ByteArrayInputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MpvIpcTest {
    private val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    private val reply = "{\"event\":\"idle\"}\n{\"data\":1.5,\"request_id\":7,\"error\":\"success\"}\n"

    @Test
    fun skipsEventsAndJoinsSplitLines() {
        val input = ByteArrayInputStream(reply.toByteArray())
        // po 5 bajtów naraz: linia przychodzi w kawałkach
        val response = MpvIpc.readResponse(7) { input.read(it, 0, 5) }
        assertEquals("1.5", response?.get("data").toString())
    }

    @Test
    fun closedConnectionGivesNull() {
        val input = ByteArrayInputStream("{\"event\":\"idle\"}\n".toByteArray())
        assertNull(MpvIpc.readResponse(7) { input.read(it) })
    }

    /** Prawdziwy kanał systemowy: potok nazwany na Windows, gniazdo Unix gdzie indziej. */
    @Test
    fun exchangesOverSystemChannel() {
        val ipc = MpvIpc()
        val stop = if (windows) startPipeServer(ipc.address) else startSocketServer(ipc.address)
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            // Jedno udane sprawdzenie wystarcza: na Windows zajmuje ono instancję potoku, więc drugie
            // zaraz po nim trafia w przerwę, zanim serwer wystawi następną.
            var ready = ipc.isReady()
            while (!ready && System.nanoTime() < deadline) {
                Thread.sleep(50)
                ready = ipc.isReady()
            }
            assertTrue(ready, "kanał nie powstał")
            repeat(3) {
                val response = ipc.exchange("{\"command\":[\"x\"],\"request_id\":7}\n".toByteArray(), 7)
                assertEquals("1.5", response?.get("data").toString())
            }
        } finally {
            stop()
            ipc.cleanup()
        }
    }

    private fun startSocketServer(address: String): () -> Unit {
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(address))
        thread(isDaemon = true) {
            runCatching {
                while (true) server.accept().use { client ->
                    client.read(ByteBuffer.allocate(1024))
                    client.write(ByteBuffer.wrap(reply.toByteArray()))
                }
            }
        }
        return { server.close() }
    }

    private fun startPipeServer(address: String): () -> Unit {
        val script = """
            while (${'$'}true) {
                ${'$'}p = New-Object IO.Pipes.NamedPipeServerStream('${address.substringAfterLast('\\')}', [IO.Pipes.PipeDirection]::InOut)
                ${'$'}p.WaitForConnection()
                try {
                    ${'$'}b = New-Object byte[] 1024
                    if (${'$'}p.Read(${'$'}b, 0, 1024) -gt 0) {
                        ${'$'}r = [Text.Encoding]::UTF8.GetBytes('${reply.replace("\n", "|")}'.Replace('|', "`n"))
                        ${'$'}p.Write(${'$'}r, 0, ${'$'}r.Length)
                        ${'$'}p.WaitForPipeDrain()
                    }
                } catch {}
                ${'$'}p.Dispose()
            }
        """.trimIndent()
        val encoded = java.util.Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
        val process = ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded)
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        return { process.destroyForcibly() }
    }
}
