package com.asteri.wear.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import com.asteri.wear.R
import com.asteri.wear.WatchSettings

@Composable
fun SettingsScreen(
    settings: WatchSettings,
    onAlwaysOnChanged: (Boolean) -> Unit,
) {
    val options by settings.options.collectAsState()
    val listState = rememberTransformingLazyColumnState()
    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(state = listState, contentPadding = contentPadding) {
            item { ListHeader { Text(stringResource(R.string.settings)) } }
            item {
                Option(options.alwaysOn, R.string.always_on, R.string.always_on_hint) {
                    settings.update(options.copy(alwaysOn = it))
                    onAlwaysOnChanged(it)
                }
            }
            item {
                Option(options.closeWhenIdle, R.string.close_when_idle, R.string.close_when_idle_hint) {
                    settings.update(options.copy(closeWhenIdle = it))
                }
            }
            item {
                Option(options.openOnPlay, R.string.open_on_play, R.string.open_on_play_hint) {
                    settings.update(options.copy(openOnPlay = it))
                }
            }
            item {
                Option(options.closeOffWrist, R.string.close_off_wrist, R.string.close_off_wrist_hint) {
                    settings.update(options.copy(closeOffWrist = it))
                }
            }
        }
    }
}

@Composable
private fun Option(
    checked: Boolean,
    label: Int,
    hint: Int,
    onChange: (Boolean) -> Unit,
) {
    SwitchButton(
        checked = checked,
        onCheckedChange = onChange,
        modifier = Modifier.fillMaxWidth(),
        secondaryLabel = { Text(stringResource(hint)) },
        label = { Text(stringResource(label)) },
    )
}
