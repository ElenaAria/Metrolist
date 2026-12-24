/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.screens

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.smart_dj_keep_set
import com.metrolist.shared.generated.resources.smart_dj_keep_set_desc
import com.metrolist.shared.generated.resources.smart_dj_keep_set_done
import com.metrolist.shared.generated.resources.smart_dj_keep_set_full
import com.metrolist.shared.generated.resources.smart_dj_keep_set_name
import com.metrolist.shared.generated.resources.smart_dj_mood_chill
import com.metrolist.shared.generated.resources.smart_dj_mood_chill_desc
import com.metrolist.shared.generated.resources.smart_dj_mood_journey
import com.metrolist.shared.generated.resources.smart_dj_mood_journey_desc
import com.metrolist.shared.generated.resources.smart_dj_mood_party
import com.metrolist.shared.generated.resources.smart_dj_mood_party_desc
import com.metrolist.shared.generated.resources.smart_dj_mood_rise
import com.metrolist.shared.generated.resources.smart_dj_mood_rise_desc
import com.metrolist.shared.generated.resources.smart_dj_mood_wind_down
import com.metrolist.shared.generated.resources.smart_dj_mood_wind_down_desc
import com.metrolist.shared.generated.resources.smart_dj_pad_horn
import com.metrolist.shared.generated.resources.smart_dj_pad_loop
import com.metrolist.shared.generated.resources.smart_dj_pad_siren
import com.metrolist.shared.generated.resources.smart_dj_pad_stutter
import com.metrolist.shared.generated.resources.smart_dj_pads
import com.metrolist.shared.generated.resources.smart_dj_party
import com.metrolist.shared.generated.resources.smart_dj_party_close
import com.metrolist.shared.generated.resources.smart_dj_party_desc
import com.metrolist.shared.generated.resources.smart_dj_party_failed
import com.metrolist.shared.generated.resources.smart_dj_party_network
import com.metrolist.shared.generated.resources.smart_dj_party_open
import com.metrolist.shared.generated.resources.smart_dj_party_qr
import com.metrolist.shared.generated.resources.smart_dj_party_scan
import com.metrolist.shared.generated.resources.smart_dj_program
import com.metrolist.shared.generated.resources.smart_dj_program_add
import com.metrolist.shared.generated.resources.smart_dj_program_guest
import com.metrolist.shared.generated.resources.smart_dj_program_hint
import com.metrolist.shared.generated.resources.smart_dj_program_more
import com.metrolist.shared.generated.resources.smart_dj_program_must
import com.metrolist.shared.generated.resources.smart_dj_program_must_drop
import com.metrolist.shared.generated.resources.smart_dj_program_next
import com.metrolist.shared.generated.resources.smart_dj_program_remove
import com.metrolist.shared.generated.resources.smart_dj_program_waiting
import com.metrolist.shared.generated.resources.smart_dj_replay_active
import com.metrolist.shared.generated.resources.smart_dj_saved_set_delete
import com.metrolist.shared.generated.resources.smart_dj_saved_set_play
import com.metrolist.shared.generated.resources.smart_dj_saved_set_songs
import com.metrolist.shared.generated.resources.smart_dj_saved_sets
import com.metrolist.shared.generated.resources.smart_dj_set_last_song
import com.metrolist.shared.generated.resources.smart_dj_set_left
import com.metrolist.shared.generated.resources.smart_dj_set_length
import com.metrolist.shared.generated.resources.smart_dj_set_minutes
import com.metrolist.shared.generated.resources.smart_dj_set_mood
import com.metrolist.shared.generated.resources.smart_dj_set_open
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.smartdj.SmartDj
import com.metrolist.shared.smartdj.SmartDjMood
import com.metrolist.shared.smartdj.SmartDjParty
import com.metrolist.shared.smartdj.SmartDjPartyState
import com.metrolist.shared.smartdj.SmartDjSavedSet
import com.metrolist.shared.smartdj.SmartDjSavedSetCodec
import com.metrolist.shared.smartdj.SmartDjSetPlan
import com.metrolist.shared.smartdj.SmartDjUserEffect
import com.metrolist.shared.smartdj.SmartDjWish
import com.metrolist.shared.ui.components.QrCode
import com.metrolist.shared.ui.icons.MetrolistIcons
import com.metrolist.shared.ui.playback.PlaybackController
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

private const val QUEUE_SONGS_SHOWN = 6

