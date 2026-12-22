package com.gonura.motocamcasco.audio

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import android.os.SystemClock
import com.gonura.motocamcasco.data.AudioRoutingMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

data class AudioMeterSnapshot(
    val dbLevel: Float = -60f,
    val vadProbability: Float = 0f,
    val activeInputName: String = "Micrófono",
    val isBluetoothRouted: Boolean = false,
    val rnnoiseActive: Boolean = false
)

class AudioPipeline {

    interface EncodedAudioSink {
        fun onAudioFormatChanged(format: MediaFormat)
        fun onAudioSample(buffer: ByteBuffer, info: MediaCodec.BufferInfo)
    }

    interface MeterListener {
        fun onMeterUpdate(snapshot: AudioMeterSnapshot)
    }

    @Volatile
    var rnnoiseEnabled: Boolean = true

    @Volatile
    var highPassEnabled: Boolean = true

    @Volatile
    var micGainDb: Float = 3f

    private val running = AtomicBoolean(false)
    private val encodingActive = AtomicBoolean(false)

    private var captureThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var nativeDsp: NativeAudioDsp? = null
    private var hwNoiseSuppressor: NoiseSuppressor? = null
    private var hwAgc: AutomaticGainControl? = null

    private var codecLock = Any()
    private var aacCodec: MediaCodec? = null
    private var encodedSink: EncodedAudioSink? = null
    private var meterListener: MeterListener? = null
    private var ghostVoiceTrack: android.media.AudioTrack? = null
    private var encodedSamplesCount: Long = 0L

    fun setMeterListener(listener: MeterListener?) {
        meterListener = listener
    }

    @SuppressLint("MissingPermission")
    fun startCapture(
        routingMode: AudioRoutingMode,
        preferredDevice: AudioDeviceInfo?,
        useHardwareNs: Boolean
    ): Boolean {
        stopCapture()

        val audioSource = when (routingMode) {
            AudioRoutingMode.FORCE_SCO_TELEGRAM -> MediaRecorder.AudioSource.DEFAULT
            AudioRoutingMode.FORCE_SCO_HYPEROS -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            AudioRoutingMode.AUTO_SCO -> {
                if (preferredDevice != null) MediaRecorder.AudioSource.VOICE_COMMUNICATION
                else MediaRecorder.AudioSource.MIC
            }
            AudioRoutingMode.PHONE_MIC -> MediaRecorder.AudioSource.MIC
        }

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_BYTES * 4)

        val bufferSize = max(minBuf * 2, CHUNK_BYTES * 4)

        val record = try {
            AudioRecord.Builder()
                .setAudioSource(audioSource)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .build()
        } catch (_: Exception) {
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            preferredDevice != null &&
            routingMode != AudioRoutingMode.PHONE_MIC
        ) {
            try {
                record.preferredDevice = preferredDevice
            } catch (_: Exception) {
            }
        }

        if (useHardwareNs) {
            attachHardwareEffects(record.audioSessionId)
        }

        val dsp = NativeAudioDsp.create()
        nativeDsp = dsp
        audioRecord = record

        try {
            record.startRecording()
        } catch (_: Exception) {
            releaseAudioRecord()
            return false
        }

        if (routingMode == AudioRoutingMode.FORCE_SCO_HYPEROS ||
            (routingMode == AudioRoutingMode.AUTO_SCO && preferredDevice != null)
        ) {
            ghostVoiceTrack = createGhostVoiceTrack()
        }

