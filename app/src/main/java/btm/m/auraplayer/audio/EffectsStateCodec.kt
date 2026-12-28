package btm.m.auraplayer.audio

import org.json.JSONArray
import org.json.JSONObject

/** Library is stored separately so dragging a slider does not reserialize 100 presets. */
internal object EffectsStateCodec {
    private const val IMPORTED_PRESET_PREFIX = "imported-"
    private const val WORKSHOP_PRESET_PREFIX = "workshop:"
    private const val MAX_LIBRARY_PRESET_ID_LENGTH = 192

    private fun isPersistedLibraryPresetId(id: String): Boolean =
        id.length in 1..MAX_LIBRARY_PRESET_ID_LENGTH &&
            (id.startsWith(IMPORTED_PRESET_PREFIX) || id.startsWith(WORKSHOP_PRESET_PREFIX))

    private fun decodeLibrary(library: String?, state: JSONObject): List<DspPreset> {
        val rows = runCatching {
            library?.let(::JSONArray) ?: state.optJSONArray("imported") ?: JSONArray()
        }.getOrDefault(JSONArray())
        return buildList {
            for (i in 0 until rows.length().coerceAtMost(100)) {
                val preset = runCatching {
                    val row = rows.getJSONObject(i)
                    val id = row.getString("id")
                    require(isPersistedLibraryPresetId(id))
                    PresetCodec.decode(row.getJSONObject("preset").toString()).copy(id = id)
                }.getOrNull()
                if (preset != null) add(preset)
            }
        }.distinctBy { it.id }
    }

