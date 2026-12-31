package com.github.damontecres.wholphin.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.github.damontecres.wholphin.R
import org.jellyfin.sdk.model.api.PlayMethod

@Composable
fun PlayMethodLabel(
    method: PlayMethod?,
    modifier: Modifier = Modifier,
) {
    val text =
        when (method) {
            PlayMethod.TRANSCODE -> R.string.transcoding
            PlayMethod.DIRECT_STREAM -> R.string.direct_stream
            PlayMethod.DIRECT_PLAY -> R.string.direct_play
            null -> null
        }
    if (text != null) {
        StreamLabel(
            text = stringResource(text),
            modifier = modifier,
        )
    }
}
