package com.metrolist.android.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberRangeSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.metrolist.android.playback.LocalPlayerConnection
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.db.entities.toSongItem
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.smart_dj_genre_chill
import com.metrolist.shared.generated.resources.smart_dj_genre_electronic
import com.metrolist.shared.generated.resources.smart_dj_genre_hip_hop
import com.metrolist.shared.generated.resources.smart_dj_genre_pop
import com.metrolist.shared.generated.resources.smart_dj_genre_rock
import com.metrolist.shared.generated.resources.smart_dj_genre_unsteady
import com.metrolist.shared.generated.resources.smart_list_bpm_range
import com.metrolist.shared.generated.resources.smart_list_chill
import com.metrolist.shared.generated.resources.smart_list_custom
import com.metrolist.shared.generated.resources.smart_list_empty
import com.metrolist.shared.generated.resources.smart_list_focus
import com.metrolist.shared.generated.resources.smart_list_key
import com.metrolist.shared.generated.resources.smart_list_party
import com.metrolist.shared.generated.resources.smart_list_play
import com.metrolist.shared.generated.resources.smart_list_play_dj
import com.metrolist.shared.generated.resources.smart_list_run
import com.metrolist.shared.generated.resources.smart_list_songs
import com.metrolist.shared.generated.resources.smart_list_workout
import com.metrolist.shared.generated.resources.smart_lists
import com.metrolist.shared.generated.resources.smart_lists_analyzed
import com.metrolist.shared.generated.resources.smart_lists_desc
import com.metrolist.shared.smartdj.SmartDj
import com.metrolist.shared.smartdj.SmartDjGenre
import com.metrolist.shared.smartdj.SmartDjListPreset
import com.metrolist.shared.smartdj.SmartDjListRule
import com.metrolist.shared.smartdj.SmartDjSmartLists
import com.metrolist.shared.smartdj.SmartDjSongProfile
import com.metrolist.shared.smartdj.SmartDjSource
import com.metrolist.shared.ui.icons.MetrolistIconsOutlined
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import kotlin.math.roundToInt

private const val MIN_BPM = 60f
private const val MAX_BPM = 200f

private val PRESET_NAMES =
    mapOf(
        SmartDjListPreset.RUN to Res.string.smart_list_run,
        SmartDjListPreset.WORKOUT to Res.string.smart_list_workout,
        SmartDjListPreset.PARTY to Res.string.smart_list_party,
        SmartDjListPreset.FOCUS to Res.string.smart_list_focus,
        SmartDjListPreset.CHILL to Res.string.smart_list_chill,
    )

private val GENRE_NAMES =
    listOf(
        SmartDjGenre.ELECTRONIC to Res.string.smart_dj_genre_electronic,
        SmartDjGenre.POP to Res.string.smart_dj_genre_pop,
        SmartDjGenre.HIP_HOP to Res.string.smart_dj_genre_hip_hop,
        SmartDjGenre.ROCK to Res.string.smart_dj_genre_rock,
        SmartDjGenre.CHILL to Res.string.smart_dj_genre_chill,
        SmartDjGenre.UNSTEADY to Res.string.smart_dj_genre_unsteady,
    )