    fun encode(s: EffectsState): String = JSONObject().apply {
        put("selected", s.selected); put("style", s.style.name); put("custom", PresetCodec.configJson(s.custom))
        put("counts", JSONObject(s.counts)); put("recent", JSONObject(s.recent))
        put("fade", s.fade); put("fadeMs", s.fadeMs); put("alwaysPlay", s.alwaysPlay)
        put("antiClipping", s.antiClipping)
        put("decoderMode", s.decoderMode.name)
        put("audioEngineMode", s.audioEngineMode.name)
        put("nativeOutputMode", s.nativeOutputMode.name)
        put("nativeResamplerQuality", s.nativeResamplerQuality.name)
        put("nativeTargetSampleRate", EffectsStore.normalizeNativeTargetSampleRate(s.nativeTargetSampleRate))
        put("nativeReplayGainMode", s.nativeReplayGainMode.name)
        put("nativeStereoBalance", s.nativeStereoBalance.coerceIn(-1f, 1f).toDouble())
        put("nativeMonoDownmix", s.nativeMonoDownmix)
        put("nativeDitherEnabled", s.nativeDitherEnabled)
        put("nativeOutputGainDb", s.nativeOutputGainDb.coerceIn(0f, 12f).toDouble())
        put("nativeEnginePrefsVersion", 2)
        put("nativePreviousBehavior", s.nativePreviousBehavior)
        put("skipSilence", s.skipSilence)
        put("usbExclusive", s.usbExclusive)
        put("usbBufferMs", EffectsStore.normalizeUsbBufferMs(s.usbBufferMs))
        put("usbLockFixedFormat", s.usbLockFixedFormat)
        put("usbVolume", s.usbVolume.coerceIn(0f, 1f).toDouble())
        put("usbVolumeCollapseOnRepeat", s.usbVolumeCollapseOnRepeat)
        put("usbVolumePosition", EffectsStore.normalizeUsbVolumePosition(s.usbVolumePosition))
        put("usbVolumeOffsetY", s.usbVolumeOffsetY.coerceIn(-64, 96))
        put("usbVolumeOffsetX", s.usbVolumeOffsetX.coerceIn(-32, 64))
        put("usbVolumeHeightScale", s.usbVolumeHeightScale.coerceIn(-100, 100))
        put("usbVolumeWidthScale", s.usbVolumeWidthScale.coerceIn(-100, 100))
        put("draftDirty", s.draftDirty); put("draftBase", s.draftBase)
        s.draftOriginal?.let { put("draftOriginal", PresetCodec.configJson(it)) }
        // Pending confirmation belongs to the live UI, never resume an action after process death.
    }.toString()
    fun encodeLibrary(list: List<DspPreset>): String = JSONArray().apply {
        list.forEach { p -> put(JSONObject().put("id", p.id).put("preset", JSONObject(PresetCodec.encode(p)))) }
    }.toString()
    fun decode(raw: String, library: String? = null): EffectsState = runCatching {
        val j = JSONObject(raw)
        val defaults = EffectsState()
        val imported = decodeLibrary(library, j)
        fun longs(key: String): Map<String, Long> = j.optJSONObject(key)?.let { obj -> obj.keys().asSequence().associateWith { obj.getLong(it).coerceAtLeast(0) } } ?: emptyMap()
        defaults.copy(selected = j.optString("selected", "reference"), style = SoundStyle.valueOf(j.optString("style", "ORIGINAL")),
            custom = j.optJSONObject("custom")?.let(PresetCodec::readConfig) ?: defaults.custom,
            imported = imported, counts = longs("counts").mapValues { it.value.coerceAtMost(1000000).toInt() }, recent = longs("recent"),
            fade = j.optBoolean("fade"), fadeMs = j.optInt("fadeMs", 600).coerceIn(100, 3000), alwaysPlay = j.optBoolean("alwaysPlay"),
            antiClipping = j.optBoolean("antiClipping", defaults.antiClipping),
            decoderMode = AudioDecoderMode.entries.firstOrNull { it.name == j.optString("decoderMode") } ?: defaults.decoderMode,
            audioEngineMode = AudioEngineMode.entries.firstOrNull { it.name == j.optString("audioEngineMode") } ?: defaults.audioEngineMode,
            nativeOutputMode = run {
                val rawMode = j.optString("nativeOutputMode")
                val parsed = when (rawMode) {
                    "AAUDIO_POWER_SAVING" -> NativeOutputMode.AAUDIO_HIFI_MUSIC
                    else -> NativeOutputMode.entries.firstOrNull { it.name == rawMode } ?: defaults.nativeOutputMode
                }
                val prefsVersion = j.optInt("nativeEnginePrefsVersion", 0)
                if (prefsVersion < 2 && parsed == NativeOutputMode.AAUDIO_LOW_LATENCY) {
                    NativeOutputMode.AAUDIO_HIFI_MUSIC
                } else {
                    parsed
                }
            },
            nativeResamplerQuality = NativeResamplerQuality.entries.firstOrNull { it.name == j.optString("nativeResamplerQuality") } ?: defaults.nativeResamplerQuality,
            nativeTargetSampleRate = EffectsStore.normalizeNativeTargetSampleRate(j.optInt("nativeTargetSampleRate", defaults.nativeTargetSampleRate)),
            nativeReplayGainMode = NativeReplayGainMode.entries.firstOrNull { it.name == j.optString("nativeReplayGainMode") } ?: defaults.nativeReplayGainMode,
            nativeStereoBalance = j.optDouble("nativeStereoBalance", defaults.nativeStereoBalance.toDouble()).toFloat().let { if (it.isFinite()) it.coerceIn(-1f, 1f) else defaults.nativeStereoBalance },
            nativeMonoDownmix = j.optBoolean("nativeMonoDownmix", defaults.nativeMonoDownmix),
            nativeDitherEnabled = j.optBoolean("nativeDitherEnabled", defaults.nativeDitherEnabled),
            nativeOutputGainDb = j.optDouble("nativeOutputGainDb", defaults.nativeOutputGainDb.toDouble()).toFloat().let { if (it.isFinite()) it.coerceIn(0f, 12f) else defaults.nativeOutputGainDb },
            nativePreviousBehavior = j.optBoolean("nativePreviousBehavior", defaults.nativePreviousBehavior),
            skipSilence = j.optBoolean("skipSilence", defaults.skipSilence),
            usbExclusive = j.optBoolean("usbExclusive", defaults.usbExclusive),
            usbBufferMs = EffectsStore.normalizeUsbBufferMs(j.optInt("usbBufferMs", defaults.usbBufferMs)),
            usbLockFixedFormat = j.optBoolean("usbLockFixedFormat", defaults.usbLockFixedFormat),
            usbVolume = j.optDouble("usbVolume", defaults.usbVolume.toDouble()).toFloat().let { if (it.isFinite()) it.coerceIn(0f, 1f) else defaults.usbVolume },
            usbVolumeCollapseOnRepeat = j.optBoolean("usbVolumeCollapseOnRepeat", defaults.usbVolumeCollapseOnRepeat),
            usbVolumePosition = EffectsStore.normalizeUsbVolumePosition(j.optString("usbVolumePosition", defaults.usbVolumePosition)),
            usbVolumeOffsetY = j.optInt("usbVolumeOffsetY", defaults.usbVolumeOffsetY).coerceIn(-64, 96),
            usbVolumeOffsetX = j.optInt("usbVolumeOffsetX", defaults.usbVolumeOffsetX).coerceIn(-32, 64),
            usbVolumeHeightScale = j.optInt("usbVolumeHeightScale", defaults.usbVolumeHeightScale).coerceIn(-100, 100),
            usbVolumeWidthScale = j.optInt("usbVolumeWidthScale", defaults.usbVolumeWidthScale).coerceIn(-100, 100),
            draftDirty = j.optBoolean("draftDirty"), draftBase = j.optString("draftBase", "reference"), draftOriginal = j.optJSONObject("draftOriginal")?.let(PresetCodec::readConfig))
            .let { s -> if (s.presets.any { it.id == s.selected }) s.copy(draftDirty = s.draftDirty && s.selected == "custom") else s.copy(selected = "reference", draftDirty = false) }
    }.getOrDefault(EffectsState())
}
