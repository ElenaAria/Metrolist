package com.metrolist.shared.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.back
import com.metrolist.shared.generated.resources.smart_dj
import com.metrolist.shared.generated.resources.smart_dj_active
import com.metrolist.shared.generated.resources.smart_dj_analyzing
import com.metrolist.shared.generated.resources.smart_dj_blocked
import com.metrolist.shared.generated.resources.smart_dj_choices
import com.metrolist.shared.generated.resources.smart_dj_choices_hint
import com.metrolist.shared.generated.resources.smart_dj_crossfader
import com.metrolist.shared.generated.resources.smart_dj_deck_next
import com.metrolist.shared.generated.resources.smart_dj_deck_now
import com.metrolist.shared.generated.resources.smart_dj_description
import com.metrolist.shared.generated.resources.smart_dj_dislike_mix
import com.metrolist.shared.generated.resources.smart_dj_echo
import com.metrolist.shared.generated.resources.smart_dj_filter
import com.metrolist.shared.generated.resources.smart_dj_filter_hint
import com.metrolist.shared.generated.resources.smart_dj_genre_chill
import com.metrolist.shared.generated.resources.smart_dj_genre_electronic
import com.metrolist.shared.generated.resources.smart_dj_genre_hip_hop
import com.metrolist.shared.generated.resources.smart_dj_genre_pop
import com.metrolist.shared.generated.resources.smart_dj_genre_rock
import com.metrolist.shared.generated.resources.smart_dj_genre_unsteady
import com.metrolist.shared.generated.resources.smart_dj_home_subtitle
import com.metrolist.shared.generated.resources.smart_dj_last_mix
import com.metrolist.shared.generated.resources.smart_dj_like_mix
import com.metrolist.shared.generated.resources.smart_dj_line_up_analyzed
import com.metrolist.shared.generated.resources.smart_dj_live
import com.metrolist.shared.generated.resources.smart_dj_mix_mode
import com.metrolist.shared.generated.resources.smart_dj_mix_now
import com.metrolist.shared.generated.resources.smart_dj_mix_rated
import com.metrolist.shared.generated.resources.smart_dj_mixing
import com.metrolist.shared.generated.resources.smart_dj_mixing_style
import com.metrolist.shared.generated.resources.smart_dj_mode_beatmatch
import com.metrolist.shared.generated.resources.smart_dj_mode_beatmatch_desc
import com.metrolist.shared.generated.resources.smart_dj_mode_smart
import com.metrolist.shared.generated.resources.smart_dj_mode_smart_desc
import com.metrolist.shared.generated.resources.smart_dj_next_mix_in
import com.metrolist.shared.generated.resources.smart_dj_next_style
import com.metrolist.shared.generated.resources.smart_dj_no_song
import com.metrolist.shared.generated.resources.smart_dj_opt_analyze
import com.metrolist.shared.generated.resources.smart_dj_opt_analyze_desc
import com.metrolist.shared.generated.resources.smart_dj_opt_chorus
import com.metrolist.shared.generated.resources.smart_dj_opt_chorus_desc
import com.metrolist.shared.generated.resources.smart_dj_opt_eq
import com.metrolist.shared.generated.resources.smart_dj_opt_eq_desc
import com.metrolist.shared.generated.resources.smart_dj_opt_genre
import com.metrolist.shared.generated.resources.smart_dj_opt_genre_desc
import com.metrolist.shared.generated.resources.smart_dj_opt_key
import com.metrolist.shared.generated.resources.smart_dj_opt_key_desc
import com.metrolist.shared.generated.resources.smart_dj_opt_learning
import com.metrolist.shared.generated.resources.smart_dj_opt_learning_desc
import com.metrolist.shared.generated.resources.smart_dj_opt_loop
import com.metrolist.shared.generated.resources.smart_dj_opt_loop_desc
import com.metrolist.shared.generated.resources.smart_dj_opt_loudness
import com.metrolist.shared.generated.resources.smart_dj_opt_loudness_desc
import com.metrolist.shared.generated.resources.smart_dj_opt_order
import com.metrolist.shared.generated.resources.smart_dj_opt_order_desc
import com.metrolist.shared.generated.resources.smart_dj_opt_rewind
import com.metrolist.shared.generated.resources.smart_dj_opt_rewind_desc
import com.metrolist.shared.generated.resources.smart_dj_opt_vocals
import com.metrolist.shared.generated.resources.smart_dj_opt_vocals_desc
import com.metrolist.shared.generated.resources.smart_dj_performance_active
import com.metrolist.shared.generated.resources.smart_dj_preparing_next
import com.metrolist.shared.generated.resources.smart_dj_reason_after_peak
import com.metrolist.shared.generated.resources.smart_dj_reason_build_into_drop
import com.metrolist.shared.generated.resources.smart_dj_reason_chorus
import com.metrolist.shared.generated.resources.smart_dj_reason_drop
import com.metrolist.shared.generated.resources.smart_dj_reason_energy_down
import com.metrolist.shared.generated.resources.smart_dj_reason_energy_up
import com.metrolist.shared.generated.resources.smart_dj_reason_far
import com.metrolist.shared.generated.resources.smart_dj_reason_intro
import com.metrolist.shared.generated.resources.smart_dj_reason_key_clash
import com.metrolist.shared.generated.resources.smart_dj_reason_key_match
import com.metrolist.shared.generated.resources.smart_dj_reason_live_ending
import com.metrolist.shared.generated.resources.smart_dj_reason_loop
import com.metrolist.shared.generated.resources.smart_dj_reason_loudness
import com.metrolist.shared.generated.resources.smart_dj_reason_mid_song
import com.metrolist.shared.generated.resources.smart_dj_reason_phrase
import com.metrolist.shared.generated.resources.smart_dj_reason_silence
import com.metrolist.shared.generated.resources.smart_dj_reason_tempo
import com.metrolist.shared.generated.resources.smart_dj_reason_vocals
import com.metrolist.shared.generated.resources.smart_dj_reset_learning
import com.metrolist.shared.generated.resources.smart_dj_search
import com.metrolist.shared.generated.resources.smart_dj_search_failed
import com.metrolist.shared.generated.resources.smart_dj_search_hint
import com.metrolist.shared.generated.resources.smart_dj_settings
import com.metrolist.shared.generated.resources.smart_dj_settings_desc
import com.metrolist.shared.generated.resources.smart_dj_start
import com.metrolist.shared.generated.resources.smart_dj_start_choices
import com.metrolist.shared.generated.resources.smart_dj_start_choices_desc
import com.metrolist.shared.generated.resources.smart_dj_start_performance
import com.metrolist.shared.generated.resources.smart_dj_start_performance_desc
import com.metrolist.shared.generated.resources.smart_dj_start_queue
import com.metrolist.shared.generated.resources.smart_dj_start_queue_desc
import com.metrolist.shared.generated.resources.smart_dj_start_recommendations
import com.metrolist.shared.generated.resources.smart_dj_start_recommendations_desc
import com.metrolist.shared.generated.resources.smart_dj_stop
import com.metrolist.shared.generated.resources.smart_dj_style_auto
import com.metrolist.shared.generated.resources.smart_dj_style_blend
import com.metrolist.shared.generated.resources.smart_dj_style_cut
import com.metrolist.shared.generated.resources.smart_dj_style_echo
import com.metrolist.shared.generated.resources.smart_dj_style_filter
import com.metrolist.shared.generated.resources.smart_dj_style_rewind
import com.metrolist.shared.generated.resources.smart_dj_style_vinyl
import com.metrolist.shared.generated.resources.smart_dj_suggested_detail
import com.metrolist.shared.generated.resources.smart_dj_suggested_mix
import com.metrolist.shared.generated.resources.smart_dj_tempo
import com.metrolist.shared.generated.resources.smart_dj_tempo_matched
import com.metrolist.shared.generated.resources.smart_dj_tempo_pair
import com.metrolist.shared.model.SearchFilter
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.smartdj.SmartDj
import com.metrolist.shared.smartdj.SmartDjDeckLive
import com.metrolist.shared.smartdj.SmartDjGenre
import com.metrolist.shared.smartdj.SmartDjLive
import com.metrolist.shared.smartdj.SmartDjMixMode
import com.metrolist.shared.smartdj.SmartDjMixPlan
import com.metrolist.shared.smartdj.SmartDjMixReason
import com.metrolist.shared.smartdj.SmartDjPlanner
import com.metrolist.shared.smartdj.SmartDjSource
import com.metrolist.shared.smartdj.SmartDjTransitionStyle
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.ui.icons.MetrolistIcons
import com.metrolist.shared.ui.icons.MetrolistIconsOutlined
import com.metrolist.shared.ui.playback.LocalPlaybackController
import com.metrolist.shared.ui.playback.PlaybackController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs
import kotlin.math.roundToInt

