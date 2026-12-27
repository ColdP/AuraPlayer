// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.audio.engine

import android.util.Log
import btm.m.auraplayer.audio.DspConfig
import btm.m.auraplayer.audio.OutputWaveform
import java.io.Closeable
import java.nio.ByteBuffer

/**
 * Kotlin JNI wrapper around `libaura_audio_engine.so` (AAudio MMAP/Exclusive + 64-bit DSP +
 * polyphase Kaiser-windowed Sinc resampler + Float32 WSOLA time-stretcher + TPDF dither).
 */
class NativeAudioEngine : Closeable {
    @Volatile
    private var handle: Long = if (nativeAvailable) nativeCreate() else 0L

    val isReady: Boolean get() = handle != 0L

    private val telemetryInts = IntArray(8)
    private val telemetryFloats = FloatArray(1)

    fun configure(
        sourceSampleRate: Int,
        channels: Int,
        targetSampleRate: Int,
        outputMode: Int,
        resamplerQuality: Int,
        audioSessionId: Int,
    ): Boolean {
        val h = handle
        if (h == 0L) return false
        return nativeConfigure(h, sourceSampleRate, channels, targetSampleRate, outputMode, resamplerQuality, audioSessionId)
    }

    fun start(): Boolean {
        val h = handle
        return h != 0L && nativeStart(h)
    }

    fun pause() {
        val h = handle
        if (h != 0L) nativePause(h)
    }

    fun flush() {
        val h = handle
        if (h != 0L) nativeFlush(h)
    }

    fun closeOutput() {
        val h = handle
        if (h != 0L) nativeCloseOutput(h)
    }

    fun setVolume(volume: Float) {
        val h = handle
        if (h != 0L) nativeSetVolume(h, volume.coerceIn(0f, 1f))
    }

    fun setPlaybackParams(speed: Float, pitch: Float) {
        val h = handle
        if (h != 0L) nativeSetPlaybackParams(h, speed, pitch)
    }

    fun setDspConfig(config: DspConfig, antiClipping: Boolean) {
        val h = handle
        if (h == 0L) return
        val bands = config.bands.take(8)
        val freqs = DoubleArray(bands.size) { bands[it].frequency }
        val gains = DoubleArray(bands.size) { bands[it].gainDb }
        val qs = DoubleArray(bands.size) { bands[it].q }
        val types = IntArray(bands.size) { bands[it].type.ordinal }
        nativeSetDspConfig(
            h,
            config.bypass,
            antiClipping,
            config.preampDb,
            config.width,
            config.crossfeed,
            config.saturation,
            config.thresholdDb,
            config.ratio,
            config.attackMs,
            config.releaseMs,
            freqs,
            gains,
            qs,
            types,
        )
    }

    fun setEnhancements(
        balance: Float,
        monoDownmix: Boolean,
        ditherEnabled: Boolean,
        replayGainLinear: Float,
        outputGainDb: Float = 0f,
    ) {
        val h = handle
        if (h != 0L) nativeSetEnhancements(h, balance, monoDownmix, ditherEnabled, replayGainLinear, outputGainDb)
    }

    fun setWaveformEnabled(enabled: Boolean) {
        val h = handle
        if (h != 0L) nativeSetWaveformEnabled(h, enabled)
    }

    /** Returns bytes consumed, -1 if ring buffer is full, or -2 on non-direct buffer error. */
    fun pushPcm(
        pcmBuffer: ByteBuffer,
        offset: Int,
        length: Int,
        encoding: Int,
        sourceChannels: Int,
        sourceSampleRate: Int,
    ): Int {
        val h = handle
        if (h == 0L) return -2
        return nativePushPcm(h, pcmBuffer, offset, length, encoding, sourceChannels, sourceSampleRate)
    }

    /** Runs full C++ pipeline into caller-provided direct Float32 ByteBuffer (for AudioTrack / USB Exclusive). */
    fun processToFloat(
        inBuffer: ByteBuffer,
        offset: Int,
        length: Int,
        encoding: Int,
        sourceChannels: Int,
        sourceSampleRate: Int,
        outFloatBuffer: ByteBuffer,
        outMaxFloats: Int,
    ): Int {
        val h = handle
        if (h == 0L) return 0
        return nativeProcessToFloat(h, inBuffer, offset, length, encoding, sourceChannels, sourceSampleRate, outFloatBuffer, outMaxFloats)
    }

    fun availableWriteFrames(): Int {
        val h = handle
        return if (h != 0L) nativeGetAvailableWriteFrames(h) else 0
    }

    fun queuedFrames(): Int {
        val h = handle
        return if (h != 0L) nativeGetQueuedFrames(h) else 0
    }

    fun framesPlayed(): Long {
        val h = handle
        return if (h != 0L) nativeGetFramesPlayed(h) else 0L
    }

