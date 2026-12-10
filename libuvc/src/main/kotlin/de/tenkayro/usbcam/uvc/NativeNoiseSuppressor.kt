package de.tenkayro.usbcam.uvc

class NativeNoiseSuppressor : AutoCloseable {
    private var handle = create()

    init {
        check(handle != 0L) { "Native RNNoise initialization failed" }
    }

    fun processFrame(frame: FloatArray, offset: Int = 0): Float {
        val state = handle
        check(state != 0L) { "Noise suppressor is closed" }
        require(offset >= 0 && offset + FRAME_SIZE <= frame.size) { "Expected at least $FRAME_SIZE samples" }
        return processFrame(state, frame, offset)
    }

    override fun close() {
        val state = handle
        if (state == 0L) return
        handle = 0L
        destroy(state)
    }

    private external fun create(): Long
    private external fun destroy(handle: Long)
    private external fun processFrame(handle: Long, frame: FloatArray, offset: Int): Float

    companion object {
        const val SAMPLE_RATE = 48_000
        const val FRAME_SIZE = 480

        init { System.loadLibrary("usbcam") }
    }
}