private const val SMART_DJ_CHOICE_COUNT = 3

/** A performance needs songs to choose from; with fewer ahead it plays the radio of the current song. */
private const val SMART_DJ_PERFORMANCE_SONGS = 4

internal data class SmartDjQueue(
    val current: SongItem? = null,
    val songs: List<SongItem> = emptyList(),
    val index: Int = -1,
) {
    val upcoming: List<SongItem> get() = if (index in songs.indices) songs.subList(index + 1, songs.size) else emptyList()
}

/**
 * Starts and steers Smart DJ sessions.
 *
 * @param onPlayList plays the songs of a smart list under its title and nothing after them
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartDjScreen(
    database: MusicDatabase,
    onNavigateBack: () -> Unit,
    onPlayList: (songs: List<SongItem>, title: String) -> Unit,
) {
    val controller = LocalPlaybackController.current
    val djState by SmartDj.state.collectAsState()
    val queue by remember(controller) {
        controller.presentationState
            .map { SmartDjQueue(it.currentSong, it.queue, it.currentQueueIndex) }
            .distinctUntilChanged()
    }.collectAsState(SmartDjQueue())
    val currentSong = queue.current
    val performing = djState.active && djState.source == SmartDjSource.PERFORMANCE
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
                                text =
                                    stringResource(
                                        when {
                                            performing -> Res.string.smart_dj_performance_active
                                            djState.active -> Res.string.smart_dj_active
                                            else -> Res.string.smart_dj
                                        },
                                    ),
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

            if (djState.active) {
                item(key = "live") { SmartDjLivePanel() }
            }
            if (performing) {
                item(key = "set") { SmartDjRunningSet() }
                item(key = "program") { SmartDjProgramCard(controller, queue) }
                item(key = "party") { SmartDjPartyCard() }
            }
            item(key = "keep-set") { SmartDjKeepSet() }
            if (!djState.active) {
                item(key = "saved-sets") {
                    SmartDjSavedSets { set ->
                        val songs = set.songs.map { it.song }
                        SmartDj.start(SmartDjSource.PERFORMANCE, songs.first(), replay = set)
                        onPlayList(songs, set.name)
                    }
                }
            }

            item(key = "smart-lists") { SmartListsSection(database, currentSong?.id, onPlayList) }
            item(key = "settings") { SmartDjSettingsSection() }

            // A performance matches tempos and beats wherever the songs allow it.
            if (!performing) {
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
            }

            if (!djState.active) {
                item(key = "start") { SmartDjStartOptions(controller, queue) }
            }

            if (djState.active && djState.source == SmartDjSource.CHOICES) {
                val upcoming = queue.upcoming.take(SMART_DJ_CHOICE_COUNT)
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
                    upcoming.forEachIndexed { offset, song ->
                        item(key = "choice_${offset}_${song.id}") {
                            SmartDjChoice(song, next = offset == 0) {
                                val next = queue.index + 1
                                val _ =
                                    controller.arrangeQueue(
                                        queue.songs.indices
                                            .toMutableList()
                                            .apply { add(next, removeAt(next + offset)) },
                                    )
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
private fun SmartDjStartOptions(
    controller: PlaybackController,
    queue: SmartDjQueue,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(Res.string.smart_dj_start), style = MaterialTheme.typography.titleMedium)
        SmartDjSongSearch(stringResource(Res.string.smart_dj_search_hint)) { seed ->
            SmartDj.start(SmartDjSource.RECOMMENDATIONS, seed)
            controller.startRadio(seed)
        }
        val song = queue.current
        if (song == null) {
            Text(stringResource(Res.string.smart_dj_no_song), style = MaterialTheme.typography.bodyMedium)
            return@Column
        }
        var plan by remember { mutableStateOf(storedSetPlan()) }
        SmartDjSetChooser(plan) {
            plan = it
            storeSetPlan(it)
        }
        SmartDjStartOption(
            title = stringResource(Res.string.smart_dj_start_performance),
            description = stringResource(Res.string.smart_dj_start_performance_desc),
            primary = true,
        ) {
            SmartDj.start(SmartDjSource.PERFORMANCE, song, plan)
            if (queue.upcoming.size < SMART_DJ_PERFORMANCE_SONGS) controller.startRadio(song)
        }
        SmartDjStartOption(
            title = stringResource(Res.string.smart_dj_start_recommendations),
            description = stringResource(Res.string.smart_dj_start_recommendations_desc, song.title),
        ) {
            SmartDj.start(SmartDjSource.RECOMMENDATIONS, song)
            controller.startRadio(song)
        }
        SmartDjStartOption(
            title = stringResource(Res.string.smart_dj_start_choices),
            description = stringResource(Res.string.smart_dj_start_choices_desc),
        ) {
            SmartDj.start(SmartDjSource.CHOICES, song)
            controller.startRadio(song)
        }
        SmartDjStartOption(
            title = stringResource(Res.string.smart_dj_start_queue),
            description = stringResource(Res.string.smart_dj_start_queue_desc),
        ) {
            SmartDj.start(SmartDjSource.PLAYLIST, song)
            if (queue.upcoming.size > 1) {
                val upcoming = (queue.index..queue.songs.lastIndex).toList()
                val ordered = SmartDjPlanner.orderByTempo(upcoming, 0) { SmartDj.Tempos.get(queue.songs[it].id) }
                if (ordered != upcoming) {
                    val _ = controller.arrangeQueue((0 until queue.index).toList() + ordered)
                }
            }
        }
    }
}

@Composable
private fun SmartDjChoice(
    song: SongItem,
    next: Boolean,
    onChoose: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (next) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth().clickable(enabled = !next, onClick = onChoose),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(song.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val subtitle =
                listOfNotNull(
                    song.artists.joinToString { it.name }.ifBlank { null },
                    SmartDj.Tempos.get(song.id)?.let { stringResource(Res.string.smart_dj_tempo, it.roundToInt()) },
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

/** Live decks, crossfader and performance controls, shown while a Smart DJ session runs. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SmartDjLivePanel() {
    val live by SmartDj.live.collectAsState()
    val nextStyle by SmartDj.nextStyle.collectAsState()
    var dragging by remember { mutableStateOf<Float?>(null) }
    // Leaving the screen mid-drag never reports the end of the drag, and a held crossfader blocks automatic mixes.
    DisposableEffect(Unit) {
        onDispose { if (dragging != null) SmartDj.releaseCrossfader() }
    }
    var filter by remember { mutableStateOf(SmartDj.userFilter) }
    val mixing = (live.style != null && live.crossfader > 0f) || live.manualCrossfader
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(stringResource(Res.string.smart_dj_live), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SmartDjDeckCard(
                    label = stringResource(Res.string.smart_dj_deck_now),
                    deck = live.current,
                    highlighted = live.crossfader < 0.5f,
                    modifier = Modifier.weight(1f),
                )
                SmartDjDeckCard(
                    label = stringResource(Res.string.smart_dj_deck_next),
                    deck = live.next,
                    highlighted = live.crossfader >= 0.5f,
                    modifier = Modifier.weight(1f),
                )
            }
            if (!mixing) SmartDjRateLastMix()
            val liveStyle = live.style
            val nextMixInMs = live.nextMixInMs
            val status =
                when {
                    mixing && liveStyle != null -> stringResource(Res.string.smart_dj_mixing_style, smartDjStyleName(liveStyle))
                    nextMixInMs != null -> stringResource(Res.string.smart_dj_next_mix_in, formatSmartDjTime(nextMixInMs))
                    else -> null
                }
            if (status != null) Text(status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            val plan = live.plan
            if (plan != null && !mixing) {
                SmartDjPlanCard(plan, live)
            } else if (live.analyzing && !mixing) {
                Text(
                    stringResource(Res.string.smart_dj_analyzing),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            live.lineUp?.let { (analyzed, songs) ->
                if (analyzed < songs) {
                    Text(
                        stringResource(Res.string.smart_dj_line_up_analyzed, analyzed, songs),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(Res.string.smart_dj_crossfader), style = MaterialTheme.typography.labelLarge)
                Slider(
                    value = dragging ?: live.crossfader,
                    onValueChange = {
                        dragging = it
                        SmartDj.moveCrossfader(it)
                    },
                    onValueChangeFinished = {
                        dragging = null
                        SmartDj.releaseCrossfader()
                    },
                    enabled = live.canMixNow || mixing,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = SmartDj::mixNow, enabled = live.canMixNow, modifier = Modifier.weight(1f)) {
                    Text(stringResource(Res.string.smart_dj_mix_now))
                }
                SmartDjHoldButton(stringResource(Res.string.smart_dj_echo), Modifier.weight(1f)) { SmartDj.userEcho = it }
            }
            val waiting =
                when {
                    live.canMixNow || mixing -> null
                    live.blocked -> Res.string.smart_dj_blocked
                    live.next != null -> Res.string.smart_dj_preparing_next
                    else -> null
                }
            if (waiting != null) {
                Text(
                    stringResource(waiting),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (live.blocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            SmartDjPadRow()

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(Res.string.smart_dj_filter), style = MaterialTheme.typography.labelLarge)
                Slider(
                    value = filter,
                    onValueChange = {
                        filter = it
                        SmartDj.userFilter = it
                    },
                    onValueChangeFinished = {
                        // The centre detent turns the filter off.
                        if (abs(filter) < SMART_DJ_FILTER_DETENT) {
                            filter = 0f
                            SmartDj.userFilter = 0f
                        }
                    },
                    valueRange = -1f..1f,
                )
                Text(
                    stringResource(Res.string.smart_dj_filter_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(Res.string.smart_dj_next_style), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilterChip(
                        selected = nextStyle == null,
                        onClick = { SmartDj.chooseNextStyle(null) },
                        label = { Text(stringResource(Res.string.smart_dj_style_auto)) },
                    )
                    SmartDjTransitionStyle.entries.forEach { style ->
                        FilterChip(
                            selected = nextStyle == style,
                            onClick = { SmartDj.chooseNextStyle(style) },
                            label = { Text(smartDjStyleName(style)) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SmartDjDeckCard(
    label: String,
    deck: SmartDjDeckLive?,
    highlighted: Boolean,
    modifier: Modifier = Modifier,
) {
    val beatAlpha = deck?.beatPhase?.let { 1f - it } ?: 0f
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (highlighted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                // Pulses on every beat the deck has learned.
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f + 0.85f * beatAlpha * beatAlpha),
                    modifier = Modifier.size(12.dp),
                ) {}
            }
            Text(
                deck?.title.orEmpty(),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                deck?.artists.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                deck?.bpm?.let { stringResource(Res.string.smart_dj_tempo, it.roundToInt()) } ?: "–",
                style = MaterialTheme.typography.titleMedium,
            )
            LinearProgressIndicator(progress = { deck?.energy ?: 0f }, modifier = Modifier.fillMaxWidth())
            if (deck != null && deck.durationMs > 0L) {
                Text(
                    "${formatSmartDjTime(deck.positionMs)} / ${formatSmartDjTime(deck.durationMs)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Thumbs up or down for the last transition; ratings teach Smart DJ which styles the user likes per genre. */
