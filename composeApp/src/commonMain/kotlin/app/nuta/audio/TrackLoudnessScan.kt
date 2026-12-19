package app.nuta.audio

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Próbkowanie utworu w punktach 10%…90% długości. Z dziewięciu krótkich okien bierzemy
 * najgłośniejsze RMS — to „hipotetyczne maksimum” utworu, zanim zdąży zagrać refren.
 * Pojedynczy szczyt między punktami nadal łapie korekta na żywo w [LoudnessNormalizer].
 */
object TrackLoudnessScan {
    /** Te same 200 ms co okno pomiaru na żywo — skan i bieżąca korekta mówią tą samą miarą. */
    const val WindowMs: Int = LoudnessNormalizer.WindowMs

    /** Ułamki długości: 0.1, 0.2, …, 0.9. */
    val Fractions: List<Double> = (1..9).map { it / 10.0 }

    /** Pozycje startu okien w milisekundach. Pusta lista, gdy długość jest nieznana. */
    fun positionsMs(durationMs: Long): List<Long> {
        if (durationMs <= 0L) return emptyList()
        return Fractions.map { fraction -> (durationMs * fraction).toLong().coerceIn(0L, durationMs - 1) }
    }

    fun rms(samples: FloatArray, count: Int = samples.size): Double {
        if (count <= 0) return 0.0
        var sum = 0.0
        for (i in 0 until count) {
            val sample = samples[i].toDouble()
            sum += sample * sample
        }
        return sqrt(sum / count)
    }

    /**
     * Najgłośniejszy fragment powyżej progu ciszy. `null`, gdy wszystkie okna są ciszą
     * albo skan nic nie zmierzył — wtedy zostaje wyłącznie korekta na żywo.
     */
    fun loudestRms(fragmentRms: Iterable<Double>): Double? {
        var loudest = 0.0
        var found = false
        for (rms in fragmentRms) {
            if (rms <= 0.0) continue
            val dbfs = 20.0 * log10(rms)
            if (dbfs < LoudnessNormalizer.SilenceFloorDbfs) continue
            if (!found || rms > loudest) {
                loudest = rms
                found = true
            }
        }
        return if (found) loudest else null
    }
}
