package app.nuta

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import app.nuta.core.logging.NutaLogger
import app.nuta.core.models.PlayerStatus
import app.nuta.domain.AudioPlayer
import app.nuta.ui.TextInputFocus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal enum class PlayerShortcut { PLAY_PAUSE, SEEK_BACK, SEEK_FORWARD, PREVIOUS, NEXT }

/** Spacja: pauza/graj, strzałki ←/→: 10 s, Ctrl+←/→: poprzedni/następny utwór. */
internal fun playerShortcut(key: Key, ctrl: Boolean, otherModifier: Boolean): PlayerShortcut? = when {
    otherModifier -> null
    key == Key.Spacebar && !ctrl -> PlayerShortcut.PLAY_PAUSE
    key == Key.DirectionLeft -> if (ctrl) PlayerShortcut.PREVIOUS else PlayerShortcut.SEEK_BACK
    key == Key.DirectionRight -> if (ctrl) PlayerShortcut.NEXT else PlayerShortcut.SEEK_FORWARD
    else -> null
}

/**
 * Obsługa skrótów dla całego okna. Zdarzenia przychodzą przed elementami UI (`onPreviewKeyEvent`),
 * bo inaczej spacja „klikałaby” ostatnio użyty przycisk; pola tekstowe mają pierwszeństwo.
 */
internal class PlayerShortcuts(
    private val player: AudioPlayer,
    private val scope: CoroutineScope,
    private val logger: NutaLogger,
) {
    private var held: PlayerShortcut? = null

    fun onKeyEvent(event: KeyEvent): Boolean {
        if (TextInputFocus.active) return false
        val shortcut = playerShortcut(
            event.key,
            ctrl = event.isCtrlPressed,
            otherModifier = event.isAltPressed || event.isShiftPressed || event.isMetaPressed,
        ) ?: return false
        when (event.type) {
            KeyEventType.KeyDown -> {
                // Przytrzymany klawisz powtarza KeyDown — powtarzać ma się tylko przewijanie.
                val repeated = held == shortcut
                held = shortcut
                if (!repeated || shortcut == PlayerShortcut.SEEK_BACK || shortcut == PlayerShortcut.SEEK_FORWARD) run(shortcut)
            }
            KeyEventType.KeyUp -> held = null
        }
        return true
    }

    private fun run(shortcut: PlayerShortcut) {
        val state = player.state.value
        if (state.currentTrack == null) return
        scope.launch {
            try {
                when (shortcut) {
                    PlayerShortcut.PLAY_PAUSE -> when (state.status) {
                        PlayerStatus.PLAYING -> player.pause()
                        PlayerStatus.LOADING -> Unit
                        else -> player.play()
                    }
                    PlayerShortcut.SEEK_BACK -> player.seekTo((state.positionMs - SEEK_STEP_MS).coerceAtLeast(0))
                    PlayerShortcut.SEEK_FORWARD -> player.seekTo(state.positionMs + SEEK_STEP_MS)
                    PlayerShortcut.PREVIOUS -> player.previous()
                    PlayerShortcut.NEXT -> player.next()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                logger.warn("PlayerShortcuts", "shortcut_failed", "Skrót klawiszowy się nie powiódł", fields = mapOf("shortcut" to shortcut.name, "reason" to (error.message ?: "unknown")))
            }
        }
    }

    private companion object {
        const val SEEK_STEP_MS = 10_000L
    }
}
