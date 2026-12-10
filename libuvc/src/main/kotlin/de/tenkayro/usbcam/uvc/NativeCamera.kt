package de.tenkayro.usbcam.uvc

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.view.Surface

data class StreamMode(
    val interfaceId: Int, val formatId: Int, val frameId: Int, val mjpeg: Boolean,
    val width: Int, val height: Int, val interval: Int,
) {
    val fps get() = 10_000_000.0 / interval
    val preferenceKey get() = "$width,$height,$interval,$mjpeg"
}

enum class Control {
    AUTO_FOCUS, FOCUS, EXPOSURE_MODE, EXPOSURE_PRIORITY, EXPOSURE, BRIGHTNESS, CONTRAST, SATURATION,
    AUTO_WHITE_BALANCE, WHITE_BALANCE
}

data class ControlValue(val min: Int, val max: Int, val step: Int, val current: Int, val default: Int = current)

class NativeCamera(device: UsbDevice, private val connection: UsbDeviceConnection) : AutoCloseable {
    private var handle = 0L

    init {
        try {
            val parts = device.deviceName.split('/')
            handle = connect(connection.fileDescriptor, device.vendorId, device.productId,
                parts[parts.lastIndex - 1].toInt(), parts.last().toInt())
            check(handle != 0L) { "Native UVC connection failed" }
        } catch (error: Throwable) {
            connection.close()
            throw error
        }
    }

    fun modes(): List<StreamMode> = descriptors(handle).toList().chunked(7).map {
        StreamMode(it[0], it[1], it[2], it[3] != 0, it[4], it[5], it[6])
    }.distinctBy { it.preferenceKey }

    fun start(surface: Surface, mode: StreamMode) {
        val result = begin(handle, surface, mode.interfaceId, mode.formatId, mode.frameId,
            mode.width, mode.height, mode.interval)
        check(result == 0) { "UVC negotiation failed: $result" }
    }

    fun stop() = end(handle)

    fun read(control: Control): ControlValue? = control(handle, control.ordinal)?.let { values ->
        ControlValue(values[0], values[1], values[2], values[3], values.getOrElse(4) { values[3] })
    }

    fun set(control: Control, value: Int): Boolean = writeControl(handle, control.ordinal, value) == 0

    override fun close() {
        if (handle == 0L) return
        disconnect(handle)
        handle = 0L
        connection.close()
    }

    private external fun connect(fd: Int, vid: Int, pid: Int, bus: Int, address: Int): Long
    private external fun disconnect(handle: Long)
    private external fun descriptors(handle: Long): IntArray
    private external fun begin(handle: Long, surface: Surface, interfaceId: Int, format: Int,
        frame: Int, width: Int, height: Int, interval: Int): Int
    private external fun end(handle: Long)
    private external fun control(handle: Long, id: Int): IntArray?
    private external fun writeControl(handle: Long, id: Int, value: Int): Int

    private companion object {
        init { System.loadLibrary("usbcam") }
    }
}
