package com.asteri.wear.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import com.asteri.wear.LinkStatus
import com.asteri.wear.PhoneLink
import com.asteri.wear.R
import com.asteri.wear.TimedNowPlaying
import com.asteri.wear.protocol.WearCommand
import com.asteri.wear.protocol.WearCommandType
import kotlinx.coroutines.delay

// The phone's transition styles, by name, with their labels here.
private val STYLES =
    listOf(
        "BLEND" to R.string.style_blend,
        "FILTER_SWEEP" to R.string.style_filter,
        "ECHO_OUT" to R.string.style_echo,
        "VINYL_STOP" to R.string.style_vinyl,
        "CUT" to R.string.style_cut,
        "REWIND" to R.string.style_rewind,
    )

internal fun styleLabel(name: String?): Int? = STYLES.firstOrNull { it.first == name }?.second

@Composable
fun SmartDjScreen(link: PhoneLink) {
    val status by link.status.collectAsState()
    val timed by link.nowPlaying.collectAsState()
    val listState = rememberTransformingLazyColumnState()
    ScreenScaffold(scrollState = listState) { contentPadding ->
        val current = timed
        if (status != LinkStatus.CONNECTED || current == null) {
            LinkMessage(status)
            return@ScreenScaffold
        }
        val dj = current.state.smartDj
        TransformingLazyColumn(state = listState, contentPadding = contentPadding) {
            item { ListHeader { Text(stringResource(R.string.smart_dj)) } }
            item {
                SwitchButton(
                    checked = dj.active,
                    onCheckedChange = { link.command(WearCommand(WearCommandType.SMART_DJ_TOGGLE)) },
                    modifier = Modifier.fillMaxWidth(),
                    icon = { Icon(painterResource(R.drawable.ic_auto_awesome), contentDescription = null) },
                    secondaryLabel = if (dj.active) null else ({ Text(stringResource(R.string.smart_dj_off_hint)) }),
                    label = { Text(stringResource(R.string.smart_dj)) },
                )
            }
            if (!dj.active) return@TransformingLazyColumn
            item { DjStatus(current) }
            item {
                Button(
                    onClick = { link.command(WearCommand(WearCommandType.SMART_DJ_MIX_NOW)) },
                    enabled = dj.canMixNow && !dj.mixing,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.smart_dj_mix_now)) },
                )
            }
            item {
                SwitchButton(
                    checked = dj.beatmatch,
                    onCheckedChange = { link.command(WearCommand(WearCommandType.SMART_DJ_TOGGLE_BEATMATCH)) },
                    modifier = Modifier.fillMaxWidth(),
                    secondaryLabel = { Text(stringResource(R.string.smart_dj_beatmatch_hint)) },
                    label = { Text(stringResource(R.string.smart_dj_beatmatch)) },
                )
            }
            item { ListHeader { Text(stringResource(R.string.smart_dj_next_style)) } }
            val choices = listOf<Pair<String?, Int>>(null to R.string.style_auto) + STYLES
            items(choices.size) { index ->
                val (name, label) = choices[index]
                Button(
                    onClick = { link.command(WearCommand(WearCommandType.SMART_DJ_STYLE, mediaId = name)) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = if (dj.nextStyle == name) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
                    label = { Text(stringResource(label)) },
                )
            }
        }
    }
}

@Composable
private fun DjStatus(timed: TimedNowPlaying) {
    val dj = timed.state.smartDj
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(timed) {
        while (true) {
            now = SystemClock.elapsedRealtime()
            delay(1_000L)
        }
    }
    val lines =
        buildList {
            val countdown = dj.nextMixInMs?.let { (it - if (timed.state.playing) now - timed.receivedAt else 0L).coerceAtLeast(0L) }
            when {
                dj.mixing -> add(stringResource(R.string.smart_dj_mixing))
                countdown != null -> add(stringResource(R.string.smart_dj_next_mix, formatDuration(countdown)))
            }
            styleLabel(dj.plannedStyle)?.let { add(stringResource(R.string.smart_dj_planned, stringResource(it))) }
            val bpm = dj.bpm
            val nextBpm = dj.nextBpm
            when {
                bpm != null && nextBpm != null -> add(stringResource(R.string.smart_dj_tempo_pair, bpm, nextBpm))
                bpm != null -> add(stringResource(R.string.smart_dj_tempo, bpm))
            }
        }
    Text(
        text = lines.joinToString("\n"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    )
}

private fun formatDuration(ms: Long): String {
    val seconds = ms / 1_000L
    return "%d:%02d".format(seconds / 60, seconds % 60)
}