    data class RawTelemetry(
        val outputSampleRate: Int,
        val channels: Int,
        val sharingMode: Int,
        val perfMode: Int,
        val isMMap: Boolean,
        val framesPerBurst: Int,
        val bufferCapacityFrames: Int,
        val xrunCount: Int,
        val latencyMs: Float,
    )

    fun readTelemetry(): RawTelemetry {
        val h = handle
        if (h == 0L) return RawTelemetry(0, 0, 0, 0, false, 0, 0, 0, 0f)
        nativeGetTelemetry(h, telemetryInts, telemetryFloats)
        return RawTelemetry(
            outputSampleRate = telemetryInts[0],
            channels = telemetryInts[1],
            sharingMode = telemetryInts[2],
            perfMode = telemetryInts[3],
            isMMap = telemetryInts[4] != 0,
            framesPerBurst = telemetryInts[5],
            bufferCapacityFrames = telemetryInts[6],
            xrunCount = telemetryInts[7],
            latencyMs = telemetryFloats[0],
        )
    }

    fun pollWaveform(outPeaks: FloatArray, outSpectrum: FloatArray): Float {
        val h = handle
        if (h == 0L) return 0f
        return nativePollWaveform(h, outPeaks, outSpectrum)
    }

    @Synchronized
    override fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            nativeDestroy(h)
        }
    }

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeConfigure(
        handle: Long,
        sourceSampleRate: Int,
        channels: Int,
        targetSampleRate: Int,
        outputMode: Int,
        resamplerQuality: Int,
        audioSessionId: Int,
    ): Boolean
    private external fun nativeStart(handle: Long): Boolean
    private external fun nativePause(handle: Long)
    private external fun nativeFlush(handle: Long)
    private external fun nativeCloseOutput(handle: Long)
    private external fun nativeSetVolume(handle: Long, volume: Float)
    private external fun nativeSetPlaybackParams(handle: Long, speed: Float, pitch: Float)
    private external fun nativeSetDspConfig(
        handle: Long,
        bypass: Boolean,
        antiClipping: Boolean,
        preampDb: Double,
        width: Double,
        crossfeed: Double,
        saturation: Double,
        thresholdDb: Double,
        ratio: Double,
        attackMs: Double,
        releaseMs: Double,
        bandFreqs: DoubleArray,
        bandGains: DoubleArray,
        bandQs: DoubleArray,
        bandTypes: IntArray,
    )
    private external fun nativeSetEnhancements(
        handle: Long,
        balance: Float,
        monoDownmix: Boolean,
        ditherEnabled: Boolean,
        replayGainLinear: Float,
        outputGainDb: Float,
    )
    private external fun nativeSetWaveformEnabled(handle: Long, enabled: Boolean)
    private external fun nativePushPcm(
        handle: Long,
        pcmBuffer: ByteBuffer,
        offset: Int,
        length: Int,
        encoding: Int,
        sourceChannels: Int,
        sourceSampleRate: Int,
    ): Int
    private external fun nativeProcessToFloat(
        handle: Long,
        inBuffer: ByteBuffer,
        offset: Int,
        length: Int,
        encoding: Int,
        sourceChannels: Int,
        sourceSampleRate: Int,
        outFloatBuffer: ByteBuffer,
        outMaxFloats: Int,
    ): Int
    private external fun nativeGetAvailableWriteFrames(handle: Long): Int
    private external fun nativeGetQueuedFrames(handle: Long): Int
    private external fun nativeGetFramesPlayed(handle: Long): Long
    private external fun nativeGetTelemetry(handle: Long, outInts: IntArray, outFloats: FloatArray)
    private external fun nativePollWaveform(handle: Long, outPeaks: FloatArray, outSpectrum: FloatArray): Float

    companion object {
        private const val TAG = "NativeAudioEngine"
        const val MODE_AAUDIO_LOW_LATENCY = 0
        const val MODE_AAUDIO_POWER_SAVING = 1
        const val MODE_EXTERNAL_SINK = 2
        const val MODE_AAUDIO_HIFI_MUSIC = 3

        const val WAVEFORM_RING_SIZE = 256
        const val SPECTRUM_BANDS = OutputWaveform.SPECTRUM_BANDS

        // Android NDK AAudio constants
        const val AAUDIO_SHARING_MODE_EXCLUSIVE = 0
        const val AAUDIO_SHARING_MODE_SHARED = 1
        const val AAUDIO_PERF_NONE = 10
        const val AAUDIO_PERF_POWER_SAVING = 11
        const val AAUDIO_PERF_LOW_LATENCY = 12

        val nativeAvailable: Boolean by lazy {
            runCatching {
                System.loadLibrary("aura_audio_engine")
                true
            }.onFailure {
                Log.e(TAG, "Failed to load libaura_audio_engine.so: ${it.message}")
            }.getOrDefault(false)
        }
    }
}
