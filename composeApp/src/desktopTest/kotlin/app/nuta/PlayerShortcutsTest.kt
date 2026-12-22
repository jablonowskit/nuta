package app.nuta

import androidx.compose.ui.input.key.Key
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlayerShortcutsTest {
    @Test
    fun mapsKeysToActions() {
        assertEquals(PlayerShortcut.PLAY_PAUSE, playerShortcut(Key.Spacebar, ctrl = false, otherModifier = false))
        assertEquals(PlayerShortcut.SEEK_BACK, playerShortcut(Key.DirectionLeft, ctrl = false, otherModifier = false))
        assertEquals(PlayerShortcut.SEEK_FORWARD, playerShortcut(Key.DirectionRight, ctrl = false, otherModifier = false))
        assertEquals(PlayerShortcut.PREVIOUS, playerShortcut(Key.DirectionLeft, ctrl = true, otherModifier = false))
        assertEquals(PlayerShortcut.NEXT, playerShortcut(Key.DirectionRight, ctrl = true, otherModifier = false))
    }

    @Test
    fun leavesOtherKeysAlone() {
        assertNull(playerShortcut(Key.A, ctrl = false, otherModifier = false))
        assertNull(playerShortcut(Key.Spacebar, ctrl = true, otherModifier = false))
        assertNull(playerShortcut(Key.DirectionLeft, ctrl = false, otherModifier = true))
    }
}