/** Smart lists built from the songs Smart DJ analyzed; each one plays as a queue, with or without Smart DJ. */
@Composable
internal fun SmartListsSection(currentSongId: String?) {
    val playerConnection = LocalPlayerConnection.current ?: return
    val database: MusicDatabase = koinInject()
    val scope = rememberCoroutineScope()
    var profiles by remember { mutableStateOf<Map<String, SmartDjSongProfile>>(emptyMap()) }
    // Profiles grow while songs play, so the lists are rebuilt when the song changes.
    LaunchedEffect(currentSongId) { profiles = withContext(Dispatchers.Default) { SmartDj.Profiles.all() } }
    val slider = rememberRangeSliderState(startValue = 110f, endValue = 130f, trackRange = MIN_BPM..MAX_BPM)
    val range = slider.startValue..slider.endValue
    var genres by remember { mutableStateOf(emptySet<SmartDjGenre>()) }

    fun play(
        title: StringResource,
        rule: SmartDjListRule,
        withDj: Boolean,
    ) {
        scope.launch {
            val ids = withContext(Dispatchers.Default) { SmartDjSmartLists.build(profiles, rule) }
            val songs =
                withContext(Dispatchers.IO) {
                    val byId = database.dao().getSongsByIds(ids).associateBy { it.id }
                    ids.mapNotNull { byId[it]?.toSongItem() }
                }
            if (songs.isEmpty()) return@launch
            if (withDj) SmartDj.start(SmartDjSource.PLAYLIST, songs.first())
            playerConnection.playQueue(songs, queueTitle = getString(title), finite = true)
        }
    }

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(vertical = 12.dp)) {
            Column(Modifier.padding(horizontal = 16.dp)) {
                Text(stringResource(Res.string.smart_lists), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(Res.string.smart_lists_desc) + " · " +
                        pluralStringResource(Res.plurals.smart_lists_analyzed, profiles.size, profiles.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val thresholds = remember(profiles) { SmartDjSmartLists.energyThresholds(profiles.values) }

            fun count(rule: SmartDjListRule) = profiles.values.count { SmartDjSmartLists.matches(it, rule, thresholds) }
            var any = false
            for (preset in SmartDjListPreset.entries) {
                val songs = count(preset.rule)
                if (songs == 0) continue
                any = true
                val name = checkNotNull(PRESET_NAMES[preset])
                SmartListRow(name, songs, onPlay = { play(name, preset.rule, it) })
            }
            val key = currentSongId?.let { profiles[it]?.key }
            if (key != null) {
                val rule = SmartDjListRule(compatibleWith = key)
                val songs = count(rule)
                if (songs > 1) {
                    any = true
                    SmartListRow(Res.string.smart_list_key, songs, onPlay = { play(Res.string.smart_list_key, rule, it) })
                }
            }
            if (!any) {
                Text(
                    stringResource(Res.string.smart_list_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            // A list from the user's own tempo range and genre families.
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(
                    stringResource(Res.string.smart_list_custom) + " · " +
                        stringResource(Res.string.smart_list_bpm_range, range.start.roundToInt(), range.endInclusive.roundToInt()),
                    style = MaterialTheme.typography.bodyLarge,
                )
                RangeSlider(
                    state = slider,
                    onValueChange = {
                        slider.startValue = it.start
                        slider.endValue = it.endInclusive
                    },
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GENRE_NAMES.forEach { (genre, label) ->
                        FilterChip(
                            selected = genre in genres,
                            onClick = { genres = if (genre in genres) genres - genre else genres + genre },
                            label = { Text(stringResource(label)) },
                        )
                    }
                }
                val custom = SmartDjListRule(minBpm = range.start.toDouble(), maxBpm = range.endInclusive.toDouble(), genres = genres)
                val songs = count(custom)
                Text(
                    pluralStringResource(Res.plurals.smart_list_songs, songs, songs),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (songs > 0) PlayButtons(onPlay = { play(Res.string.smart_list_custom, custom, it) })
            }
        }
    }
}

@Composable
private fun SmartListRow(
    title: StringResource,
    songs: Int,
    onPlay: (withDj: Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(title), style = MaterialTheme.typography.bodyLarge)
            Text(
                pluralStringResource(Res.plurals.smart_list_songs, songs, songs),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        PlayButtons(onPlay)
    }
}

@Composable
private fun PlayButtons(onPlay: (withDj: Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        FilledTonalButton(onClick = { onPlay(false) }) { Text(stringResource(Res.string.smart_list_play)) }
        IconButton(onClick = { onPlay(true) }) {
            Icon(MetrolistIconsOutlined.AutoAwesome, contentDescription = stringResource(Res.string.smart_list_play_dj))
        }
    }
}
