package com.asteri.wear.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.asteri.wear.LinkStatus
import com.asteri.wear.PhoneLink
import com.asteri.wear.R
import com.asteri.wear.protocol.WearCommand
import com.asteri.wear.protocol.WearCommandType
import com.asteri.wear.protocol.WearMediaEntry

@Composable
fun LibraryScreen(
    link: PhoneLink,
    parentId: String?,
    title: String?,
    onOpen: (WearMediaEntry) -> Unit,
    onPlayed: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val status by link.status.collectAsState()
    val artwork = link.artwork.collectAsState()
    val listState = rememberTransformingLazyColumnState()
    val items = remember(parentId) { mutableStateListOf<WearMediaEntry>() }
    var page by remember(parentId) { mutableIntStateOf(0) }
    var hasMore by remember(parentId) { mutableStateOf(false) }
    var loading by remember(parentId) { mutableStateOf(true) }
    var failed by remember(parentId) { mutableStateOf(false) }
    var attempt by remember(parentId) { mutableIntStateOf(0) }

    LaunchedEffect(parentId, page, attempt, status == LinkStatus.CONNECTED) {
        if (status != LinkStatus.CONNECTED) return@LaunchedEffect
        loading = true
        failed = false
        val result = link.browse(parentId, page)
        if (result == null) {
            failed = true
        } else {
            items.addAll(result.items.filter { new -> items.none { it.id == new.id } })
            hasMore = result.hasMore
        }
        loading = false
    }

    ScreenScaffold(scrollState = listState) { contentPadding ->
        if (status != LinkStatus.CONNECTED) {
            LinkMessage(status)
            return@ScreenScaffold
        }
        TransformingLazyColumn(state = listState, contentPadding = contentPadding) {
            item { ListHeader { Text(title ?: stringResource(R.string.library), maxLines = 2, textAlign = TextAlign.Center) } }
            // The remote's own settings sit at the top of the library root, next to the phone's folders.
            if (parentId == null) {
                item {
                    FilledTonalButton(
                        onClick = onOpenSettings,
                        modifier = Modifier.fillMaxWidth(),
                        icon = { Icon(painterResource(R.drawable.ic_settings), contentDescription = null) },
                        label = { Text(stringResource(R.string.settings)) },
                    )
                }
            }
            items(items, key = { it.id }) { entry ->
                Button(
                    onClick = {
                        if (entry.browsable) {
                            onOpen(entry)
                        } else if (entry.playable) {
                            link.command(WearCommand(WearCommandType.PLAY_ITEM, mediaId = entry.id))
                            onPlayed()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    icon = {
                        Thumbnail(link, entry.artKey, artwork, if (entry.browsable) R.drawable.ic_folder else R.drawable.ic_music_note)
                    },
                    secondaryLabel =
                        entry.subtitle?.takeIf(String::isNotBlank)?.let { subtitle ->
                            { Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        },
                    label = { Text(entry.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                )
            }
            when {
                loading -> {
                    item { CircularProgressIndicator() }
                }

                failed -> {
                    item {
                        FilledTonalButton(
                            onClick = { attempt++ },
                            modifier = Modifier.fillMaxWidth(),
                            secondaryLabel = { Text(stringResource(R.string.load_failed)) },
                            label = { Text(stringResource(R.string.retry)) },
                        )
                    }
                }

                hasMore -> {
                    item {
                        FilledTonalButton(
                            onClick = { page++ },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.load_more)) },
                        )
                    }
                }

                items.isEmpty() -> {
                    item {
                        Text(
                            text = stringResource(R.string.empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
