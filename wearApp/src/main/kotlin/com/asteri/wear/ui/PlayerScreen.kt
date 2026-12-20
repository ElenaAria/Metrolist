package com.asteri.wear.ui

import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.asteri.wear.LinkStatus
import com.asteri.wear.PhoneLink
import com.asteri.wear.R
import com.asteri.wear.TimedNowPlaying
import com.asteri.wear.protocol.WearCommand
import com.asteri.wear.protocol.WearCommandType
import kotlinx.coroutines.delay
import kotlin.math.abs

private const val ROTARY_STEP_PX = 48f
private const val VOLUME_LABEL_MS = 1_500L

@Composable
fun PlayerScreen(
    link: PhoneLink,
    onOpenQueue: () -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSmartDj: () -> Unit,
) {
    val status by link.status.collectAsState()
    val timed by link.nowPlaying.collectAsState()
    val artwork = link.artwork.collectAsState()
    val focusRequester = remember { FocusRequester() }
    var rotary by remember { mutableFloatStateOf(0f) }
    var volumeShownAt by remember { mutableLongStateOf(0L) }
    var showVolume by remember { mutableStateOf(false) }

    val state = timed?.state
    LaunchedEffect(volumeShownAt) {
        if (volumeShownAt == 0L) return@LaunchedEffect
        showVolume = true
        delay(VOLUME_LABEL_MS)
        showVolume = false
    }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    ScreenScaffold {
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    // The bezel or crown changes the phone's media volume.
                    .onRotaryScrollEvent { event ->
                        rotary += event.verticalScrollPixels
                        if (abs(rotary) >= ROTARY_STEP_PX) {
                            link.adjustVolume(if (rotary > 0) 1 else -1)
                            rotary = 0f
                            volumeShownAt = SystemClock.elapsedRealtime()
                        }
                        true
                    }.focusRequester(focusRequester)
                    .focusable(),
            contentAlignment = Alignment.Center,
        ) {
            when {
                status != LinkStatus.CONNECTED || state == null -> {
                    LinkMessage(status)
                }

                !state.hasMedia -> {
                    NothingPlaying(onOpenLibrary, onOpenSettings)
                }

                else -> {
                    ArtworkBackground(state.artKey, artwork)
                    timed?.let { ProgressRing(it) }
                    Column(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 30.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = state.title.orEmpty(),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.basicMarquee(),
                        )
                        val secondary =
                            if (showVolume && state.maxVolume > 0) {
                                stringResource(R.string.volume, state.volume, state.maxVolume)
                            } else {
                                state.artist.orEmpty()
                            }
                        Text(
                            text = secondary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                        Row(
                            modifier = Modifier.padding(vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = { link.command(WearCommand(WearCommandType.PREVIOUS)) }) {
                                Icon(painterResource(R.drawable.ic_skip_previous), stringResource(R.string.previous))
                            }
                            FilledIconButton(
                                onClick = {
                                    link.command(WearCommand(if (state.playing) WearCommandType.PAUSE else WearCommandType.PLAY))
                                },
                                modifier = Modifier.size(IconButtonDefaults.LargeButtonSize),
                            ) {
                                Icon(
                                    painter = painterResource(if (state.playing) R.drawable.ic_pause else R.drawable.ic_play),
                                    contentDescription = stringResource(if (state.playing) R.string.pause else R.string.play),
                                    modifier = Modifier.size(IconButtonDefaults.LargeIconSize),
                                )
                            }
                            IconButton(
                                onClick = { link.command(WearCommand(WearCommandType.NEXT)) },
                                enabled = state.hasNext,
                            ) {
                                Icon(painterResource(R.drawable.ic_skip_next), stringResource(R.string.next))
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            SmallIconButton(R.drawable.ic_queue_music, stringResource(R.string.queue), onOpenQueue)
                            SmallIconButton(
                                icon = if (state.liked) R.drawable.ic_favorite else R.drawable.ic_favorite_border,
                                label = stringResource(if (state.liked) R.string.unlike else R.string.like),
                                onClick = { link.command(WearCommand(WearCommandType.TOGGLE_LIKE)) },
                            )
                            SmallIconButton(
                                icon = R.drawable.ic_auto_awesome,
                                label = stringResource(R.string.smart_dj),
                                onClick = onOpenSmartDj,
                                active = state.smartDj.active,
                            )
                            SmallIconButton(R.drawable.ic_library_music, stringResource(R.string.library), onOpenLibrary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SmallIconButton(
    icon: Int,
    label: String,
    onClick: () -> Unit,
    active: Boolean = false,
) {
    val modifier = Modifier.size(IconButtonDefaults.SmallButtonSize)
    if (active) {
        FilledTonalIconButton(onClick = onClick, modifier = modifier) {
            Icon(painterResource(icon), label, modifier = Modifier.size(IconButtonDefaults.SmallIconSize))
        }
    } else {
        IconButton(onClick = onClick, modifier = modifier) {
            Icon(painterResource(icon), label, modifier = Modifier.size(IconButtonDefaults.SmallIconSize))
        }
    }
}

@Composable
private fun NothingPlaying(
    onOpenLibrary: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.nothing_playing),
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        FilledTonalButton(
            onClick = onOpenLibrary,
            modifier = Modifier.padding(top = 10.dp),
            icon = { Icon(painterResource(R.drawable.ic_library_music), contentDescription = null) },
            label = { Text(stringResource(R.string.library)) },
        )
        SmallIconButton(R.drawable.ic_settings, stringResource(R.string.settings), onOpenSettings)
    }
}

@Composable
private fun ArtworkBackground(
    artKey: String?,
    artwork: State<Map<String, ImageBitmap>>,
) {
    val image by remember(artKey, artwork) { derivedStateOf { artKey?.let { artwork.value[it] } } }
    image?.let {
        Image(
            bitmap = it,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)))
    }
}

// Owns the once-a-second tick, so only the ring redraws while a song plays.
@Composable
private fun ProgressRing(timed: TimedNowPlaying) {
    val duration = timed.state.durationMs
    if (duration <= 0) return
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(timed) {
        now = SystemClock.elapsedRealtime()
        while (timed.state.playing) {
            delay(1_000L - (SystemClock.elapsedRealtime() - timed.receivedAt) % 1_000L)
            now = SystemClock.elapsedRealtime()
        }
    }
    CircularProgressIndicator(
        progress = { (timed.positionAt(now).toFloat() / duration).coerceIn(0f, 1f) },
        modifier = Modifier.fillMaxSize().padding(2.dp),
        strokeWidth = 4.dp,
    )
}
