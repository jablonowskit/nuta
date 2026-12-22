package app.nuta.ui

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged

/**
 * Czy użytkownik pisze w polu tekstowym. Skróty klawiszowe desktopu dostają zdarzenia przed
 * polem, więc bez tego spacja w wyszukiwarce włączałaby pauzę. Każde pole tekstowe w aplikacji
 * ma mieć [trackTextInputFocus].
 */
object TextInputFocus {
    private var owner: Any? = null
    val active: Boolean get() = owner != null

    internal fun onFocus(field: Any, focused: Boolean) {
        if (focused) owner = field else if (owner === field) owner = null
    }
}

fun Modifier.trackTextInputFocus(): Modifier = composed {
    val field = remember { Any() }
    // pole może zniknąć (zmiana zakładki, zamknięcie okna) bez zdarzenia utraty fokusu
    DisposableEffect(field) { onDispose { TextInputFocus.onFocus(field, false) } }
    onFocusChanged { TextInputFocus.onFocus(field, it.hasFocus) }
}
