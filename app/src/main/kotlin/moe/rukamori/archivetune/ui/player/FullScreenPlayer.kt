package moe.rukamori.archivetune.ui.player

import android.content.res.Configuration
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import moe.rukamori.archivetune.R
import moe.rukamori.archivetune.lyrics.LyricsEntry
import moe.rukamori.archivetune.lyrics.LyricsUtils
import moe.rukamori.archivetune.models.MediaMetadata

/**
 * Full-screen player like the PC app's: the artwork blurred behind everything, a big cover, synced
 * lyrics that follow the song, and the basic controls. System bars are hidden and the screen stays on
 * while it's open (handled by the activity). Back or the arrow closes it.
 */
@Composable
fun FullScreenPlayer(
    mediaMetadata: MediaMetadata,
    isPlaying: Boolean,
    position: Long,
    duration: Long,
    sliderPosition: Long?,
    canSkipPrevious: Boolean,
    canSkipNext: Boolean,
    lyricsText: String?,
    lyricsSyncOffset: Int,
    onPlayPause: () -> Unit,
    onSkipPrevious: () -> Unit,
    onSkipNext: () -> Unit,
    onSeek: (Long) -> Unit,
    onSeekFinished: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onExit)
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    // Stored lyrics can be LRC, Apple-style TTML (XML) or plain text; read each the way the lyrics screen does.
    val text = lyricsText?.takeIf { it.isNotBlank() && it.trim() != "LYRICS_NOT_FOUND" }
    val isTtml = remember(text) { text != null && LyricsUtils.isTtml(text) }
    val lines =
        remember(text) {
            text
                ?.let { runCatching { if (isTtml) LyricsUtils.parseTtml(it) else LyricsUtils.parseLyrics(it) }.getOrNull() }
                .orEmpty()
                .filter { it.text.isNotBlank() }
        }
    val synced = lines.size > 1 && lines.any { it.time > 0L }
    val plainLines =
        remember(text, synced) {
            when {
                synced || text == null -> emptyList()
                isTtml -> lines.map { it.text.trim() } // never show the raw XML
                else -> text.lines().map { it.replace(Regex("^\\[[^]]*]"), "").trim() }.filter { it.isNotBlank() }
            }
        }
    val currentIndex = if (synced) LyricsUtils.findCurrentLineIndex(lines, position + lyricsSyncOffset.toLong()) else -1

    Box(modifier.fillMaxSize().background(Color.Black)) {
        // Blurred artwork behind everything, darkened so text stays readable.
        AsyncImage(
            model = mediaMetadata.thumbnailUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier =
                Modifier
                    .fillMaxSize()
                    .then(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Modifier.blur(70.dp) else Modifier),
        )
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Black.copy(alpha = 0.55f), Color.Black.copy(alpha = 0.72f), Color.Black.copy(alpha = 0.92f)),
                    ),
                ),
        )

        if (landscape) {
            Row(Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 18.dp)) {
                Column(
                    Modifier.weight(0.9f).fillMaxHeight(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Cover(mediaMetadata, Modifier.weight(1f, fill = false).aspectRatio(1f))
                    Spacer(Modifier.height(14.dp))
                    SongInfo(mediaMetadata, center = true)
                    Spacer(Modifier.height(10.dp))
                    Controls(isPlaying, position, duration, sliderPosition, canSkipPrevious, canSkipNext, onPlayPause, onSkipPrevious, onSkipNext, onSeek, onSeekFinished)
                }
                Spacer(Modifier.size(28.dp))
                Box(Modifier.weight(1.1f).fillMaxHeight()) {
                    LyricsPane(lines, plainLines, synced, currentIndex)
                }
            }
        } else {
            Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 20.dp)) {
                Spacer(Modifier.height(36.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Cover(mediaMetadata, Modifier.size(96.dp))
                    Spacer(Modifier.size(16.dp))
                    Box(Modifier.weight(1f)) { SongInfo(mediaMetadata, center = false) }
                }
                Spacer(Modifier.height(18.dp))
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (lines.isEmpty() && plainLines.isEmpty()) {
                        // No lyrics: the cover takes the space instead.
                        Cover(mediaMetadata, Modifier.align(Alignment.Center).fillMaxWidth().aspectRatio(1f))
                    } else {
                        LyricsPane(lines, plainLines, synced, currentIndex)
                    }
                }
                Spacer(Modifier.height(12.dp))
                Controls(isPlaying, position, duration, sliderPosition, canSkipPrevious, canSkipNext, onPlayPause, onSkipPrevious, onSkipNext, onSeek, onSeekFinished)
                Spacer(Modifier.height(12.dp))
            }
        }

        IconButton(
            onClick = onExit,
            modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
        ) {
            Icon(painterResource(R.drawable.expand_more), contentDescription = "Close full screen", tint = Color.White)
        }
    }
}

