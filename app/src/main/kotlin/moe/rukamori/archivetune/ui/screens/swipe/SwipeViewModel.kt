package moe.rukamori.archivetune.ui.screens.swipe

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.rukamori.archivetune.db.MusicDatabase
import moe.rukamori.archivetune.db.entities.PlaylistSongMap
import moe.rukamori.archivetune.db.entities.Song
import moe.rukamori.archivetune.extensions.toMediaItem
import moe.rukamori.archivetune.innertube.YouTube
import moe.rukamori.archivetune.innertube.models.SongItem
import moe.rukamori.archivetune.innertube.models.WatchEndpoint
import moe.rukamori.archivetune.repository.RecommendedPlaylistRepository
import moe.rukamori.archivetune.ui.menu.removeSongFromRemotePlaylist
import moe.rukamori.archivetune.utils.SyncUtils
import timber.log.Timber
import javax.inject.Inject

@Immutable
data class SwipeCard(
    val id: String,
    val title: String,
    val artist: String,
    val thumbnailUrl: String?,
    val mediaItem: MediaItem,
    val mapId: Int? = null,
)

@Immutable
data class SwipeUiState(
    val loading: Boolean = true,
    val title: String = "Swipe",
    val cleanup: Boolean = false,
    val deck: List<SwipeCard> = emptyList(),
    val total: Int = 0,
    val kept: Int = 0,
    val removed: Int = 0,
    val liked: Int = 0,
    val canUndo: Boolean = false,
    val message: String? = null,
    val refilling: Boolean = false,
)

/**
 * Swipe page. Without a playlist it shows your Recommended for you songs: right adds a song to Liked
 * songs, left skips it (it isn't shown here again). With a playlist it's a clean-up: right keeps the
 * song, left removes it from the playlist (and from YouTube for synced playlists). Your place in a
 * clean-up is remembered.
 */
