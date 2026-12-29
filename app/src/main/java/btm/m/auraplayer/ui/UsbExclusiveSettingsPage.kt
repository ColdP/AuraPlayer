// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.audio.usb.UsbAudioDevice
import btm.m.auraplayer.audio.usb.UsbAudioDeviceSummary
import btm.m.auraplayer.audio.usb.UsbBitDepthMode
import btm.m.auraplayer.audio.usb.UsbExclusiveStatus
import btm.m.auraplayer.audio.usb.UsbSampleRateMode
import btm.m.auraplayer.audio.usb.UsbVolumeMode
import btm.m.auraplayer.audio.usb.UsbVolumeRange
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
internal fun UsbExclusiveSettingsPage(padding: PaddingValues) {
    val context = LocalContext.current
    val app = context.applicationContext as AuraApplication
    val store = app.effects
    val state by store.state.collectAsState()
    val usbStatus by store.usbStatus.collectAsState()
    val telemetry by store.usbTelemetry.collectAsState()
    val usbManager = remember(context) { UsbAudioDevice.getInstance(context) }

    var connectedDevices by remember { mutableStateOf<List<UsbAudioDeviceSummary>>(emptyList()) }

    fun refreshDevices() {
        connectedDevices = usbManager.listUsbAudioDevices()
        store.refreshUsbStatus()
    }

    DisposableEffect(context, state.usbExclusive, state.usbPreferredDeviceKey) {
        refreshDevices()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                refreshDevices()
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    LaunchedEffect(state.usbExclusive) {
        while (state.usbExclusive) {
            connectedDevices = usbManager.listUsbAudioDevices()
            delay(1000L)
        }
    }

    val listState = rememberLazyListState()
    HandleSettingsHighlightScroll(listState) { targetId ->
        when (targetId) {
            "audio_usb_exclusive", "audio_usb_diagnostics" -> 0
            "audio_usb_device", "audio_usb_pause_on_detach" -> 1
            "audio_usb_bit_perfect", "audio_usb_signal" -> 2
            "audio_usb_volume_mode", "audio_usb_safe_cap", "audio_usb_volume_steps" -> 3
            "audio_usb_hud" -> 4
            else -> null
        }
    }

    val usbStatusSummary = formatUsbStatusSummary(usbStatus)

    LazyColumn(
        pageContentModifier(),
        state = listState,
        contentPadding = padding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "usb_status") {
            Group(tr("audio_usb_group_status", "设备状态与实时诊断")) {
                SettingsHighlightItem("audio_usb_exclusive") {
                    SwitchPreference(
                        title = tr("audio_usb_exclusive", "USB 独占输出"),
                        summary = usbStatusSummary,
                        checked = state.usbExclusive,
                    ) { enabled ->
                        store.audio(usbExclusive = enabled)
                        if (enabled) {
                            val dac = usbManager.findUsbAudioDevice(state.usbPreferredDeviceKey)
                            if (dac != null && !usbManager.hasPermission(dac)) {
                                usbManager.requestPermission(dac) { refreshDevices() }
                            } else {
                                refreshDevices()
                            }
                        } else {
                            refreshDevices()
                        }
                    }
                }
                if (usbStatus is UsbExclusiveStatus.NeedsPermission) {
                    val pendingName = (usbStatus as UsbExclusiveStatus.NeedsPermission).deviceName
                    Preference(
                        title = tr("audio_usb_grant_permission", "授予 USB 访问权限"),
                        summary = tr("audio_usb_grant_permission_summary", "点击为 %s 申请 USB 独占访问权限").format(pendingName),
                    ) {
                        val dac = usbManager.findUsbAudioDevice(state.usbPreferredDeviceKey)
                        if (dac != null) {
                            usbManager.requestPermission(dac) { refreshDevices() }
                        } else {
                            refreshDevices()
                        }
                    }
                }
                Preference(
                    title = tr("audio_usb_rescan", "重新扫描并连接 DAC"),
                    summary = if (connectedDevices.isEmpty()) {
                        tr("audio_usb_rescan_empty", "当前未检测到支持音频输出的 USB DAC")
                    } else {
                        tr("audio_usb_rescan_count", "已检测到 %d 台 USB 音频设备 · 点击刷新").format(connectedDevices.size)
                    },
                ) {
                    val dac = usbManager.findUsbAudioDevice(state.usbPreferredDeviceKey)
                    if (state.usbExclusive && dac != null && !usbManager.hasPermission(dac)) {
                        usbManager.requestPermission(dac) { refreshDevices() }
                    } else {
                        refreshDevices()
                    }
                }
                if (telemetry.connected) {
                    SettingsHighlightItem("audio_usb_diagnostics") {
                        val proto = if (telemetry.isUac1) "UAC 1.0" else "UAC 2.0"
                        val devLine = buildString {
                            append(telemetry.deviceKey.ifBlank { "—" })
                            if (telemetry.manufacturer.isNotBlank()) {
                                append(" · ").append(telemetry.manufacturer)
                            }
                            append(" · ").append(proto)
                        }
                        Preference(
                            title = telemetry.deviceName.ifBlank { "USB DAC" },
                            summary = devLine,
                        ) {}
                    }
                    val ratesLabel = if (telemetry.supportedSampleRates.isNotEmpty()) {
                        telemetry.supportedSampleRates.joinToString(" / ") { formatRateKhz(it) }
                    } else {
                        tr("audio_usb_diag_rates_unknown", "按端点协商")
                    }
                    val altsLabel = if (telemetry.altFormats.isNotEmpty()) {
                        telemetry.altFormats
                            .map { "${it.bitResolution}bit/${it.channels}ch" }
                            .distinct()
                            .joinToString(" · ")
                    } else "—"
                    val hwVolLabel = if (telemetry.supportsHardwareVolume) {
                        String.format(Locale.US, "%.1f ~ %.1f dB", telemetry.volumeRangeMinDb, telemetry.volumeRangeMaxDb)
                    } else {
                        tr("audio_usb_diag_hw_vol_none", "不支持（使用高精度软件衰减）")
                    }
                    Preference(
                        title = tr("audio_usb_diag_caps", "硬件规格"),
                        summary = "$ratesLabel\n$altsLabel · ${tr("audio_usb_diag_hw_vol", "硬件音量")}: $hwVolLabel",
                    ) {}
                    if (telemetry.active) {
                        val pathLabel = if (telemetry.bitPerfect) {
                            tr("audio_usb_diag_path_bit_perfect", "Bit-Perfect 源码直通")
                        } else {
                            tr("audio_usb_diag_path_dsp", "DSP 独占输出")
                        }
                        val srcLabel = if (telemetry.sourceSampleRate > 0) formatRateKhz(telemetry.sourceSampleRate) else "—"
                        val outLabel = if (telemetry.sampleRate > 0) formatRateKhz(telemetry.sampleRate) else "—"
                        Preference(
                            title = tr("audio_usb_diag_signal", "实时信号链路"),
                            summary = "$pathLabel · $srcLabel → $outLabel · ${telemetry.bitDepth} bit / ${telemetry.channels} ch · ${telemetry.bufferMs} ms",
                        ) {}
                        val clockSummary = if (telemetry.feedbackActive && telemetry.measuredClockHz > 0.0) {
                            val driftSign = if (telemetry.clockDriftPpm >= 0) "+" else ""
                            String.format(
                                Locale.US,
                                "%s · %.1f Hz (%s%.1f ppm)",
                                tr("audio_usb_diag_clock_locked", "异步反馈已锁定"),
                                telemetry.measuredClockHz,
                                driftSign,
                                telemetry.clockDriftPpm,
                            )
                        } else if (!telemetry.supportsAsyncFeedback) {
                            tr("audio_usb_diag_clock_sync", "端点无异步反馈通道（使用标称时钟）")
                        } else {
                            tr("audio_usb_diag_clock_nominal", "已切换为标称时钟模式")
                        }
                        val xruns = telemetry.reapTimeouts + telemetry.droppedBuffers
                        Preference(
                            title = tr("audio_usb_diag_health", "时钟与传输健康"),
                            summary = "$clockSummary\nURB ${telemetry.urbsInFlight} / ${telemetry.urbsSubmitted} · XRun $xruns (超时 ${telemetry.reapTimeouts} / 丢帧 ${telemetry.droppedBuffers})",
                        ) {}
                    }
                }
            }
        }

        item(key = "usb_device") {
            Group(tr("audio_usb_group_device", "设备与热插拔")) {
                SettingsHighlightItem("audio_usb_device") {
                    val deviceKeys = buildList {
                        add("")
                        connectedDevices.forEach { if (it.deviceKey !in this) add(it.deviceKey) }
                        if (state.usbPreferredDeviceKey.isNotBlank() && state.usbPreferredDeviceKey !in this) {
                            add(state.usbPreferredDeviceKey)
                        }
                    }
                    val deviceLabels = deviceKeys.map { key ->
                        if (key.isEmpty()) {
                            tr("audio_usb_preferred_auto", "自动选择（首个可用 DAC）")
                        } else {
                            val match = connectedDevices.firstOrNull { it.deviceKey == key }
                            if (match != null) {
                                "${match.name} ($key)"
                            } else {
                                "$key (${tr("audio_usb_device_offline", "未连接")})"
                            }
                        }
                    }
                    GlassDropdownPreference(
                        title = tr("audio_usb_preferred_device", "首选 USB DAC"),
                        items = deviceLabels,
                        selectedIndex = deviceKeys.indexOf(state.usbPreferredDeviceKey).coerceAtLeast(0),
                        backdrop = LocalToolbarBackdrop.current,
                    ) { index ->
                        store.audio(usbPreferredDeviceKey = deviceKeys[index])
                    }
                }
                SettingsHighlightItem("audio_usb_pause_on_detach") {
                    SwitchPreference(
                        title = tr("audio_usb_pause_on_detach", "拔出 USB DAC 时自动暂停"),
                        summary = tr("audio_usb_pause_on_detach_summary", "断开外接解码耳放时立即暂停播放，避免扬声器突然外放"),
                        checked = state.usbPauseOnDetach,
                    ) { store.audio(usbPauseOnDetach = it) }
                }
            }
        }

        item(key = "usb_signal") {
            Group(tr("audio_usb_group_signal", "信号链路与输出调校")) {
                SettingsHighlightItem("audio_usb_bit_perfect") {
                    SwitchPreference(
                        title = tr("audio_usb_bit_perfect", "Bit-Perfect 源码直通"),
                        summary = tr("audio_usb_bit_perfect_summary", "跳过均衡器、ReplayGain、重采样与静音跳过，原始整数 PCM 比特精确直出 DAC"),
                        checked = state.usbBitPerfect,
                        enabled = !state.usbLockFixedFormat,
                    ) { store.audio(usbBitPerfect = it) }
                }
                SettingsHighlightItem("audio_usb_signal") {
                    val rateModes = UsbSampleRateMode.entries
                    val rateLabels = listOf(
                        tr("audio_usb_rate_auto", "跟随音源原生采样率"),
                        "48 kHz",
                        "96 kHz",
                        "192 kHz",
                        tr("audio_usb_rate_max", "DAC 最高支持采样率"),
                    )
                    GlassDropdownPreference(
                        title = tr("audio_usb_sample_rate", "目标输出采样率"),
                        items = rateLabels,
                        selectedIndex = rateModes.indexOf(state.usbSampleRateMode).coerceAtLeast(0),
                        enabled = !state.usbBitPerfect && !state.usbLockFixedFormat,
                        backdrop = LocalToolbarBackdrop.current,
                    ) { index ->
                        store.audio(usbSampleRateMode = rateModes[index])
                    }
                }
                val depthModes = UsbBitDepthMode.entries
                val depthLabels = listOf(
                    tr("audio_usb_depth_auto", "自动（匹配 DAC 最高精度）"),
                    "16 bit",
                    "24 bit",
                    "32 bit",
                )
                GlassDropdownPreference(
                    title = tr("audio_usb_bit_depth", "输出位深偏好"),
                    items = depthLabels,
                    selectedIndex = depthModes.indexOf(state.usbBitDepthMode).coerceAtLeast(0),
                    enabled = !state.usbLockFixedFormat,
                    backdrop = LocalToolbarBackdrop.current,
                ) { index ->
                    store.audio(usbBitDepthMode = depthModes[index])
                }
                SwitchPreference(
                    title = tr("audio_usb_lock_format", "锁定固定采样率/位深"),
                    summary = tr("audio_usb_lock_format_summary", "兼容模式：固定以 48 kHz / 16 bit 输出，改善部分 DAC 切歌爆音或无声问题"),
                    checked = state.usbLockFixedFormat,
                ) { locked ->
                    store.audio(usbLockFixedFormat = locked)
                }
                val bufferOptions = listOf(20, 40, 100, 200)
                val bufferLabels = listOf(
                    tr("audio_usb_buffer_ultra_low", "超低延迟 (20 ms)"),
                    tr("audio_usb_buffer_low", "低延迟 (40 ms)"),
                    tr("audio_usb_buffer_balanced", "均衡 (100 ms)"),
                    tr("audio_usb_buffer_stable", "高稳定 (200 ms)"),
                )
                GlassDropdownPreference(
                    title = tr("audio_usb_buffer_size", "USB 缓冲区大小"),
                    items = bufferLabels,
                    selectedIndex = bufferOptions.indexOf(state.usbBufferMs).coerceAtLeast(2),
                    backdrop = LocalToolbarBackdrop.current,
                ) { index ->
                    store.audio(usbBufferMs = bufferOptions[index])
                }
                SwitchPreference(
                    title = tr("audio_usb_async_feedback", "异步时钟反馈同步"),
                    summary = tr("audio_usb_async_feedback_summary", "使用 DAC 硬件反馈端点校准发包速率以降低抖动；遇兼容性问题可关闭"),
                    checked = state.usbAsyncFeedback,
                ) { store.audio(usbAsyncFeedback = it) }
                SwitchPreference(
                    title = tr("audio_usb_anti_pop", "防爆音平滑启停"),
                    summary = tr("audio_usb_anti_pop_summary", "在启动与切歌跳转边界施加约 6 ms 平滑淡入，抑制部分 DAC 继电器爆音"),
                    checked = state.usbAntiPop,
                ) { store.audio(usbAntiPop = it) }
            }
        }

        item(key = "usb_volume") {
            Group(tr("audio_usb_group_volume", "音量控制与听觉保护")) {
                SettingsHighlightItem("audio_usb_volume_mode") {
                    val volModes = UsbVolumeMode.entries
                    val volModeLabels = listOf(
                        tr("audio_usb_vol_mode_auto", "自动（优先硬件音量）"),
                        tr("audio_usb_vol_mode_software", "高精度软件音量（TPDF 抖动）"),
                        tr("audio_usb_vol_mode_fixed_max", "固定 100% 电平输出（Line-Out）"),
                    )
                    GlassDropdownPreference(
                        title = tr("audio_usb_volume_mode", "音量控制模式"),
                        items = volModeLabels,
                        selectedIndex = volModes.indexOf(state.usbVolumeMode).coerceAtLeast(0),
                        backdrop = LocalToolbarBackdrop.current,
                    ) { index ->
                        store.audio(usbVolumeMode = volModes[index])
                    }
                }
                val isFixedMax = state.usbVolumeMode == UsbVolumeMode.FIXED_MAX
                val pct = (state.usbVolume * 100f).roundToInt()
                val volValueText = when {
                    isFixedMax -> "100% (0 dB)"
                    state.usbVolumeMode == UsbVolumeMode.AUTO && telemetry.supportsHardwareVolume && telemetry.volumeRangeMaxDb > telemetry.volumeRangeMinDb -> {
                        val vr = UsbVolumeRange(
                            minDb256 = (telemetry.volumeRangeMinDb * 256f).roundToInt(),
                            maxDb256 = (telemetry.volumeRangeMaxDb * 256f).roundToInt(),
                            resDb256 = (telemetry.volumeRangeResDb * 256f).roundToInt().coerceAtLeast(1),
                        )
                        "$pct% (${vr.formatDb(state.usbVolume)})"
                    }
                    else -> "$pct%"
                }
                SliderPreference(
                    title = tr("audio_usb_volume_level", "USB 输出音量"),
                    value = if (isFixedMax) 100f else state.usbVolume * 100f,
                    range = 0f..100f,
                    valueText = volValueText,
                    enabled = !isFixedMax,
                    steps = 99,
                    defaultValue = 30f,
                ) { value ->
                    store.setUsbVolume(value / 100f, showHud = false)
                }
                SettingsHighlightItem("audio_usb_volume_steps") {
                    val stepOptions = listOf(15, 25, 50, 100)
                    val stepLabels = stepOptions.map { tr("audio_usb_volume_steps_item", "%d 级").format(it) }
                    GlassDropdownPreference(
                        title = tr("audio_usb_volume_steps", "音量键调节步进"),
                        items = stepLabels,
                        selectedIndex = stepOptions.indexOf(state.usbVolumeSteps).coerceAtLeast(1),
                        enabled = !isFixedMax,
                        backdrop = LocalToolbarBackdrop.current,
                    ) { index ->
                        store.audio(usbVolumeSteps = stepOptions[index])
                    }
                }
                SettingsHighlightItem("audio_usb_safe_cap") {
                    val capOptions = listOf(1.0f, 0.20f, 0.30f, 0.40f, 0.50f, 0.60f)
                    val capLabels = capOptions.map { cap ->
                        if (cap >= 0.99f) tr("audio_usb_safe_cap_off", "关闭")
                        else "${(cap * 100f).roundToInt()}%"
                    }
                    val selectedCapIdx = capOptions.indexOfFirst { abs(it - state.usbSafeVolumeCap) < 0.02f }.coerceAtLeast(0)
                    GlassDropdownPreference(
                        title = tr("audio_usb_safe_cap", "接入安全音量上限"),
                        items = capLabels,
                        selectedIndex = selectedCapIdx,
                        enabled = !isFixedMax,
                        backdrop = LocalToolbarBackdrop.current,
                    ) { index ->
                        store.audio(usbSafeVolumeCap = capOptions[index])
                    }
                }
                SwitchPreference(
                    title = tr("audio_usb_remember_volume", "按设备记住独立音量"),
                    summary = tr("audio_usb_remember_volume_summary", "根据 DAC 型号 (VID:PID) 自动记忆并恢复各自的常用音量"),
                    checked = state.usbRememberDeviceVolume,
                ) { store.audio(usbRememberDeviceVolume = it) }
            }
        }

        item(key = "usb_hud") {
            Group(tr("audio_usb_group_hud", "悬浮音量条 HUD 外观")) {
                SettingsHighlightItem("audio_usb_hud") {
                    SwitchPreference(
                        title = tr("audio_usb_volume_show_percent", "显示音量百分比数值"),
                        summary = tr("audio_usb_volume_show_percent_summary", "展开音量条时在顶部显示当前音量百分比或 0 dB 标识"),
                        checked = state.usbVolumeShowPercent,
                    ) {
                        store.audio(usbVolumeShowPercent = it)
                        store.previewUsbVolumeHud()
                    }
                }
                SwitchPreference(
                    title = tr("audio_usb_volume_collapse", "连续按压收起为细音量条"),
                    summary = tr("audio_usb_volume_collapse_summary", "连续按下音量键时，音量条自动收起为侧边细条"),
                    checked = state.usbVolumeCollapseOnRepeat,
                ) { collapse ->
                    store.audio(usbVolumeCollapseOnRepeat = collapse)
                }
                val usbPositionValues = listOf("left", "right")
                val usbPositionLabels = listOf(
                    tr("audio_usb_volume_pos_left", "左侧"),
                    tr("audio_usb_volume_pos_right", "右侧"),
                )
                GlassDropdownPreference(
                    title = tr("audio_usb_volume_position", "音量条显示位置"),
                    items = usbPositionLabels,
                    selectedIndex = usbPositionValues.indexOf(state.usbVolumePosition).coerceAtLeast(1),
                    backdrop = LocalToolbarBackdrop.current,
                ) { index ->
                    store.audio(usbVolumePosition = usbPositionValues[index])
                    store.previewUsbVolumeHud()
                }
                SliderPreference(
                    title = tr("audio_usb_volume_offset_y", "音量条垂直偏移"),
                    value = state.usbVolumeOffsetY.toFloat(),
                    range = -64f..96f,
                    valueText = "${state.usbVolumeOffsetY} dp",
                    steps = 159,
                    defaultValue = 0f,
                    centerValue = 0f,
                ) { value ->
                    store.audio(usbVolumeOffsetY = value.roundToInt())
                    store.previewUsbVolumeHud()
                }
                SliderPreference(
                    title = tr("audio_usb_volume_offset_x", "音量条水平偏移"),
                    value = state.usbVolumeOffsetX.toFloat(),
                    range = -32f..64f,
                    valueText = "${state.usbVolumeOffsetX} dp",
                    steps = 95,
                    defaultValue = 0f,
                    centerValue = 0f,
                ) { value ->
                    store.audio(usbVolumeOffsetX = value.roundToInt())
                    store.previewUsbVolumeHud()
                }
                SliderPreference(
                    title = tr("audio_usb_volume_height_scale", "音量条高度缩放"),
                    value = state.usbVolumeHeightScale.toFloat(),
                    range = -100f..100f,
                    valueText = "${state.usbVolumeHeightScale}%",
                    steps = 199,
                    defaultValue = 0f,
                    centerValue = 0f,
                ) { value ->
                    store.audio(usbVolumeHeightScale = value.roundToInt())
                    store.previewUsbVolumeHud()
                }
                SliderPreference(
                    title = tr("audio_usb_volume_width_scale", "音量条宽度缩放"),
                    value = state.usbVolumeWidthScale.toFloat(),
                    range = -100f..100f,
                    valueText = "${state.usbVolumeWidthScale}%",
                    steps = 199,
                    defaultValue = 0f,
                    centerValue = 0f,
                ) { value ->
                    store.audio(usbVolumeWidthScale = value.roundToInt())
                    store.previewUsbVolumeHud()
                }
                Preference(
                    title = tr("audio_usb_volume_preview", "预览悬浮音量条"),
                    summary = tr("audio_usb_volume_preview_summary", "仅在 USB 独占输出激活播放时显示"),
                ) {
                    store.previewUsbVolumeHud()
                }
            }
        }
    }
}