@Composable
private fun Cover(
    metadata: MediaMetadata,
    modifier: Modifier,
) {
    AsyncImage(
        model = metadata.thumbnailUrl,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier.clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = 0.08f)),
    )
}

@Composable
private fun SongInfo(
    metadata: MediaMetadata,
    center: Boolean,
) {
    Column(horizontalAlignment = if (center) Alignment.CenterHorizontally else Alignment.Start) {
        Text(
            metadata.title,
            color = Color.White,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = if (center) TextAlign.Center else TextAlign.Start,
        )
        Text(
            metadata.artists.joinToString(", ") { it.name },
            color = Color.White.copy(alpha = 0.7f),
            fontSize = 15.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun BoxScope.LyricsPane(
    lines: List<LyricsEntry>,
    plainLines: List<String>,
    synced: Boolean,
    currentIndex: Int,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(currentIndex) {
        if (synced && currentIndex >= 0) listState.animateScrollToItem(currentIndex, scrollOffset = -220)
    }
    if (!synced && plainLines.isEmpty() && lines.isEmpty()) {
        Text(
            "No lyrics for this song",
            color = Color.White.copy(alpha = 0.6f),
            fontSize = 18.sp,
            modifier = Modifier.align(Alignment.Center),
        )
        return
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 120.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (synced) {
            itemsIndexed(lines, key = { i, l -> "$i:${l.time}" }) { i, line ->
                val color by animateColorAsState(
                    when {
                        i == currentIndex -> Color.White
                        i < currentIndex -> Color.White.copy(alpha = 0.45f)
                        else -> Color.White.copy(alpha = 0.3f)
                    },
                    tween(250),
                    label = "lyricColor",
                )
                Text(
                    line.text,
                    color = color,
                    fontSize = 26.sp,
                    lineHeight = 32.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        } else {
            itemsIndexed(plainLines) { _, text ->
                Text(text, color = Color.White.copy(alpha = 0.85f), fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun Controls(
    isPlaying: Boolean,
    position: Long,
    duration: Long,
    sliderPosition: Long?,
    canSkipPrevious: Boolean,
    canSkipNext: Boolean,
    onPlayPause: () -> Unit,
    onSkipPrevious: () -> Unit,
    onSkipNext: () -> Unit,
    onSeek: (Long) -> Unit,
    onSeekFinished: () -> Unit,
) {
    Column(Modifier.widthIn(max = 520.dp).fillMaxWidth()) {
        val shown = sliderPosition ?: position
        Slider(
            value = if (duration > 0) (shown.toFloat() / duration).coerceIn(0f, 1f) else 0f,
            onValueChange = { if (duration > 0) onSeek((it * duration).toLong()) },
            onValueChangeFinished = onSeekFinished,
            colors =
                SliderDefaults.colors(
                    thumbColor = Color.White,
                    activeTrackColor = Color.White,
                    inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                ),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatTime(shown), color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
            Text(formatTime(duration), color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onSkipPrevious, enabled = canSkipPrevious, modifier = Modifier.size(56.dp)) {
                Icon(painterResource(R.drawable.skip_previous), null, tint = Color.White, modifier = Modifier.size(34.dp))
            }
            Spacer(Modifier.size(20.dp))
            Box(
                Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(Color.White)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onPlayPause,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(if (isPlaying) R.drawable.pause else R.drawable.play),
                    contentDescription = null,
                    tint = Color.Black,
                    modifier = Modifier.size(36.dp),
                )
            }
            Spacer(Modifier.size(20.dp))
            IconButton(onClick = onSkipNext, enabled = canSkipNext, modifier = Modifier.size(56.dp)) {
                Icon(painterResource(R.drawable.skip_next), null, tint = Color.White, modifier = Modifier.size(34.dp))
            }
        }
    }
}

private fun formatTime(ms: Long): String {
    val total = (ms.coerceAtLeast(0L) / 1000L)
    return "%d:%02d".format(total / 60, total % 60)
}
