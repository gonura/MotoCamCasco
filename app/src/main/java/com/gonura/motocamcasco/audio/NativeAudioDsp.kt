package com.gonura.motocamcasco.audio

import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

class NativeAudioDsp private constructor(private var handle: Long) : Closeable {

    private val closed = AtomicBoolean(false)

    val frameSize: Int
        get() = nativeGetFrameSize()

    fun process(
        pcm: ShortArray,
        sampleCount: Int,
        enableHighPass: Boolean,
        enableRnnoise: Boolean,
        gainDb: Float
    ): Float {
        if (closed.get() || handle == 0L) return 0f
        return nativeProcess(handle, pcm, sampleCount, enableHighPass, enableRnnoise, gainDb)
    }

    fun reset() {
        if (!closed.get() && handle != 0L) {
            nativeReset(handle)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            val h = handle
            handle = 0L
            if (h != 0L) {
                nativeDestroy(h)
            }
        }
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        const val FRAME_SAMPLES = 480

        @Volatile
        private var libraryLoaded = false

        private fun ensureLoaded(): Boolean {
            if (libraryLoaded) return true
            return try {
                System.loadLibrary("motocam_dsp")
                libraryLoaded = true
                true
            } catch (_: UnsatisfiedLinkError) {
                false
            }
        }

        fun create(): NativeAudioDsp? {
            if (!ensureLoaded()) return null
            val handle = nativeCreate()
            return if (handle != 0L) NativeAudioDsp(handle) else null
        }

        @JvmStatic
        private external fun nativeCreate(): Long

        @JvmStatic
        private external fun nativeGetFrameSize(): Int

        @JvmStatic
        private external fun nativeProcess(
            handle: Long,
            pcm: ShortArray,
            sampleCount: Int,
            enableHighPass: Boolean,
            enableRnnoise: Boolean,
            gainDb: Float
        ): Float

        @JvmStatic
        private external fun nativeReset(handle: Long)

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}
