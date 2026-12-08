@file:OptIn(ExperimentalLayoutApi::class)

package moe.rukamori.archivetune.ui.component

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@Immutable
data class GenreSong(
    val id: String,
    val title: String,
    val artist: String,
)

@Immutable
data class GenreShare(
    val name: String,
    val share: Float,
)

@Immutable
data class GenreSummary(
    val genres: List<GenreShare>,
    val matched: Int,
)

/**
 * YouTube doesn't give songs a genre, so a sample of the playlist is matched on Deezer (free, no key)
 * and each song takes its album's genre. Results are kept on the phone, so each song is only looked
 * up once. Same approach as the PC app.
 */
object PlaylistGenres {
    private const val PREFS = "playlist_genres"
    private const val MAX_SAMPLE = 60
    private val client =
        OkHttpClient
            .Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    private val summaries = ConcurrentHashMap<String, GenreSummary>()
    private val names =
        mapOf(
            "Rap/Hip Hop" to "Hip-Hop",
            "Films/Games" to "Soundtrack",
            "Latin Music" to "Latin",
            "Electro" to "Electronic",
            "African Music" to "Afro",
            "Asian Music" to "Asian",
            "Brazilian Music" to "Brazilian",
            "Indian Music" to "Indian",
            "Singer & Songwriter" to "Singer-songwriter",
        )

    fun cached(key: String): GenreSummary? = summaries[key]

    /** Genre of every song ("" when Deezer doesn't know it), for splitting a playlist. */
    suspend fun genresFor(
        context: Context,
        songs: List<GenreSong>,
        onProgress: (done: Int, total: Int) -> Unit,
    ): Map<String, String> =
        withContext(Dispatchers.IO) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val gate = Semaphore(3)
            val done = java.util.concurrent.atomic.AtomicInteger(0)
            val result = ConcurrentHashMap<String, String>()
            coroutineScope {
                songs
                    .map { song ->
                        async {
                            gate.withPermit {
                                val genre =
                                    try {
                                        genreOf(prefs, song)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        null
                                    }
                                result[song.id] = genre.orEmpty()
                                val n = done.incrementAndGet()
                                if (n % 4 == 0 || n == songs.size) onProgress(n, songs.size)
                            }
                        }
                    }.awaitAll()
            }
            result
        }

    suspend fun summarize(
        context: Context,
        key: String,
        songs: List<GenreSong>,
    ): GenreSummary =
        withContext(Dispatchers.IO) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val list = songs.filter { it.id.isNotBlank() && it.title.isNotBlank() }
            val step = maxOf(1f, list.size / MAX_SAMPLE.toFloat())
            val sample =
                buildList {
                    var i = 0f
                    while (i < list.size && size < MAX_SAMPLE) {
                        add(list[i.toInt()])
                        i += step
                    }
                }
            val gate = Semaphore(3)
            val found =
                coroutineScope {
                    sample
                        .map { song ->
                            async {
                                gate.withPermit {
                                    try {
                                        genreOf(prefs, song)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        Timber.tag("PlaylistGenres").d("Lookup failed for %s: %s", song.id, e.message)
                                        null
                                    }
                                }
                            }
                        }.awaitAll()
                        .filterNotNull()
                        .filter { it.isNotBlank() }
                }
            val total = found.size
            val summary =
                GenreSummary(
                    genres =
                        found
                            .groupingBy { it }
                            .eachCount()
                            .entries
                            .sortedByDescending { it.value }
                            .map { GenreShare(it.key, it.value / total.toFloat()) },
                    matched = total,
                )
            // Only remember a real result: if every lookup failed (offline), try again next time.
            if (summary.matched > 0) summaries[key] = summary
            summary
        }

    private fun genreOf(
        prefs: android.content.SharedPreferences,
        song: GenreSong,
    ): String? {
        prefs.getString("s:${song.id}", null)?.let { return it }
        val artist = cleanArtist(song.artist)
        val title = cleanTitle(song.title, artist)
        if (title.isBlank()) return null
        val hit =
            search("artist:\"$artist\" track:\"$title\"")
                ?: search("$artist $title")
        var genre = ""
        val albumId = (hit?.get("album") as? JsonObject)?.get("id")?.prim()?.longOrNull
        if (albumId != null) {
            val cachedAlbum = prefs.getString("a:$albumId", null)
            genre =
                cachedAlbum ?: run {
                    val album = get("https://api.deezer.com/album/$albumId") as? JsonObject
                    val raw =
                        ((album?.get("genres") as? JsonObject)?.get("data") as? JsonArray)
                            ?.firstOrNull()
                            ?.let { (it as? JsonObject)?.get("name")?.prim()?.contentOrNull }
                            .orEmpty()
                    val name = names[raw] ?: raw
                    prefs.edit().putString("a:$albumId", name).apply()
                    name
                }
        }
        // A song Deezer doesn't know is remembered as "" so it isn't looked up again. (Network errors
        // throw before this, so they are retried next time.)
        prefs.edit().putString("s:${song.id}", genre).apply()
        return genre
    }

    private fun search(query: String): JsonObject? {
        val url =
            "https://api.deezer.com/search"
                .toHttpUrl()
                .newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("limit", "1")
                .build()
                .toString()
        val data = (get(url) as? JsonObject)?.get("data") as? JsonArray
        return data?.firstOrNull() as? JsonObject
    }

    // Deezer allows about 50 requests per 5 seconds: keep to ~8 a second across all lookups.
    private val slotLock = Any()
    private var nextSlot = 0L

    private fun waitForSlot() {
        val wait =
            synchronized(slotLock) {
                val now = System.currentTimeMillis()
                val at = maxOf(now, nextSlot)
                nextSlot = at + 125
                at - now
            }
        if (wait > 0) Thread.sleep(wait)
    }

    private fun get(url: String): JsonElement? {
        repeat(4) {
            waitForSlot()
            val request = Request.Builder().url(url).header("User-Agent", "ArchiveTune").build()
            val body =
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw java.io.IOException("Deezer HTTP ${response.code}")
                    response.body.string()
                }
            val json = Json.parseToJsonElement(body)
            val code = ((json as? JsonObject)?.get("error") as? JsonObject)?.get("code")?.prim()?.intOrNull
            if (code != 4) return json // 4 = Deezer rate limit: wait and try again
            Thread.sleep(2000)
        }
        throw java.io.IOException("Deezer is busy") // not cached, so it's tried again next time
    }

    private fun JsonElement.prim(): JsonPrimitive? = this as? JsonPrimitive

    private fun cleanTitle(
        title: String,
        artist: String,
    ): String {
        var t = title
        val parts = t.split(Regex("\\s[-–—]\\s"))
        if (parts.size > 1 && artist.isNotBlank() && parts[0].contains(artist.take(6), ignoreCase = true)) {
            t = parts.drop(1).joinToString(" - ")
        }
        return t
            .replace(Regex("\\s*[(\\[{][^)\\]}]*[)\\]}]"), "")
            .replace(Regex("\\s+(ft\\.?|feat\\.?|featuring|prod\\.?)\\s.*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[\"“”]"), "")
            .trim()
    }

    private fun cleanArtist(artist: String): String =
        artist
            .split(Regex(",|&| x | X |\\s+(?:ft\\.?|feat\\.?|featuring)\\s"))
            .first()
            .replace(Regex("\\s*-\\s*Topic$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("VEVO$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[\"“”]"), "")
            .trim()
}

