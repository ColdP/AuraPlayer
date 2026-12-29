// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.audio.engine

import android.content.Context
import android.hardware.usb.UsbDevice
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import btm.m.auraplayer.audio.BuiltInPresets
import btm.m.auraplayer.audio.DspConfig
import btm.m.auraplayer.audio.EffectsStore
import btm.m.auraplayer.audio.SilenceSkipGate
import btm.m.auraplayer.audio.NativeEngineTelemetry
import btm.m.auraplayer.audio.NativeOutputMode
import btm.m.auraplayer.audio.SmartTuningAnalyzer
import btm.m.auraplayer.audio.usb.UsbAudioDevice
import btm.m.auraplayer.audio.usb.UsbAudioStream
import btm.m.auraplayer.audio.usb.UsbBitDepthMode
import btm.m.auraplayer.audio.usb.UsbDescriptorParser
import btm.m.auraplayer.audio.usb.UsbExclusiveStatus
import btm.m.auraplayer.audio.usb.UsbExclusiveTelemetry
import btm.m.auraplayer.audio.usb.UsbSampleRateMode
import btm.m.auraplayer.audio.usb.UsbStreamingThread
import btm.m.auraplayer.audio.usb.UsbVolumeMode
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow

/**
 * Owns [NativeAudioEngine] (C++17 DSP + Sinc resampler + WSOLA + TPDF dither + AAudio)
 * plus fallback [AudioTrack] and direct USB Exclusive DAC output for `AuraNativePlayer`.
 */
