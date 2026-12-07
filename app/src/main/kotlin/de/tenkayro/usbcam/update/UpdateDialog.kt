package de.tenkayro.usbcam.update

import android.graphics.Color
import android.text.format.Formatter
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import de.tenkayro.usbcam.R
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.HtmlRenderer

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
                        if (release.notes.isNotBlank()) {
                            Text(stringResource(R.string.updates_changelog), style = MaterialTheme.typography.titleSmall)
                            Changelog(release.notes)
                        }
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

private fun cssColor(argb: Int): String = "#%06x".format(argb and 0xffffff)

internal fun renderChangelog(markdown: String): String =
    HtmlRenderer.builder().escapeHtml(true).sanitizeUrls(true).build().render(Parser.builder().build().parse(markdown))

@Composable
private fun Changelog(markdown: String) {
    val context = LocalContext.current
    val foreground = cssColor(MaterialTheme.colorScheme.onSurface.toArgb())
    val secondary = cssColor(MaterialTheme.colorScheme.surfaceVariant.toArgb())
    val accent = cssColor(MaterialTheme.colorScheme.primary.toArgb())
    val html = remember(markdown, foreground, secondary, accent) {
        """
        <!doctype html><html dir="auto"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
        <style>
        body { margin: 0; color: $foreground; font: 14px/1.45 sans-serif; overflow-wrap: anywhere; }
        a { color: $accent; } img { display: none; }
        h1,h2,h3,h4 { font-size: 1.15em; line-height: 1.3; }
        ul,ol { padding-inline-start: 1.4em; }
        pre { background: $secondary; padding: 8px; white-space: pre-wrap; }
        blockquote { border-inline-start: 3px solid $accent; margin-inline-start: 0; padding-inline-start: 10px; }
        body > :first-child { margin-top: 0; }
        </style></head><body>${renderChangelog(markdown)}</body></html>
        """.trimIndent()
    }
    key(html) {
        AndroidView(factory = {
            WebView(context).apply {
                setBackgroundColor(Color.TRANSPARENT)
                settings.javaScriptEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.blockNetworkLoads = true
                resources.configuration.fontScale.let { settings.textZoom = (it * 100).toInt() }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                }
                loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
            }
        }, modifier = Modifier.fillMaxWidth().height(170.dp), onRelease = WebView::destroy)
    }
}
