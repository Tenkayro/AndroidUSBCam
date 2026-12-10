package de.tenkayro.usbcam

import android.content.Context
import android.content.pm.ActivityInfo
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import de.tenkayro.usbcam.update.UpdateState
import java.util.Locale
import org.xmlpull.v1.XmlPullParser

private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

internal enum class AppOrientation(val request: Int, @param:StringRes @get:StringRes val label: Int) {
    AUTOMATIC(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, R.string.automatic),
    PORTRAIT(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, R.string.orientation_portrait),
    LANDSCAPE(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, R.string.orientation_landscape)
}

internal fun nextToggleOrientation(current: AppOrientation, isCurrentlyLandscape: Boolean): AppOrientation =
    when (current) {
        AppOrientation.PORTRAIT -> AppOrientation.LANDSCAPE
        AppOrientation.LANDSCAPE -> AppOrientation.PORTRAIT
        AppOrientation.AUTOMATIC -> if (isCurrentlyLandscape) AppOrientation.PORTRAIT else AppOrientation.LANDSCAPE
    }

private fun appLanguages(context: Context): List<Locale> = buildList {
    context.resources.getXml(R.xml.app_locales).use { xml ->
        while (xml.next() != XmlPullParser.END_DOCUMENT) {
            if (xml.eventType == XmlPullParser.START_TAG && xml.name == "locale") {
                xml.getAttributeValue(ANDROID_NS, "name")?.let { add(Locale.forLanguageTag(it)) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppSettings(canChangeDisplay: Boolean, orientation: AppOrientation,
    changeOrientation: (AppOrientation) -> Unit, update: UpdateState, autoUpdates: Boolean,
    onAutomatic: (Boolean) -> Unit, check: () -> Unit, showUpdate: () -> Unit, close: () -> Unit) {
    val context = LocalContext.current
    val languages = remember(context) { appLanguages(context) }
    val chosen = AppCompatDelegate.getApplicationLocales()[0]
    var showLanguages by remember { mutableStateOf(false) }
    var showOrientations by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = close, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
            .padding(start = 22.dp, end = 22.dp, bottom = 22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.app_settings), style = MaterialTheme.typography.titleLarge)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.language), Modifier.weight(1f))
                Box {
                    TextButton(onClick = { showLanguages = true }, enabled = canChangeDisplay) {
                        Text(chosen?.let { it.getDisplayName(it) } ?: stringResource(R.string.system_default))
                    }
                    DropdownMenu(expanded = showLanguages, onDismissRequest = { showLanguages = false }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.system_default)) }, onClick = {
                            showLanguages = false
                            AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
                        })
                        languages.forEach { locale ->
                            DropdownMenuItem(text = { Text(locale.getDisplayName(locale)) }, onClick = {
                                showLanguages = false
                                AppCompatDelegate.setApplicationLocales(LocaleListCompat.create(locale))
                            })
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.app_orientation), Modifier.weight(1f))
                Box {
                    TextButton(onClick = { showOrientations = true }) {
                        Text(stringResource(orientation.label))
                    }
                    DropdownMenu(expanded = showOrientations, onDismissRequest = { showOrientations = false }) {
                        AppOrientation.entries.forEach { option ->
                            DropdownMenuItem(text = { Text(stringResource(option.label)) }, onClick = {
                                showOrientations = false
                                changeOrientation(option)
                            })
                        }
                    }
                }
            }
            HorizontalDivider()
            Text(stringResource(R.string.updates), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.app_version, BuildConfig.VERSION_NAME), style = MaterialTheme.typography.bodyMedium)
            if (BuildConfig.DEBUG) {
                Text(stringResource(R.string.updates_debug_disabled), style = MaterialTheme.typography.bodySmall)
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val autoLabel = stringResource(R.string.updates_automatic)
                    Text(autoLabel, Modifier.weight(1f))
                    Switch(checked = autoUpdates, onCheckedChange = onAutomatic,
                        modifier = Modifier.semantics { contentDescription = autoLabel })
                }
                when (update) {
                    UpdateState.Checking -> Text(stringResource(R.string.updates_checking))
                    is UpdateState.Status -> Text(stringResource(update.message), style = MaterialTheme.typography.bodySmall)
                    else -> Unit
                }
                if (update is UpdateState.Available || update is UpdateState.Downloading || update is UpdateState.Ready) {
                    FilledTonalButton(onClick = { close(); showUpdate() }) {
                        Text(stringResource(when (update) {
                            is UpdateState.Downloading -> R.string.updates_downloading
                            is UpdateState.Ready -> R.string.updates_ready
                            else -> R.string.updates_available
                        }))
                    }
                }
                if (update !is UpdateState.Downloading && update !is UpdateState.Ready) {
                    TextButton(onClick = check, enabled = update != UpdateState.Checking) {
                        Text(stringResource(R.string.updates_check))
                    }
                }
            }
            HorizontalDivider()
            TextButton(
                onClick = { confirmReset = true },
                enabled = canChangeDisplay,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.reset_defaults))
            }
            if (confirmReset) {
                AlertDialog(
                    onDismissRequest = { confirmReset = false },
                    title = { Text(stringResource(R.string.reset_app_confirm_title)) },
                    text = { Text(stringResource(R.string.reset_app_confirm_body)) },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmReset = false
                            AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
                            changeOrientation(AppOrientation.AUTOMATIC)
                            onAutomatic(true)
                            close()
                        }) { Text(stringResource(R.string.reset_action)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmReset = false }) { Text(stringResource(R.string.cancel)) }
                    },
                )
            }
        }
    }
}
