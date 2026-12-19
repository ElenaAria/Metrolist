package com.asteri.wear.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.asteri.wear.LinkStatus
import com.asteri.wear.PhoneLink
import com.asteri.wear.R
import com.asteri.wear.protocol.WearCommand
import com.asteri.wear.protocol.WearCommandType
import com.asteri.wear.protocol.WearRepeatMode

// Items before the songs: the header and the shuffle and repeat row.
private const val LEADING_ITEMS = 2

@Composable
fun QueueScreen(
    link: PhoneLink,
    onPlayed: () -> Unit,
) {
    val status by link.status.collectAsState()
    val queue by link.queue.collectAsState()
    val timed by link.nowPlaying.collectAsState()
    val artwork = link.artwork.collectAsState()
    val listState = rememberTransformingLazyColumnState()
    var scrolled by remember { mutableStateOf(false) }

    DisposableEffect(link) {
        link.watchQueue(true)
        onDispose { link.watchQueue(false) }
    }
    LaunchedEffect(queue) {
        val current = queue ?: return@LaunchedEffect
        if (scrolled || current.currentIndex < 0) return@LaunchedEffect
        listState.scrollToItem((current.currentIndex - current.offset + LEADING_ITEMS - 1).coerceAtLeast(0))
        scrolled = true
    }

    ScreenScaffold(scrollState = listState) { contentPadding ->
        if (status != LinkStatus.CONNECTED) {
            LinkMessage(status)
            return@ScreenScaffold
        }
        TransformingLazyColumn(state = listState, contentPadding = contentPadding) {
            item { ListHeader { Text(stringResource(R.string.queue)) } }
            item {
                val state = timed?.state
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ModeButton(
                        active = state?.shuffle == true,
                        icon = R.drawable.ic_shuffle,
                        label = stringResource(R.string.shuffle),
                        onClick = { link.command(WearCommand(WearCommandType.TOGGLE_SHUFFLE)) },
                    )
                    ModeButton(
                        active = state != null && state.repeat != WearRepeatMode.OFF,
                        icon = if (state?.repeat == WearRepeatMode.ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat,
                        label = stringResource(R.string.repeat),
                        onClick = { link.command(WearCommand(WearCommandType.CYCLE_REPEAT)) },
                    )
                }
            }
            val current = queue
            if (current != null) {
                items(current.items.size) { position ->
                    val entry = current.items[position]
                    val index = current.offset + position
                    Button(
                        onClick = {
                            link.command(WearCommand(WearCommandType.PLAY_QUEUE_INDEX, index = index))
                            onPlayed()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors =
                            if (index == current.currentIndex) {
                                ButtonDefaults.buttonColors()
                            } else {
                                ButtonDefaults.filledTonalButtonColors()
                            },
                        icon = { Thumbnail(link, entry.artKey, artwork, R.drawable.ic_music_note) },
                        secondaryLabel = entry.subtitle?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
                        label = { Text(entry.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ModeButton(
    active: Boolean,
    icon: Int,
    label: String,
    onClick: () -> Unit,
) {
    if (active) {
        FilledTonalIconButton(onClick = onClick) { Icon(painterResource(icon), label) }
    } else {
        IconButton(onClick = onClick) { Icon(painterResource(icon), label) }
    }
}
