package btm.m.auraplayer.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import btm.m.auraplayer.audio.usb.UsbAudioDevice
import btm.m.auraplayer.audio.usb.UsbBitDepthMode
import btm.m.auraplayer.audio.usb.UsbExclusiveStatus
import btm.m.auraplayer.audio.usb.UsbExclusiveTelemetry
import btm.m.auraplayer.audio.usb.UsbSampleRateMode
import btm.m.auraplayer.audio.usb.UsbVolumeMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

enum class AudioDecoderMode {
    FFMPEG_FIRST,
    SYSTEM_FIRST,
    SYSTEM_ONLY,
}

enum class AudioEngineMode {
    MEDIA3,
    AURA_NATIVE,
}

enum class NativeOutputMode {
    AAUDIO_HIFI_MUSIC,
    AAUDIO_LOW_LATENCY,
    AAUDIO_POWER_SAVING,
    AUDIOTRACK_COMPAT,
}

enum class NativeResamplerQuality {
    FAST_LINEAR,
    SINC_BALANCED,
    SINC_HIGH,
}

enum class NativeReplayGainMode {
    OFF,
    TRACK,
    ALBUM,
}

data class NativeEngineTelemetry(
    val active: Boolean = false,
    val outputBackend: String = "",
    val sharingMode: String = "",
    val performanceMode: String = "",
    val isMMap: Boolean = false,
    val sourceSampleRate: Int = 0,
    val outputSampleRate: Int = 0,
    val channels: Int = 0,
    val bitsPerSample: Int = 0,
    val framesPerBurst: Int = 0,
    val bufferCapacityFrames: Int = 0,
    val latencyMs: Float = 0f,
    val xrunCount: Int = 0,
    val replayGainDb: Float = 0f,
)

