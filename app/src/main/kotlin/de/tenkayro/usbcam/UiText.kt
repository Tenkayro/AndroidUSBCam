package de.tenkayro.usbcam

import android.content.Context
import androidx.annotation.StringRes
import de.tenkayro.usbcam.uvc.Control

internal class UiFailure(@get:StringRes @param:StringRes val resource: Int) : IllegalStateException()

internal fun Context.errorText(error: Throwable, @StringRes fallback: Int): String =
    getString((error as? UiFailure)?.resource ?: fallback)

@get:StringRes
internal val Control.labelRes: Int
    get() = when (this) {
        Control.AUTO_FOCUS -> R.string.autofocus
        Control.FOCUS -> R.string.focus
        Control.EXPOSURE_MODE -> R.string.exposure_mode
        Control.EXPOSURE_PRIORITY -> R.string.constant_frame_rate
        Control.EXPOSURE -> R.string.exposure
        Control.BRIGHTNESS -> R.string.brightness
        Control.CONTRAST -> R.string.contrast
        Control.SATURATION -> R.string.saturation
        Control.AUTO_WHITE_BALANCE -> R.string.auto_white_balance
        Control.WHITE_BALANCE -> R.string.white_balance
    }
