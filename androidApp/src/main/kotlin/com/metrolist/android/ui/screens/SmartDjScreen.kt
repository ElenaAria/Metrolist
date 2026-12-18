package com.metrolist.android.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.metrolist.android.playback.LocalPlayerConnection
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.back
import com.metrolist.shared.generated.resources.smart_dj
import com.metrolist.shared.generated.resources.smart_dj_active
import com.metrolist.shared.generated.resources.smart_dj_choices
import com.metrolist.shared.generated.resources.smart_dj_choices_hint
import com.metrolist.shared.generated.resources.smart_dj_description
import com.metrolist.shared.generated.resources.smart_dj_home_subtitle
import com.metrolist.shared.generated.resources.smart_dj_mix_mode
import com.metrolist.shared.generated.resources.smart_dj_mixing
import com.metrolist.shared.generated.resources.smart_dj_mode_beatmatch
import com.metrolist.shared.generated.resources.smart_dj_mode_beatmatch_desc
import com.metrolist.shared.generated.resources.smart_dj_mode_smart
import com.metrolist.shared.generated.resources.smart_dj_mode_smart_desc
import com.metrolist.shared.generated.resources.smart_dj_no_song
import com.metrolist.shared.generated.resources.smart_dj_start
import com.metrolist.shared.generated.resources.smart_dj_start_choices
import com.metrolist.shared.generated.resources.smart_dj_start_choices_desc
import com.metrolist.shared.generated.resources.smart_dj_start_queue
import com.metrolist.shared.generated.resources.smart_dj_start_queue_desc
import com.metrolist.shared.generated.resources.smart_dj_start_recommendations
import com.metrolist.shared.generated.resources.smart_dj_start_recommendations_desc
import com.metrolist.shared.generated.resources.smart_dj_stop
import com.metrolist.shared.generated.resources.smart_dj_tempo
import com.metrolist.shared.generated.resources.smart_dj_tempo_matched
import com.metrolist.shared.playback.MusicQueueState
import com.metrolist.shared.smartdj.SmartDj
import com.metrolist.shared.smartdj.SmartDjMixMode
import com.metrolist.shared.smartdj.SmartDjPlanner
import com.metrolist.shared.smartdj.SmartDjSource
import com.metrolist.shared.ui.icons.MetrolistIcons
import com.metrolist.shared.ui.icons.MetrolistIconsOutlined
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