@Composable
private fun SmartDjRateLastMix() {
    val mix by SmartDj.lastMix.collectAsState()
    val last = mix ?: return
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(Res.string.smart_dj_last_mix, smartDjStyleName(last.style)),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (last.liked != null) {
                Text(
                    stringResource(Res.string.smart_dj_mix_rated),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        // There is no thumbs-up glyph in the icon set, so the thumbs-down one is turned over.
        IconButton(onClick = { SmartDj.rateLastMix(liked = true) }) {
            Icon(
                if (last.liked == true) MetrolistIcons.Filled.ThumbDown else MetrolistIcons.Outlined.ThumbDown,
                contentDescription = stringResource(Res.string.smart_dj_like_mix),
                tint = if (last.liked == true) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                modifier = Modifier.rotate(180f),
            )
        }
        IconButton(onClick = { SmartDj.rateLastMix(liked = false) }) {
            Icon(
                if (last.liked == false) MetrolistIcons.Filled.ThumbDown else MetrolistIcons.Outlined.ThumbDown,
                contentDescription = stringResource(Res.string.smart_dj_dislike_mix),
                tint = if (last.liked == false) MaterialTheme.colorScheme.error else LocalContentColor.current,
            )
        }
    }
}

@Composable
internal fun smartDjStyleName(style: SmartDjTransitionStyle): String =
    stringResource(
        when (style) {
            SmartDjTransitionStyle.BLEND -> Res.string.smart_dj_style_blend
            SmartDjTransitionStyle.FILTER_SWEEP -> Res.string.smart_dj_style_filter
            SmartDjTransitionStyle.ECHO_OUT -> Res.string.smart_dj_style_echo
            SmartDjTransitionStyle.VINYL_STOP -> Res.string.smart_dj_style_vinyl
            SmartDjTransitionStyle.CUT -> Res.string.smart_dj_style_cut
            SmartDjTransitionStyle.REWIND -> Res.string.smart_dj_style_rewind
        },
    )

private fun formatSmartDjTime(ms: Long): String {
    val totalSeconds = (ms / 1_000L).coerceAtLeast(0L)
    return "${totalSeconds / 60}:${(totalSeconds % 60).toString().padStart(2, '0')}"
}

private const val SMART_DJ_FILTER_DETENT = 0.06f

/** The mapped transition Smart DJ suggests next, with the reasons behind it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SmartDjPlanCard(
    plan: SmartDjMixPlan,
    live: SmartDjLive,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                stringResource(Res.string.smart_dj_suggested_mix, smartDjStyleName(plan.style)),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                stringResource(
                    Res.string.smart_dj_suggested_detail,
                    formatSmartDjTime(plan.mixOutMs),
                    formatSmartDjTime(plan.cueInMs),
                    formatSmartDjSeconds(plan.fadeMs),
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            val outgoingBpm = live.current?.bpm
            val incomingBpm = live.next?.bpm
            val outgoingKey = plan.outgoingKey
            val incomingKey = plan.incomingKey
            val details =
                listOfNotNull(
                    smartDjGenreName(plan.genre),
                    if (outgoingBpm != null && incomingBpm != null) {
                        stringResource(Res.string.smart_dj_tempo_pair, outgoingBpm.roundToInt(), incomingBpm.roundToInt())
                    } else {
                        null
                    },
                    if (outgoingKey != null && incomingKey != null) "${outgoingKey.camelot} → ${incomingKey.camelot}" else null,
                )
            Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
            if (plan.reasons.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    plan.reasons.forEach { reason ->
                        Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surface) {
                            Text(
                                smartDjReasonName(reason),
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun smartDjReasonName(reason: SmartDjMixReason): String =
    stringResource(
        when (reason) {
            SmartDjMixReason.INTRO_OVER_OUTRO -> Res.string.smart_dj_reason_intro
            SmartDjMixReason.DROP_ON_CUT -> Res.string.smart_dj_reason_drop
            SmartDjMixReason.TEMPO_MATCHED -> Res.string.smart_dj_reason_tempo
            SmartDjMixReason.TEMPO_FAR -> Res.string.smart_dj_reason_far
            SmartDjMixReason.SKIPS_SILENCE -> Res.string.smart_dj_reason_silence
            SmartDjMixReason.PHRASE_ALIGNED -> Res.string.smart_dj_reason_phrase
            SmartDjMixReason.KEY_MATCH -> Res.string.smart_dj_reason_key_match
            SmartDjMixReason.KEY_CLASH -> Res.string.smart_dj_reason_key_clash
            SmartDjMixReason.VOCALS_AVOIDED -> Res.string.smart_dj_reason_vocals
            SmartDjMixReason.CHORUS_ENTRY -> Res.string.smart_dj_reason_chorus
            SmartDjMixReason.LOOPED_BUILD -> Res.string.smart_dj_reason_loop
            SmartDjMixReason.LOUDNESS_MATCHED -> Res.string.smart_dj_reason_loudness
            SmartDjMixReason.SKIPS_LIVE_ENDING -> Res.string.smart_dj_reason_live_ending
            SmartDjMixReason.LEAVES_AFTER_PEAK -> Res.string.smart_dj_reason_after_peak
            SmartDjMixReason.BUILD_INTO_DROP -> Res.string.smart_dj_reason_build_into_drop
            SmartDjMixReason.MID_SONG_ENTRY -> Res.string.smart_dj_reason_mid_song
            SmartDjMixReason.ENERGY_UP -> Res.string.smart_dj_reason_energy_up
            SmartDjMixReason.ENERGY_DOWN -> Res.string.smart_dj_reason_energy_down
        },
    )

private fun formatSmartDjSeconds(ms: Long): String = "${(ms + 500) / 1_000} s"

/** Song search, for the song a session starts from or one that joins the set. */
@Composable
internal fun SmartDjSongSearch(
    label: String,
    onPick: (SongItem) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<SongItem>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var searchJob by remember { mutableStateOf<Job?>(null) }

    fun search() {
        val submitted = query.trim()
        if (submitted.isEmpty()) return
        searchJob?.cancel()
        searchJob =
            scope.launch {
                searching = true
                failed = false
                try {
                    results =
                        GlobalYouTubeRepository.instance
                            .searchFiltered(submitted, SearchFilter.SONG, recordSearchHistory = !Settings.shared.pauseSearchHistory)
                            .items
                            .filterIsInstance<SongItem>()
                            .take(SMART_DJ_SEARCH_RESULTS)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    failed = true
                } finally {
                    searching = false
                }
            }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(label) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { search() }),
            trailingIcon = {
                TextButton(onClick = ::search, enabled = !searching) { Text(stringResource(Res.string.smart_dj_search)) }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        if (searching) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        if (failed) Text(stringResource(Res.string.smart_dj_search_failed), color = MaterialTheme.colorScheme.error)
        results.forEach { result ->
            Surface(
                onClick = { onPick(result) },
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(result.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        result.artists.joinToString { it.name },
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

private const val SMART_DJ_SEARCH_RESULTS = 8

@Composable
private fun smartDjGenreName(genre: SmartDjGenre): String =
    stringResource(
        when (genre) {
            SmartDjGenre.ELECTRONIC -> Res.string.smart_dj_genre_electronic
            SmartDjGenre.HIP_HOP -> Res.string.smart_dj_genre_hip_hop
            SmartDjGenre.POP -> Res.string.smart_dj_genre_pop
            SmartDjGenre.UNSTEADY -> Res.string.smart_dj_genre_unsteady
            SmartDjGenre.ROCK -> Res.string.smart_dj_genre_rock
            SmartDjGenre.CHILL -> Res.string.smart_dj_genre_chill
        },
    )

/** Switches for the Smart DJ features the user can turn on and off. */
@Composable
private fun SmartDjSettingsSection() {
    var expanded by remember { mutableStateOf(false) }
    val settings = Settings.shared
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(vertical = 8.dp)) {
            Row(
                Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(Res.string.smart_dj_settings), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(Res.string.smart_dj_settings_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    if (expanded) MetrolistIcons.Outlined.KeyboardArrowUp else MetrolistIcons.Outlined.KeyboardArrowDown,
                    contentDescription = null,
                )
            }
            if (expanded) {
                SmartDjSwitch(Res.string.smart_dj_opt_genre, Res.string.smart_dj_opt_genre_desc, settings.smartDjGenreRules) {
                    settings.smartDjGenreRules =
                        it
                }
                SmartDjSwitch(Res.string.smart_dj_opt_key, Res.string.smart_dj_opt_key_desc, settings.smartDjKeyMatching) {
                    settings.smartDjKeyMatching =
                        it
                }
                SmartDjSwitch(Res.string.smart_dj_opt_loudness, Res.string.smart_dj_opt_loudness_desc, settings.smartDjLoudnessMatching) {
                    settings.smartDjLoudnessMatching = it
                }
                SmartDjSwitch(Res.string.smart_dj_opt_vocals, Res.string.smart_dj_opt_vocals_desc, settings.smartDjVocalAvoidance) {
                    settings.smartDjVocalAvoidance = it
                }
                SmartDjSwitch(Res.string.smart_dj_opt_eq, Res.string.smart_dj_opt_eq_desc, settings.smartDjThreeBandEq) {
                    settings.smartDjThreeBandEq =
                        it
                }
                SmartDjSwitch(Res.string.smart_dj_opt_loop, Res.string.smart_dj_opt_loop_desc, settings.smartDjBuildUpLoop) {
                    settings.smartDjBuildUpLoop =
                        it
                }
                SmartDjSwitch(Res.string.smart_dj_opt_rewind, Res.string.smart_dj_opt_rewind_desc, settings.smartDjRewind) {
                    settings.smartDjRewind =
                        it
                }
                SmartDjSwitch(Res.string.smart_dj_opt_chorus, Res.string.smart_dj_opt_chorus_desc, settings.smartDjChorusEntry) {
                    settings.smartDjChorusEntry =
                        it
                }
                SmartDjSwitch(Res.string.smart_dj_opt_order, Res.string.smart_dj_opt_order_desc, settings.smartDjSmartOrder) {
                    settings.smartDjSmartOrder =
                        it
                }
                SmartDjSwitch(Res.string.smart_dj_opt_analyze, Res.string.smart_dj_opt_analyze_desc, settings.smartDjAnalyzeEverySong) {
                    settings.smartDjAnalyzeEverySong = it
                }
                SmartDjSwitch(Res.string.smart_dj_opt_learning, Res.string.smart_dj_opt_learning_desc, settings.smartDjLearning) {
                    settings.smartDjLearning =
                        it
                }
                TextButton(onClick = SmartDj.Learning::reset, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Text(stringResource(Res.string.smart_dj_reset_learning))
                }
            }
        }
    }
}

@Composable
private fun SmartDjSwitch(
    title: StringResource,
    description: StringResource,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
