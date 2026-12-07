package moe.rukamori.archivetune.ui.screens.swipe

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavController
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.rukamori.archivetune.R
import moe.rukamori.archivetune.db.MusicDatabase
import moe.rukamori.archivetune.db.entities.PlaylistEntity
import moe.rukamori.archivetune.innertube.YouTube
import moe.rukamori.archivetune.repository.PlaylistCreationRepository
import moe.rukamori.archivetune.ui.component.GenreSong
import moe.rukamori.archivetune.ui.component.PlaylistGenres
import timber.log.Timber
import java.time.LocalDateTime
import javax.inject.Inject

@Immutable
data class GenreGroup(
    val genre: String,
    val songIds: List<String>,
    val topArtists: String,
    val selected: Boolean,
)

@Immutable
data class SplitUiState(
    val playlistName: String = "",
    val prefix: String = "",
    val done: Int = 0,
    val total: Int = 0,
    val groups: List<GenreGroup>? = null,
    val creating: Boolean = false,
    val status: String? = null,
)

/**
 * Splits a playlist into smaller ones, one per genre. Every song gets a genre from Deezer (cached),
 * tiny genres are folded into "Other", and you pick which genres become playlists. New playlists are
 * also created on your YouTube account when sync is on. The original playlist isn't changed.
 */