        running.set(true)
        captureThread = Thread({ runCaptureLoop(record, dsp) }, "MotoCamAudioCapture").apply {
            start()
        }
        return true
    }

    fun startEncoding(audioBitrateKbps: Int, sink: EncodedAudioSink): Boolean {
        synchronized(codecLock) {
            stopEncodingLocked()
            return try {
                val format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC,
                    SAMPLE_RATE,
                    CHANNEL_COUNT
                ).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, audioBitrateKbps * 1000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_BYTES * 4)
                }

                val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()

                aacCodec = codec
                encodedSink = sink
                encodedSamplesCount = 0L
                nativeDsp?.reset()
                encodingActive.set(true)
                true
            } catch (_: Exception) {
                stopEncodingLocked()
                false
            }
        }
    }

    fun stopEncoding() {
        synchronized(codecLock) {
            stopEncodingLocked()
        }
    }

    fun stopCapture() {
        running.set(false)
        stopEncoding()
        captureThread?.let { t ->
            try {
                t.join(1000L)
            } catch (_: InterruptedException) {
            }
        }
        captureThread = null
        releaseAudioRecord()
    }

    private fun stopEncodingLocked() {
        val wasActive = encodingActive.getAndSet(false)
        val codec = aacCodec
        val sink = encodedSink

        if (wasActive && codec != null && sink != null) {
            try {
                val inIdx = codec.dequeueInputBuffer(50_000L)
                if (inIdx >= 0) {
                    val ptsUs = (encodedSamplesCount * 1_000_000L) / SAMPLE_RATE
                    codec.queueInputBuffer(
                        inIdx,
                        0,
                        0,
                        ptsUs,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    )
                }
                drainEncoderLocked(codec, sink, endOfStream = true)
            } catch (_: Exception) {
            }
        }

        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        aacCodec = null
        encodedSink = null
    }

    private fun runCaptureLoop(record: AudioRecord, dsp: NativeAudioDsp?) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)

        val pcmShorts = ShortArray(CHUNK_SAMPLES)
        val silenceShorts = ShortArray(CHUNK_SAMPLES)
        val pcmBytes = ByteArray(CHUNK_BYTES)
        val byteBuf = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        var lastMeterMs = 0L

        while (running.get()) {
            val readSamples = record.read(pcmShorts, 0, CHUNK_SAMPLES)
            if (readSamples <= 0) {
                if (readSamples < 0) break
                continue
            }

            ghostVoiceTrack?.let { track ->
                try {
                    track.write(silenceShorts, 0, readSamples, android.media.AudioTrack.WRITE_NON_BLOCKING)
                } catch (_: Exception) {
                }
            }

            val useRnnoise = rnnoiseEnabled && dsp != null
            val vad = if (dsp != null) {
                dsp.process(
                    pcm = pcmShorts,
                    sampleCount = readSamples,
                    enableHighPass = highPassEnabled,
                    enableRnnoise = useRnnoise,
                    gainDb = micGainDb
                )
            } else {
                0f
            }

            if (encodingActive.get()) {
                byteBuf.clear()
                for (i in 0 until readSamples) {
                    byteBuf.putShort(pcmShorts[i])
                }
                encodePcm(pcmBytes, readSamples * 2, readSamples)
            }

            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastMeterMs >= METER_INTERVAL_MS) {
                lastMeterMs = nowMs
                val db = computeDb(pcmShorts, readSamples)
                val routed = record.routedDevice
                val isBt = routed != null && (
                    routed.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            routed.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                    )
                val label = when {
                    isBt -> routed?.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Casco BT (SCO)"
                    routed != null -> "Mic Teléfono"
                    else -> "Micrófono"
                }

                meterListener?.onMeterUpdate(
                    AudioMeterSnapshot(
                        dbLevel = db,
                        vadProbability = vad,
                        activeInputName = label,
                        isBluetoothRouted = isBt,
                        rnnoiseActive = useRnnoise
                    )
                )
            }
        }
    }

    private fun encodePcm(bytes: ByteArray, length: Int, sampleCount: Int) {
        synchronized(codecLock) {
            if (!encodingActive.get()) return
            val codec = aacCodec ?: return
            val sink = encodedSink ?: return

            try {
                val inputIndex = codec.dequeueInputBuffer(20_000L)
                if (inputIndex >= 0) {
                    val inputBuffer = codec.getInputBuffer(inputIndex)
                    if (inputBuffer != null) {
                        inputBuffer.clear()
                        inputBuffer.put(bytes, 0, length)
                        val ptsUs = (encodedSamplesCount * 1_000_000L) / SAMPLE_RATE
                        codec.queueInputBuffer(inputIndex, 0, length, ptsUs, 0)
                        encodedSamplesCount += sampleCount
                    }
                }
                drainEncoderLocked(codec, sink, endOfStream = false)
            } catch (_: Exception) {
            }
        }
    }

    private fun drainEncoderLocked(
        codec: MediaCodec,
        sink: EncodedAudioSink,
        endOfStream: Boolean
    ) {
        val info = MediaCodec.BufferInfo()
        val timeoutUs = if (endOfStream) 20_000L else 0L
        var eosRetries = 0

        while (true) {
            val outIndex = codec.dequeueOutputBuffer(info, timeoutUs)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream || ++eosRetries >= 25) break
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    sink.onAudioFormatChanged(codec.outputFormat)
                }
                outIndex >= 0 -> {
                    val outBuf = codec.getOutputBuffer(outIndex)
                    if (outBuf != null && info.size > 0 &&
                        (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        sink.onAudioSample(outBuf, info)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
                else -> break
            }
        }
    }

    private fun attachHardwareEffects(sessionId: Int) {
        try {
            if (NoiseSuppressor.isAvailable()) {
                hwNoiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
        }
        try {
            if (AutomaticGainControl.isAvailable()) {
                hwAgc = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseAudioRecord() {
        try {
            hwNoiseSuppressor?.release()
        } catch (_: Exception) {
        }
        hwNoiseSuppressor = null

        try {
            hwAgc?.release()
        } catch (_: Exception) {
        }
        hwAgc = null

        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null

        try {
            ghostVoiceTrack?.stop()
        } catch (_: Exception) {
        }
        try {
            ghostVoiceTrack?.release()
        } catch (_: Exception) {
        }
        ghostVoiceTrack = null

        try {
            nativeDsp?.close()
        } catch (_: Exception) {
        }
        nativeDsp = null
    }

    private fun createGhostVoiceTrack(): android.media.AudioTrack? {
        return try {
            val minOut = android.media.AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(CHUNK_BYTES * 2)
            android.media.AudioTrack.Builder()
                .setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minOut * 2)
                .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                .build().apply { play() }
        } catch (_: Exception) {
            null
        }
    }

    private fun computeDb(samples: ShortArray, count: Int): Float {
        var sumSq = 0.0
        for (i in 0 until count) {
            val v = samples[i].toDouble() / 32768.0
            sumSq += v * v
        }
        val rms = sqrt(sumSq / count.coerceAtLeast(1))
        if (rms <= 1e-6) return -60f
        return (20.0 * log10(rms)).toFloat().coerceIn(-60f, 0f)
    }

    companion object {
        const val SAMPLE_RATE = NativeAudioDsp.SAMPLE_RATE
        const val CHANNEL_COUNT = 1
        // 960 muestras = 20 ms = exactamente 2 frames de RNNoise (480 muestras c/u)
        const val CHUNK_SAMPLES = NativeAudioDsp.FRAME_SAMPLES * 2
        const val CHUNK_BYTES = CHUNK_SAMPLES * 2
        private const val METER_INTERVAL_MS = 65L
    }
}
