package app.nuta.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Card
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nuta.core.models.Artist
import app.nuta.core.models.Playlist
import app.nuta.ui.theme.LocalNutaPalette
import app.nuta.resources.*
import org.jetbrains.compose.resources.pluralStringResource

/**
 * Karty używane przez więcej niż jeden ekran: [PlaylistCard] przez Start, Bibliotekę i Szukaj,
 * [ArtistSearchCard] przez Szukaj. Trzymane wspólnie, żeby żaden ekran
 * nie musiał importować wnętrza innego.
 */
@Composable
internal fun PlaylistCard(playlist: Playlist, onClick: () -> Unit) {
    val palette = LocalNutaPalette.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
    val compact = maxWidth < 520.dp
    Card(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        backgroundColor = MaterialTheme.colors.surface,
        shape = RoundedCornerShape(10.dp),
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Cover(playlist.name, playlist.imageUrl ?: playlist.tracks.firstNotNullOfOrNull { it.imageUrl })
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(playlist.name, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(playlist.description, color = palette.muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            // Lista playlist przychodzi bez utworów, więc zero znaczy tu „nie wiadomo”.
            if (!compact && playlist.tracks.isNotEmpty()) Text(pluralStringResource(Res.plurals.track_count, playlist.tracks.size, playlist.tracks.size), color = palette.muted, fontSize = 12.sp)
        }
    }
    }
}

/**
 * Wykonawca w wynikach wyszukiwania. Kliknięcie wchodzi w wykonawcę (utwory dociągane
 * z serwisu), dlatego karta nie ma osobnego przycisku odtwarzania — całość jest klikalna.
 * MusicBrainz nie daje zdjęć wykonawców, więc [Cover] rysuje kafelkę z pierwszą literą.
 */
@Composable
internal fun ArtistSearchCard(artist: Artist, onClick: () -> Unit) {
    Card(
        backgroundColor = MaterialTheme.colors.surface,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable(onClick = onClick),
    ) {
        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Cover(artist.name, artist.imageUrl, Modifier.size(40.dp))
            Spacer(Modifier.width(12.dp))
            Text(artist.name, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