/** The set the user last ordered. */
internal fun storedSetPlan(): SmartDjSetPlan =
    SmartDjSetPlan(
        mood = SmartDjMood.entries.getOrElse(Settings.shared.smartDjSetMood) { SmartDjMood.JOURNEY },
        minutes = Settings.shared.smartDjSetMinutes.takeIf { it > 0 },
    )

internal fun storeSetPlan(plan: SmartDjSetPlan) {
    Settings.shared.smartDjSetMood = plan.mood.ordinal
    Settings.shared.smartDjSetMinutes = plan.minutes ?: 0
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SmartDjSetChooser(
    plan: SmartDjSetPlan,
    onChange: (SmartDjSetPlan) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(Res.string.smart_dj_set_mood), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SmartDjMood.entries.forEach { mood ->
                FilterChip(
                    selected = plan.mood == mood,
                    onClick = { onChange(plan.copy(mood = mood)) },
                    label = { Text(stringResource(mood.title())) },
                )
            }
        }
        Text(
            stringResource(plan.mood.description()),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(stringResource(Res.string.smart_dj_set_length), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SmartDjSetPlan.LENGTHS.forEach { minutes ->
                FilterChip(
                    selected = plan.minutes == minutes,
                    onClick = { onChange(plan.copy(minutes = minutes)) },
                    label = {
                        Text(
                            minutes?.let { stringResource(Res.string.smart_dj_set_minutes, it) }
                                ?: stringResource(Res.string.smart_dj_set_open),
                        )
                    },
                )
            }
        }
    }
}

private fun SmartDjMood.title() =
    when (this) {
        SmartDjMood.JOURNEY -> Res.string.smart_dj_mood_journey
        SmartDjMood.PARTY -> Res.string.smart_dj_mood_party
        SmartDjMood.CHILL -> Res.string.smart_dj_mood_chill
        SmartDjMood.RISE -> Res.string.smart_dj_mood_rise
        SmartDjMood.WIND_DOWN -> Res.string.smart_dj_mood_wind_down
    }

private fun SmartDjMood.description() =
    when (this) {
        SmartDjMood.JOURNEY -> Res.string.smart_dj_mood_journey_desc
        SmartDjMood.PARTY -> Res.string.smart_dj_mood_party_desc
        SmartDjMood.CHILL -> Res.string.smart_dj_mood_chill_desc
        SmartDjMood.RISE -> Res.string.smart_dj_mood_rise_desc
        SmartDjMood.WIND_DOWN -> Res.string.smart_dj_mood_wind_down_desc
    }

/** The set that runs: how much of it is left, and its mood, which can change on the way. */
@Composable
internal fun SmartDjRunningSet() {
    val state by SmartDj.state.collectAsState()
    val program by SmartDj.program.collectAsState()
    val replay = state.replay
    val left = state.set.lengthMs?.let { ((it - program.playedMs).coerceAtLeast(0L) / 60_000L + 1).toInt() }
    SmartDjSection(
        title =
            when {
                replay != null -> stringResource(Res.string.smart_dj_replay_active, replay.name)
                program.lastSong -> stringResource(Res.string.smart_dj_set_last_song)
                left != null -> stringResource(Res.string.smart_dj_set_left, left)
                else -> null
            },
    ) {
        if (replay == null) {
            SmartDjSetChooser(state.set) {
                storeSetPlan(it)
                SmartDj.changeSet(it)
            }
        }
    }
}

