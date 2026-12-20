package com.asteri.wear.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import com.asteri.wear.PhoneLink
import com.asteri.wear.R

/**
 * The always-on display: black with dim text and no artwork or moving parts, which keeps OLED pixels and
 * the battery from wearing while the wrist is down.
 */
@Composable
fun AmbientScreen(link: PhoneLink) {
    val timed by link.nowPlaying.collectAsState()
    val state = timed?.state
    val dim = Color(0xFFB0B0B0)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        TimeText()
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 30.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = state?.title?.takeIf { state.hasMedia } ?: stringResource(R.string.nothing_playing),
                style = MaterialTheme.typography.titleMedium,
                color = dim,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            state?.artist?.takeIf { state.hasMedia }?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = dim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
