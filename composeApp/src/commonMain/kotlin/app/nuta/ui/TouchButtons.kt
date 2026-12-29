package app.nuta.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.DropdownMenu
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Najmniejsze pole, w które da się wygodnie trafić palcem. */
internal val TouchTarget = 48.dp

/** Układ telefonu, także w poziomie, gdy sam wiersz jest już szeroki. */
internal val LocalPhoneLayout = compositionLocalOf { false }

/** Telefon w poziomie: mało wysokości, dużo szerokości (patrz [useSideTabs]). */
internal val LocalLandscapePhone = compositionLocalOf { false }

/** Znak jako przycisk na telefonie; [label] czyta czytnik ekranu zamiast samego znaku. */
@Composable
internal fun GlyphButton(
    glyph: String,
    label: String,
    color: Color,
    fontSize: TextUnit,
    enabled: Boolean = true,
    size: Dp = TouchTarget,
    background: Color = Color.Transparent,
    onClick: () -> Unit,
) {
    Box(
        Modifier.size(size).clip(CircleShape).background(background)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Text(glyph, color = color, fontSize = fontSize, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, modifier = Modifier.clearAndSetSemantics {})
    }
}

/** „⋯” z rzadziej używanymi akcjami; [content] dostaje funkcję zamykającą menu. */
@Composable
internal fun OverflowMenu(label: String, color: Color, content: @Composable ColumnScope.(close: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        GlyphButton("⋯", label, color, 26.sp) { open = true }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) { content { open = false } }
    }
}
