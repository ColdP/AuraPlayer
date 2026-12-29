/*
 * Adapted from decent-player (https://github.com/Ma145/decent-player)
 * Copyright (c) 2026 Marcelo Silva — MIT License
 * Modified for Aura Player (btm.m.auraplayer): UAC1/UAC2 Feature Unit (0x06) parsing,
 * playback topology tracing, and hardware volume metadata.
 */

package btm.m.auraplayer.audio.usb

import android.hardware.usb.UsbDeviceConnection
import java.util.Locale

enum class UsbVolumeMode {
    AUTO,
    SOFTWARE,
    FIXED_MAX,
}

enum class UsbBitDepthMode {
    AUTO,
    BIT_16,
    BIT_24,
    BIT_32,
}

enum class UsbSampleRateMode {
    AUTO_SOURCE,
    FIXED_48K,
    FIXED_96K,
    FIXED_192K,
    MAX_DAC_RATE,
}

data class UsbAudioDeviceSummary(
    val deviceId: Int,
    val deviceKey: String,
    val name: String,
    val manufacturer: String,
    val hasPermission: Boolean,
)

data class UsbExclusiveTelemetry(
    val connected: Boolean = false,
    val active: Boolean = false,
    val deviceKey: String = "",
    val deviceName: String = "",
    val manufacturer: String = "",
    val isUac1: Boolean = false,
    val supportedSampleRates: List<Int> = emptyList(),
    val altFormats: List<UsbAltFormat> = emptyList(),
    val supportsHardwareVolume: Boolean = false,
    val volumeRangeMinDb: Float = 0f,
    val volumeRangeMaxDb: Float = 0f,
    val volumeRangeResDb: Float = 0f,
    val supportsAsyncFeedback: Boolean = false,
    val bitPerfect: Boolean = false,
    val sampleRate: Int = 0,
    val sourceSampleRate: Int = 0,
    val bitDepth: Int = 0,
    val channels: Int = 0,
    val bufferMs: Int = 100,
    val volumeMode: UsbVolumeMode = UsbVolumeMode.AUTO,
    val hardwareVolumeActive: Boolean = false,
    val feedbackActive: Boolean = false,
    val measuredClockHz: Double = 0.0,
    val clockDriftPpm: Double = 0.0,
    val urbsSubmitted: Long = 0L,
    val urbsInFlight: Int = 0,
    val reapTimeouts: Long = 0L,
    val droppedBuffers: Long = 0L,
)

data class UsbAltFormat(
    val altSetting: Int,
    val channels: Int,
    val subslotBytes: Int,
    val bitResolution: Int,
) {
    /** Wire container bit depth sent over USB isochronous packets (16, 24, or 32). */
    val wireBitDepth: Int
        get() = (subslotBytes * 8).coerceIn(16, 32)
}

data class UsbFeatureUnitInfo(
    val unitId: Int,
    val sourceId: Int,
    val supportsMasterMute: Boolean,
    val supportsMasterVolume: Boolean,
    val channelVolumeCount: Int,
) {
    val supportsAnyVolume: Boolean
        get() = supportsMasterVolume || channelVolumeCount > 0
}

data class UsbVolumeRange(
    val minDb256: Int,
    val maxDb256: Int,
    val resDb256: Int,
) {
    /** Map normalized 0..1 slider over the upper 60 dB perceptual span for natural hearing response. */
    fun toDb256(normalized: Float): Short {
        val clamped = normalized.coerceIn(0f, 1f)
        if (clamped <= 0.001f) return minDb256.coerceIn(-32767, 32767).toShort()
        val effectiveMin = maxOf(minDb256, maxDb256 - 60 * 256)
        val raw = effectiveMin + ((maxDb256 - effectiveMin) * clamped).toInt()
        val step = resDb256.coerceAtLeast(1)
        val snapped = effectiveMin + ((raw - effectiveMin) / step) * step
        return snapped.coerceIn(minDb256, maxDb256).coerceIn(-32767, 32767).toShort()
    }

    /** Returns 0 dB if within the DAC's hardware range, otherwise its maximum supported dB. */
    fun zeroDbOrMax(): Short {
        val target = if (0 in minDb256..maxDb256) 0 else maxDb256
        return target.coerceIn(-32767, 32767).toShort()
    }

    fun formatDb(normalized: Float): String {
        val clamped = normalized.coerceIn(0f, 1f)
        if (clamped <= 0.001f) return "-∞ dB"
        val db = toDb256(clamped) / 256.0
        return String.format(Locale.US, "%+.1f dB", db)
    }
}