data class EffectsState(
    val selected: String = "reference",
    val style: SoundStyle = SoundStyle.ORIGINAL,
    val custom: DspConfig = DspConfig(bands = listOf(60.0, 250.0, 1000.0, 4000.0, 12000.0).map { EqBand(it, 0.0) }),
    val imported: List<DspPreset> = emptyList(),
    val counts: Map<String, Int> = emptyMap(),
    val recent: Map<String, Long> = emptyMap(),
    val fade: Boolean = false,
    val fadeMs: Int = 600,
    val alwaysPlay: Boolean = false,
    val antiClipping: Boolean = true,
    val decoderMode: AudioDecoderMode = AudioDecoderMode.FFMPEG_FIRST,
    val audioEngineMode: AudioEngineMode = AudioEngineMode.AURA_NATIVE,
    val nativeOutputMode: NativeOutputMode = NativeOutputMode.AAUDIO_HIFI_MUSIC,
    val nativeResamplerQuality: NativeResamplerQuality = NativeResamplerQuality.SINC_HIGH,
    val nativeTargetSampleRate: Int = 0,
    val nativeReplayGainMode: NativeReplayGainMode = NativeReplayGainMode.OFF,
    val nativeStereoBalance: Float = 0f,
    val nativeMonoDownmix: Boolean = false,
    val nativeDitherEnabled: Boolean = true,
    val nativeOutputGainDb: Float = 0f,
    val nativePreviousBehavior: Boolean = true,
    val skipSilence: Boolean = false,
    val usbExclusive: Boolean = false,
    val usbBufferMs: Int = 100,
    val usbLockFixedFormat: Boolean = false,
    val usbBitPerfect: Boolean = false,
    val usbSampleRateMode: UsbSampleRateMode = UsbSampleRateMode.AUTO_SOURCE,
    val usbBitDepthMode: UsbBitDepthMode = UsbBitDepthMode.AUTO,
    val usbVolumeMode: UsbVolumeMode = UsbVolumeMode.AUTO,
    val usbVolumeSteps: Int = 25,
    val usbSafeVolumeCap: Float = 0.40f,
    val usbRememberDeviceVolume: Boolean = true,
    val usbDeviceVolumes: Map<String, Float> = emptyMap(),
    val usbPauseOnDetach: Boolean = true,
    val usbAsyncFeedback: Boolean = true,
    val usbAntiPop: Boolean = true,
    val usbPreferredDeviceKey: String = "",
    val usbVolumeShowPercent: Boolean = true,
    val usbVolume: Float = 0.30f,
    val usbVolumeCollapseOnRepeat: Boolean = true,
    val usbVolumePosition: String = "right",
    val usbVolumeOffsetY: Int = 0,
    val usbVolumeOffsetX: Int = 0,
    val usbVolumeHeightScale: Int = 0,
    val usbVolumeWidthScale: Int = 0,
    val draftDirty: Boolean = false,
    val draftBase: String = "reference",
    val draftOriginal: DspConfig? = null,
    val pendingSelection: String? = null,
) {
    val presets get() = BuiltInPresets.all + BuiltInPresets.smart + DspPreset("custom", "Custom", "", custom) + imported
    val current get() = presets.firstOrNull { it.id == selected } ?: BuiltInPresets.all.first()
    val config get() = BuiltInPresets.styled(current.config, style)
    val featured get() = featuredPresets(presets, selected, counts, recent)
    val editableConfig get() = (if (selected == "custom") custom else current.config).let {
        if (it.bands.isEmpty()) it.copy(bands = listOf(60.0, 250.0, 1000.0, 4000.0, 12000.0).map { hz -> EqBand(hz, 0.0) }) else it
    }
    fun edited(c: DspConfig): EffectsState {
        val original = if (selected == "custom") draftOriginal ?: custom else current.config
        return copy(custom = c.validate(), selected = "custom", draftOriginal = original,
            draftBase = if (selected == "custom") draftBase else selected, draftDirty = c != original)
    }
    fun requestPreset(id: String, now: Long): EffectsState {
        require(id == "__defaults__" || presets.any { it.id == id })
        if (id == "custom") return copy(selected = "custom")
        return if (draftDirty && id != "custom") copy(pendingSelection = id) else applyPreset(id, now)
    }
    fun applyPreset(id: String, now: Long): EffectsState {
        if (id == "__defaults__") return copy(selected = "reference", style = SoundStyle.ORIGINAL, custom = EffectsState().custom,
            draftDirty = false, draftBase = "reference", draftOriginal = null, pendingSelection = null)
        return copy(selected = id, draftDirty = false, draftOriginal = null, pendingSelection = null,
            counts = counts + (id to ((counts[id] ?: 0) + 1).coerceAtMost(1000000)), recent = recent + (id to now))
    }
    fun savedDraft(name: String, now: Long): EffectsState {
        require(name.isNotBlank() && name.trim().length <= 80 && imported.size < 100)
        val p = DspPreset("imported-${java.util.UUID.randomUUID()}", name.trim(), "", custom.validate())
        return copy(imported = imported + p, selected = p.id, draftDirty = false, draftOriginal = null,
            counts = counts + (p.id to 1), recent = recent + (p.id to now))
    }
}

data class UsbVolumeHudEvent(
    val seq: Long = 0L,
    val isBoundary: Boolean = false,
    val isUpper: Boolean = true,
    val isPreview: Boolean = false,
    val isFixedMax: Boolean = false,
)

