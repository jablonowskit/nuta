package app.nuta.ui

import androidx.compose.ui.geometry.Size
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CassetteBackgroundTest {
    @Test
    fun `on a tall phone screen the cassette stands upright, fits and is much larger`() {
        val area = Size(1008f, 1530f)
        val cassette = cassetteSize(area)

        assertTrue(cassetteUpright(area))
        assertTrue(cassette.width <= area.height && cassette.height <= area.width)
        // Leżąca kaseta miała tu 80% szerokości ekranu.
        assertTrue(cassette.width > area.width * 0.8f * 1.5f)
    }

    @Test
    fun `on a wide screen the cassette lies flat and fits`() {
        val area = Size(1600f, 800f)
        val cassette = cassetteSize(area)

        assertFalse(cassetteUpright(area))
        assertTrue(cassette.width <= area.width && cassette.height <= area.height)
    }
}
