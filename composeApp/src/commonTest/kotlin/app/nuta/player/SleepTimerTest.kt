package app.nuta.player

import app.nuta.core.logging.MemoryLogger
import app.nuta.core.models.PlayerStatus
import app.nuta.core.models.Track
import app.nuta.data.fake.FakeAudioPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SleepTimerTest {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val player = FakeAudioPlayer(scope, MemoryLogger(now = { "test" }))
    private val timer = SleepTimer({ player }, scope)

    @AfterTest
    fun tearDown() = scope.cancel()

    @Test
    fun endOfLastTrackTurnsTimerOff() = runBlocking {
        player.setQueue(listOf(Track("a", "A", listOf("X"), "", 1_000)))
        player.play()
        timer.startEndOfTrack()
        withTimeout(5_000) {
            timer.state.first { it == SleepTimerState.EndOfTrack }
            timer.state.first { it == SleepTimerState.Off }
        }
        assertEquals(PlayerStatus.ENDED, player.state.value.status)
    }

    @Test
    fun trackChangePauses() = runBlocking {
        player.setQueue(listOf(Track("a", "A", listOf("X"), "", 60_000), Track("b", "B", listOf("X"), "", 60_000)))
        player.play()
        timer.startEndOfTrack()
        withTimeout(5_000) {
            timer.state.first { it == SleepTimerState.EndOfTrack }
            // timer zapamiętuje utwór tuż po ogłoszeniu stanu
            kotlinx.coroutines.delay(200)
            player.next()
            timer.state.first { it == SleepTimerState.Off }
        }
        assertEquals(PlayerStatus.PAUSED, player.state.value.status)
    }
}
