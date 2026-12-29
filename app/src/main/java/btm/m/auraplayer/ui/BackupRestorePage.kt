// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.data.AppBackupManager
import btm.m.auraplayer.data.BackupInspection
import btm.m.auraplayer.data.BackupModule
import btm.m.auraplayer.data.BackupModuleStat
import btm.m.auraplayer.data.BackupRestoreMode
import btm.m.auraplayer.data.LibraryHealthEngine
import btm.m.auraplayer.data.LiveDataSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import ui.feice.mochi.basic.MochiActivityIndicator
import ui.feice.mochi.basic.MochiButton
import ui.feice.mochi.basic.MochiButtonStyle
import ui.feice.mochi.basic.MochiChip
import ui.feice.mochi.basic.MochiChipGroup
import ui.feice.mochi.basic.Text as MochiText
import java.text.DateFormat
import java.util.Date

@Composable
internal fun BackupRestorePage(
    model: AuraViewModel,
    padding: PaddingValues,
) {
    val context = LocalContext.current
    val app = context.applicationContext as AuraApplication
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    var liveSummary by remember { mutableStateOf(AppBackupManager.inspectLiveSummary(app)) }
    var exportSelection by remember { mutableStateOf(BackupModule.entries.toSet()) }
    var exporting by remember { mutableStateOf(false) }

    var inspecting by remember { mutableStateOf(false) }
    var inspection by remember { mutableStateOf<BackupInspection?>(null) }
    var restoreSelection by remember { mutableStateOf<Set<BackupModule>>(emptySet()) }
    var restoreMode by remember { mutableStateOf(BackupRestoreMode.MERGE) }
    var showRestoreConfirm by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf(false) }

    fun toast(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val modules = exportSelection
        if (modules.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            exporting = true
            try {
                val bytes = AppBackupManager.exportBackup(app, uri, modules)
                view.performAuraHapticFeedback(HapticFeedbackConstants.CONFIRM)
                toast(
                    tr("backup_export_success", "已导出 %d 个模块（%s）")
                        .format(modules.size, LibraryHealthEngine.formatFileSize(bytes)),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toast(tr("backup_export_failed", "导出备份失败，请检查存储权限后重试"))
            } finally {
                exporting = false
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            inspecting = true
            try {
                val parsed = AppBackupManager.inspectBackupFile(context, uri)
                inspection = parsed
                restoreSelection = parsed.availableModules
                view.performAuraHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                inspection = null
                restoreSelection = emptySet()
                toast(tr("backup_invalid_file", "无法识别该备份文件，请选择 Aura Player 导出的备份"))
            } finally {
                inspecting = false
            }
        }
    }

    val allModulesSelected = exportSelection.size == BackupModule.entries.size

    AuraMochiTheme {
        LazyColumn(
            modifier = pageContentModifier(),
            state = listState,
            contentPadding = padding,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item("export") {
                Group(tr("backup_export_section", "导出备份")) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = tr(
                                    "backup_privacy_note",
                                    "备份仅保存在你选择的位置，不会包含网易云/QQ 账号 Cookie、Token、ListenBrainz 令牌或大模型 API 密钥。",
                                ),
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        BackupModule.entries.forEachIndexed { index, module ->
                            if (index > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    color = MiuixTheme.colorScheme.dividerLine.copy(alpha = 0.45f),
                                )
                            }
                            val checked = module in exportSelection
                            BackupModuleRow(
                                title = module.title(),
                                summary = module.liveSummary(liveSummary),
                                checked = checked,
                                enabled = !exporting && !restoring,
                                onToggle = {
                                    exportSelection = if (checked) exportSelection - module else exportSelection + module
                                    view.performAuraHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                },
                            )
                        }
                        Column(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                MochiButton(
                                    onClick = {
                                        exportSelection = if (allModulesSelected) emptySet() else BackupModule.entries.toSet()
                                    },
                                    enabled = !exporting && !restoring,
                                    style = MochiButtonStyle.Tonal,
                                    modifier = Modifier.weight(0.9f),
                                ) {
                                    MochiText(
                                        if (allModulesSelected) tr("library_health_clear_selection", "取消全选")
                                        else tr("select_all", "全选"),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                MochiButton(
                                    onClick = {
                                        if (exportSelection.isEmpty()) {
                                            toast(tr("backup_select_module_hint", "请至少选择一个模块"))
                                        } else {
                                            exportLauncher.launch(AppBackupManager.defaultBackupFileName())
                                        }
                                    },
                                    enabled = !exporting && !restoring && exportSelection.isNotEmpty(),
                                    modifier = Modifier.weight(1.4f),
                                ) {
                                    if (exporting) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            MochiActivityIndicator(size = 16.dp, color = MiuixTheme.colorScheme.onPrimary)
                                            MochiText(tr("backup_exporting", "正在导出…"))
                                        }
                                    } else {
                                        MochiText(
                                            tr("backup_export_action", "导出备份 (%d)").format(exportSelection.size),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item("import") {
                Group(tr("backup_import_section", "导入与恢复")) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = tr(
                                "backup_import_summary",
                                "选择此前导出的备份文件，可先预览其中包含的模块与数据量，再决定智能合并或完全覆盖。",
                            ),
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        MochiButton(
                            onClick = {
                                importLauncher.launch(arrayOf("application/json", "application/octet-stream", "*/*"))
                            },
                            enabled = !inspecting && !exporting && !restoring,
                            style = MochiButtonStyle.Tonal,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            if (inspecting) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    MochiActivityIndicator(size = 16.dp, color = MiuixTheme.colorScheme.primary)
                                    MochiText(tr("backup_reading", "正在读取备份…"))
                                }
                            } else {
                                MochiText(tr("backup_choose_file", "选择备份文件"))
                            }
                        }
                    }
                }
            }

            item("preview") {
                BlurAnimatedVisibility(visible = inspection != null, label = "backup_preview") {
                    val parsed = inspection ?: return@BlurAnimatedVisibility
                    val scheme = MiuixTheme.colorScheme
                    SeamlessCard(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 24.dp,
                        insideMargin = PaddingValues(vertical = 12.dp),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier.padding(horizontal = 16.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = parsed.displayName,
                                        style = MiuixTheme.textStyles.body1,
                                        fontWeight = FontWeight.SemiBold,
                                        color = scheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (parsed.appVersion.isNotBlank()) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(scheme.primaryContainer)
                                                .padding(horizontal = 8.dp, vertical = 2.dp),
                                        ) {
                                            Text(
                                                text = "v${parsed.appVersion}",
                                                style = MiuixTheme.textStyles.footnote1,
                                                color = scheme.onPrimaryContainer,
                                            )
                                        }
                                    }
                                }
                                if (parsed.exportedAtMs > 0L) {
                                    val dateText = remember(parsed.exportedAtMs) {
                                        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                                            .format(Date(parsed.exportedAtMs))
                                    }
                                    Text(
                                        text = tr("backup_exported_at", "备份时间：%s").format(dateText),
                                        style = MiuixTheme.textStyles.footnote1,
                                        color = scheme.onSurfaceVariantSummary,
                                    )
                                }
                                MochiChipGroup(
                                    modifier = Modifier.fillMaxWidth().selectableGroup().padding(top = 4.dp),
                                ) {
                                    MochiChip(
                                        label = tr("backup_mode_merge", "智能合并"),
                                        selected = restoreMode == BackupRestoreMode.MERGE,
                                        onClick = { restoreMode = BackupRestoreMode.MERGE },
                                    )
                                    MochiChip(
                                        label = tr("backup_mode_overwrite", "完全覆盖"),
                                        selected = restoreMode == BackupRestoreMode.OVERWRITE,
                                        onClick = { restoreMode = BackupRestoreMode.OVERWRITE },
                                    )
                                }
                                Text(
                                    text = if (restoreMode == BackupRestoreMode.MERGE) {
                                        tr("backup_mode_merge_desc", "保留当前已有歌单、收藏、预设与听歌记录，仅补充备份中的新增条目。")
                                    } else {
                                        tr("backup_mode_overwrite_desc", "使用备份内容完全替换所选模块当前的本地数据。")
                                    },
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = scheme.onSurfaceVariantSummary,
                                )
                            }

                            Spacer(Modifier.size(8.dp))
                            parsed.availableModules.forEachIndexed { index, module ->
                                if (index > 0) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(horizontal = 16.dp),
                                        color = scheme.dividerLine.copy(alpha = 0.45f),
                                    )
                                }
                                val checked = module in restoreSelection
                                val stat = parsed.moduleStats[module]
                                BackupModuleRow(
                                    title = module.title(),
                                    summary = module.backupSummary(stat),
                                    checked = checked,
                                    enabled = !restoring,
                                    onToggle = {
                                        restoreSelection = if (checked) restoreSelection - module else restoreSelection + module
                                        view.performAuraHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    },
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                MochiButton(
                                    onClick = {
                                        inspection = null
                                        restoreSelection = emptySet()
                                    },
                                    enabled = !restoring,
                                    style = MochiButtonStyle.Tonal,
                                    modifier = Modifier.weight(0.8f),
                                ) {
                                    MochiText(tr("cancel", "取消"))
                                }
                                MochiButton(
                                    onClick = { showRestoreConfirm = true },
                                    enabled = !restoring && restoreSelection.isNotEmpty(),
                                    modifier = Modifier.weight(1.5f),
                                ) {
                                    if (restoring) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            MochiActivityIndicator(size = 16.dp, color = scheme.onPrimary)
                                            MochiText(tr("backup_restoring", "正在恢复…"))
                                        }
                                    } else {
                                        MochiText(
                                            tr("backup_restore_action", "恢复所选 (%d)").format(restoreSelection.size),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    WindowDialog(
        show = showRestoreConfirm && inspection != null,
        title = tr("backup_confirm_title", "确认恢复备份？"),
        summary = if (restoreMode == BackupRestoreMode.MERGE) {
            tr("backup_confirm_merge_summary", "将把所选 %d 个模块合并到当前本地数据中，并即时刷新界面配置。").format(restoreSelection.size)
        } else {
            tr("backup_confirm_overwrite_summary", "将用备份覆盖所选 %d 个模块当前的全部本地数据，此操作不可撤销。").format(restoreSelection.size)
        },
        onDismissRequest = { showRestoreConfirm = false },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GlassDialogButton(
                onClick = { showRestoreConfirm = false },
                modifier = Modifier.weight(1f),
            ) {
                Text(tr("cancel", "取消"))
            }
            GlassDialogButton(
                onClick = {
                    val target = inspection ?: return@GlassDialogButton
                    val selected = restoreSelection
                    val mode = restoreMode
                    showRestoreConfirm = false
                    scope.launch {
                        restoring = true
                        try {
                            val result = AppBackupManager.restoreBackup(app, target, selected, mode)
                            model.reloadAfterBackupRestore()
                            liveSummary = AppBackupManager.inspectLiveSummary(app)
                            inspection = null
                            restoreSelection = emptySet()
                            view.performAuraHapticFeedback(HapticFeedbackConstants.CONFIRM)
                            toast(tr("backup_restore_success", "已恢复 %d 个模块的数据").format(result.restoredModules))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            toast(tr("backup_restore_failed", "恢复备份失败，请稍后重试"))
                        } finally {
                            restoring = false
                        }
                    }
                },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text(tr("backup_confirm_button", "确认恢复"))
            }
        }
    }
}

@Composable
private fun BackupModuleRow(
    title: String,
    summary: String,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body1,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = summary,
                style = MiuixTheme.textStyles.footnote1,
                color = scheme.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(12.dp))
        AuraCheckbox(
            checked = checked,
            enabled = enabled,
            onCheckedChange = { onToggle() },
            modifier = Modifier.size(26.dp),
        )
    }
}

private fun BackupModule.title(): String = when (this) {
    BackupModule.APPEARANCE_UI -> tr("backup_mod_appearance", "外观、主题与播放页")
    BackupModule.AUDIO_DSP -> tr("backup_mod_audio", "音效预设与音频设置")
    BackupModule.LIBRARY_PLAYLISTS -> tr("backup_mod_library", "本地歌单、收藏与屏蔽")
    BackupModule.LYRICS_AND_BOOKMARKS -> tr("backup_mod_lyrics", "歌词设置、偏移与收藏夹")
    BackupModule.LISTENING_ARCHIVE -> tr("backup_mod_archive", "听歌档案统计")
    BackupModule.LLM_CONFIG -> tr("backup_mod_llm", "AI 翻译配置（不含密钥）")
}

private fun BackupModule.liveSummary(summary: LiveDataSummary): String = when (this) {
    BackupModule.APPEARANCE_UI -> tr("backup_mod_appearance_desc", "界面风格、玻璃材质、正在播放页、小部件与背屏设置")
    BackupModule.AUDIO_DSP -> tr("backup_mod_audio_live", "%d 个自定义预设 · 含 DSP、Aura Mix 与白噪音参数").format(summary.customPresetCount)
    BackupModule.LIBRARY_PLAYLISTS -> tr("backup_mod_library_live", "%d 个歌单 · %d 首收藏 · %d 首已屏蔽")
        .format(summary.playlistCount, summary.favoriteCount, summary.blockedCount)
    BackupModule.LYRICS_AND_BOOKMARKS -> tr("backup_mod_lyrics_live", "%d 条歌词收藏 · %d 项时间轴偏移")
        .format(summary.lyricBookmarkCount, summary.lyricOffsetCount)
    BackupModule.LISTENING_ARCHIVE -> tr("backup_mod_archive_live", "%d 条本地与云端听歌记录").format(summary.listeningRecordCount)
    BackupModule.LLM_CONFIG -> tr("backup_mod_llm_desc", "模型、接口地址、提示词与自动语言规则")
}

private fun BackupModule.backupSummary(stat: BackupModuleStat?): String {
    if (stat == null) return "—"
    return when (this) {
        BackupModule.APPEARANCE_UI -> tr("backup_mod_pref_count", "包含 %d 组配置").format(stat.prefCount)
        BackupModule.AUDIO_DSP -> tr("backup_mod_audio_live", "%d 个自定义预设 · 含 DSP、Aura Mix 与白噪音参数").format(stat.customPresetCount)
        BackupModule.LIBRARY_PLAYLISTS -> tr("backup_mod_library_live", "%d 个歌单 · %d 首收藏 · %d 首已屏蔽")
            .format(stat.playlistCount, stat.favoriteCount, stat.blockedCount)
        BackupModule.LYRICS_AND_BOOKMARKS -> tr("backup_mod_lyrics_live", "%d 条歌词收藏 · %d 项时间轴偏移")
            .format(stat.lyricBookmarkCount, stat.lyricOffsetCount)
        BackupModule.LISTENING_ARCHIVE -> tr("backup_mod_archive_live", "%d 条本地与云端听歌记录").format(stat.listeningRecordCount)
        BackupModule.LLM_CONFIG -> tr("backup_mod_llm_desc", "模型、接口地址、提示词与自动语言规则")
    }
}
