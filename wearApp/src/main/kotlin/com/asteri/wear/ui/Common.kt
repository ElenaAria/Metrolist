package com.asteri.wear.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.asteri.wear.LinkStatus
import com.asteri.wear.PhoneLink
import com.asteri.wear.R

/** A small artwork thumbnail for list rows, falling back to [fallbackIcon] until the phone sends the image. */
@Composable
internal fun Thumbnail(
    link: PhoneLink,
    artKey: String?,
    artwork: State<Map<String, ImageBitmap>>,
    fallbackIcon: Int,
) {
    DisposableEffect(artKey) {
        artKey?.let(link::requestArt)
        onDispose { artKey?.let(link::cancelArt) }
    }
    // Reading the map through derivedStateOf redraws this row only when its own image arrives.
    val image by remember(artKey, artwork) { derivedStateOf { artKey?.let { artwork.value[it] } } }
    val bitmap = image
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(32.dp).clip(CircleShape),
        )
    } else {
        Icon(painter = painterResource(fallbackIcon), contentDescription = null, modifier = Modifier.size(24.dp))
    }
}

/** Shown in place of a screen's content while the phone cannot be reached. */
@Composable
internal fun LinkMessage(status: LinkStatus) {
    val title =
        when (status) {
            LinkStatus.NO_PHONE -> R.string.no_phone
            LinkStatus.NO_ANSWER -> R.string.no_answer
            else -> R.string.connecting
        }
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_smartphone),
            contentDescription = null,
            modifier = Modifier.size(28.dp),
        )
        Text(
            text = stringResource(title),
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp),
        )
        Text(
            text = stringResource(if (status == LinkStatus.NO_ANSWER) R.string.no_answer_hint else R.string.phone_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}
