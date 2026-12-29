/*
 * Adapted from decent-player (https://github.com/Ma145/decent-player)
 * Copyright (c) 2026 Marcelo Silva — MIT License
 * Modified for Aura Player (btm.m.auraplayer).
 */

package btm.m.auraplayer.audio.usb

import android.util.Log

data class UsbStreamStats(
    val urbsSubmitted: Long,
    val reapTimeouts: Long,
    val feedbackPackets: Long,
    val urbsInFlight: Int,
    val calibratedFpmf: Double,
    val nominalFpmf: Double,
    val feedbackActive: Boolean,
)

/**
 * JNI handle for direct USB audio isochronous output via Linux usbdevfs.
 */
class UsbAudioStream(
    fd: Int,
    interfaceId: Int,
    endpointOut: Int,
    endpointFeedback: Int,
    sampleRate: Int,
    channelCount: Int,
    bitDepth: Int,
    maxPacketSize: Int,
    packetsPerSecond: Int,
    bufferMs: Int = 100,
    useAsyncFeedback: Boolean = true,
    antiPop: Boolean = true,
) {
    private var nativeHandle: Long = 0L

    init {
        if (nativeAvailable) {
            nativeHandle = nativeUsbAudioCreate(
                fd,
                interfaceId,
                endpointOut,
                endpointFeedback,
                sampleRate,
                channelCount,
                bitDepth,
                maxPacketSize,
                packetsPerSecond,
                bufferMs,
                useAsyncFeedback,
                antiPop,
            )
            if (nativeHandle == 0L) {
                Log.e(TAG, "nativeUsbAudioCreate returned 0")
            }
        }
    }

    val isReady: Boolean
        get() = nativeHandle != 0L

    val isAlive: Boolean
        get() = nativeHandle != 0L && nativeIsRunning(nativeHandle)

    val framesWritten: Long
        get() = if (nativeHandle != 0L) nativeGetFramesWritten(nativeHandle) else 0L

    fun setSoftwareGain(gain: Float) {
        if (nativeHandle != 0L) nativeSetSoftwareGain(nativeHandle, gain.coerceIn(0f, 1f))
    }

    fun setSoftwareBalance(balance: Float) {
        if (nativeHandle != 0L) nativeSetSoftwareBalance(nativeHandle, balance.coerceIn(-1f, 1f))
    }

    fun start(): Boolean = nativeHandle != 0L && nativeUsbAudioStart(nativeHandle)

    fun write(pcmBuffer: FloatArray) {
        if (nativeHandle != 0L) nativeUsbAudioWrite(nativeHandle, pcmBuffer)
    }

    fun writeRaw(pcmBytes: ByteArray, inputBitDepth: Int) {
        if (nativeHandle != 0L) nativeUsbAudioWriteRaw(nativeHandle, pcmBytes, inputBitDepth)
    }

    fun stop() {
        if (nativeHandle != 0L) nativeUsbAudioStop(nativeHandle)
    }

    fun flush() {
        if (nativeHandle != 0L) nativeFlush(nativeHandle)
    }

    fun drainUrbs(): Int = if (nativeHandle != 0L) nativeDrainUrbs(nativeHandle) else 0

    fun getStats(): UsbStreamStats? {
        val h = nativeHandle
        if (h == 0L) return null
        val arr = nativeGetStats(h) ?: return null
        if (arr.size < 7) return null
        return UsbStreamStats(
            urbsSubmitted = arr[0].toLong(),
            reapTimeouts = arr[1].toLong(),
            feedbackPackets = arr[2].toLong(),
            urbsInFlight = arr[3].toInt(),
            calibratedFpmf = arr[4],
            nominalFpmf = arr[5],
            feedbackActive = arr[6] > 0.5,
        )
    }

    fun release() {
        if (nativeHandle != 0L) {
            nativeUsbAudioDestroy(nativeHandle)
            nativeHandle = 0L
        }
    }

    private external fun nativeUsbAudioCreate(
        fd: Int,
        interfaceId: Int,
        endpointOut: Int,
        endpointFeedback: Int,
        sampleRate: Int,
        channelCount: Int,
        bitDepth: Int,
        maxPacketSize: Int,
        packetsPerSec: Int,
        bufferMs: Int,
        useAsyncFeedback: Boolean,
        antiPop: Boolean,
    ): Long

    private external fun nativeSetSoftwareGain(handle: Long, gain: Float)
    private external fun nativeSetSoftwareBalance(handle: Long, balance: Float)
    private external fun nativeUsbAudioStart(handle: Long): Boolean
    private external fun nativeUsbAudioWrite(handle: Long, pcmBuffer: FloatArray)
    private external fun nativeUsbAudioWriteRaw(handle: Long, pcmBytes: ByteArray, inputBitDepth: Int)
    private external fun nativeUsbAudioStop(handle: Long)
    private external fun nativeFlush(handle: Long)
    private external fun nativeDrainUrbs(handle: Long): Int
    private external fun nativeUsbAudioDestroy(handle: Long)
    private external fun nativeIsRunning(handle: Long): Boolean
    private external fun nativeGetFramesWritten(handle: Long): Long
    private external fun nativeGetStats(handle: Long): DoubleArray?

    companion object {
        private const val TAG = "UsbAudioStream"

        val nativeAvailable: Boolean by lazy {
            runCatching {
                System.loadLibrary("aura_usb_audio")
                true
            }.onFailure {
                Log.e(TAG, "Failed to load libaura_usb_audio.so: ${it.message}")
            }.getOrDefault(false)
        }
    }
}
