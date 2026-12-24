package app.nuta.offline

import app.nuta.core.logging.MemoryLogger
import app.nuta.core.models.Track
import app.nuta.youtube.AudioStreamSource
import app.nuta.youtube.YouTubeMediaService
import app.nuta.youtube.YouTubeResolution
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfflineLibraryTest {
    private val directory: File = Files.createTempDirectory("nuta-offline").toFile()
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val logger = MemoryLogger(now = { "test" })
    private val stream = DownloadedStream("opus", "audio/webm", 160_000, 201_000)
    private val a = Track("id/a", "A „cudzysłów”", listOf("X", "Y"), "Album", 200_000, "https://img", "mbid")
    private val b = Track("b", "B", listOf("Z"), "", 100_000)

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        directory.deleteRecursively()
    }

    private fun library(network: () -> Boolean = { true }, downloader: StreamDownloader = saving()) =
        OfflineLibrary(directory, scope, downloader, network, logger, retryDelayMs = 1)

    private fun saving() = StreamDownloader { track, target -> target.writeText("audio-${track.id}"); stream }

    private suspend fun OfflineLibrary.awaitState(condition: (OfflineState) -> Boolean): OfflineState =
        withTimeout(10_000) { state.first(condition) }

    /** Na Windows plik na moment znika, gdy biblioteka go podmienia — wtedy sprawdzamy jeszcze raz. */
    private suspend fun awaitTrue(condition: () -> Boolean) = withTimeout(10_000) {
        while (!(try { condition() } catch (_: java.io.IOException) { false })) delay(10)
    }

    private fun audioFiles() = directory.listFiles().orEmpty().filter { it.name.endsWith(".audio") || it.name.endsWith(".part") }

    @Test
    fun savesTracksAndRestoresThemAfterRestart() = runBlocking {
        val library = library()
        library.download(listOf(a, b, a))
        library.awaitState { it.saved.size == 2 && it.pending.isEmpty() }
        assertEquals("audio-id/a", library.find(a.id)?.file?.readText())
        awaitTrue { File(directory, "index.json").let { it.isFile && "\"pending\":[]" in it.readText() } }

        val restored = library(downloader = { _, _ -> error("nie powinno pobierać ponownie") })
        assertEquals(listOf(b, a), restored.state.value.saved.map { it.track })
        assertEquals(stream, restored.find(a.id)?.stream)
    }

    @Test
    fun waitsForAllowedNetworkAndResumes() = runBlocking {
        var online = false
        val library = library(network = { online })
        library.download(listOf(a))
        library.awaitState { it.waitingForNetwork }
        online = true
        library.resume()
        val state = library.awaitState { it.saved.size == 1 }
        assertTrue(state.pending.isEmpty())
    }

    @Test
    fun failedTrackDoesNotBlockTheQueueAndCanBeRetried() = runBlocking {
        val calls = AtomicInteger()
        val library = library(downloader = { track, target ->
            if (track.id == a.id && calls.incrementAndGet() <= 2) error("HTTP 403")
            target.writeText("x")
            stream
        })
        library.download(listOf(a, b))
        val state = library.awaitState { it.saved.size == 1 && it.failed.size == 1 }
        assertEquals(a, state.failed.single())
        library.retryFailed()
        assertTrue(library.awaitState { it.saved.size == 2 }.failed.isEmpty())
    }

    @Test
    fun removingCancelsRunningDownloadAndContinuesWithNext() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val library = library(downloader = { track, target ->
            target.writeText("x")
            if (track.id == a.id) { started.complete(Unit); awaitCancellation() }
            stream
        })
        library.download(listOf(a, b))
        withTimeout(10_000) { started.await() }
        library.remove(setOf(a.id))
        val state = library.awaitState { it.saved.size == 1 }
        assertEquals(b, state.saved.single().track)
        assertTrue(state.failed.isEmpty())
        assertEquals(1, audioFiles().size)
    }

    @Test
    fun removingDeletesTheFile() = runBlocking {
        val library = library()
        library.download(listOf(a))
        library.awaitState { it.saved.size == 1 }
        library.removeAll()
        assertNull(library.find(a.id))
        awaitTrue { audioFiles().isEmpty() }
    }

    @Test
    fun missingFileAndLeftoversAreCleanedOnStart() = runBlocking {
        val library = library()
        library.download(listOf(a, b))
        library.awaitState { it.saved.size == 2 }
        awaitTrue { File(directory, "index.json").let { it.isFile && "\"pending\":[]" in it.readText() } }
        assertNotNull(library.find(a.id)).file.delete()
        File(directory, "leftover.part").writeText("x")

        val restored = library()
        assertEquals(listOf(b), restored.state.value.saved.map { it.track })
        assertEquals(1, audioFiles().size)
    }

    @Test
    fun mediaServicePrefersSavedFile() = runBlocking {
        val library = library()
        val online = object : YouTubeMediaService {
            override suspend fun resolve(track: Track): YouTubeResolution = error("sieć")
            override suspend fun validate(stream: AudioStreamSource) = Unit
        }
        val service = OfflineFirstMediaService(online, library)
        assertEquals("sieć", runCatching { service.resolve(a) }.exceptionOrNull()?.message)
        library.download(listOf(a))
        library.awaitState { it.saved.size == 1 }
        val resolved = service.resolve(a)
        assertTrue(resolved.stream.url.use { it.startsWith("file://") })
        assertEquals(201_000, resolved.match.candidate.durationMs)
    }
}