@HiltViewModel
class SplitByGenreViewModel
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val database: MusicDatabase,
        private val creation: PlaylistCreationRepository,
        savedStateHandle: SavedStateHandle,
    ) : ViewModel() {
        private val playlistId: String = savedStateHandle.get<String>("playlistId").orEmpty()
        private val _state = MutableStateFlow(SplitUiState())
        val state: StateFlow<SplitUiState> = _state.asStateFlow()

        init {
            viewModelScope.launch { load() }
        }

        private suspend fun load() {
            val playlist = withContext(Dispatchers.IO) { database.getPlaylistById(playlistId) }
            val songs = withContext(Dispatchers.IO) { database.playlistSongs(playlistId).first() }.map { it.song }
            val name = playlist?.playlist?.name ?: "Playlist"
            _state.update { it.copy(playlistName = name, prefix = "$name · ", total = songs.size) }
            val genres =
                PlaylistGenres.genresFor(
                    context,
                    songs.map { GenreSong(it.id, it.song.title, it.artists.firstOrNull()?.name.orEmpty()) },
                ) { done, total -> _state.update { it.copy(done = done, total = total) } }
            val byGenre = LinkedHashMap<String, MutableList<moe.rukamori.archivetune.db.entities.Song>>()
            songs.forEach { song -> byGenre.getOrPut(genres[song.id].orEmpty().ifBlank { OTHER }) { mutableListOf() }.add(song) }
            // Tiny genres go into "Other" so you don't get a pile of 2-song playlists.
            val min = maxOf(4, (songs.size * 0.02).toInt())
            byGenre.keys.toList().forEach { genre ->
                val list = byGenre.getValue(genre)
                if (genre != OTHER && list.size < min) {
                    byGenre.getOrPut(OTHER) { mutableListOf() }.addAll(list)
                    byGenre.remove(genre)
                }
            }
            val groups =
                byGenre.entries
                    .sortedWith(compareBy<Map.Entry<String, MutableList<moe.rukamori.archivetune.db.entities.Song>>> { it.key == OTHER }.thenByDescending { it.value.size })
                    .map { (genre, list) ->
                        val artists =
                            list
                                .flatMap { s -> s.artists.map { it.name } }
                                .groupingBy { it }
                                .eachCount()
                                .entries
                                .sortedByDescending { it.value }
                                .take(3)
                                .joinToString(", ") { it.key }
                        GenreGroup(genre, list.map { it.id }, artists, selected = genre != OTHER)
                    }
            _state.update { it.copy(groups = groups) }
        }

        fun toggle(index: Int) =
            _state.update { s ->
                s.copy(groups = s.groups?.mapIndexed { i, g -> if (i == index) g.copy(selected = !g.selected) else g })
            }

        fun setPrefix(value: String) = _state.update { it.copy(prefix = value) }

        fun create() {
            val s = _state.value
            val picked = s.groups.orEmpty().filter { it.selected }
            if (picked.isEmpty() || s.creating) return
            _state.update { it.copy(creating = true, status = null) }
            viewModelScope.launch(Dispatchers.IO) {
                var made = 0
                try {
                    val sync = creation.getAvailability().isSyncEnabled
                    for (group in picked) {
                        val name = "${s.prefix}${group.genre}".take(150)
                        _state.update { it.copy(status = "Creating “$name” (${made + 1} of ${picked.size})…") }
                        val browseId =
                            if (sync) {
                                YouTube.createPlaylist(name, group.songIds.take(INITIAL_BATCH)).getOrNull()
                            } else {
                                null
                            }
                        if (browseId != null) {
                            group.songIds.drop(INITIAL_BATCH).forEach { id -> YouTube.addToPlaylist(browseId, id) }
                        }
                        val entity =
                            PlaylistEntity(
                                name = name,
                                browseId = browseId,
                                bookmarkedAt = LocalDateTime.now(),
                                isEditable = true,
                            )
                        database.withTransaction {
                            insert(entity)
                            getPlaylistById(entity.id)?.let { addSongToPlaylist(it, group.songIds) }
                        }
                        made++
                    }
                    _state.update {
                        it.copy(
                            creating = false,
                            status = "Done: $made new playlist${if (made == 1) "" else "s"}${if (sync) " (also on your YouTube account)" else ""}.",
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "Split by genre failed")
                    _state.update { it.copy(creating = false, status = "Stopped after $made: ${e.message?.take(100)}") }
                }
            }
        }

        private companion object {
            const val OTHER = "Other"
            const val INITIAL_BATCH = 100
        }
    }

private val GroupColors =
    listOf(Color(0xFFB388FF), Color(0xFFE0A3FF), Color(0xFF7DD3FC), Color(0xFFFCA5A5), Color(0xFFFDE68A), Color(0xFF86EFAC))

@Composable
fun SplitByGenreScreen(
    navController: NavController,
    viewModel: SplitByGenreViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .windowInsetsPadding(WindowInsets.systemBars),
    ) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { navController.navigateUp() }) {
                Icon(painterResource(R.drawable.arrow_back), contentDescription = "Back")
            }
            Text(
                "Split “${state.playlistName}” by genre",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            "Every song gets a genre, and you choose which genres become their own playlist. “${state.playlistName}” itself isn't changed.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        Spacer(Modifier.height(12.dp))
        val groups = state.groups
        if (groups == null) {
            Column(Modifier.padding(20.dp)) {
                LinearProgressIndicator(
                    progress = { if (state.total > 0) state.done / state.total.toFloat() else 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Text("Finding genres… ${state.done} of ${state.total}", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            }
            return@Column
        }
        OutlinedTextField(
            value = state.prefix,
            onValueChange = viewModel::setPrefix,
            label = { Text("Name each playlist (genre is added)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
        )
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(vertical = 8.dp),
        ) {
            itemsIndexed(groups, key = { _, g -> g.genre }) { i, g ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { viewModel.toggle(i) }
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = g.selected, onCheckedChange = { viewModel.toggle(i) })
                    Box(Modifier.size(10.dp).clip(CircleShape).background(GroupColors[i % GroupColors.size]))
                    Spacer(Modifier.size(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(g.genre, fontWeight = FontWeight.SemiBold)
                        Text(
                            g.topArtists,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text("${g.songIds.size} songs", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                }
            }
        }
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            state.status?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp) }
            val count = groups.count { it.selected }
            Button(
                onClick = viewModel::create,
                enabled = count > 0 && !state.creating,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (count > 0) "Create $count playlist${if (count == 1) "" else "s"}" else "Pick at least one genre")
            }
        }
    }
}