/** What the performance means to play, with everything the user can do about it. */
@Composable
internal fun SmartDjProgramCard(
    controller: PlaybackController,
    queue: SmartDjQueue,
) {
    val program by SmartDj.program.collectAsState()
    val wishes by SmartDj.wishes.collectAsState()
    val state by SmartDj.state.collectAsState()
    val replaying = state.replay != null

    fun indexOf(song: SongItem): Int? = queue.songs.indices.firstOrNull { it > queue.index && queue.songs[it].id == song.id }

    fun playNext(song: SongItem) {
        val from = indexOf(song) ?: return
        val _ =
            controller.arrangeQueue(
                queue.songs.indices
                    .toMutableList()
                    .apply { add(queue.index + 1, removeAt(from)) },
            )
    }

    fun remove(song: SongItem) {
        SmartDj.dropWish(song.id)
        indexOf(song)?.let(controller::removeQueueItem)
    }

    @Composable
    fun row(
        song: SongItem,
        detail: String?,
        first: Boolean = false,
    ) {
        val wish = wishes.firstOrNull { it.song.id == song.id }
        SmartDjSongRow(
            song = song,
            detail = listOfNotNull(wish?.guest?.let { stringResource(Res.string.smart_dj_program_guest, it) }, detail).joinToString(" · "),
            highlighted = first,
            wished = wish != null,
            onNext = if (first || replaying) null else ({ playNext(song) }),
            onWish =
                if (first || replaying) {
                    null
                } else {
                    { if (wish != null) SmartDj.dropWish(song.id) else SmartDj.wish(SmartDjWish(song)) }
                },
            onRemove = if (replaying) null else ({ remove(song) }),
        )
    }

    val planned = program.entries.map { it.song.id }
    val waiting = wishes.map { it.song }.filter { it.id !in planned }
    val others = queue.upcoming.filter { song -> song.id !in planned && waiting.none { it.id == song.id } }.take(QUEUE_SONGS_SHOWN)
    SmartDjSection(stringResource(Res.string.smart_dj_program)) {
        if (program.entries.isNotEmpty() && !replaying) {
            Text(
                stringResource(Res.string.smart_dj_program_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        program.entries.forEachIndexed { index, entry ->
            val why = listOf(smartDjStyleName(entry.style)) + entry.reasons.take(2).map { smartDjReasonName(it) }
            row(entry.song, why.joinToString(" · "), first = index == 0)
        }
        if (waiting.isNotEmpty()) {
            Text(stringResource(Res.string.smart_dj_program_waiting), style = MaterialTheme.typography.labelLarge)
            waiting.forEach { row(it, detail = null) }
        }
        if (!replaying) {
            if (others.isNotEmpty()) {
                Text(stringResource(Res.string.smart_dj_program_more), style = MaterialTheme.typography.labelLarge)
                others.forEach { row(it, detail = null) }
            }
            SmartDjSongSearch(stringResource(Res.string.smart_dj_program_add)) { SmartDj.wish(SmartDjWish(it)) }
        }
    }
}

@Composable
private fun SmartDjSongRow(
    song: SongItem,
    detail: String,
    highlighted: Boolean,
    wished: Boolean,
    onNext: (() -> Unit)?,
    onWish: (() -> Unit)?,
    onRemove: (() -> Unit)?,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (highlighted) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(start = 14.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                Text(song.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    song.artists.joinToString { it.name },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (detail.isNotEmpty()) {
                    Text(
                        detail,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (onNext != null) {
                IconButton(onClick = onNext) {
                    Icon(MetrolistIcons.Filled.SkipNext, contentDescription = stringResource(Res.string.smart_dj_program_next))
                }
            }
            if (onWish != null) {
                IconButton(onClick = onWish) {
                    Icon(
                        if (wished) MetrolistIcons.Filled.Star else MetrolistIcons.Outlined.Star,
                        contentDescription =
                            stringResource(if (wished) Res.string.smart_dj_program_must_drop else Res.string.smart_dj_program_must),
                        tint = if (wished) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                    )
                }
            }
            if (onRemove != null) {
                IconButton(onClick = onRemove) {
                    Icon(MetrolistIcons.Filled.Close, contentDescription = stringResource(Res.string.smart_dj_program_remove))
                }
            }
        }
    }
}

/** Buttons that sound as long as they are held. */
@Composable
internal fun SmartDjPadRow() {
    val pads =
        listOf(
            SmartDjUserEffect.LOOP to Res.string.smart_dj_pad_loop,
            SmartDjUserEffect.STUTTER to Res.string.smart_dj_pad_stutter,
            SmartDjUserEffect.SIREN to Res.string.smart_dj_pad_siren,
            SmartDjUserEffect.HORN to Res.string.smart_dj_pad_horn,
        )
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(Res.string.smart_dj_pads), style = MaterialTheme.typography.labelLarge)
        pads.chunked(2).forEach { line ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                line.forEach { (effect, title) ->
                    SmartDjHoldButton(
                        text = stringResource(title),
                        modifier = Modifier.weight(1f),
                        onHold = { held ->
                            if (held) {
                                SmartDj.userEffect = effect
                            } else if (SmartDj.userEffect == effect) {
                                SmartDj.userEffect = null
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun SmartDjHoldButton(
    text: String,
    modifier: Modifier = Modifier,
    onHold: (Boolean) -> Unit,
) {
    var held by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(50),
        color = if (held) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.tertiaryContainer,
        modifier =
            modifier.pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        held = true
                        onHold(true)
                        try {
                            tryAwaitRelease()
                        } finally {
                            held = false
                            onHold(false)
                        }
                    },
                )
            },
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp).fillMaxWidth(),
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
internal fun SmartDjPartyCard() {
    if (!SmartDjParty.supported) return
    val party by SmartDjParty.state.collectAsState()
    SmartDjSection(stringResource(Res.string.smart_dj_party)) {
        when (val state = party) {
            SmartDjPartyState.Off, SmartDjPartyState.Failed -> {
                Text(stringResource(Res.string.smart_dj_party_desc), style = MaterialTheme.typography.bodyMedium)
                if (state == SmartDjPartyState.Failed) {
                    Text(stringResource(Res.string.smart_dj_party_failed), color = MaterialTheme.colorScheme.error)
                }
                Button(onClick = SmartDjParty::open) { Text(stringResource(Res.string.smart_dj_party_open)) }
            }

            SmartDjPartyState.Starting -> {
                CircularProgressIndicator()
            }

            is SmartDjPartyState.Open -> {
                SmartDjPartyCode(state.links)
                OutlinedButton(onClick = SmartDjParty::close) { Text(stringResource(Res.string.smart_dj_party_close)) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SmartDjPartyCode(links: List<String>) {
    var chosen by remember(links) { mutableIntStateOf(0) }
    val link = links[chosen]
    Text(stringResource(Res.string.smart_dj_party_scan), style = MaterialTheme.typography.bodyMedium)
    Surface(shape = RoundedCornerShape(16.dp), modifier = Modifier.widthIn(max = 260.dp).fillMaxWidth()) {
        QrCode(link, stringResource(Res.string.smart_dj_party_qr))
    }
    SelectionContainer { Text(link, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    if (links.size > 1) {
        Text(stringResource(Res.string.smart_dj_party_network), style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            links.forEachIndexed { index, other ->
                FilterChip(
                    selected = index == chosen,
                    onClick = { chosen = index },
                    label = { Text(other.substringAfter("://").substringBefore(':')) },
                )
            }
        }
    }
}

/** Offers to keep what the running or the last performance played, once it has mixed at least two songs. */
@Composable
internal fun SmartDjKeepSet() {
    val log by SmartDj.setLog.collectAsState()
    val state by SmartDj.state.collectAsState()
    // The song that played before the first mix of a radio is not part of the set.
    val songs = log.dropWhile { it.mix == null }
    if (songs.size < 3 || state.replay != null) return
    var name by remember { mutableStateOf("") }
    var savedSongs by remember { mutableIntStateOf(0) }
    val full = SmartDjSavedSetCodec.decode(Settings.shared.smartDjSavedSets).size >= SmartDj.SavedSets.MAX_SETS
    SmartDjSection(stringResource(Res.string.smart_dj_keep_set)) {
        if (savedSongs == songs.size) {
            Text(stringResource(Res.string.smart_dj_keep_set_done), style = MaterialTheme.typography.bodyMedium)
            return@SmartDjSection
        }
        Text(stringResource(Res.string.smart_dj_keep_set_desc), style = MaterialTheme.typography.bodyMedium)
        if (full) {
            Text(
                stringResource(Res.string.smart_dj_keep_set_full, SmartDj.SavedSets.MAX_SETS),
                color = MaterialTheme.colorScheme.error,
            )
            return@SmartDjSection
        }
        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(60) },
            label = { Text(stringResource(Res.string.smart_dj_keep_set_name)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        FilledTonalButton(
            onClick = { if (SmartDj.SavedSets.save(name.trim(), songs)) savedSongs = songs.size },
            enabled = name.isNotBlank(),
        ) { Text(stringResource(Res.string.smart_dj_keep_set)) }
    }
}

@Composable
internal fun SmartDjSavedSets(onPlay: (SmartDjSavedSet) -> Unit) {
    val stored = Settings.shared.smartDjSavedSets
    val sets = remember(stored) { SmartDjSavedSetCodec.decode(stored).asReversed() }
    if (sets.isEmpty()) return
    SmartDjSection(stringResource(Res.string.smart_dj_saved_sets)) {
        sets.forEach { set ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(set.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        pluralStringResource(Res.plurals.smart_dj_saved_set_songs, set.songs.size, set.songs.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = { onPlay(set) }) {
                    Icon(MetrolistIcons.Filled.PlayArrow, contentDescription = stringResource(Res.string.smart_dj_saved_set_play))
                }
                IconButton(onClick = { SmartDj.SavedSets.delete(set.id) }) {
                    Icon(MetrolistIcons.Outlined.Delete, contentDescription = stringResource(Res.string.smart_dj_saved_set_delete))
                }
            }
        }
    }
}

@Composable
private fun SmartDjSection(
    title: String?,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (title != null) Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}