@UnstableApi
class NativeAudioOutputController(
    private val context: Context,
    private val effects: EffectsStore,
    private val audioSessionId: Int,
) : Closeable {
    private val native = NativeAudioEngine()
    private val usbAudioDevice = UsbAudioDevice.getInstance(context)
    private val lock = Any()

    // External sink outputs (used when AUDIOTRACK_COMPAT, AAudio fails, or USB Exclusive is active)
    private var audioTrack: AudioTrack? = null
    private var usbStream: UsbAudioStream? = null
    private var usbThread: UsbStreamingThread? = null
    private var usbHardwareVolumeActive = false
    private var usbStartFrame = 0L
    private var usbActiveSampleRate = 0
    private var usbActiveBits = 0
    private var usbActiveChannels = 0
    private var usbActivePacketsPerSec = 8000
    private var usbBitPerfectActive = false
    private var usbBufferMs = 100
    private var configuredUsbSig = ""
    private var useExternalSink = false
    private var externalBackendLabel = "AAudio"

    private var configuredSourceRate = 0
    private var configuredOutputRate = 0
    private var configuredChannels = 0
    private var configuredOutputMode = -1
    private var configuredResamplerQuality = -1
    private var isPlaying = false
    private var volume = 1f
    private var speed = 1f
    private var pitch = 1f
    private var replayGainLinear = 1f
    private var replayGainDb = 0f

    // SmartTuning bridge
    private var smartAnalyzer: SmartTuningAnalyzer? = null
    private var lastTrackGen = -1L
    private var lastAppliedDsp: DspConfig? = null
    private var lastAppliedAntiClip: Boolean? = null

    // External float scratch buffer
    private var externalFloatBuf: ByteBuffer = ByteBuffer.allocateDirect(65536 * 4).order(ByteOrder.nativeOrder())
    private var externalFloatArray = FloatArray(65536)

    // Waveform polling scratch
    private val wavePeaks = FloatArray(NativeAudioEngine.WAVEFORM_RING_SIZE)
    private val waveSpectrum = FloatArray(NativeAudioEngine.SPECTRUM_BANDS)
    private var lastWavePollMs = 0L
    private val silenceSkip = SilenceSkipGate()
    private var lastTelemetryMs = 0L

    // Track position anchor (in output frames)
    private var externalFramesWritten = 0L

    val isAvailable: Boolean get() = native.isReady

    private fun currentUsbConfigSignature(): String =
        "${effects.usbExclusiveEnabled}|${effects.usbBufferDurationMs}|${effects.usbLockFixedFormatEnabled}|" +
            "${effects.usbBitPerfectEnabled}|${effects.usbSampleRateMode.name}|${effects.usbBitDepthMode.name}|" +
            "${effects.usbVolumeMode.name}|${effects.usbAsyncFeedbackEnabled}|${effects.usbAntiPopEnabled}|" +
            effects.usbPreferredDeviceKey

    fun configure(sourceSampleRate: Int, channels: Int): Boolean = synchronized(lock) {
        if (!native.isReady) return false
        val safeRate = sourceSampleRate.coerceIn(8000, 384000)
        val safeCh = channels.coerceIn(1, 2)
        silenceSkip.reset()
        val targetRate = effects.nativeTargetSampleRate
        val outputModeEnum = effects.nativeOutputMode
        val resamplerQ = effects.nativeResamplerQuality.ordinal
        val wantsUsb = effects.usbExclusiveEnabled && usbAudioDevice.findUsbAudioDevice(effects.usbPreferredDeviceKey)?.let { usbAudioDevice.hasPermission(it) } == true
        val usbSig = currentUsbConfigSignature()

        val nativeMode = when {
            wantsUsb -> NativeAudioEngine.MODE_EXTERNAL_SINK
            outputModeEnum == NativeOutputMode.AUDIOTRACK_COMPAT -> NativeAudioEngine.MODE_EXTERNAL_SINK
            outputModeEnum == NativeOutputMode.AAUDIO_LOW_LATENCY -> NativeAudioEngine.MODE_AAUDIO_LOW_LATENCY
            else -> NativeAudioEngine.MODE_AAUDIO_HIFI_MUSIC
        }

        if (safeRate == configuredSourceRate &&
            safeCh == configuredChannels &&
            nativeMode == configuredOutputMode &&
            resamplerQ == configuredResamplerQuality &&
            usbSig == configuredUsbSig &&
            (targetRate == 0 || targetRate == configuredOutputRate)
        ) {
            return true
        }

        releaseExternalLocked()
        useExternalSink = false

        val ok = native.configure(
            sourceSampleRate = safeRate,
            channels = safeCh,
            targetSampleRate = targetRate,
            outputMode = nativeMode,
            resamplerQuality = resamplerQ,
            audioSessionId = audioSessionId,
        )

        if (!ok && nativeMode != NativeAudioEngine.MODE_EXTERNAL_SINK) {
            Log.w(TAG, "AAudio configure failed; falling back to AudioTrackFloat")
            native.configure(
                sourceSampleRate = safeRate,
                channels = safeCh,
                targetSampleRate = targetRate,
                outputMode = NativeAudioEngine.MODE_EXTERNAL_SINK,
                resamplerQuality = resamplerQ,
                audioSessionId = audioSessionId,
            )
            useExternalSink = true
        } else if (nativeMode == NativeAudioEngine.MODE_EXTERNAL_SINK) {
            useExternalSink = true
        }

        val desiredOutRate = if (targetRate > 0) targetRate else safeRate
        if (useExternalSink) {
            if (wantsUsb && openUsbExclusiveLocked(safeRate, safeCh)) {
                externalBackendLabel = "USB Exclusive"
                configuredOutputRate = usbActiveSampleRate
                if (usbActiveSampleRate != desiredOutRate) {
                    native.configure(
                        sourceSampleRate = safeRate,
                        channels = safeCh,
                        targetSampleRate = usbActiveSampleRate,
                        outputMode = NativeAudioEngine.MODE_EXTERNAL_SINK,
                        resamplerQuality = resamplerQ,
                        audioSessionId = audioSessionId,
                    )
                }
            } else {
                openAudioTrackLocked(desiredOutRate, safeCh)
                externalBackendLabel = "AudioTrack"
                configuredOutputRate = audioTrack?.sampleRate ?: desiredOutRate
            }
        } else {
            val raw = native.readTelemetry()
            configuredOutputRate = raw.outputSampleRate.takeIf { it > 0 } ?: desiredOutRate
            externalBackendLabel = "AAudio"
        }

        configuredSourceRate = safeRate
        configuredChannels = safeCh
        configuredOutputMode = nativeMode
        configuredResamplerQuality = resamplerQ
        configuredUsbSig = usbSig
        externalFramesWritten = 0L

        syncDspAndEnhancementsLocked(force = true)
        native.setPlaybackParams(speed, pitch)
        native.setVolume(volume)
        if (isPlaying) {
            startOutputLocked()
        }
        publishTelemetryLocked(force = true)
        true
    }

    fun start() = synchronized(lock) {
        if (isPlaying && configuredSourceRate > 0) return
        isPlaying = true
        if (configuredSourceRate > 0) {
            startOutputLocked()
        }
        publishTelemetryLocked(force = true)
    }

    private fun startOutputLocked() {
        if (!useExternalSink) {
            native.start()
        } else {
            usbThread?.resumeStreaming()
            runCatching { audioTrack?.play() }
        }
    }

    fun pause() = synchronized(lock) {
        isPlaying = false
        if (!useExternalSink) {
            native.pause()
        } else {
            usbThread?.pauseStreaming()
            runCatching { audioTrack?.pause() }
        }
        publishTelemetryLocked(force = true)
    }

    fun flush() {
        synchronized(lock) {
            if (configuredSourceRate <= 0) return
            native.flush()
            usbThread?.flush()
            usbStream?.flush()
            audioTrack?.let {
                runCatching { it.pause() }
                runCatching { it.flush() }
                if (isPlaying) runCatching { it.play() }
            }
            if (isPlaying && !useExternalSink) {
                native.start()
            }
            externalFramesWritten = 0L
            usbStartFrame = usbStream?.framesWritten ?: 0L
            silenceSkip.reset()
        }
    }

    fun skippedSilenceMs(): Long = synchronized(lock) { silenceSkip.skippedMs(configuredSourceRate) }

    fun setVolume(v: Float) = synchronized(lock) {
        volume = v.coerceIn(0f, 1f)
        native.setVolume(volume)
        runCatching { audioTrack?.setVolume(volume) }
    }

    fun setPlaybackParams(newSpeed: Float, newPitch: Float) = synchronized(lock) {
        speed = newSpeed.coerceIn(0.25f, 4.0f)
        pitch = newPitch.coerceIn(0.5f, 2.0f)
        native.setPlaybackParams(speed, pitch)
    }

    fun setReplayGain(gainLinear: Float, gainDb: Float) = synchronized(lock) {
        replayGainLinear = gainLinear.coerceIn(0.125f, 4.0f)
        replayGainDb = gainDb
        syncEnhancementsLocked()
    }

    fun onSettingsChanged() = synchronized(lock) {
        syncDspAndEnhancementsLocked(force = true)
        if (configuredSourceRate > 0 && configuredChannels > 0) {
            val targetRate = effects.nativeTargetSampleRate
            val resamplerQ = effects.nativeResamplerQuality.ordinal
            val usbSig = currentUsbConfigSignature()
            val wantsUsb = effects.usbExclusiveEnabled && usbAudioDevice.findUsbAudioDevice(effects.usbPreferredDeviceKey)?.let { usbAudioDevice.hasPermission(it) } == true
            val desiredNativeMode = when {
                wantsUsb -> NativeAudioEngine.MODE_EXTERNAL_SINK
                effects.nativeOutputMode == NativeOutputMode.AUDIOTRACK_COMPAT -> NativeAudioEngine.MODE_EXTERNAL_SINK
                effects.nativeOutputMode == NativeOutputMode.AAUDIO_LOW_LATENCY -> NativeAudioEngine.MODE_AAUDIO_LOW_LATENCY
                else -> NativeAudioEngine.MODE_AAUDIO_HIFI_MUSIC
            }
            if (desiredNativeMode != configuredOutputMode ||
                resamplerQ != configuredResamplerQuality ||
                usbSig != configuredUsbSig ||
                (targetRate > 0 && targetRate != configuredOutputRate) ||
                (targetRate == 0 && configuredOutputRate != configuredSourceRate && configuredOutputMode != NativeAudioEngine.MODE_EXTERNAL_SINK)
            ) {
                val sr = configuredSourceRate
                val ch = configuredChannels
                configuredOutputMode = -1 // force reopen
                configure(sr, ch)
            }
        }
        publishTelemetryLocked(force = true)
    }

    fun onUsbVolumeChanged(v: Float) {
        synchronized(lock) {
            val stream = usbStream ?: return
            val info = usbAudioDevice.currentDeviceInfo() ?: return
            applyUsbVolumeLocked(info, stream, v)
        }
    }

    fun onUsbDetached(device: UsbDevice?) = synchronized(lock) {
        val invalidated = usbAudioDevice.invalidateIfDetached(device)
        if (invalidated || usbAudioDevice.findUsbAudioDevice(effects.usbPreferredDeviceKey) == null) {
            releaseUsbLocked()
            if (effects.usbExclusiveEnabled) {
                effects.updateUsbStatus(UsbExclusiveStatus.NoDevice)
            } else {
                effects.updateUsbStatus(UsbExclusiveStatus.Disabled)
            }
            if (configuredSourceRate > 0 && configuredChannels > 0 && externalBackendLabel == "USB Exclusive") {
                configuredOutputMode = -1
                configure(configuredSourceRate, configuredChannels)
            }
        }
    }

    fun onUsbAttached() = synchronized(lock) {
        effects.refreshUsbStatus()
        if (effects.usbExclusiveEnabled && configuredSourceRate > 0 && configuredChannels > 0) {
            configuredOutputMode = -1
            configure(configuredSourceRate, configuredChannels)
        }
    }

    /**
     * Writes a PCM chunk through the C++ DSP/resampler/WSOLA pipeline.
     * Returns true if consumed, false if output queue is full (caller should sleep briefly and retry).
     */
    fun writeChunk(
        buffer: ByteBuffer,
        encoding: Int,
        channels: Int,
        sampleRate: Int,
        allowSilenceSkip: Boolean = true,
    ): Boolean = synchronized(lock) {
        if (!native.isReady) return true
        val bypassForBitPerfect = isUsbExclusiveActive() && effects.usbBitPerfectEnabled
        if (!bypassForBitPerfect && allowSilenceSkip && effects.skipSilenceEnabled && silenceSkip.shouldDrop(buffer, encoding, channels, sampleRate)) {
            return true
        }
        syncDspAndEnhancementsLocked(force = false)

        val wf = effects.outputWaveform
        val waveWanted = wf.enabled || wf.spectrumEnabled || wf.levelEnabled
        native.setWaveformEnabled(waveWanted)

        // Feed SmartTuning analyzer lightly when active
        val smartStyle = effects.activeSmartStyle
        if (smartStyle != null) {
            val gen = effects.trackGeneration
            if (smartAnalyzer == null || gen != lastTrackGen) {
                lastTrackGen = gen
                smartAnalyzer = SmartTuningAnalyzer(sampleRate.coerceIn(8000, 384000), channels.coerceIn(1, 2))
            }
            feedSmartAnalyzer(buffer, encoding, channels)
        }

        val direct = if (buffer.isDirect) buffer else {
            val copy = ByteBuffer.allocateDirect(buffer.remaining()).order(buffer.order())
            copy.put(buffer.duplicate())
            copy.flip()
            copy
        }

        val consumed = if (!useExternalSink) {
            val res = native.pushPcm(direct, direct.position(), direct.remaining(), encoding, channels, sampleRate)
            res >= 0
        } else {
            writeExternalSinkLocked(direct, encoding, channels, sampleRate)
        }

        val nowMs = SystemClock.elapsedRealtime()
        if (waveWanted && nowMs - lastWavePollMs >= 33L) {
            lastWavePollMs = nowMs
            val rms = native.pollWaveform(wavePeaks, waveSpectrum)
            wf.offerNativeSnapshot(wavePeaks, waveSpectrum, rms)
        }
        if (nowMs - lastTelemetryMs >= 500L) {
            publishTelemetryLocked(force = false)
        }
        consumed
    }

    private fun writeExternalSinkLocked(
        direct: ByteBuffer,
        encoding: Int,
        channels: Int,
        sampleRate: Int,
    ): Boolean {
        val thread = usbThread
        if (thread != null && usbStream?.isAlive == true) {
            if (thread.queueSize() >= thread.backpressureThreshold) return false
        }

        val frameBytes = NativeTrackDecoder.bytesPerSample(encoding) * channels.coerceAtLeast(1)
        val inFrames = direct.remaining() / frameBytes.coerceAtLeast(1)

        // True Bit-Perfect integer PCM pass-through (bypasses float DSP / resampler / dither)
        val canRawBitPerfect = thread != null &&
            usbStream?.isAlive == true &&
            effects.usbBitPerfectEnabled &&
            !effects.usbLockFixedFormatEnabled &&
            speed == 1f &&
            pitch == 1f &&
            sampleRate == usbActiveSampleRate &&
            (encoding == C.ENCODING_PCM_16BIT || encoding == C.ENCODING_PCM_24BIT || encoding == C.ENCODING_PCM_32BIT)

        if (canRawBitPerfect && thread != null) {
            val bitDepth = when (encoding) {
                C.ENCODING_PCM_16BIT -> 16
                C.ENCODING_PCM_24BIT -> 24
                else -> 32
            }
            val bps = bitDepth / 8
            val slice = direct.duplicate()
            val remaining = slice.remaining()
            if (remaining > 0) {
                val rawBytes = if (channels == 1 && usbActiveChannels == 2) {
                    val src = ByteArray(remaining)
                    slice.get(src)
                    val expanded = ByteArray(remaining * 2)
                    var srcPos = 0
                    var dstPos = 0
                    while (srcPos + bps <= src.size) {
                        System.arraycopy(src, srcPos, expanded, dstPos, bps)
                        System.arraycopy(src, srcPos, expanded, dstPos + bps, bps)
                        srcPos += bps
                        dstPos += bps * 2
                    }
                    expanded
                } else {
                    ByteArray(remaining).also { slice.get(it) }
                }
                thread.enqueueRaw(rawBytes, bitDepth)
                externalFramesWritten += inFrames
            }
            usbBitPerfectActive = true
            return true
        }
        if (thread != null && usbStream?.isAlive == true) {
            usbBitPerfectActive = false
        }

        val outSr = configuredOutputRate.coerceAtLeast(sampleRate)
        val estFloats = ((inFrames.toLong() * outSr) / sampleRate.coerceAtLeast(1)).toInt() * configuredChannels.coerceAtLeast(1) + 1024
        if (externalFloatBuf.capacity() < estFloats * 4) {
            externalFloatBuf = ByteBuffer.allocateDirect(estFloats * 4).order(ByteOrder.nativeOrder())
        }
        externalFloatBuf.clear()
        val floatsOut = native.processToFloat(
            direct,
            direct.position(),
            direct.remaining(),
            encoding,
            channels,
            sampleRate,
            externalFloatBuf,
            externalFloatBuf.capacity() / 4,
        )
        if (floatsOut <= 0) return true

        val engCh = configuredChannels.coerceAtLeast(1)
        externalFramesWritten += floatsOut / engCh

        if (thread != null && usbStream?.isAlive == true) {
            val arr = FloatArray(floatsOut)
            externalFloatBuf.position(0)
            externalFloatBuf.asFloatBuffer().get(arr, 0, floatsOut)
            thread.enqueueFloat(arr)
        } else {
            val track = audioTrack ?: return true
            if (externalFloatArray.size < floatsOut) {
                externalFloatArray = FloatArray(floatsOut)
            }
            externalFloatBuf.position(0)
            externalFloatBuf.asFloatBuffer().get(externalFloatArray, 0, floatsOut)
            track.write(externalFloatArray, 0, floatsOut, AudioTrack.WRITE_BLOCKING)
        }
        return true
    }

    fun framesPlayed(): Long = synchronized(lock) {
        if (!useExternalSink) {
            native.framesPlayed()
        } else if (usbStream?.isAlive == true) {
            (usbStream!!.framesWritten - usbStartFrame).coerceAtLeast(0L)
        } else {
            runCatching { audioTrack?.playbackHeadPosition?.toLong()?.and(0xFFFFFFFFL) ?: 0L }.getOrDefault(0L)
        }
    }

    fun outputSampleRate(): Int = configuredOutputRate.coerceAtLeast(48000)

    fun bufferedLatencyMs(): Long = synchronized(lock) {
        if (!native.isReady || configuredOutputRate <= 0) return 0L
        if (!useExternalSink) {
            val queuedMs = (native.queuedFrames().toLong() * 1000L) / configuredOutputRate.coerceAtLeast(1)
            val hwMs = native.readTelemetry().latencyMs.toLong().coerceIn(0L, 400L)
            (queuedMs + hwMs).coerceIn(0L, 1_200L)
        } else if (externalBackendLabel == "USB Exclusive") {
            usbBufferMs.toLong().coerceIn(40L, 400L)
        } else {
            120L
        }
    }

    fun isUsbExclusiveActive(): Boolean = synchronized(lock) {
        useExternalSink && externalBackendLabel == "USB Exclusive" && usbStream?.isAlive == true
    }

    fun updateSourceSampleRateSeamless(sourceSampleRate: Int) = synchronized(lock) {
        val safeRate = sourceSampleRate.coerceIn(8000, 384000)
        if (safeRate != configuredSourceRate) {
            configuredSourceRate = safeRate
            publishTelemetryLocked(force = true)
        }
    }

    private fun syncDspAndEnhancementsLocked(force: Boolean) {
        if (isUsbExclusiveActive() && effects.usbBitPerfectEnabled) {
            val neutral = DspConfig()
            if (force || neutral != lastAppliedDsp || lastAppliedAntiClip != false) {
                lastAppliedDsp = neutral
                lastAppliedAntiClip = false
                native.setDspConfig(neutral, false)
            }
            native.setEnhancements(
                balance = 0f,
                monoDownmix = false,
                ditherEnabled = false,
                replayGainLinear = 1f,
                outputGainDb = 0f,
            )
            return
        }
        val activeStyle = effects.activeSmartStyle
        val desired = if (activeStyle != null) {
            val base = smartAnalyzer?.currentConfig ?: SmartTuningAnalyzer.neutralConfig()
            BuiltInPresets.styled(base, activeStyle)
        } else {
            effects.realtimeConfig
        }
        val antiClip = effects.antiClippingEnabled
        if (force || desired != lastAppliedDsp || antiClip != lastAppliedAntiClip) {
            lastAppliedDsp = desired
            lastAppliedAntiClip = antiClip
            native.setDspConfig(desired, antiClip)
            if (activeStyle != null) {
                effects.liveSmartConfig = desired
            }
        }
        syncEnhancementsLocked()
    }

    private fun syncEnhancementsLocked() {
        if (isUsbExclusiveActive() && effects.usbBitPerfectEnabled) {
            native.setEnhancements(0f, false, false, 1f, 0f)
            return
        }
        native.setEnhancements(
            balance = effects.nativeStereoBalance,
            monoDownmix = effects.nativeMonoDownmix,
            ditherEnabled = effects.nativeDitherEnabled,
            replayGainLinear = replayGainLinear,
            outputGainDb = effects.nativeOutputGainDb,
        )
    }

    private fun feedSmartAnalyzer(buffer: ByteBuffer, encoding: Int, channels: Int) {
        val analyzer = smartAnalyzer ?: return
        val ch = channels.coerceIn(1, 2)
        val dup = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val frame = DoubleArray(ch)
        var step = 0
        // Sample every 16th frame to keep CPU negligible
        val bps = NativeTrackDecoder.bytesPerSample(encoding)
        val strideBytes = bps * ch * 16
        while (dup.remaining() >= bps * ch && step < 32) {
            for (c in 0 until ch) {
                frame[c] = when (encoding) {
                    C.ENCODING_PCM_16BIT -> dup.short.toDouble() / 32768.0
                    C.ENCODING_PCM_FLOAT -> dup.float.toDouble().let { if (it.isFinite()) it.coerceIn(-4.0, 4.0) else 0.0 }
                    else -> 0.0
                }
            }
            if (analyzer.offerFrame(frame)) {
                val style = effects.activeSmartStyle ?: break
                val updated = BuiltInPresets.styled(analyzer.currentConfig, style)
                if (updated != lastAppliedDsp) {
                    lastAppliedDsp = updated
                    native.setDspConfig(updated, effects.antiClippingEnabled)
                    effects.liveSmartConfig = updated
                }
            }
            val skip = strideBytes - bps * ch
            if (dup.remaining() >= skip) dup.position(dup.position() + skip) else break
            step++
        }
    }

    private fun openAudioTrackLocked(sampleRate: Int, channels: Int) {
        releaseAudioTrackLocked()
        val chMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_FLOAT)
            .coerceAtLeast(sampleRate * channels * 4 / 20)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AndroidAudioAttributes.Builder()
                    .setUsage(AndroidAudioAttributes.USAGE_MEDIA)
                    .setContentType(AndroidAudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(chMask)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuf * 2)
            .setSessionId(audioSessionId)
            .build()
        track.setVolume(volume)
        audioTrack = track
    }

    private fun openUsbExclusiveLocked(sourceSampleRate: Int, channels: Int): Boolean {
        if (!UsbAudioStream.nativeAvailable) return false
        val device = usbAudioDevice.findUsbAudioDevice(effects.usbPreferredDeviceKey) ?: return false
        if (!usbAudioDevice.hasPermission(device)) return false
        val info = usbAudioDevice.openDevice(device) ?: return false
        val lockFixed = effects.usbLockFixedFormatEnabled
        val bitPerfect = effects.usbBitPerfectEnabled && !lockFixed
        val depthMode = effects.usbBitDepthMode
        val rateMode = effects.usbSampleRateMode
        val preferredBits = when {
            lockFixed -> 16
            depthMode == UsbBitDepthMode.BIT_16 -> 16
            depthMode == UsbBitDepthMode.BIT_24 -> 24
            depthMode == UsbBitDepthMode.BIT_32 -> 32
            else -> 32
        }
        val targetCh = if (lockFixed || (channels == 1 && info.altFormats.none { it.channels == 1 })) 2 else channels
        val chosenAlt = usbAudioDevice.selectAltForFormat(info, preferredBits, targetCh)
        val eps = usbAudioDevice.resolveEndpointsForAlt(chosenAlt.altSetting)
        val outEp = eps?.first ?: info.endpointOutAddress
        val fbEp = eps?.second ?: info.endpointFeedbackAddress
        val maxPkt = usbAudioDevice.resolveMaxPacketForAlt(chosenAlt.altSetting) ?: info.maxPacketSize
        val bytesPerFrame = (chosenAlt.wireBitDepth / 8) * chosenAlt.channels
        val maxRateHs = if (maxPkt > 0) ((maxPkt * 8000L) / bytesPerFrame).toInt() else 384000
        val maxRateFs = if (maxPkt > 0) ((maxPkt * 1000L) / bytesPerFrame).toInt() else 48000
        val maxRateByBw = if (info.isUac1 && maxRateFs >= 44100 && info.supportedSampleRates.all { it <= maxRateFs }) {
            maxRateFs
        } else maxRateHs

        val desiredRate = when {
            lockFixed -> 48000
            bitPerfect -> sourceSampleRate
            rateMode == UsbSampleRateMode.FIXED_48K -> 48000
            rateMode == UsbSampleRateMode.FIXED_96K -> 96000
            rateMode == UsbSampleRateMode.FIXED_192K -> 192000
            rateMode == UsbSampleRateMode.MAX_DAC_RATE -> info.supportedSampleRates.filter { it <= maxRateByBw }.maxOrNull() ?: maxRateByBw.coerceAtMost(192000)
            else -> if (effects.nativeTargetSampleRate > 0) effects.nativeTargetSampleRate else sourceSampleRate
        }
        val negotiatedRate = UsbDescriptorParser.selectBestSampleRate(
            desiredRate = desiredRate,
            supportedRates = info.supportedSampleRates,
            maxRateByBandwidth = maxRateByBw,
        )
        val bytesPerSec = negotiatedRate.toLong() * bytesPerFrame
        val pps = if (info.isUac1 && maxPkt > 0 && bytesPerSec / 1000.0 <= maxPkt * 1.05) 1000 else 8000
        if (maxPkt > 0 && bytesPerSec.toDouble() / pps > maxPkt) {
            usbAudioDevice.closeDevice()
            return false
        }
        usbAudioDevice.setAltSetting(info.interfaceId, 0)
        usbAudioDevice.setSampleRate(info, negotiatedRate)
        usbAudioDevice.readClockValid(info)
        usbAudioDevice.setAltSetting(info.interfaceId, 0)
        if (!usbAudioDevice.setAltSetting(info.interfaceId, chosenAlt.altSetting)) {
            usbAudioDevice.closeDevice()
            return false
        }
        usbBufferMs = effects.usbBufferDurationMs
        val stream = UsbAudioStream(
            fd = info.fd,
            interfaceId = info.interfaceId,
            endpointOut = outEp,
            endpointFeedback = fbEp,
            sampleRate = negotiatedRate,
            channelCount = chosenAlt.channels,
            bitDepth = chosenAlt.wireBitDepth,
            maxPacketSize = maxPkt,
            packetsPerSecond = pps,
            bufferMs = usbBufferMs,
            useAsyncFeedback = effects.usbAsyncFeedbackEnabled,
            antiPop = effects.usbAntiPopEnabled,
        )
        if (!stream.isReady) {
            stream.release()
            usbAudioDevice.closeDevice()
            return false
        }
        val initialVol = effects.onUsbDeviceOpened(info.deviceKey)
        applyUsbVolumeLocked(info, stream, initialVol)
        if (!stream.start()) {
            stream.release()
            usbAudioDevice.closeDevice()
            return false
        }
        val backpressure = when (usbBufferMs) {
            20 -> 4
            40 -> 6
            200 -> 20
            else -> 12
        }
        val thread = UsbStreamingThread(stream, backpressure).apply { start() }
        usbStream = stream
        usbThread = thread
        usbStartFrame = stream.framesWritten
        usbActiveSampleRate = negotiatedRate
        usbActiveBits = chosenAlt.wireBitDepth
        usbActiveChannels = chosenAlt.channels
        usbActivePacketsPerSec = pps
        usbBitPerfectActive = bitPerfect && negotiatedRate == sourceSampleRate && speed == 1f && pitch == 1f
        effects.updateUsbStatus(
            UsbExclusiveStatus.Active(
                deviceName = info.deviceName,
                sampleRate = negotiatedRate,
                bitDepth = chosenAlt.wireBitDepth,
                hardwareVolume = usbHardwareVolumeActive,
                bitPerfect = usbBitPerfectActive,
                volumeMode = effects.usbVolumeMode,
                deviceKey = info.deviceKey,
            ),
        )
        effects.updateUsbTelemetry(
            usbAudioDevice.buildCapabilitiesTelemetry(
                info = info,
                active = true,
                bitPerfect = usbBitPerfectActive,
                sampleRate = negotiatedRate,
                sourceSampleRate = sourceSampleRate,
                bitDepth = chosenAlt.wireBitDepth,
                channels = chosenAlt.channels,
                bufferMs = usbBufferMs,
                volumeMode = effects.usbVolumeMode,
                hardwareVolumeActive = usbHardwareVolumeActive,
                stats = stream.getStats(),
                droppedBuffers = thread.droppedBuffers,
                packetsPerSecond = pps,
            ),
        )
        return true
    }

    private fun applyUsbVolumeLocked(info: btm.m.auraplayer.audio.usb.UsbAudioDeviceInfo, stream: UsbAudioStream, vol: Float) {
        val clamped = vol.coerceIn(0f, 1f)
        when (effects.usbVolumeMode) {
            UsbVolumeMode.FIXED_MAX -> {
                usbAudioDevice.setHardwareVolume(info, 1f, forceMax = true)
                usbHardwareVolumeActive = false
                stream.setSoftwareGain(1.0f)
            }
            UsbVolumeMode.SOFTWARE -> {
                usbAudioDevice.setHardwareVolume(info, 1f, forceMax = true)
                usbHardwareVolumeActive = false
                stream.setSoftwareGain(clamped.pow(2.5f))
            }
            UsbVolumeMode.AUTO -> {
                if (info.featureUnit?.supportsAnyVolume == true && info.volumeRange != null) {
                    val ok = usbAudioDevice.setHardwareVolume(info, clamped)
                    if (ok) {
                        usbHardwareVolumeActive = true
                        stream.setSoftwareGain(1.0f)
                        return
                    }
                }
                usbHardwareVolumeActive = false
                stream.setSoftwareGain(clamped.pow(2.5f))
            }
        }
    }

    private fun releaseExternalLocked() {
        releaseUsbLocked()
        releaseAudioTrackLocked()
    }

    private fun releaseUsbLocked() {
        usbThread?.stop()
        usbThread = null
        usbStream?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        usbStream = null
        usbAudioDevice.closeDevice()
        usbActiveSampleRate = 0
        usbActiveBits = 0
        usbActiveChannels = 0
        usbBitPerfectActive = false
        usbHardwareVolumeActive = false
        effects.updateUsbTelemetry(UsbExclusiveTelemetry())
    }

    private fun releaseAudioTrackLocked() {
        audioTrack?.let {
            runCatching { it.pause() }
            runCatching { it.flush() }
            runCatching { it.release() }
        }
        audioTrack = null
    }

    private fun publishTelemetryLocked(force: Boolean) {
        val nowMs = SystemClock.elapsedRealtime()
        if (!force && nowMs - lastTelemetryMs < 450L) return
        lastTelemetryMs = nowMs
        if (!useExternalSink) {
            val raw = native.readTelemetry()
            val sharing = when (raw.sharingMode) {
                NativeAudioEngine.AAUDIO_SHARING_MODE_EXCLUSIVE -> "EXCLUSIVE"
                NativeAudioEngine.AAUDIO_SHARING_MODE_SHARED -> "SHARED"
                else -> ""
            }
            val perf = when (raw.perfMode) {
                NativeAudioEngine.AAUDIO_PERF_LOW_LATENCY -> "LOW_LATENCY"
                NativeAudioEngine.AAUDIO_PERF_POWER_SAVING -> "POWER_SAVING"
                else -> "NONE"
            }
            effects.updateNativeTelemetry(
                NativeEngineTelemetry(
                    active = isPlaying && configuredSourceRate > 0,
                    outputBackend = "AAudio",
                    sharingMode = sharing,
                    performanceMode = perf,
                    isMMap = raw.isMMap,
                    sourceSampleRate = configuredSourceRate,
                    outputSampleRate = raw.outputSampleRate,
                    channels = raw.channels,
                    bitsPerSample = 32,
                    framesPerBurst = raw.framesPerBurst,
                    bufferCapacityFrames = raw.bufferCapacityFrames,
                    latencyMs = raw.latencyMs,
                    xrunCount = raw.xrunCount,
                    replayGainDb = replayGainDb,
                ),
            )
        } else {
            val outRate = configuredOutputRate.coerceAtLeast(configuredSourceRate)
            val isUsb = externalBackendLabel == "USB Exclusive" && usbStream?.isAlive == true
            val latencyMs = if (isUsb) usbBufferMs.toFloat() else 80f
            var usbXruns = 0
            if (isUsb) {
                val stats = usbStream?.getStats()
                val dropped = usbThread?.droppedBuffers ?: 0L
                usbXruns = ((stats?.reapTimeouts ?: 0L) + dropped).toInt()
                usbAudioDevice.currentDeviceInfo()?.let { info ->
                    effects.updateUsbTelemetry(
                        usbAudioDevice.buildCapabilitiesTelemetry(
                            info = info,
                            active = isPlaying,
                            bitPerfect = usbBitPerfectActive,
                            sampleRate = usbActiveSampleRate,
                            sourceSampleRate = configuredSourceRate,
                            bitDepth = usbActiveBits,
                            channels = usbActiveChannels,
                            bufferMs = usbBufferMs,
                            volumeMode = effects.usbVolumeMode,
                            hardwareVolumeActive = usbHardwareVolumeActive,
                            stats = stats,
                            droppedBuffers = dropped,
                            packetsPerSecond = usbActivePacketsPerSec,
                        ),
                    )
                    effects.updateUsbStatus(
                        UsbExclusiveStatus.Active(
                            deviceName = info.deviceName,
                            sampleRate = usbActiveSampleRate,
                            bitDepth = usbActiveBits,
                            hardwareVolume = usbHardwareVolumeActive,
                            bitPerfect = usbBitPerfectActive,
                            volumeMode = effects.usbVolumeMode,
                            deviceKey = info.deviceKey,
                        ),
                    )
                }
            }
            effects.updateNativeTelemetry(
                NativeEngineTelemetry(
                    active = isPlaying && configuredSourceRate > 0,
                    outputBackend = externalBackendLabel,
                    sharingMode = if (isUsb) "EXCLUSIVE" else "SHARED",
                    performanceMode = if (isUsb) {
                        if (usbBitPerfectActive) "BIT_PERFECT" else "DIRECT_USB"
                    } else "COMPAT",
                    isMMap = false,
                    sourceSampleRate = configuredSourceRate,
                    outputSampleRate = outRate,
                    channels = configuredChannels,
                    bitsPerSample = if (isUsb) usbActiveBits else 32,
                    framesPerBurst = 0,
                    bufferCapacityFrames = 0,
                    latencyMs = latencyMs,
                    xrunCount = usbXruns,
                    replayGainDb = replayGainDb,
                ),
            )
        }
    }

    override fun close() = synchronized(lock) {
        isPlaying = false
        releaseExternalLocked()
        native.closeOutput()
        native.close()
        effects.updateNativeTelemetry(NativeEngineTelemetry())
    }

    companion object {
        private const val TAG = "NativeAudioOutput"
    }
}