data class ParsedUsbAudioDescriptors(
    val isUac1: Boolean,
    val clockSourceId: Int,
    val altFormats: List<UsbAltFormat>,
    val playbackFeatureUnit: UsbFeatureUnitInfo? = null,
    val uac1SampleRates: List<Int> = emptyList(),
)

data class UsbAudioDeviceInfo(
    val connection: UsbDeviceConnection,
    val fd: Int,
    val deviceId: Int,
    val deviceName: String,
    val controlInterfaceId: Int,
    val interfaceId: Int,
    val endpointOutAddress: Int,
    val endpointFeedbackAddress: Int,
    val maxPacketSize: Int,
    val isUac1: Boolean,
    val clockSourceId: Int,
    val altFormats: List<UsbAltFormat>,
    val bestAltSetting: Int,
    val bestWireBitDepth: Int,
    val bestChannels: Int,
    val featureUnit: UsbFeatureUnitInfo? = null,
    val volumeRange: UsbVolumeRange? = null,
    val vendorId: Int = 0,
    val productId: Int = 0,
    val deviceKey: String = "",
    val manufacturerName: String = "",
    val supportedSampleRates: List<Int> = emptyList(),
)

/**
 * Pure USB descriptor parser supporting UAC 1.0 and UAC 2.0 AudioControl / AudioStreaming
 * descriptors, including Feature Unit (0x06) discovery along the playback output path.
 */
internal object UsbDescriptorParser {
    private const val DESCRIPTOR_TYPE_INTERFACE = 0x04
    private const val DESCRIPTOR_TYPE_CS_INTERFACE = 0x24
    private const val USB_CLASS_AUDIO = 1
    private const val SUBCLASS_AUDIO_CONTROL = 1
    private const val SUBCLASS_AUDIO_STREAMING = 2

    private const val AC_SUBTYPE_HEADER = 0x01
    private const val AC_SUBTYPE_OUTPUT_TERMINAL = 0x03
    private const val AC_SUBTYPE_MIXER_UNIT = 0x04
    private const val AC_SUBTYPE_SELECTOR_UNIT = 0x05
    private const val AC_SUBTYPE_FEATURE_UNIT = 0x06
    private const val AC_SUBTYPE_CLOCK_SOURCE = 0x0A
    private const val AS_SUBTYPE_FORMAT_TYPE = 0x02

    private const val TERMINAL_USB_STREAMING = 0x0101

    private data class OutputTerminal(val terminalId: Int, val terminalType: Int, val sourceId: Int)

