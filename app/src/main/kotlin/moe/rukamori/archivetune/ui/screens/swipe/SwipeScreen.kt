package moe.rukamori.archivetune.ui.screens.swipe

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import coil3.compose.AsyncImage
import kotlinx.coroutines.launch
import moe.rukamori.archivetune.LocalPlayerConnection
import moe.rukamori.archivetune.R
import moe.rukamori.archivetune.playback.queues.ListQueue
import kotlin.math.abs

@Composable
fun SwipeScreen(
    navController: NavController,
    viewModel: SwipeViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val playerConnection = LocalPlayerConnection.current
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("swipe", android.content.Context.MODE_PRIVATE) }
    var autoplay by remember { mutableStateOf(prefs.getBoolean("autoplay", true)) }
    val top = state.deck.firstOrNull()

    // Play each card as it comes up (if "Play each song" is on).
    LaunchedEffect(top?.id, autoplay) {
        if (top == null || !autoplay || playerConnection == null) return@LaunchedEffect
        kotlinx.coroutines.delay(300)
        if (playerConnection.mediaMetadata.value?.id != top.id) {
            playerConnection.playQueue(ListQueue(title = state.title, items = listOf(top.mediaItem)))
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .windowInsetsPadding(WindowInsets.systemBars)
            .padding(horizontal = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { navController.navigateUp() }) {
                Icon(painterResource(R.drawable.arrow_back), contentDescription = "Back")
            }
            Text(
                state.title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    state.cleanup -> "${(state.total - state.deck.size + 1).coerceAtMost(state.total)} of ${state.total} · kept ${state.kept} · removed ${state.removed}"
                    else -> "${state.liked} liked so far"
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp,
                modifier = Modifier.weight(1f),
            )
            Text("Play each song", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.size(8.dp))
            Switch(
                checked = autoplay,
                onCheckedChange = {
                    autoplay = it
                    prefs.edit().putBoolean("autoplay", it).apply()
                },
            )
        }
        Text(
            if (state.cleanup) "Swipe right to keep a song, left to take it out. Your place is saved." else "Swipe right to add a song to your Liked songs, left to skip it.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(vertical = 8.dp),
        )

        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            when {
                state.loading -> CircularProgressIndicator()
                top == null && state.refilling && !state.cleanup ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(12.dp))
                        Text("Finding more songs like the ones you love…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                top == null ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            painterResource(if (state.cleanup) R.drawable.done else R.drawable.favorite),
                            null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(48.dp),
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(if (state.cleanup) "All done" else "That's everything for now", style = MaterialTheme.typography.titleMedium)
                        Text(
                            state.message
                                ?: if (state.cleanup) {
                                    "You went through the whole playlist: kept ${state.kept}, removed ${state.removed}."
                                } else {
                                    "You liked ${state.liked}. Come back later for more."
                                },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                else -> {
                    state.deck.getOrNull(1)?.let { next ->
                        key(next.id) {
                            CardFace(
                                next,
                                Modifier
                                    .graphicsLayer {
                                        scaleX = 0.94f
                                        scaleY = 0.94f
                                        translationY = 30f
                                        alpha = 0.55f
                                    },
                                cleanup = state.cleanup,
                                dragFraction = 0f,
                            )
                        }
                    }
                    key(top.id) {
                        DraggableCard(top, state.cleanup) { right -> viewModel.decide(right) }
                    }
                }
            }
        }

        Row(
            Modifier.padding(vertical = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(22.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledTonalIconButton(
                onClick = { viewModel.decide(false) },
                enabled = top != null,
                modifier = Modifier.size(68.dp),
                colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = Color(0x33F87171)),
            ) {
                Icon(painterResource(if (state.cleanup) R.drawable.delete else R.drawable.close), contentDescription = if (state.cleanup) "Remove" else "Skip", tint = Color(0xFFFCA5A5))
            }
            FilledTonalIconButton(onClick = viewModel::undo, enabled = state.canUndo, modifier = Modifier.size(48.dp)) {
                Icon(painterResource(R.drawable.undo), contentDescription = "Undo")
            }
            FilledTonalIconButton(
                onClick = { viewModel.decide(true) },
                enabled = top != null,
                modifier = Modifier.size(68.dp),
                colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = Color(0x334ADE80)),
            ) {
                Icon(painterResource(if (state.cleanup) R.drawable.done else R.drawable.favorite), contentDescription = if (state.cleanup) "Keep" else "Like", tint = Color(0xFF86EFAC))
            }
        }
    }
}

@Composable
private fun DraggableCard(
    card: SwipeCard,
    cleanup: Boolean,
    onDecide: (Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val offsetX = remember { Animatable(0f) }
    val offsetY = remember { Animatable(0f) }
    var widthPx by remember { mutableStateOf(1f) }
    CardFace(
        card,
        Modifier
            .onSizeChanged { widthPx = it.width.toFloat().coerceAtLeast(1f) }
            .graphicsLayer {
                translationX = offsetX.value
                translationY = offsetY.value * 0.3f
                rotationZ = offsetX.value / 40f
            }.pointerInput(card.id) {
                detectDragGestures(
                    onDragEnd = {
                        val threshold = widthPx * 0.3f
                        scope.launch {
                            if (abs(offsetX.value) > threshold) {
                                val right = offsetX.value > 0
                                offsetX.animateTo(if (right) widthPx * 1.6f else -widthPx * 1.6f, tween(200))
                                onDecide(right)
                            } else {
                                launch { offsetX.animateTo(0f, tween(200)) }
                                offsetY.animateTo(0f, tween(200))
                            }
                        }
                    },
                    onDragCancel = {
                        scope.launch {
                            launch { offsetX.animateTo(0f) }
                            offsetY.animateTo(0f)
                        }
                    },
                ) { change, drag ->
                    change.consume()
                    scope.launch {
                        offsetX.snapTo(offsetX.value + drag.x)
                        offsetY.snapTo(offsetY.value + drag.y)
                    }
                }
            },
        cleanup = cleanup,
        dragFraction = (offsetX.value / (widthPx * 0.3f)).coerceIn(-1f, 1f),
    )
}

@Composable
private fun CardFace(
    card: SwipeCard,
    modifier: Modifier,
    cleanup: Boolean,
    dragFraction: Float,
) {
    Box(
        modifier
            .widthIn(max = 380.dp)
            .fillMaxWidth()
            .aspectRatio(0.78f)
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0xFF1B1B22)),
    ) {
        Column(Modifier.fillMaxSize()) {
            AsyncImage(
                model = card.thumbnailUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.weight(1f).fillMaxWidth().background(Color(0xFF26262E)),
            )
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
                Text(card.title, color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(card.artist, color = Color.White.copy(alpha = 0.7f), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (dragFraction > 0f) {
            Stamp(if (cleanup) "KEEP" else "LIKE", Color(0xFF4ADE80), dragFraction, Modifier.align(Alignment.TopStart).padding(18.dp), -14f)
        } else if (dragFraction < 0f) {
            Stamp(if (cleanup) "REMOVE" else "SKIP", Color(0xFFF87171), -dragFraction, Modifier.align(Alignment.TopEnd).padding(18.dp), 14f)
        }
    }
}

@Composable
private fun Stamp(
    text: String,
    color: Color,
    alpha: Float,
    modifier: Modifier,
    rotation: Float,
) {
    Box(
        modifier
            .graphicsLayer {
                this.alpha = alpha
                rotationZ = rotation
            }.clip(RoundedCornerShape(8.dp))
            .background(Color.Black.copy(alpha = 0.45f))
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Text(text, color = color, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 2.sp)
    }
}