@HiltViewModel
class SwipeViewModel
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val database: MusicDatabase,
        private val syncUtils: SyncUtils,
        private val recommended: RecommendedPlaylistRepository,
        savedStateHandle: SavedStateHandle,
    ) : ViewModel() {
        private val playlistId: String? = savedStateHandle.get<String>("playlistId")?.takeIf { it.isNotBlank() }
        private val prefs = context.getSharedPreferences("swipe", Context.MODE_PRIVATE)
        private val _state = MutableStateFlow(SwipeUiState(cleanup = playlistId != null, refilling = playlistId == null))
        val state: StateFlow<SwipeUiState> = _state.asStateFlow()
        private val undo = ArrayDeque<Pair<SwipeCard, Boolean>>()

        // Endless discover: when cards run low, more come from YouTube's "songs like this" for songs you
        // just swiped right on, your liked songs and your most played, so they stay close to your taste.
        private val sessionLikes = ArrayList<String>()
        private val usedSeeds = HashSet<String>()
        private val seedPool = ArrayDeque<String>()
        private var refillJob: Job? = null

        init {
            viewModelScope.launch {
                load()
                maybeRefill()
            }
        }

        private fun maybeRefill() {
            if (playlistId != null || refillJob?.isActive == true || _state.value.deck.size >= REFILL_AT) return
            refillJob =
                viewModelScope.launch(Dispatchers.IO) {
                    _state.update { it.copy(refilling = true) }
                    try {
                        refill()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "Swipe refill failed")
                    } finally {
                        _state.update { it.copy(refilling = false) }
                    }
                }
        }

        private var youTubePicksUsed = false
        private var recommendedUsed = false

        private suspend fun refill() {
            val seen = readSet(seenKey)
            val fresh = LinkedHashMap<String, SwipeCard>()
            val perArtist = HashMap<String, Int>()
            _state.value.deck.forEach { perArtist.merge(Discovery.artistKey(it.artist), 1, Int::plus) }

            suspend fun offer(card: SwipeCard): Boolean {
                if (card.id in seen || card.id in fresh || _state.value.deck.any { it.id == card.id }) return false
                if (Discovery.isKnown(database, card.id)) return false // already yours: not a discovery
                val artist = Discovery.artistKey(card.artist)
                if ((perArtist[artist] ?: 0) >= MAX_PER_ARTIST) return false // keep it varied
                perArtist.merge(artist, 1, Int::plus)
                fresh[card.id] = card
                return true
            }

            // 1. YouTube Music's own recommendations for your account (daily discover, mixes, quick picks).
            if (!youTubePicksUsed) {
                youTubePicksUsed = true
                Discovery.youTubePicks().filter { (it.duration ?: 0) <= 10 * 60 }.forEach { offer(it.toCard()) }
            }
            // 2. Your Recommended for you list (built from "the main playlist").
            if (fresh.size < BATCH && !recommendedUsed) {
                recommendedUsed = true
                try {
                    recommended.refreshIfStale()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "Recommended refresh failed; using the saved list")
                }
                database
                    .playlistSongs(RecommendedPlaylistRepository.PLAYLIST_ID)
                    .first()
                    .shuffled()
                    .forEach { offer(it.song.toCard(null)) }
            }
            // 3. Songs like the ones you swipe right on / like / play most (never the same seed twice).
            var attempts = 0
            while (fresh.size < BATCH && attempts < 6) {
                attempts++
                val seed = nextSeed() ?: break
                Discovery.similarTo(seed).filter { (it.duration ?: 0) <= 10 * 60 }.forEach { offer(it.toCard()) }
            }
            if (fresh.isNotEmpty()) {
                // Mix artists so the same one doesn't come up twice in a row.
                _state.update { s -> s.copy(deck = s.deck + interleave(fresh.values.shuffled()), message = null) }
            } else if (_state.value.deck.isEmpty()) {
                _state.update {
                    it.copy(message = "Couldn't find new songs right now. Check your connection, or like a few songs and come back.")
                }
            }
        }

        /** Orders cards so the same artist never appears twice in a row when it can be avoided. */
        private fun interleave(cards: List<SwipeCard>): List<SwipeCard> {
            val left = cards.toMutableList()
            val out = ArrayList<SwipeCard>(cards.size)
            var lastArtist = _state.value.deck.lastOrNull()?.let { Discovery.artistKey(it.artist) }
            while (left.isNotEmpty()) {
                val i = left.indexOfFirst { Discovery.artistKey(it.artist) != lastArtist }.takeIf { it >= 0 } ?: 0
                val card = left.removeAt(i)
                lastArtist = Discovery.artistKey(card.artist)
                out += card
            }
            return out
        }

        private suspend fun nextSeed(): String? {
            // Strongest signal first: what you've just swiped right on.
            sessionLikes.lastOrNull { it !in usedSeeds }?.let {
                usedSeeds += it
                return it
            }
            if (seedPool.isEmpty()) {
                val monthAgo = System.currentTimeMillis() - 90L * 24 * 60 * 60 * 1000
                val liked = database.likedSongsByCreateDateAsc().first().map { it.id }.takeLast(120)
                val top = database.mostPlayedSongs(fromTimeStamp = monthAgo, limit = 40).first().map { it.id }
                seedPool.addAll((liked.shuffled().take(50) + top.shuffled()).distinct().shuffled().filter { it !in usedSeeds })
                if (seedPool.isEmpty()) usedSeeds.clear() // went through everything: start the rotation again
            }
            return seedPool.removeFirstOrNull()?.also { usedSeeds += it }
        }

        private fun SongItem.toCard() =
            SwipeCard(
                id = id,
                title = title,
                artist = artists.joinToString(", ") { it.name },
                thumbnailUrl = thumbnail,
                mediaItem = toMediaItem(),
            )

        private val seenKey get() = "seen"
        private val cleanKey get() = "clean:$playlistId"

        private fun readSet(key: String): MutableSet<String> = prefs.getStringSet(key, emptySet()).orEmpty().toMutableSet()

        private fun writeSet(
            key: String,
            set: Set<String>,
        ) = prefs.edit().putStringSet(key, if (set.size > 5000) set.toList().takeLast(4000).toSet() else set).apply()

        private suspend fun load() {
            val result =
                withContext(Dispatchers.IO) {
                    try {
                        if (playlistId != null) {
                            val playlist = database.getPlaylistById(playlistId)
                            val songs = database.playlistSongs(playlistId).first()
                            var done = readSet(cleanKey)
                            if (songs.all { it.song.id in done }) {
                                done = mutableSetOf()
                                writeSet(cleanKey, done)
                            }
                            val deck = songs.filter { it.song.id !in done }.map { it.song.toCard(it.map.id) }
                            Triple(playlist?.playlist?.name ?: "playlist", deck, songs.size)
                        } else {
                            // Cards come from the refill sources (YouTube's picks for you first), see refill().
                            Triple("Swipe", emptyList<SwipeCard>(), 0)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "Swipe deck failed")
                        null
                    }
                }
            if (result == null) {
                _state.update { it.copy(loading = false, message = "Couldn't load songs. Check your connection and try again.") }
                return
            }
            val (name, deck, total) = result
            _state.update {
                it.copy(
                    loading = false,
                    title = if (playlistId != null) "Clean up “$name”" else name,
                    deck = deck,
                    total = total,
                    message =
                        null,
                )
            }
        }

        private fun Song.toCard(mapId: Int?) =
            SwipeCard(
                id = id,
                title = song.title,
                artist = artists.joinToString(", ") { it.name },
                thumbnailUrl = song.thumbnailUrl,
                mediaItem = toMediaItem(),
                mapId = mapId,
            )

        /** right = like / keep, left = skip / remove. */
        fun decide(right: Boolean) {
            val card = _state.value.deck.firstOrNull() ?: return
            undo.addLast(card to right)
            if (undo.size > 50) undo.removeFirst()
            _state.update {
                it.copy(
                    deck = it.deck.drop(1),
                    kept = it.kept + if (it.cleanup && right) 1 else 0,
                    removed = it.removed + if (it.cleanup && !right) 1 else 0,
                    liked = it.liked + if (!it.cleanup && right) 1 else 0,
                    canUndo = true,
                )
            }
            maybeRefill()
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    if (playlistId != null) {
                        writeSet(cleanKey, readSet(cleanKey).apply { add(card.id) })
                        if (!right) removeFromPlaylist(card)
                    } else {
                        writeSet(seenKey, readSet(seenKey).apply { add(card.id) })
                        if (right) {
                            sessionLikes += card.id
                            setLiked(card.id, true)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "Swipe action failed")
                    _state.update { it.copy(message = "Couldn't save that last one: ${e.message?.take(80)}") }
                }
            }
        }

        fun undo() {
            val (card, right) = undo.removeLastOrNull() ?: return
            _state.update {
                it.copy(
                    deck = listOf(card) + it.deck,
                    kept = it.kept - if (it.cleanup && right) 1 else 0,
                    removed = it.removed - if (it.cleanup && !right) 1 else 0,
                    liked = it.liked - if (!it.cleanup && right) 1 else 0,
                    canUndo = undo.isNotEmpty(),
                )
            }
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    if (playlistId != null) {
                        writeSet(cleanKey, readSet(cleanKey).apply { remove(card.id) })
                        if (!right) addBack(card)
                    } else {
                        writeSet(seenKey, readSet(seenKey).apply { remove(card.id) })
                        if (right) {
                            sessionLikes.remove(card.id)
                            setLiked(card.id, false)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "Swipe undo failed")
                }
            }
        }

        fun clearMessage() = _state.update { it.copy(message = null) }

        private companion object {
            const val REFILL_AT = 8
            const val BATCH = 15
            const val MAX_PER_ARTIST = 2
        }

        private suspend fun setLiked(
            songId: String,
            liked: Boolean,
        ) {
            val requested =
                database.withTransaction {
                    val current = getSongById(songId)?.song ?: return@withTransaction null
                    if (current.liked == liked) null else current.toggleLike()
                } ?: return
            syncUtils.likeSong(requested).getOrThrow()
        }

        private suspend fun removeFromPlaylist(card: SwipeCard) {
            val id = playlistId ?: return
            val browseId = database.getPlaylistById(id)?.playlist?.browseId
            // Positions shift as songs are removed, so look the entry up fresh.
            val map: PlaylistSongMap =
                database.playlistSongs(id).first().firstOrNull { it.map.id == card.mapId }?.map
                    ?: database.playlistSongs(id).first().firstOrNull { it.song.id == card.id }?.map
                    ?: return
            if (browseId != null) removeSongFromRemotePlaylist(browseId, map).getOrThrow()
            database.withTransaction {
                move(map.playlistId, map.position, Int.MAX_VALUE)
                delete(map.copy(position = Int.MAX_VALUE))
            }
        }

        private suspend fun addBack(card: SwipeCard) {
            val id = playlistId ?: return
            val playlist = database.getPlaylistById(id) ?: return
            val setVideoId = playlist.playlist.browseId?.let { YouTube.addToPlaylist(it, card.id).getOrNull() }
            database.withTransaction {
                addSongEntriesToPlaylist(playlist, listOf(card.id to setVideoId?.toString()))
            }
        }
    }