    fun parse(raw: ByteArray, targetStreamingInterfaceId: Int): ParsedUsbAudioDescriptors {
        var isUac1 = false
        var clockSourceId = -1
        val formats = mutableListOf<UsbAltFormat>()
        val uac1Rates = mutableListOf<Int>()
        val featureUnits = mutableListOf<UsbFeatureUnitInfo>()
        val outputTerminals = mutableListOf<OutputTerminal>()
        val unitUpstream = mutableMapOf<Int, List<Int>>()

        var i = 0
        var inAudioControl = false
        var inTargetStreaming = false
        var currentAlt = 0

        while (i + 1 < raw.size) {
            val bLength = raw[i].toInt() and 0xFF
            if (bLength < 2 || i + bLength > raw.size) break
            val bDescriptorType = raw[i + 1].toInt() and 0xFF

            if (bDescriptorType == DESCRIPTOR_TYPE_INTERFACE && bLength >= 9) {
                val ifaceId = raw[i + 2].toInt() and 0xFF
                val altSetting = raw[i + 3].toInt() and 0xFF
                val ifaceClass = raw[i + 5].toInt() and 0xFF
                val ifaceSubClass = raw[i + 6].toInt() and 0xFF
                inAudioControl = ifaceClass == USB_CLASS_AUDIO && ifaceSubClass == SUBCLASS_AUDIO_CONTROL
                inTargetStreaming = ifaceClass == USB_CLASS_AUDIO &&
                    ifaceSubClass == SUBCLASS_AUDIO_STREAMING &&
                    ifaceId == targetStreamingInterfaceId
                if (inTargetStreaming) {
                    currentAlt = altSetting
                }
            } else if (inAudioControl && bDescriptorType == DESCRIPTOR_TYPE_CS_INTERFACE && bLength >= 3) {
                val subtype = raw[i + 2].toInt() and 0xFF
                when (subtype) {
                    AC_SUBTYPE_HEADER -> if (bLength >= 5) {
                        val bcdAdc = (raw[i + 3].toInt() and 0xFF) or ((raw[i + 4].toInt() and 0xFF) shl 8)
                        isUac1 = bcdAdc < 0x0200
                    }
                    AC_SUBTYPE_CLOCK_SOURCE -> if (bLength >= 5 && clockSourceId < 0) {
                        clockSourceId = raw[i + 3].toInt() and 0xFF
                    }
                    AC_SUBTYPE_OUTPUT_TERMINAL -> {
                        val minLen = if (isUac1) 9 else 12
                        if (bLength >= minLen) {
                            val termId = raw[i + 3].toInt() and 0xFF
                            val termType = (raw[i + 4].toInt() and 0xFF) or ((raw[i + 5].toInt() and 0xFF) shl 8)
                            val srcId = raw[i + 7].toInt() and 0xFF
                            outputTerminals += OutputTerminal(termId, termType, srcId)
                            unitUpstream[termId] = listOf(srcId)
                        }
                    }
                    AC_SUBTYPE_MIXER_UNIT, AC_SUBTYPE_SELECTOR_UNIT -> if (bLength >= 6) {
                        val unitId = raw[i + 3].toInt() and 0xFF
                        val nrInPins = raw[i + 4].toInt() and 0xFF
                        if (nrInPins > 0 && 5 + nrInPins <= bLength) {
                            unitUpstream[unitId] = List(nrInPins) { pin -> raw[i + 5 + pin].toInt() and 0xFF }
                        }
                    }
                    AC_SUBTYPE_FEATURE_UNIT -> {
                        val parsedFu = parseFeatureUnit(raw, i, bLength, isUac1)
                        if (parsedFu != null) {
                            featureUnits += parsedFu
                            unitUpstream[parsedFu.unitId] = listOf(parsedFu.sourceId)
                        }
                    }
                }
            } else if (inTargetStreaming && currentAlt > 0 && bDescriptorType == DESCRIPTOR_TYPE_CS_INTERFACE && bLength >= 6) {
                val subtype = raw[i + 2].toInt() and 0xFF
                if (subtype == AS_SUBTYPE_FORMAT_TYPE) {
                    val formatType = raw[i + 3].toInt() and 0xFF
                    if (formatType == 1) {
                        if (!isUac1 && bLength == 6) {
                            val subslot = raw[i + 4].toInt() and 0xFF
                            val bits = raw[i + 5].toInt() and 0xFF
                            if (subslot in 2..4 && bits in 16..32) {
                                formats += UsbAltFormat(currentAlt, 2, subslot, bits)
                            }
                        } else if (bLength >= 8) {
                            val channels = raw[i + 4].toInt() and 0xFF
                            val subframe = raw[i + 5].toInt() and 0xFF
                            val bits = raw[i + 6].toInt() and 0xFF
                            if (channels in 1..8 && subframe in 2..4 && bits in 16..32) {
                                formats += UsbAltFormat(currentAlt, channels, subframe, bits)
                            }
                            if (isUac1) {
                                val samFreqType = raw[i + 7].toInt() and 0xFF
                                if (samFreqType == 0 && bLength >= 14) {
                                    val minRate = readU24Le(raw, i + 8)
                                    val maxRate = readU24Le(raw, i + 11)
                                    for (std in STANDARD_SAMPLE_RATES) {
                                        if (std in minRate..maxRate) uac1Rates += std
                                    }
                                } else if (samFreqType > 0) {
                                    for (k in 0 until samFreqType) {
                                        val pos = i + 8 + k * 3
                                        if (pos + 2 < i + bLength) {
                                            val r = readU24Le(raw, pos)
                                            if (r in 8000..768000) uac1Rates += r
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            i += bLength
        }

        val playbackFeatureUnit = resolvePlaybackFeatureUnit(featureUnits, outputTerminals, unitUpstream)

        return ParsedUsbAudioDescriptors(
            isUac1 = isUac1,
            clockSourceId = clockSourceId,
            altFormats = formats.distinctBy { it.altSetting },
            playbackFeatureUnit = playbackFeatureUnit,
            uac1SampleRates = uac1Rates.distinct().sorted(),
        )
    }

    val STANDARD_SAMPLE_RATES = listOf(
        8000, 11025, 16000, 22050, 32000,
        44100, 48000, 88200, 96000,
        176400, 192000, 352800, 384000,
    )

    private fun readU24Le(raw: ByteArray, offset: Int): Int =
        (raw[offset].toInt() and 0xFF) or
            ((raw[offset + 1].toInt() and 0xFF) shl 8) or
            ((raw[offset + 2].toInt() and 0xFF) shl 16)

    private fun readU32Le(raw: ByteArray, offset: Int): Long =
        (raw[offset].toLong() and 0xFFL) or
            ((raw[offset + 1].toLong() and 0xFFL) shl 8) or
            ((raw[offset + 2].toLong() and 0xFFL) shl 16) or
            ((raw[offset + 3].toLong() and 0xFFL) shl 24)

    fun parseUac2ClockRange(buf: ByteArray, length: Int): List<Int> {
        if (length < 2) return emptyList()
        val numSubRanges = (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)
        val rates = mutableListOf<Int>()
        for (i in 0 until numSubRanges) {
            val base = 2 + i * 12
            if (base + 12 > length) break
            val min = readU32Le(buf, base)
            val max = readU32Le(buf, base + 4)
            if (min <= 0L || max < min) continue
            if (min == max) {
                if (min in 8000L..768000L) rates += min.toInt()
            } else {
                for (std in STANDARD_SAMPLE_RATES) {
                    if (std.toLong() in min..max) rates += std
                }
            }
        }
        return rates.distinct().sorted()
    }

    fun selectBestSampleRate(
        desiredRate: Int,
        supportedRates: List<Int>,
        maxRateByBandwidth: Int = Int.MAX_VALUE,
    ): Int {
        if (supportedRates.isEmpty()) {
            return if (maxRateByBandwidth < desiredRate && maxRateByBandwidth > 0) maxRateByBandwidth else desiredRate
        }
        val candidates = supportedRates.filter { it <= maxRateByBandwidth }.sorted()
        if (candidates.isEmpty()) {
            return supportedRates.minOrNull() ?: desiredRate
        }
        if (desiredRate in candidates) return desiredRate

        val is44Family = desiredRate % 11025 == 0
        val sameFamily = candidates.filter { r ->
            if (is44Family) r % 11025 == 0 else r % 8000 == 0
        }
        if (sameFamily.isNotEmpty()) {
            val integerUp = sameFamily.firstOrNull { it >= desiredRate && it % desiredRate == 0 }
            if (integerUp != null) return integerUp
            val nearestFamilyUp = sameFamily.firstOrNull { it >= desiredRate }
            if (nearestFamilyUp != null) return nearestFamilyUp
            return sameFamily.last()
        }

        return candidates.firstOrNull { it >= desiredRate } ?: candidates.last()
    }

    private fun parseFeatureUnit(raw: ByteArray, offset: Int, bLength: Int, isUac1: Boolean): UsbFeatureUnitInfo? {
        if (!isUac1) {
            // UAC 2.0 Feature Unit: [3]=bUnitID, [4]=bSourceID, [5..8]=bmaControls(0) (4 bytes/ch), ..., [len-1]=iFeature
            if (bLength < 10) return null
            val unitId = raw[offset + 3].toInt() and 0xFF
            val sourceId = raw[offset + 4].toInt() and 0xFF
            val ctrl0 = raw[offset + 5].toInt() and 0xFF
            val masterMute = (ctrl0 and 0x03) == 0x03
            val masterVol = (ctrl0 and 0x0C) == 0x0C
            val chSlots = ((bLength - 6) / 4 - 1).coerceAtLeast(0)
            var chVolCount = 0
            for (ch in 1..chSlots) {
                val pos = offset + 5 + ch * 4
                if (pos < offset + bLength) {
                    val chCtrl = raw[pos].toInt() and 0xFF
                    if ((chCtrl and 0x0C) == 0x0C) chVolCount++
                }
            }
            return UsbFeatureUnitInfo(unitId, sourceId, masterMute, masterVol, chVolCount)
        } else {
            // UAC 1.0 Feature Unit: [3]=bUnitID, [4]=bSourceID, [5]=bControlSize, [6..]=bmaControls(0..)
            if (bLength < 8) return null
            val unitId = raw[offset + 3].toInt() and 0xFF
            val sourceId = raw[offset + 4].toInt() and 0xFF
            val ctrlSize = (raw[offset + 5].toInt() and 0xFF).coerceAtLeast(1)
            val ctrl0 = raw[offset + 6].toInt() and 0xFF
            val masterMute = (ctrl0 and 0x01) != 0
            val masterVol = (ctrl0 and 0x02) != 0
            val chSlots = ((bLength - 7) / ctrlSize - 1).coerceAtLeast(0)
            var chVolCount = 0
            for (ch in 1..chSlots) {
                val pos = offset + 6 + ch * ctrlSize
                if (pos < offset + bLength) {
                    val chCtrl = raw[pos].toInt() and 0xFF
                    if ((chCtrl and 0x02) != 0) chVolCount++
                }
            }
            return UsbFeatureUnitInfo(unitId, sourceId, masterMute, masterVol, chVolCount)
        }
    }

    private fun resolvePlaybackFeatureUnit(
        featureUnits: List<UsbFeatureUnitInfo>,
        outputTerminals: List<OutputTerminal>,
        unitUpstream: Map<Int, List<Int>>,
    ): UsbFeatureUnitInfo? {
        if (featureUnits.isEmpty()) return null
        val fuById = featureUnits.associateBy { it.unitId }
        val playbackTerminals = outputTerminals.filter { it.terminalType != TERMINAL_USB_STREAMING }
        for (ot in playbackTerminals) {
            val visited = HashSet<Int>()
            val queue = ArrayDeque<Int>()
            queue.add(ot.sourceId)
            while (queue.isNotEmpty()) {
                val id = queue.removeFirst()
                if (!visited.add(id)) continue
                val fu = fuById[id]
                if (fu != null && fu.supportsAnyVolume) return fu
                unitUpstream[id]?.forEach(queue::addLast)
            }
        }
        return featureUnits.firstOrNull { it.supportsAnyVolume }
    }

    fun selectBestFormat(
        formats: List<UsbAltFormat>,
        preferredBitDepth: Int,
        preferredChannels: Int = 2,
    ): UsbAltFormat {
        val channelCandidates = formats.filter { it.channels == preferredChannels }
            .ifEmpty { formats.filter { it.channels == 2 } }
            .ifEmpty { formats }
        if (channelCandidates.isEmpty()) {
            return UsbAltFormat(altSetting = 1, channels = 2, subslotBytes = 2, bitResolution = 16)
        }
        return channelCandidates
            .filter { it.bitResolution == preferredBitDepth }
            .maxByOrNull { it.subslotBytes }
            ?: channelCandidates
                .filter { it.bitResolution > preferredBitDepth }
                .minWithOrNull(compareBy<UsbAltFormat> { it.bitResolution }.thenBy { it.subslotBytes })
            ?: channelCandidates.maxWithOrNull(compareBy<UsbAltFormat> { it.bitResolution }.thenBy { it.subslotBytes })!!
    }
}

sealed interface UsbExclusiveStatus {
    data object Disabled : UsbExclusiveStatus
    data object NoDevice : UsbExclusiveStatus
    data class NeedsPermission(val deviceName: String) : UsbExclusiveStatus
    data class Ready(val deviceName: String) : UsbExclusiveStatus
    data class Active(
        val deviceName: String,
        val sampleRate: Int,
        val bitDepth: Int,
        val hardwareVolume: Boolean = false,
        val bitPerfect: Boolean = false,
        val volumeMode: UsbVolumeMode = UsbVolumeMode.AUTO,
        val deviceKey: String = "",
    ) : UsbExclusiveStatus
    data class Fallback(val deviceName: String, val reason: String) : UsbExclusiveStatus
}
