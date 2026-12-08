package moe.rukamori.archivetune.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import coil3.compose.AsyncImage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import moe.rukamori.archivetune.db.MusicDatabase
import moe.rukamori.archivetune.db.entities.Song
import moe.rukamori.archivetune.extensions.toMediaItem
import moe.rukamori.archivetune.innertube.YouTube
import moe.rukamori.archivetune.innertube.models.SongItem
import moe.rukamori.archivetune.innertube.models.WatchEndpoint
import moe.rukamori.archivetune.repository.RecommendedPlaylistRepository
import moe.rukamori.archivetune.ui.screens.swipe.Discovery
import timber.log.Timber
import javax.inject.Inject

@Immutable
data class TasteSong(
    val id: String,
    val title: String,
    val artist: String,
    val thumbnailUrl: String?,
    val mediaItem: MediaItem,
)

@Immutable
data class TasteRow(
    val key: String,
    val title: String,
    val songs: List<TasteSong>,
)

/**
 * Home rows built from Taha's own listening rather than YouTube's generic shelves: Recommended for you
 * (from "the main playlist"), On repeat (most played this month) and "Because you like <artist>" for
 * the three most played artists (YouTube's songs-like-this for one of their songs).
 */
@HiltViewModel
class TasteRowsViewModel
    @Inject
    constructor(
        private val database: MusicDatabase,
    ) : ViewModel() {
        private val _rows = MutableStateFlow<List<TasteRow>>(emptyList())
        val rows: StateFlow<List<TasteRow>> = _rows.asStateFlow()

        init {
            refresh()
        }

        fun refresh() {
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    _rows.value = build()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "Home taste rows failed")
                }
            }
        }

        private suspend fun build(): List<TasteRow> {
            val day = 24L * 60 * 60 * 1000
            val now = System.currentTimeMillis()
            val rows = ArrayList<TasteRow>()

            val recommended =
                database
                    .playlistSongs(RecommendedPlaylistRepository.PLAYLIST_ID)
                    .first()
                    .map { it.song }
                    .distinctBy { it.id }
                    .filterNot { Discovery.isKnown(database, it.id) } // suggestions are songs you don't know yet
                    .shuffled()
                    .let { varied(it) { s -> s.artists.firstOrNull()?.name.orEmpty() } }
                    .take(20)
            if (recommended.size >= 4) rows += TasteRow("taste_recommended", "Recommended for you", recommended.map { it.toTaste() })
            // Show local rows straight away; the online ones follow.
            _rows.value = rows.toList()

            val onRepeat = database.mostPlayedSongs(fromTimeStamp = now - 30 * day, limit = 20).first().distinctBy { it.id }
            if (onRepeat.size >= 4) rows += TasteRow("taste_on_repeat", "On repeat", onRepeat.map { it.toTaste() })
            _rows.value = rows.toList()

            // Three most played artists (by songs played), each seeded with their most played song.
            val top = database.mostPlayedSongs(fromTimeStamp = now - 90 * day, limit = 80).first()
            val artists =
                top
                    .mapNotNull { song -> song.artists.firstOrNull()?.name?.takeIf { it.isNotBlank() }?.let { it to song } }
                    .groupBy({ it.first }, { it.second })
                    .entries
                    .sortedByDescending { it.value.size }
                    .take(3)
            val similar =
                kotlinx.coroutines.coroutineScope {
                    artists
                        .map { (artist, songs) ->
                            async {
                                val seed = songs.first().id
                                val items =
                                    YouTube
                                        .next(WatchEndpoint(videoId = seed, playlistId = "RDAMVM$seed"))
                                        .getOrNull()
                                        ?.items
                                        .orEmpty()
                                        .filter { it.id != seed && (it.duration ?: 0) <= 10 * 60 }
                                        .distinctBy { it.id }
                                        .filterNot { Discovery.isKnown(database, it.id) }
                                        .let { list -> varied(list) { s -> s.artists.firstOrNull()?.name.orEmpty() } }
                                        .take(20)
                                if (items.size >= 4) {
                                    TasteRow("taste_like_${artist.lowercase()}", "Because you like $artist", items.map { it.toTaste() })
                                } else {
                                    null
                                }
                            }
                        }.awaitAll()
                        .filterNotNull()
                }
            // The same song shouldn't show up in two rows.
            val shown = rows.flatMapTo(HashSet()) { row -> row.songs.map { it.id } }
            similar.forEach { row ->
                val songs = row.songs.filter { shown.add(it.id) }
                if (songs.size >= 4) rows += row.copy(songs = songs)
            }
            return rows
        }

        /** At most two songs per artist, so a row isn't one artist over and over. */
        private fun <T> varied(
            list: List<T>,
            artistOf: (T) -> String,
        ): List<T> {
            val count = HashMap<String, Int>()
            return list.filter { item ->
                val key = Discovery.artistKey(artistOf(item))
                val n = count.getOrDefault(key, 0)
                count[key] = n + 1
                n < 2
            }
        }

        private fun Song.toTaste() =
            TasteSong(
                id = id,
                title = song.title,
                artist = artists.joinToString(", ") { it.name },
                thumbnailUrl = song.thumbnailUrl,
                mediaItem = toMediaItem(),
            )

        private fun SongItem.toTaste() =
            TasteSong(
                id = id,
                title = title,
                artist = artists.joinToString(", ") { it.name },
                thumbnailUrl = thumbnail,
                mediaItem = toMediaItem(),
            )
    }

/** Adds the taste rows to Home's list. Tapping a song plays the row from that song. */
fun LazyListScope.tasteRowItems(
    rows: List<TasteRow>,
    onPlay: (row: TasteRow, index: Int) -> Unit,
) {
    rows.forEach { row ->
        item(key = row.key, contentType = "taste_row") {
            Column(Modifier.fillMaxWidth().padding(top = 18.dp)) {
                Text(
                    row.title,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    itemsIndexed(row.songs, key = { _, s -> s.id }) { index, song ->
                        TasteSongCard(song) { onPlay(row, index) }
                    }
                }
            }
        }
    }
}

@Composable
private fun TasteSongCard(
    song: TasteSong,
    onClick: () -> Unit,
) {
    Column(
        Modifier
            .width(140.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
    ) {
        AsyncImage(
            model = song.thumbnailUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
        )
        Text(
            song.title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
        Text(
            song.artist,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.height(18.dp),
        )
    }
}