/** Application-owned immutable snapshots. No SharedPreferences access on ExoPlayer's audio thread. */
class EffectsStore(context: Context) {
    private val appContext = context.applicationContext
    val outputWaveform = OutputWaveform()
    @Volatile var audioSessionId: Int = 0
    private val prefs = context.getSharedPreferences("aura.audio.effects.v1", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(EffectsStateCodec.decode(prefs.getString("state", "{}")!!, prefs.getString("library", null)))
    val state = mutable.asStateFlow()
    private val usbStatusMutable = MutableStateFlow<UsbExclusiveStatus>(
        if (mutable.value.usbExclusive) UsbExclusiveStatus.NoDevice else UsbExclusiveStatus.Disabled,
    )
    val usbStatus = usbStatusMutable.asStateFlow()
    private val usbTelemetryMutable = MutableStateFlow(UsbExclusiveTelemetry())
    val usbTelemetry = usbTelemetryMutable.asStateFlow()
    private val usbVolumeHudEventMutable = MutableStateFlow(UsbVolumeHudEvent())
    val usbVolumeHudEvent = usbVolumeHudEventMutable.asStateFlow()
    private val nativeTelemetryMutable = MutableStateFlow(NativeEngineTelemetry())
    val nativeTelemetry = nativeTelemetryMutable.asStateFlow()
    private var hudEventSeq = 0L
    @Volatile private var lastNonZeroUsbVolume: Float = mutable.value.usbVolume.takeIf { it > 0.001f } ?: 0.30f
    @Volatile var realtimeConfig: DspConfig = mutable.value.config; private set
    @Volatile var antiClippingEnabled: Boolean = mutable.value.antiClipping; private set
    @Volatile var audioEngineMode: AudioEngineMode = mutable.value.audioEngineMode; private set
    @Volatile var nativeOutputMode: NativeOutputMode = mutable.value.nativeOutputMode; private set
    @Volatile var nativeResamplerQuality: NativeResamplerQuality = mutable.value.nativeResamplerQuality; private set
    @Volatile var nativeTargetSampleRate: Int = normalizeNativeTargetSampleRate(mutable.value.nativeTargetSampleRate); private set
    @Volatile var nativeReplayGainMode: NativeReplayGainMode = mutable.value.nativeReplayGainMode; private set
    @Volatile var nativeStereoBalance: Float = mutable.value.nativeStereoBalance.coerceIn(-1f, 1f); private set
    @Volatile var nativeMonoDownmix: Boolean = mutable.value.nativeMonoDownmix; private set
    @Volatile var skipSilenceEnabled: Boolean = mutable.value.skipSilence; private set
    @Volatile var nativeDitherEnabled: Boolean = mutable.value.nativeDitherEnabled; private set
    @Volatile var nativeOutputGainDb: Float = mutable.value.nativeOutputGainDb.coerceIn(0f, 12f); private set
    @Volatile var usbExclusiveEnabled: Boolean = mutable.value.usbExclusive; private set
    @Volatile var usbBufferDurationMs: Int = normalizeUsbBufferMs(mutable.value.usbBufferMs); private set
    @Volatile var usbLockFixedFormatEnabled: Boolean = mutable.value.usbLockFixedFormat; private set
    @Volatile var usbBitPerfectEnabled: Boolean = mutable.value.usbBitPerfect; private set
    @Volatile var usbSampleRateMode: UsbSampleRateMode = mutable.value.usbSampleRateMode; private set
    @Volatile var usbBitDepthMode: UsbBitDepthMode = mutable.value.usbBitDepthMode; private set
    @Volatile var usbVolumeMode: UsbVolumeMode = mutable.value.usbVolumeMode; private set
    @Volatile var usbVolumeSteps: Int = normalizeUsbVolumeSteps(mutable.value.usbVolumeSteps); private set
    @Volatile var usbSafeVolumeCap: Float = normalizeUsbSafeVolumeCap(mutable.value.usbSafeVolumeCap); private set
    @Volatile var usbRememberDeviceVolume: Boolean = mutable.value.usbRememberDeviceVolume; private set
    @Volatile var usbPauseOnDetachEnabled: Boolean = mutable.value.usbPauseOnDetach; private set
    @Volatile var usbAsyncFeedbackEnabled: Boolean = mutable.value.usbAsyncFeedback; private set
    @Volatile var usbAntiPopEnabled: Boolean = mutable.value.usbAntiPop; private set
    @Volatile var usbPreferredDeviceKey: String = mutable.value.usbPreferredDeviceKey; private set
    @Volatile var usbVolumeLevel: Float = mutable.value.usbVolume.coerceIn(0f, 1f); private set
    @Volatile var smartTuningEnabled: Boolean = mutable.value.selected == BuiltInPresets.SMART_ID; private set
    @Volatile private var usbMonitorRegistered = false
    @Volatile private var activeStyle: SoundStyle = mutable.value.style
    @Volatile var liveSmartConfig: DspConfig = BuiltInPresets.smart.config
    @Volatile var trackGeneration: Long = 0L; private set
    @Volatile private var currentTrackKey: String = ""

    val activeSmartStyle: SoundStyle? get() = if (smartTuningEnabled) activeStyle else null
    val activeCurrentConfig: DspConfig get() = if (state.value.selected == BuiltInPresets.SMART_ID) liveSmartConfig else state.value.current.config

    fun notifyTrackChanged(trackKey: String) {
        if (trackKey != currentTrackKey) {
            currentTrackKey = trackKey
            trackGeneration++
            liveSmartConfig = BuiltInPresets.styled(BuiltInPresets.smart.config, activeStyle)
        }
    }

    fun select(id: String) = update { it.requestPreset(id, System.currentTimeMillis()) }
    fun restoreDefaults() = select("__defaults__")
    fun cancelPending() = update { it.copy(pendingSelection = null) }
    fun finishPending() = update { s -> s.pendingSelection?.let { s.applyPreset(it, System.currentTimeMillis()) } ?: s }
    fun style(style: SoundStyle) = update { it.copy(style = style) }
    fun custom(c: DspConfig) = update { it.edited(c) }
    fun saveDraft(name: String) = update { it.savedDraft(name, System.currentTimeMillis()) }
    fun importPreset(p: DspPreset) = update {
        require(it.imported.size < 100) { "LIBRARY_FULL" }; p.config.validate()
        it.copy(imported = it.imported + p).requestPreset(p.id, System.currentTimeMillis())
    }
    fun delete(id: String) = update { it.copy(imported = it.imported.filterNot { p -> p.id == id }, selected = if (it.selected == id) "reference" else it.selected,
        pendingSelection = if (it.pendingSelection == id) null else it.pendingSelection, counts = it.counts - id, recent = it.recent - id) }
    val isUsbExclusiveActive: Boolean get() = usbStatus.value is UsbExclusiveStatus.Active
    val isUsbBitPerfectBypassActive: Boolean get() = isUsbExclusiveActive && usbBitPerfectEnabled

    fun audio(
        fade: Boolean = state.value.fade,
        ms: Int = state.value.fadeMs,
        always: Boolean = state.value.alwaysPlay,
        antiClipping: Boolean = state.value.antiClipping,
        decoderMode: AudioDecoderMode = state.value.decoderMode,
        audioEngineMode: AudioEngineMode = state.value.audioEngineMode,
        nativeOutputMode: NativeOutputMode = state.value.nativeOutputMode,
        nativeResamplerQuality: NativeResamplerQuality = state.value.nativeResamplerQuality,
        nativeTargetSampleRate: Int = state.value.nativeTargetSampleRate,
        nativeReplayGainMode: NativeReplayGainMode = state.value.nativeReplayGainMode,
        nativeStereoBalance: Float = state.value.nativeStereoBalance,
        nativeMonoDownmix: Boolean = state.value.nativeMonoDownmix,
        nativeDitherEnabled: Boolean = state.value.nativeDitherEnabled,
        nativeOutputGainDb: Float = state.value.nativeOutputGainDb,
        nativePrevious: Boolean = state.value.nativePreviousBehavior,
        skipSilence: Boolean = state.value.skipSilence,
        usbExclusive: Boolean = state.value.usbExclusive,
        usbBufferMs: Int = state.value.usbBufferMs,
        usbLockFixedFormat: Boolean = state.value.usbLockFixedFormat,
        usbBitPerfect: Boolean = state.value.usbBitPerfect,
        usbSampleRateMode: UsbSampleRateMode = state.value.usbSampleRateMode,
        usbBitDepthMode: UsbBitDepthMode = state.value.usbBitDepthMode,
        usbVolumeMode: UsbVolumeMode = state.value.usbVolumeMode,
        usbVolumeSteps: Int = state.value.usbVolumeSteps,
        usbSafeVolumeCap: Float = state.value.usbSafeVolumeCap,
        usbRememberDeviceVolume: Boolean = state.value.usbRememberDeviceVolume,
        usbPauseOnDetach: Boolean = state.value.usbPauseOnDetach,
        usbAsyncFeedback: Boolean = state.value.usbAsyncFeedback,
        usbAntiPop: Boolean = state.value.usbAntiPop,
        usbPreferredDeviceKey: String = state.value.usbPreferredDeviceKey,
        usbVolumeShowPercent: Boolean = state.value.usbVolumeShowPercent,
        usbVolumeCollapseOnRepeat: Boolean = state.value.usbVolumeCollapseOnRepeat,
        usbVolumePosition: String = state.value.usbVolumePosition,
        usbVolumeOffsetY: Int = state.value.usbVolumeOffsetY,
        usbVolumeOffsetX: Int = state.value.usbVolumeOffsetX,
        usbVolumeHeightScale: Int = state.value.usbVolumeHeightScale,
        usbVolumeWidthScale: Int = state.value.usbVolumeWidthScale,
    ) = update {
        it.copy(
            fade = fade,
            fadeMs = ms.coerceIn(100, 3000),
            alwaysPlay = always,
            antiClipping = antiClipping,
            decoderMode = decoderMode,
            audioEngineMode = audioEngineMode,
            nativeOutputMode = nativeOutputMode,
            nativeResamplerQuality = nativeResamplerQuality,
            nativeTargetSampleRate = normalizeNativeTargetSampleRate(nativeTargetSampleRate),
            nativeReplayGainMode = nativeReplayGainMode,
            nativeStereoBalance = nativeStereoBalance.takeIf { v -> v.isFinite() }?.coerceIn(-1f, 1f) ?: 0f,
            nativeMonoDownmix = nativeMonoDownmix,
            nativeDitherEnabled = nativeDitherEnabled,
            nativeOutputGainDb = nativeOutputGainDb.takeIf { v -> v.isFinite() }?.coerceIn(0f, 12f) ?: 0f,
            nativePreviousBehavior = nativePrevious,
            skipSilence = skipSilence,
            usbExclusive = usbExclusive,
            usbBufferMs = normalizeUsbBufferMs(usbBufferMs),
            usbLockFixedFormat = usbLockFixedFormat,
            usbBitPerfect = usbBitPerfect,
            usbSampleRateMode = usbSampleRateMode,
            usbBitDepthMode = usbBitDepthMode,
            usbVolumeMode = usbVolumeMode,
            usbVolumeSteps = normalizeUsbVolumeSteps(usbVolumeSteps),
            usbSafeVolumeCap = normalizeUsbSafeVolumeCap(usbSafeVolumeCap),
            usbRememberDeviceVolume = usbRememberDeviceVolume,
            usbPauseOnDetach = usbPauseOnDetach,
            usbAsyncFeedback = usbAsyncFeedback,
            usbAntiPop = usbAntiPop,
            usbPreferredDeviceKey = usbPreferredDeviceKey.take(32),
            usbVolumeShowPercent = usbVolumeShowPercent,
            usbVolumeCollapseOnRepeat = usbVolumeCollapseOnRepeat,
            usbVolumePosition = normalizeUsbVolumePosition(usbVolumePosition),
            usbVolumeOffsetY = usbVolumeOffsetY.coerceIn(-64, 96),
            usbVolumeOffsetX = usbVolumeOffsetX.coerceIn(-32, 64),
            usbVolumeHeightScale = usbVolumeHeightScale.coerceIn(-100, 100),
            usbVolumeWidthScale = usbVolumeWidthScale.coerceIn(-100, 100),
        )
    }

    fun updateNativeTelemetry(telemetry: NativeEngineTelemetry) {
        nativeTelemetryMutable.value = telemetry
    }

    fun updateUsbTelemetry(telemetry: UsbExclusiveTelemetry) {
        usbTelemetryMutable.value = telemetry
    }

    private fun activeDeviceKey(): String {
        val st = usbStatus.value
        if (st is UsbExclusiveStatus.Active && st.deviceKey.isNotBlank()) return st.deviceKey
        val tel = usbTelemetry.value
        if (tel.deviceKey.isNotBlank()) return tel.deviceKey
        return ""
    }

    private fun withDeviceVolumeUpdated(map: Map<String, Float>, key: String, vol: Float): Map<String, Float> {
        if (key.isBlank()) return map
        val next = LinkedHashMap(map)
        next.remove(key)
        next[key] = vol
        while (next.size > 32) {
            val first = next.keys.firstOrNull() ?: break
            next.remove(first)
        }
        return next
    }

    fun onUsbDeviceOpened(deviceKey: String): Float {
        var resolved = state.value.usbVolume.coerceIn(0f, 1f)
        update { s ->
            val remembered = if (s.usbRememberDeviceVolume && deviceKey.isNotBlank()) s.usbDeviceVolumes[deviceKey] else null
            var vol = (remembered ?: s.usbVolume).coerceIn(0f, 1f)
            val cap = normalizeUsbSafeVolumeCap(s.usbSafeVolumeCap)
            if (s.usbVolumeMode != UsbVolumeMode.FIXED_MAX && cap < 0.99f && vol > cap) {
                vol = cap
            }
            resolved = vol
            if (vol > 0.001f) lastNonZeroUsbVolume = vol
            val updatedMap = if (s.usbRememberDeviceVolume && deviceKey.isNotBlank()) {
                withDeviceVolumeUpdated(s.usbDeviceVolumes, deviceKey, vol)
            } else s.usbDeviceVolumes
            s.copy(usbVolume = vol, usbDeviceVolumes = updatedMap)
        }
        return resolved
    }

    fun setUsbVolume(volume: Float, showHud: Boolean = false) {
        if (usbVolumeMode == UsbVolumeMode.FIXED_MAX) {
            if (showHud) {
                hudEventSeq++
                usbVolumeHudEventMutable.value = UsbVolumeHudEvent(
                    seq = hudEventSeq,
                    isBoundary = true,
                    isUpper = true,
                    isFixedMax = true,
                )
            }
            return
        }
        val clamped = volume.coerceIn(0f, 1f)
        if (clamped > 0.001f) lastNonZeroUsbVolume = clamped
        val devKey = activeDeviceKey()
        update { s ->
            val updatedMap = if (s.usbRememberDeviceVolume && devKey.isNotBlank()) {
                withDeviceVolumeUpdated(s.usbDeviceVolumes, devKey, clamped)
            } else s.usbDeviceVolumes
            s.copy(usbVolume = clamped, usbDeviceVolumes = updatedMap)
        }
        if (showHud) {
            hudEventSeq++
            usbVolumeHudEventMutable.value = UsbVolumeHudEvent(seq = hudEventSeq, isBoundary = false, isUpper = true)
        }
    }

    fun toggleUsbMute(): Float {
        if (usbVolumeMode == UsbVolumeMode.FIXED_MAX) return 1f
        val cur = state.value.usbVolume.coerceIn(0f, 1f)
        val target = if (cur > 0.001f) {
            lastNonZeroUsbVolume = cur
            0f
        } else {
            lastNonZeroUsbVolume.coerceIn(0.05f, 1f)
        }
        setUsbVolume(target, showHud = false)
        return target
    }

    fun previewUsbVolumeHud() {
        if (!isUsbExclusiveActive) return
        hudEventSeq++
        usbVolumeHudEventMutable.value = UsbVolumeHudEvent(seq = hudEventSeq, isBoundary = false, isUpper = true, isPreview = true)
    }

    fun stepUsbVolume(increase: Boolean, showHud: Boolean = true): Float {
        if (usbVolumeMode == UsbVolumeMode.FIXED_MAX) {
            if (showHud) {
                hudEventSeq++
                usbVolumeHudEventMutable.value = UsbVolumeHudEvent(
                    seq = hudEventSeq,
                    isBoundary = true,
                    isUpper = true,
                    isFixedMax = true,
                )
            }
            return 1f
        }
        val steps = normalizeUsbVolumeSteps(state.value.usbVolumeSteps)
        val step = 1f / steps.toFloat()
        val current = state.value.usbVolume.coerceIn(0f, 1f)
        val atBoundary = (increase && current >= 0.999f) || (!increase && current <= 0.001f)
        val rawNext = if (increase) current + step else current - step
        val snapped = ((rawNext.coerceIn(0f, 1f) * steps).roundToInt() / steps.toFloat()).coerceIn(0f, 1f)
        if (!atBoundary) {
            if (snapped > 0.001f) lastNonZeroUsbVolume = snapped
            val devKey = activeDeviceKey()
            update { s ->
                val updatedMap = if (s.usbRememberDeviceVolume && devKey.isNotBlank()) {
                    withDeviceVolumeUpdated(s.usbDeviceVolumes, devKey, snapped)
                } else s.usbDeviceVolumes
                s.copy(usbVolume = snapped, usbDeviceVolumes = updatedMap)
            }
        }
        if (showHud) {
            hudEventSeq++
            usbVolumeHudEventMutable.value = UsbVolumeHudEvent(
                seq = hudEventSeq,
                isBoundary = atBoundary,
                isUpper = increase,
            )
        }
        return snapped
    }

    fun registerProcessUsbMonitor() {
        if (usbMonitorRegistered) return
        usbMonitorRegistered = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        if (usbExclusiveEnabled) {
                            val usbDev = UsbAudioDevice.getInstance(appContext)
                            val audioDev = usbDev.findUsbAudioDevice(usbPreferredDeviceKey)
                            if (audioDev != null && !usbDev.hasPermission(audioDev)) {
                                usbDev.requestPermission(audioDev) { refreshUsbStatus() }
                            }
                        }
                        refreshUsbStatus()
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        val detached = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                        UsbAudioDevice.getInstance(appContext).invalidateIfDetached(detached)
                        refreshUsbStatus()
                    }
                }
            }
        }
        runCatching {
            appContext.registerReceiver(
                receiver,
                IntentFilter().apply {
                    addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                    addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                },
                Context.RECEIVER_EXPORTED,
            )
        }
    }

    fun updateUsbStatus(status: UsbExclusiveStatus) {
        usbStatusMutable.value = status
    }

    fun refreshUsbStatus() {
        if (!usbExclusiveEnabled) {
            usbStatusMutable.value = UsbExclusiveStatus.Disabled
            return
        }
        val usbDevice = UsbAudioDevice.getInstance(appContext)
        val device = usbDevice.findUsbAudioDevice(usbPreferredDeviceKey)
        if (device == null) {
            usbStatusMutable.value = UsbExclusiveStatus.NoDevice
            usbTelemetryMutable.value = UsbExclusiveTelemetry()
            return
        }
        val name = device.productName?.takeIf { it.isNotBlank() } ?: "USB DAC"
        if (!usbDevice.hasPermission(device)) {
            usbStatusMutable.value = UsbExclusiveStatus.NeedsPermission(name)
            return
        }
        if (usbStatusMutable.value !is UsbExclusiveStatus.Active) {
            usbStatusMutable.value = UsbExclusiveStatus.Ready(name)
        }
    }

    private fun syncVolatileMirrors(next: EffectsState) {
        realtimeConfig = next.config
        antiClippingEnabled = next.antiClipping
        audioEngineMode = next.audioEngineMode
        nativeOutputMode = next.nativeOutputMode
        nativeResamplerQuality = next.nativeResamplerQuality
        nativeTargetSampleRate = normalizeNativeTargetSampleRate(next.nativeTargetSampleRate)
        nativeReplayGainMode = next.nativeReplayGainMode
        nativeStereoBalance = next.nativeStereoBalance.coerceIn(-1f, 1f)
        nativeMonoDownmix = next.nativeMonoDownmix
        skipSilenceEnabled = next.skipSilence
        nativeDitherEnabled = next.nativeDitherEnabled
        nativeOutputGainDb = next.nativeOutputGainDb.coerceIn(0f, 12f)
        usbExclusiveEnabled = next.usbExclusive
        usbBufferDurationMs = normalizeUsbBufferMs(next.usbBufferMs)
        usbLockFixedFormatEnabled = next.usbLockFixedFormat
        usbBitPerfectEnabled = next.usbBitPerfect
        usbSampleRateMode = next.usbSampleRateMode
        usbBitDepthMode = next.usbBitDepthMode
        usbVolumeMode = next.usbVolumeMode
        usbVolumeSteps = normalizeUsbVolumeSteps(next.usbVolumeSteps)
        usbSafeVolumeCap = normalizeUsbSafeVolumeCap(next.usbSafeVolumeCap)
        usbRememberDeviceVolume = next.usbRememberDeviceVolume
        usbPauseOnDetachEnabled = next.usbPauseOnDetach
        usbAsyncFeedbackEnabled = next.usbAsyncFeedback
        usbAntiPopEnabled = next.usbAntiPop
        usbPreferredDeviceKey = next.usbPreferredDeviceKey
        usbVolumeLevel = next.usbVolume.coerceIn(0f, 1f)
        smartTuningEnabled = next.selected == BuiltInPresets.SMART_ID
        activeStyle = next.style
        if (!smartTuningEnabled) liveSmartConfig = BuiltInPresets.smart.config
    }

    @Synchronized fun reload() {
        val next = EffectsStateCodec.decode(prefs.getString("state", "{}")!!, prefs.getString("library", null))
        syncVolatileMirrors(next)
        mutable.value = next
        if (!next.usbExclusive) {
            usbStatusMutable.value = UsbExclusiveStatus.Disabled
        } else {
            refreshUsbStatus()
        }
    }

    @Synchronized private fun update(block: (EffectsState) -> EffectsState) {
        val previous = mutable.value
        val next = block(previous)
        syncVolatileMirrors(next)
        mutable.value = next
        if (!next.usbExclusive) {
            usbStatusMutable.value = UsbExclusiveStatus.Disabled
        } else if (previous.usbExclusive != next.usbExclusive || previous.usbPreferredDeviceKey != next.usbPreferredDeviceKey) {
            refreshUsbStatus()
        }
        prefs.edit().putString("state", EffectsStateCodec.encode(next)).apply {
            if (!prefs.contains("library") || previous.imported != next.imported) putString("library", EffectsStateCodec.encodeLibrary(next.imported))
        }.apply()
    }

    companion object {
        fun normalizeUsbBufferMs(raw: Int): Int = when (raw) {
            20 -> 20
            40 -> 40
            200 -> 200
            else -> 100
        }

        fun normalizeUsbVolumeSteps(raw: Int): Int = when (raw) {
            15, 25, 50, 100 -> raw
            else -> 25
        }

        fun normalizeUsbSafeVolumeCap(raw: Float): Float {
            if (!raw.isFinite() || raw >= 0.99f) return 1.0f
            return raw.coerceIn(0.20f, 0.60f)
        }

        fun normalizeUsbVolumePosition(raw: String?): String =
            if (raw == "left") "left" else "right"

        fun normalizeNativeTargetSampleRate(raw: Int): Int = when (raw) {
            48000, 96000, 192000 -> raw
            else -> 0
        }
    }
}
