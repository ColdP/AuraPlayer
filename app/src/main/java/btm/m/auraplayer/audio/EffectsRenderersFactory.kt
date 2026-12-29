package btm.m.auraplayer.audio

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.*
import btm.m.auraplayer.audio.usb.UsbExclusiveAudioSink
import btm.m.auraplayer.auramix.AuraMixAudioEngine
import btm.m.auraplayer.sing.AuraSingEngine

/** Force decoding through the PCM path even on HDMI/Bluetooth offload capable routes. */
@UnstableApi
class EffectsRenderersFactory(
    context: Context,
    private val store: EffectsStore,
    private val auraSing: AuraSingEngine? = null,
    private val auraMix: AuraMixAudioEngine? = null,
    private val onUsbSinkCreated: (UsbExclusiveAudioSink) -> Unit = {},
) : DefaultRenderersFactory(context) {
    init {
        setExtensionRendererMode(
            when (store.state.value.decoderMode) {
                AudioDecoderMode.FFMPEG_FIRST -> EXTENSION_RENDERER_MODE_PREFER
                AudioDecoderMode.SYSTEM_FIRST -> EXTENSION_RENDERER_MODE_ON
                AudioDecoderMode.SYSTEM_ONLY -> EXTENSION_RENDERER_MODE_OFF
            },
        )
    }

    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink {
        val usbSink = UsbExclusiveAudioSink(
            delegate = PlaybackSpeedAudioSink(context),
            context = context,
            isExclusiveEnabled = { store.usbExclusiveEnabled },
            bufferMsProvider = { store.usbBufferDurationMs },
            lockFixedFormatProvider = { store.usbLockFixedFormatEnabled },
            bitPerfectProvider = { store.usbBitPerfectEnabled },
            sampleRateModeProvider = { store.usbSampleRateMode },
            bitDepthModeProvider = { store.usbBitDepthMode },
            volumeModeProvider = { store.usbVolumeMode },
            asyncFeedbackProvider = { store.usbAsyncFeedbackEnabled },
            antiPopProvider = { store.usbAntiPopEnabled },
            preferredDeviceKeyProvider = { store.usbPreferredDeviceKey },
            usbVolumeProvider = { store.usbVolumeLevel },
            onDeviceOpenedVolume = { key -> store.onUsbDeviceOpened(key) },
            onTelemetryChanged = { store.updateUsbTelemetry(it) },
            onStatusChanged = { store.updateUsbStatus(it) },
        )
        onUsbSinkCreated(usbSink)
        return ProcessingAudioSink(
            sink = usbSink,
            waveform = store.outputWaveform,
            auraSing = auraSing,
            auraMix = auraMix,
            smartStyle = { store.activeSmartStyle },
            trackGeneration = { store.trackGeneration },
            onSmartConfig = { store.liveSmartConfig = it },
            antiClipping = { store.antiClippingEnabled },
            skipSilence = { store.skipSilenceEnabled },
            monoDownmix = { store.nativeMonoDownmix },
            bypassProcessing = { store.isUsbBitPerfectBypassActive },
        ) { store.realtimeConfig }
    }
}
