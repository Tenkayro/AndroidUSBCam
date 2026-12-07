package de.tenkayro.usbcam.update

import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import de.tenkayro.usbcam.R

@Composable
internal fun UpdateDialog(state: UpdateState, canInstall: Boolean, download: (Release) -> Unit,
    cancel: () -> Unit, install: () -> Unit, discard: () -> Unit, dismiss: () -> Unit) {
    when (state) {
        is UpdateState.Available -> {
            val release = state.release
            val size = Formatter.formatFileSize(LocalContext.current, release.size)
            AlertDialog(onDismissRequest = dismiss,
                title = { Text(stringResource(R.string.updates_available)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.updates_version_size, release.version, size))
                        state.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { download(release) }) {
                        Text(stringResource(if (state.error == null) R.string.updates_download else R.string.retry))
                    }
                },
                dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.updates_later)) } })
        }
        is UpdateState.Downloading -> AlertDialog(onDismissRequest = {},
            title = { Text(stringResource(R.string.updates_downloading)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    LinearProgressIndicator(progress = { state.progress / 100f }, modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.percent_value, state.progress))
                }
            },
            confirmButton = {
                TextButton(onClick = cancel, enabled = !state.cancelling) { Text(stringResource(R.string.cancel)) }
            })
        is UpdateState.Ready -> AlertDialog(onDismissRequest = dismiss,
            title = { Text(stringResource(R.string.updates_ready)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.updates_version, state.version))
                    if (!canInstall) Text(stringResource(R.string.updates_install_permission))
                    TextButton(onClick = { discard(); dismiss() }, contentPadding = PaddingValues(0.dp)) {
                        Text(stringResource(R.string.updates_discard))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = install) {
                    Text(stringResource(if (canInstall) R.string.updates_install else R.string.updates_open_settings))
                }
            },
            dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.updates_later)) } })
        else -> Unit
    }
}
