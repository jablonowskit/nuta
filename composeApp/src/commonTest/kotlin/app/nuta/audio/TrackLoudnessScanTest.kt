package app.nuta.audio

import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrackLoudnessScanTest {
    @Test
    fun positionsCoverTenToNinetyPercent() {
        val positions = TrackLoudnessScan.positionsMs(200_000L)
        assertEquals(listOf(20_000L, 40_000L, 60_000L, 80_000L, 100_000L, 120_000L, 140_000L, 160_000L, 180_000L), positions)
    }

    @Test
    fun unknownDurationYieldsNoPositions() {
        assertTrue(TrackLoudnessScan.positionsMs(0L).isEmpty())
        assertTrue(TrackLoudnessScan.positionsMs(-1L).isEmpty())
    }

    @Test
    fun loudestRmsIgnoresSilenceAndPicksPeak() {
        val quiet = 10.0.pow(-30.0 / 20.0)
        val loud = 10.0.pow(-8.0 / 20.0)
        val silence = 10.0.pow(-60.0 / 20.0)
        val picked = TrackLoudnessScan.loudestRms(listOf(quiet, silence, loud, quiet))
        assertEquals(loud, picked)
    }

    @Test
    fun loudestRmsIsNullWhenEveryFragmentIsSilence() {
        val silence = 10.0.pow(-60.0 / 20.0)
        assertNull(TrackLoudnessScan.loudestRms(listOf(silence, 0.0, silence)))
        assertNull(TrackLoudnessScan.loudestRms(emptyList()))
    }
}