/**
 * "Mostly Hip-Hop" line, a coloured bar and the top genres with their share, under a playlist header.
 * Tapping a genre narrows the playlist to that genre ([onSelect]); tapping it again or "Show all" clears it.
 */
@Composable
fun PlaylistGenreSummary(
    key: String,
    songs: List<GenreSong>,
    modifier: Modifier = Modifier,
    selected: String? = null,
    sortingProgress: Pair<Int, Int>? = null,
    onSelect: ((String?) -> Unit)? = null,
) {
    if (songs.size < 3) return
    val context = LocalContext.current
    val stateKey = "$key:${songs.size}"
    val summary by produceState(PlaylistGenres.cached(stateKey), stateKey) {
        if (value == null) {
            value =
                try {
                    PlaylistGenres.summarize(context, stateKey, songs)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    GenreSummary(emptyList(), 0)
                }
        }
    }
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val palette =
        remember {
            listOf(Color(0xFFB388FF), Color(0xFFE0A3FF), Color(0xFF7DD3FC), Color(0xFFFCA5A5), Color(0xFFFDE68A))
        }
    Column(modifier = modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)) {
        val current = summary
        if (current == null) {
            Text("Working out the genres…", color = dim, fontSize = 13.sp)
            return@Column
        }
        if (current.genres.isEmpty()) return@Column
        val top = current.genres.take(5)
        Text(
            buildAnnotatedString {
                append("Mostly ")
                withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)) {
                    append(top.first().name)
                }
            },
            color = dim,
            fontSize = 14.sp,
        )
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(50))
                .background(Color.White.copy(alpha = 0.10f)),
        ) {
            top.forEachIndexed { i, g ->
                if (g.share > 0f) {
                    Box(Modifier.weight(g.share).fillMaxHeight().background(palette[i]))
                }
            }
            val rest = 1f - top.sumOf { it.share.toDouble() }.toFloat()
            if (rest > 0.005f) Spacer(Modifier.weight(rest))
        }
        Spacer(Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            top.forEachIndexed { i, g ->
                val isSelected = selected == g.name
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(if (isSelected) palette[i].copy(alpha = 0.28f) else Color.White.copy(alpha = 0.06f))
                            .then(
                                if (onSelect != null) {
                                    Modifier.clickable { onSelect(if (isSelected) null else g.name) }
                                } else {
                                    Modifier
                                },
                            ).padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(palette[i]))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        g.name,
                        fontSize = 13.sp,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("${(g.share * 100).toInt()}%", fontSize = 13.sp, color = dim)
                }
            }
            if (selected != null && onSelect != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.2f))
                            .clickable { onSelect(null) }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text("✕  Show all", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
        when {
            sortingProgress != null ->
                Text(
                    "Sorting songs by genre… ${sortingProgress.first} of ${sortingProgress.second}",
                    color = dim,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
            selected == null && onSelect != null ->
                Text("Tap a genre to play just those songs", color = dim, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
        }
    }
}
