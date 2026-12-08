package moe.rukamori.archivetune.ui.screens.swipe

import moe.rukamori.archivetune.db.MusicDatabase
import moe.rukamori.archivetune.innertube.YouTube
import moe.rukamori.archivetune.innertube.models.PlaylistItem
import moe.rukamori.archivetune.innertube.models.SongItem
import moe.rukamori.archivetune.innertube.models.WatchEndpoint
import timber.log.Timber

/**
 * Where good suggestions come from, shared by Swipe and the Home taste rows.
 *
 * YouTube Music's own recommendations for the signed-in account come first: the personal shelves on
 * its home feed (your daily discover, Similar to…, Quick picks, Mixed for you) and the songs inside the
 * personal mixes there (Discover Mix, Supermix). Radio of songs you just liked fills in after that.
 * Songs you already know (played, liked or saved) are left out, and no artist dominates a batch.
 */
internal object Discovery {
    private val PersonalShelf =
        Regex(
            "daily discover|discover|similar to|quick picks|mixed for you|made for you|for you|new release|" +
                "fans might also like|more like|recommended",
            RegexOption.IGNORE_CASE,
        )

    /** Songs from YouTube's personal home shelves and personal mixes, best first. */
    suspend fun youTubePicks(): List<SongItem> {
        val first = YouTube.home().getOrNull() ?: return emptyList()
        val sections =
            first.sections +
                (first.continuation?.let { YouTube.home(it).getOrNull()?.sections }.orEmpty())
        val songs = ArrayList<SongItem>()
        val mixes = ArrayList<PlaylistItem>()
        for (section in sections) {
            if (!PersonalShelf.containsMatchIn(section.title)) continue
            for (item in section.items) {
                when (item) {
                    is SongItem -> songs += item
                    // RDTMAK… are YouTube's personal mixes (Discover Mix, Supermix, My Mix…).
                    is PlaylistItem -> if (item.id.startsWith("RDTMAK") || item.id.startsWith("RDAT")) mixes += item
                    else -> Unit
                }
            }
        }
        for (mix in mixes.take(4)) {
            val endpoint = mix.playEndpoint ?: WatchEndpoint(playlistId = mix.id)
            YouTube.next(endpoint).getOrNull()?.items?.let { songs += it }
        }
        Timber.tag("Discovery").d("YouTube picks: %d songs from %d mixes", songs.size, mixes.size)
        return songs.distinctBy { it.id }.shuffled()
    }

    /** YouTube's "songs like this" for one song. */
    suspend fun similarTo(videoId: String): List<SongItem> =
        YouTube
            .next(WatchEndpoint(videoId = videoId, playlistId = "RDAMVM$videoId"))
            .getOrNull()
            ?.items
            .orEmpty()
            .filter { it.id != videoId }

    /** Played before, liked or saved: not something to suggest. */
    suspend fun isKnown(
        database: MusicDatabase,
        id: String,
    ): Boolean {
        val song = database.getSongById(id)?.song ?: return false
        return song.liked || song.totalPlayTime > 0 || song.inLibrary != null
    }

    fun artistKey(artist: String): String = artist.substringBefore(",").substringBefore("&").trim().lowercase()
}