private const val SMART_DJ_CHOICE_COUNT = 3

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartDjScreen(onNavigateBack: () -> Unit) {
    val playerConnection = LocalPlayerConnection.current
    val djState by SmartDj.state.collectAsState()
    val currentSong = playerConnection?.currentSong?.collectAsState()?.value
    val queueState = playerConnection?.queueState?.collectAsState()?.value ?: MusicQueueState()
    var mixMode by remember { mutableStateOf(SmartDj.mixMode) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.smart_dj)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(MetrolistIcons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(Res.string.back))
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding =
                PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = padding.calculateTopPadding() + 8.dp,
                    bottom =
                        padding.calculateBottomPadding() + 120.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "status") {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color =
                        if (djState.active) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(MetrolistIconsOutlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(28.dp))
                            Spacer(Modifier.size(12.dp))
                            Text(
                                text = stringResource(if (djState.active) Res.string.smart_dj_active else Res.string.smart_dj),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        if (!djState.active) {
                            Text(stringResource(Res.string.smart_dj_description), style = MaterialTheme.typography.bodyMedium)
                        } else {
                            if (djState.transitionActive) {
                                Text(stringResource(Res.string.smart_dj_mixing), style = MaterialTheme.typography.bodyLarge)
                            }
                            val details =
                                listOfNotNull(
                                    djState.lastTempoBpm?.let { stringResource(Res.string.smart_dj_tempo, it.roundToInt()) },
                                    if (djState.lastTempoMatched) stringResource(Res.string.smart_dj_tempo_matched) else null,
                                )
                            if (details.isNotEmpty()) Text(details.joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
                            OutlinedButton(onClick = SmartDj::stop) { Text(stringResource(Res.string.smart_dj_stop)) }
                        }
                    }
                }
            }

            item(key = "mode") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(Res.string.smart_dj_mix_mode), style = MaterialTheme.typography.titleMedium)
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        SmartDjMixMode.entries.forEachIndexed { index, mode ->
                            SegmentedButton(
                                selected = mixMode == mode,
                                onClick = {
                                    SmartDj.mixMode = mode
                                    mixMode = mode
                                },
                                shape = SegmentedButtonDefaults.itemShape(index, SmartDjMixMode.entries.size),
                            ) {
                                Text(
                                    stringResource(
                                        if (mode ==
                                            SmartDjMixMode.SMART
                                        ) {
                                            Res.string.smart_dj_mode_smart
                                        } else {
                                            Res.string.smart_dj_mode_beatmatch
                                        },
                                    ),
                                )
                            }
                        }
                    }
                    Text(
                        stringResource(
                            if (mixMode ==
                                SmartDjMixMode.SMART
                            ) {
                                Res.string.smart_dj_mode_smart_desc
                            } else {
                                Res.string.smart_dj_mode_beatmatch_desc
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            val song = currentSong
            if (!djState.active) {
                item(key = "start") {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(Res.string.smart_dj_start), style = MaterialTheme.typography.titleMedium)
                        if (song == null || playerConnection == null) {
                            Text(stringResource(Res.string.smart_dj_no_song), style = MaterialTheme.typography.bodyMedium)
                        } else {
                            SmartDjStartOption(
                                title = stringResource(Res.string.smart_dj_start_recommendations),
                                description = stringResource(Res.string.smart_dj_start_recommendations_desc, song.title),
                                primary = true,
                            ) {
                                SmartDj.start(SmartDjSource.RECOMMENDATIONS, song)
                                playerConnection.startRadio(song)
                            }
                            SmartDjStartOption(
                                title = stringResource(Res.string.smart_dj_start_choices),
                                description = stringResource(Res.string.smart_dj_start_choices_desc),
                            ) {
                                SmartDj.start(SmartDjSource.CHOICES, song)
                                playerConnection.startRadio(song)
                            }
                            SmartDjStartOption(
                                title = stringResource(Res.string.smart_dj_start_queue),
                                description = stringResource(Res.string.smart_dj_start_queue_desc),
                            ) {
                                SmartDj.start(SmartDjSource.PLAYLIST, song)
                                val entries = queueState.entries
                                val current = queueState.currentIndex
                                if (current in entries.indices && entries.size - current > 2) {
                                    val upcoming = entries.subList(current, entries.size)
                                    val ordered = SmartDjPlanner.orderByTempo(upcoming, 0) { SmartDj.Tempos.get(it.song.id) }
                                    if (ordered != upcoming) {
                                        playerConnection.reorderQueueEntries(
                                            entries.subList(0, current).map { it.key } + ordered.map { it.key },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (djState.active && djState.source == SmartDjSource.CHOICES && playerConnection != null) {
                val current = queueState.currentIndex
                val upcoming = queueState.entries.drop(current + 1).take(SMART_DJ_CHOICE_COUNT)
                if (upcoming.isNotEmpty()) {
                    item(key = "choices_header") {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(Res.string.smart_dj_choices), style = MaterialTheme.typography.titleMedium)
                            Text(
                                stringResource(Res.string.smart_dj_choices_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    upcoming.forEachIndexed { index, entry ->
                        item(key = "choice_${entry.key}") {
                            val tempo = SmartDj.Tempos.get(entry.song.id)
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color =
                                    if (index ==
                                        0
                                    ) {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainer
                                    },
                                modifier =
                                    Modifier.fillMaxWidth().clickable(enabled = index > 0) {
                                        val nextKey = queueState.entries.getOrNull(current + 1)?.key ?: return@clickable
                                        playerConnection.moveQueueEntry(entry.key, nextKey, null)
                                    },
                            ) {
                                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                                    Text(
                                        entry.song.title,
                                        style = MaterialTheme.typography.bodyLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val subtitle =
                                        listOfNotNull(
                                            entry.song.artists
                                                .joinToString { it.name }
                                                .ifBlank { null },
                                            tempo?.let { stringResource(Res.string.smart_dj_tempo, it.roundToInt()) },
                                        ).joinToString(" · ")
                                    if (subtitle.isNotEmpty()) {
                                        Text(
                                            subtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            item(key = "spacer") { Spacer(Modifier.height(8.dp)) }
        }
    }
}

@Composable
private fun SmartDjStartOption(
    title: String,
    description: String,
    primary: Boolean = false,
    onClick: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (primary) {
            Button(onClick = onClick, modifier = Modifier.fillMaxWidth()) { Text(title) }
        } else {
            FilledTonalButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) { Text(title) }
        }
        Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Home entry point to Smart DJ, placed under the home chips. */
@Composable
fun SmartDjHomeCard(onClick: () -> Unit) {
    val active by SmartDj.state.collectAsState()
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        color = if (active.active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.tertiaryContainer,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(MetrolistIconsOutlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(32.dp))
            Spacer(Modifier.size(16.dp))
            Column {
                Text(
                    stringResource(if (active.active) Res.string.smart_dj_active else Res.string.smart_dj),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    stringResource(if (active.transitionActive) Res.string.smart_dj_mixing else Res.string.smart_dj_home_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}