private fun formatRateKhz(rateHz: Int): String =
    if (rateHz % 1000 == 0) "${rateHz / 1000} kHz" else String.format(Locale.US, "%.1f kHz", rateHz / 1000.0)

private fun formatUsbStatusSummary(status: UsbExclusiveStatus): String = when (status) {
    UsbExclusiveStatus.Disabled -> tr("audio_usb_exclusive_summary", "绕过系统混音器与重采样，将 PCM 音频直通输出至外接 USB DAC")
    UsbExclusiveStatus.NoDevice -> tr("audio_usb_exclusive_waiting", "已开启 · 未检测到外接 USB DAC 时自动回退至系统输出")
    is UsbExclusiveStatus.NeedsPermission -> tr("audio_usb_exclusive_need_permission", "检测到 %s · 需要授予 USB 访问权限").format(status.deviceName)
    is UsbExclusiveStatus.Ready -> tr("audio_usb_exclusive_ready", "已就绪 · %s（播放时自动独占输出）").format(status.deviceName)
    is UsbExclusiveStatus.Active -> {
        val rateLabel = formatRateKhz(status.sampleRate)
        if (status.bitPerfect) {
            tr("audio_usb_exclusive_active_bit_perfect", "Bit-Perfect 直通 · %s（%s · %d bit）").format(status.deviceName, rateLabel, status.bitDepth)
        } else {
            tr("audio_usb_exclusive_active", "独占输出中 · %s（%s · %d bit）").format(status.deviceName, rateLabel, status.bitDepth)
        }
    }
    is UsbExclusiveStatus.Fallback -> tr("audio_usb_exclusive_fallback", "%s 当前采样率或接口暂不兼容，已回退系统输出").format(status.deviceName)
}
