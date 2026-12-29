package btm.m.auraplayer.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.LAUNCHER_SHORTCUT_SETTINGS_ROUTE
import btm.m.auraplayer.data.CUSTOM_HAPTIC_STRENGTH_TENTHS_RANGE
import btm.m.auraplayer.data.DEFAULT_HAPTIC_STRENGTH_TENTHS
import btm.m.auraplayer.data.HapticStrength
import kotlin.math.roundToInt

@Composable
internal fun OtherSettingsPage(
    model: AuraViewModel,
    padding: PaddingValues,
    open: (String) -> Unit,
    onEnterOobe: () -> Unit,
) {
    val settings = model.settings.value
    val view = LocalView.current
    val strengths = HapticStrength.entries
    val hapticTitle = tr("haptic_strength", "触感强度")
    val listState = rememberLazyListState()
    HandleSettingsHighlightScroll(listState) { targetId ->
        when (targetId) {
            "listenbrainz", "backup_restore" -> 0
            "aura_beat_lab" -> 1
            "enter_oobe" -> 2
            else -> null
        }
    }

    LazyColumn(
        modifier = pageContentModifier(),
        state = listState,
        contentPadding = padding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item("general") {
            Group(tr("other_general", "常规")) {
                Preference(launcherShortcutSettingsTitle()) { open(LAUNCHER_SHORTCUT_SETTINGS_ROUTE) }
                SettingsHighlightItem("listenbrainz") {
                    Preference(
                        title = tr("listenbrainz", "ListenBrainz"),
                        summary = tr("listenbrainz_summary", "将本地、网易云、QQ 音乐等播放记录提交到 ListenBrainz，不影响网易云官方上报"),
                    ) { open("listenbrainz") }
                }
                SettingsHighlightItem("backup_restore") {
                    Preference(
                        title = tr("backup_restore", "备份与恢复"),
                        summary = tr("backup_restore_entry_summary", "按模块一键导出或恢复本地歌单、音效预设、歌词收藏、听歌档案与外观设置（不含账号凭证）"),
                    ) { open("backup_restore") }
                }
                Preference(tr("performance_monitor", "性能监控")) { open("performance_monitor") }
                SettingsHighlightItem("app_logs") {
                    Preference(tr("app_logs", "运行日志")) { open("app_logs") }
                }
                SettingsHighlightItem("haptic_strength") {
                    GlassDropdownPreference(
                        title = hapticTitle,
                        items = strengths.map { it.label() },
                        selectedIndex = settings.hapticStrength.ordinal,
                        backdrop = LocalToolbarBackdrop.current,
                    ) { index ->
                        model.updateSettings { it.copy(hapticStrength = strengths[index]) }
                        view.performAuraHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    }
                }
                if (settings.hapticStrength == HapticStrength.CUSTOM) {
                    val range = CUSTOM_HAPTIC_STRENGTH_TENTHS_RANGE
                    val multiplier = settings.customHapticStrengthTenths / 10f
                    EditableSliderPreference(
                        value = multiplier,
                        onValueChange = { value ->
                            val tenths = (value * 10).roundToInt()
                            if (tenths != model.settings.value.customHapticStrengthTenths) {
                                model.updateSettings { it.copy(customHapticStrengthTenths = tenths) }
                            }
                        },
                        onValueChangeFinished = {
                            view.performAuraHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        },
                        title = tr("haptic_custom_strength", "自定义强度"),
                        valueText = tr("haptic_strength_multiplier", "%1\$.1fx").format(multiplier),
                        valueRange = range.first / 10f..range.last / 10f,
                        steps = range.last - range.first - 1,
                        defaultValue = DEFAULT_HAPTIC_STRENGTH_TENTHS / 10f,
                    )
                }
            }
        }
        item("playground") {
            Group(tr("other_playground", "趣味体验")) {
                SettingsHighlightItem("aura_beat_lab") {
                    Preference(
                        tr("beat_lab_title", "律动实验室"),
                        tr("beat_lab_subtitle", "音符捕手 · 拍速雷达 · 今日乐签"),
                    ) { open("aura_beat_lab") }
                }
            }
        }
        item("previews") {
            Group(tr("other_interface_previews", "界面预览")) {
                Preference(tr("interface_elements", "界面元素")) { open("interface_elements") }
                Preference(tr("icon_catalog", "图标")) { open("icon_catalog") }
                SettingsHighlightItem("enter_oobe") {
                    Preference(tr("enter_oobe", "进入首次启动引导"), onClick = onEnterOobe)
                }
            }
        }
    }
}

private fun HapticStrength.label(): String = when (this) {
    HapticStrength.OFF -> tr("haptic_off", "关闭")
    HapticStrength.VERY_LIGHT -> tr("haptic_very_light", "极弱")
    HapticStrength.LIGHT -> tr("haptic_light", "弱")
    HapticStrength.DEFAULT -> tr("default", "默认")
    HapticStrength.STRONG -> tr("haptic_strong", "强")
    HapticStrength.VERY_STRONG -> tr("haptic_very_strong", "极强")
    HapticStrength.CUSTOM -> tr("custom", "自定义")
}
