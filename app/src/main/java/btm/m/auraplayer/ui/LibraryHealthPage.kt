// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.data.DuplicateTrackGroup
import btm.m.auraplayer.data.HealthMissingTag
import btm.m.auraplayer.data.InspectedTrack
import btm.m.auraplayer.data.LibraryHealthEngine
import btm.m.auraplayer.data.LibraryHealthReport
import btm.m.auraplayer.data.Song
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

private enum class HealthTab {
    DUPLICATES,
    LOW_BITRATE,
    INCOMPLETE_TAGS,
    ABNORMAL,
}

@Composable
internal fun LibraryHealthPage(
    model: AuraViewModel,
    padding: PaddingValues,
    open: (String) -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    var scanning by remember { mutableStateOf(false) }
    var scanDone by remember { mutableIntStateOf(0) }
    var scanTotal by remember { mutableIntStateOf(0) }
    var report by remember { mutableStateOf<LibraryHealthReport?>(null) }
    var activeTab by remember { mutableStateOf(HealthTab.DUPLICATES) }

    var selectedDuplicateKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var selectedLowBitrateKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var selectedAbnormalKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pendingBlockSongs by remember { mutableStateOf<List<Song>>(emptyList()) }

    fun toast(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    fun startScan() {
        if (scanning) return
        val localSongs = model.songs.filter { !it.cloud }
        if (localSongs.isEmpty()) {
            toast(tr("library_health_no_local_songs", "当前没有可体检的本地歌曲"))
            return
        }
        view.performAuraHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        scope.launch {
            scanning = true
            scanDone = 0
            scanTotal = localSongs.size
            try {
                val result = LibraryHealthEngine.scan(context, localSongs) { done, total ->
                    mainHandler.post {
                        scanDone = done
                        scanTotal = total
                    }
                }
                report = result
                selectedDuplicateKeys = result.redundantDuplicateKeys
                selectedLowBitrateKeys = emptySet()
                selectedAbnormalKeys = emptySet()
                activeTab = when {
                    result.duplicateGroups.isNotEmpty() -> HealthTab.DUPLICATES
                    result.lowBitrateTracks.isNotEmpty() -> HealthTab.LOW_BITRATE
                    result.incompleteTagTracks.isNotEmpty() -> HealthTab.INCOMPLETE_TAGS
                    result.abnormalTracks.isNotEmpty() -> HealthTab.ABNORMAL
                    else -> HealthTab.DUPLICATES
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toast(tr("library_health_scan_failed", "曲库体检失败，请稍后重试"))
            } finally {
                scanning = false
            }
        }
    }

    val currentReport = report

    AuraMochiTheme {
        LazyColumn(
            modifier = pageContentModifier(),
            state = listState,
            contentPadding = padding,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item("overview") {
                Group(tr("library_health", "曲库体检与清理")) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = tr(
                                "library_health_intro",
                                "一键检测本地重复歌曲并按音质推荐保留项，同时排查低码率、缺标签与异常音频文件。屏蔽仅从曲库隐藏，不会删除原始文件。",
                            ),
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        if (currentReport != null) {
                            HealthScoreBanner(
                                report = currentReport,
                                onSelectTab = { tab ->
                                    activeTab = tab
                                    view.performAuraHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                                },
                            )
                        }
                        MochiButton(
                            onClick = { startScan() },
                            enabled = !scanning && model.songs.any { !it.cloud },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            if (scanning) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    MochiActivityIndicator(size = 16.dp, color = MiuixTheme.colorScheme.onPrimary)
                                    MochiText(
                                        tr("library_health_scanning", "正在体检 %d / %d")
                                            .format(scanDone, scanTotal.coerceAtLeast(1)),
                                    )
                                }
                            } else {
                                MochiText(
                                    if (currentReport == null) tr("library_health_start_scan", "开始曲库体检")
                                    else tr("library_health_rescan", "重新体检"),
                                )
                            }
                        }
                    }
                }
            }

            if (model.blockedSongs.isNotEmpty()) {
                item("blocked_shortcut") {
                    Group(tr("blocked_songs", "已屏蔽的歌曲")) {
                        Preference(
                            title = tr("blocked_songs", "已屏蔽的歌曲"),
                            summary = tr("blocked_songs_count_summary", "已屏蔽 %d 首歌曲")
                                .format(model.blockedSongs.size),
                        ) { open("blocked_songs") }
                    }
                }
            }

            if (currentReport != null && !scanning) {
                item("tabs") {
                    SeamlessCard(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 22.dp,
                        insideMargin = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        MochiChipGroup(
                            modifier = Modifier.fillMaxWidth().selectableGroup(),
                        ) {
                            MochiChip(
                                label = "${tr("library_health_tab_duplicates", "重复歌曲")} (${currentReport.duplicateGroups.size})",
                                selected = activeTab == HealthTab.DUPLICATES,
                                onClick = { activeTab = HealthTab.DUPLICATES },
                            )
                            MochiChip(
                                label = "${tr("library_health_tab_low_bitrate", "低码率")} (${currentReport.lowBitrateTracks.size})",
                                selected = activeTab == HealthTab.LOW_BITRATE,
                                onClick = { activeTab = HealthTab.LOW_BITRATE },
                            )
                            MochiChip(
                                label = "${tr("library_health_tab_incomplete_tags", "缺标签")} (${currentReport.incompleteTagTracks.size})",
                                selected = activeTab == HealthTab.INCOMPLETE_TAGS,
                                onClick = { activeTab = HealthTab.INCOMPLETE_TAGS },
                            )
                            MochiChip(
                                label = "${tr("library_health_tab_abnormal", "异常文件")} (${currentReport.abnormalTracks.size})",
                                selected = activeTab == HealthTab.ABNORMAL,
                                onClick = { activeTab = HealthTab.ABNORMAL },
                            )
                        }
                    }
                }

                when (activeTab) {
                    HealthTab.DUPLICATES -> {
                        if (currentReport.duplicateGroups.isEmpty()) {
                            item("dup_empty") {
                                EmptyState(
                                    tr("library_health_no_duplicates", "未发现重复歌曲"),
                                    tr("library_health_no_duplicates_summary", "当前本地曲库没有重复版本的歌曲"),
                                )
                            }
                        } else {
                            item("dup_actions") {
                                BatchBlockBar(
                                    summary = tr("library_health_selected_duplicates", "已选 %d 首冗余副本")
                                        .format(selectedDuplicateKeys.size),
                                    secondaryLabel = if (selectedDuplicateKeys == currentReport.redundantDuplicateKeys && selectedDuplicateKeys.isNotEmpty()) {
                                        tr("library_health_clear_selection", "取消全选")
                                    } else {
                                        tr("library_health_select_redundant", "仅选低音质副本")
                                    },
                                    onSecondaryClick = {
                                        selectedDuplicateKeys = if (selectedDuplicateKeys == currentReport.redundantDuplicateKeys && selectedDuplicateKeys.isNotEmpty()) {
                                            emptySet()
                                        } else {
                                            currentReport.redundantDuplicateKeys
                                        }
                                        view.performAuraHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                                    },
                                    primaryLabel = tr("library_health_block_selected", "屏蔽所选 (%d)")
                                        .format(selectedDuplicateKeys.size),
                                    primaryEnabled = selectedDuplicateKeys.isNotEmpty(),
                                    onPrimaryClick = {
                                        pendingBlockSongs = currentReport.duplicateGroups
                                            .flatMap { it.tracks }
                                            .filter { it.song.key in selectedDuplicateKeys }
                                            .map { it.song }
                                    },
                                )
                            }
                            items(currentReport.duplicateGroups, key = { "dup:${it.id}" }) { group ->
                                DuplicateGroupCard(
                                    group = group,
                                    selectedKeys = selectedDuplicateKeys,
                                    onToggleTrack = { key ->
                                        selectedDuplicateKeys = if (key in selectedDuplicateKeys) {
                                            selectedDuplicateKeys - key
                                        } else {
                                            selectedDuplicateKeys + key
                                        }
                                        view.performAuraHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    },
                                )
                            }
                        }
                    }

                    HealthTab.LOW_BITRATE -> {
                        if (currentReport.lowBitrateTracks.isEmpty()) {
                            item("low_empty") {
                                EmptyState(
                                    tr("library_health_no_low_bitrate", "未发现低码率歌曲"),
                                    tr("library_health_no_low_bitrate_summary", "所有可识别码率的有损歌曲均不低于 128 kbps"),
                                )
                            }
                        } else {
                            val allKeys = currentReport.lowBitrateTracks.mapTo(linkedSetOf()) { it.song.key }
                            item("low_actions") {
                                BatchBlockBar(
                                    summary = tr("library_health_selected_tracks", "已选 %d 首歌曲")
                                        .format(selectedLowBitrateKeys.size),
                                    secondaryLabel = if (selectedLowBitrateKeys.size == allKeys.size && allKeys.isNotEmpty()) {
                                        tr("library_health_clear_selection", "取消全选")
                                    } else {
                                        tr("select_all", "全选")
                                    },
                                    onSecondaryClick = {
                                        selectedLowBitrateKeys = if (selectedLowBitrateKeys.size == allKeys.size) {
                                            emptySet()
                                        } else {
                                            allKeys
                                        }
                                    },
                                    primaryLabel = tr("library_health_block_selected", "屏蔽所选 (%d)")
                                        .format(selectedLowBitrateKeys.size),
                                    primaryEnabled = selectedLowBitrateKeys.isNotEmpty(),
                                    onPrimaryClick = {
                                        pendingBlockSongs = currentReport.lowBitrateTracks
                                            .filter { it.song.key in selectedLowBitrateKeys }
                                            .map { it.song }
                                    },
                                )
                            }
                            items(currentReport.lowBitrateTracks, key = { "low:${it.song.key}" }) { track ->
                                HealthTrackRowCard(
                                    track = track,
                                    subtitle = LibraryHealthEngine.formatAudioSpec(track),
                                    detail = trackFolderAndFile(track.song),
                                    checked = track.song.key in selectedLowBitrateKeys,
                                    showCheckbox = true,
                                    onClick = {
                                        val key = track.song.key
                                        selectedLowBitrateKeys = if (key in selectedLowBitrateKeys) {
                                            selectedLowBitrateKeys - key
                                        } else {
                                            selectedLowBitrateKeys + key
                                        }
                                        view.performAuraHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    },
                                )
                            }
                        }
                    }

                    HealthTab.INCOMPLETE_TAGS -> {
                        if (currentReport.incompleteTagTracks.isEmpty()) {
                            item("tag_empty") {
                                EmptyState(
                                    tr("library_health_no_incomplete_tags", "标签与封面完整"),
                                    tr("library_health_no_incomplete_tags_summary", "所有本地歌曲均包含封面、标题、艺术家与专辑信息"),
                                )
                            }
                        } else {
                            item("tag_cta") {
                                SeamlessCard(
                                    modifier = Modifier.fillMaxWidth(),
                                    cornerRadius = 22.dp,
                                    insideMargin = PaddingValues(14.dp),
                                ) {
                                    MochiButton(
                                        onClick = { open("missing_covers") },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        MochiText(tr("library_health_open_tag_completion", "前往「补全歌曲标签」联网补全"))
                                    }
                                }
                            }
                            items(currentReport.incompleteTagTracks, key = { "tag:${it.song.key}" }) { track ->
                                val missingLabel = track.missingTags.joinToString("、") { it.label() }
                                HealthTrackRowCard(
                                    track = track,
                                    subtitle = track.song.artist.ifBlank { tr("unknown_artist", "未知艺术家") },
                                    detail = tr("missing_covers_gaps", "缺少：%s").format(missingLabel),
                                    checked = false,
                                    showCheckbox = false,
                                    onClick = { open("missing_covers") },
                                )
                            }
                        }
                    }

                    HealthTab.ABNORMAL -> {
                        if (currentReport.abnormalTracks.isEmpty()) {
                            item("abn_empty") {
                                EmptyState(
                                    tr("library_health_no_abnormal", "未发现异常文件"),
                                    tr("library_health_no_abnormal_summary", "所有本地歌曲的时长与基础文件信息均正常"),
                                )
                            }
                        } else {
                            val allKeys = currentReport.abnormalTracks.mapTo(linkedSetOf()) { it.song.key }
                            item("abn_actions") {
                                BatchBlockBar(
                                    summary = tr("library_health_selected_tracks", "已选 %d 首歌曲")
                                        .format(selectedAbnormalKeys.size),
                                    secondaryLabel = if (selectedAbnormalKeys.size == allKeys.size && allKeys.isNotEmpty()) {
                                        tr("library_health_clear_selection", "取消全选")
                                    } else {
                                        tr("select_all", "全选")
                                    },
                                    onSecondaryClick = {
                                        selectedAbnormalKeys = if (selectedAbnormalKeys.size == allKeys.size) {
                                            emptySet()
                                        } else {
                                            allKeys
                                        }
                                    },
                                    primaryLabel = tr("library_health_block_selected", "屏蔽所选 (%d)")
                                        .format(selectedAbnormalKeys.size),
                                    primaryEnabled = selectedAbnormalKeys.isNotEmpty(),
                                    onPrimaryClick = {
                                        pendingBlockSongs = currentReport.abnormalTracks
                                            .filter { it.song.key in selectedAbnormalKeys }
                                            .map { it.song }
                                    },
                                )
                            }
                            items(currentReport.abnormalTracks, key = { "abn:${it.song.key}" }) { track ->
                                val reason = when {
                                    track.song.duration <= 0L && track.fileSizeBytes <= 0L ->
                                        tr("library_health_abnormal_both", "时长异常且无法读取文件大小")
                                    track.song.duration <= 0L ->
                                        tr("library_health_abnormal_duration", "音频时长为 0 或异常")
                                    else ->
                                        tr("library_health_abnormal_unreadable", "无法读取编码信息或文件大小")
                                }
                                HealthTrackRowCard(
                                    track = track,
                                    subtitle = reason,
                                    detail = trackFolderAndFile(track.song),
                                    checked = track.song.key in selectedAbnormalKeys,
                                    showCheckbox = true,
                                    onClick = {
                                        val key = track.song.key
                                        selectedAbnormalKeys = if (key in selectedAbnormalKeys) {
                                            selectedAbnormalKeys - key
                                        } else {
                                            selectedAbnormalKeys + key
                                        }
                                        view.performAuraHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    WindowDialog(
        show = pendingBlockSongs.isNotEmpty(),
        title = tr("library_health_block_confirm_title", "屏蔽所选歌曲？"),
        summary = tr(
            "library_health_block_confirm_summary",
            "将把所选 %d 首歌曲加入「已屏蔽的歌曲」，不会删除设备上的原始音频文件，可随时在「已屏蔽的歌曲」中恢复。",
        ).format(pendingBlockSongs.size),
        onDismissRequest = { pendingBlockSongs = emptyList() },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GlassDialogButton(
                onClick = { pendingBlockSongs = emptyList() },
                modifier = Modifier.weight(1f),
            ) {
                Text(tr("cancel", "取消"))
            }
            GlassDialogButton(
                onClick = {
                    val targets = pendingBlockSongs.distinctBy { it.key }
                    pendingBlockSongs = emptyList()
                    if (targets.isNotEmpty()) {
                        val blockedKeys = targets.mapTo(hashSetOf()) { it.key }
                        model.blockSongs(targets)
                        report = report?.let { LibraryHealthEngine.removeBlockedTracks(it, blockedKeys) }
                        selectedDuplicateKeys = selectedDuplicateKeys - blockedKeys
                        selectedLowBitrateKeys = selectedLowBitrateKeys - blockedKeys
                        selectedAbnormalKeys = selectedAbnormalKeys - blockedKeys
                        view.performAuraHapticFeedback(HapticFeedbackConstants.CONFIRM)
                        toast(tr("library_health_blocked_toast", "已屏蔽 %d 首歌曲").format(targets.size))
                    }
                },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text(tr("library_health_confirm_block", "确认屏蔽"))
            }
        }
    }
}

@Composable
private fun HealthScoreBanner(
    report: LibraryHealthReport,
    onSelectTab: (HealthTab) -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val statusText = when {
        report.healthScore >= 90 -> tr("library_health_status_great", "曲库状态极佳")
        report.healthScore >= 70 -> tr("library_health_status_good", "整体良好，建议轻度整理")
        else -> tr("library_health_status_needs_work", "发现较多可优化项")
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(scheme.primaryContainer.copy(alpha = 0.55f))
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = statusText,
                    style = MiuixTheme.textStyles.body1,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onPrimaryContainer,
                )
                Text(
                    text = tr("library_health_scanned_count", "已检测 %d 首本地歌曲").format(report.totalScanned),
                    style = MiuixTheme.textStyles.footnote1,
                    color = scheme.onPrimaryContainer.copy(alpha = 0.8f),
                )
            }
            Text(
                text = "${report.healthScore}",
                fontSize = 34.sp,
                fontWeight = FontWeight.Bold,
                color = scheme.primary,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HealthMetricCell(
                modifier = Modifier.weight(1f),
                label = tr("library_health_tab_duplicates", "重复歌曲"),
                count = report.duplicateGroups.size,
                onClick = { onSelectTab(HealthTab.DUPLICATES) },
            )
            HealthMetricCell(
                modifier = Modifier.weight(1f),
                label = tr("library_health_tab_low_bitrate", "低码率"),
                count = report.lowBitrateTracks.size,
                onClick = { onSelectTab(HealthTab.LOW_BITRATE) },
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HealthMetricCell(
                modifier = Modifier.weight(1f),
                label = tr("library_health_tab_incomplete_tags", "缺标签"),
                count = report.incompleteTagTracks.size,
                onClick = { onSelectTab(HealthTab.INCOMPLETE_TAGS) },
            )
            HealthMetricCell(
                modifier = Modifier.weight(1f),
                label = tr("library_health_tab_abnormal", "异常文件"),
                count = report.abnormalTracks.size,
                onClick = { onSelectTab(HealthTab.ABNORMAL) },
            )
        }
    }
}

@Composable
private fun HealthMetricCell(
    modifier: Modifier,
    label: String,
    count: Int,
    onClick: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(scheme.surfaceVariant.copy(alpha = 0.55f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = "$count",
            style = MiuixTheme.textStyles.title4,
            fontWeight = FontWeight.SemiBold,
            color = if (count > 0) scheme.primary else scheme.onSurface,
        )
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            color = scheme.onSurfaceVariantSummary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun BatchBlockBar(
    summary: String,
    secondaryLabel: String,
    onSecondaryClick: () -> Unit,
    primaryLabel: String,
    primaryEnabled: Boolean,
    onPrimaryClick: () -> Unit,
) {
    SeamlessCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 22.dp,
        insideMargin = PaddingValues(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = summary,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MochiButton(
                    onClick = onSecondaryClick,
                    style = MochiButtonStyle.Tonal,
                    modifier = Modifier.weight(1f),
                ) {
                    MochiText(secondaryLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                MochiButton(
                    onClick = onPrimaryClick,
                    enabled = primaryEnabled,
                    modifier = Modifier.weight(1f),
                ) {
                    MochiText(primaryLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun DuplicateGroupCard(
    group: DuplicateTrackGroup,
    selectedKeys: Set<String>,
    onToggleTrack: (String) -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    SeamlessCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 24.dp,
        insideMargin = PaddingValues(14.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = group.title.ifBlank { tr("unknown_title", "未命名歌曲") },
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = group.artist.ifBlank { tr("unknown_artist", "未知艺术家") },
                        style = MiuixTheme.textStyles.footnote1,
                        color = scheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(scheme.surfaceVariant.copy(alpha = 0.7f))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = tr("library_health_version_count", "%d 个版本").format(group.tracks.size),
                        style = MiuixTheme.textStyles.footnote1,
                        color = scheme.onSurfaceVariantSummary,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            group.tracks.forEachIndexed { index, track ->
                if (index > 0) {
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 8.dp),
                        color = scheme.dividerLine.copy(alpha = 0.45f),
                    )
                }
                val isKeep = track.song.key == group.recommendedKeepKey
                val checked = track.song.key in selectedKeys
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onToggleTrack(track.song.key) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Artwork(
                        uri = track.song.artwork,
                        modifier = Modifier.size(46.dp),
                        cornerRadius = 10.dp,
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = LibraryHealthEngine.formatAudioSpec(track),
                                style = MiuixTheme.textStyles.body2,
                                fontWeight = FontWeight.Medium,
                                color = scheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (isKeep) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(scheme.primaryContainer)
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        text = tr("library_health_keep_best", "建议保留"),
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = scheme.onPrimaryContainer,
                                    )
                                }
                            }
                        }
                        Text(
                            text = trackFolderAndFile(track.song),
                            style = MiuixTheme.textStyles.footnote1,
                            color = scheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    AuraCheckbox(
                        checked = checked,
                        onCheckedChange = { onToggleTrack(track.song.key) },
                        modifier = Modifier.size(26.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun HealthTrackRowCard(
    track: InspectedTrack,
    subtitle: String,
    detail: String,
    checked: Boolean,
    showCheckbox: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    SeamlessCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 22.dp,
        insideMargin = PaddingValues(0.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Artwork(
                uri = track.song.artwork,
                modifier = Modifier.size(48.dp),
                cornerRadius = 11.dp,
            )
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = track.song.title.ifBlank { tr("unknown_title", "未命名歌曲") },
                    style = MiuixTheme.textStyles.body1,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MiuixTheme.textStyles.body2,
                    color = scheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = detail,
                    style = MiuixTheme.textStyles.footnote1,
                    color = scheme.onSurfaceVariantSummary.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (showCheckbox) {
                Spacer(Modifier.width(8.dp))
                AuraCheckbox(
                    checked = checked,
                    onCheckedChange = { onClick() },
                    modifier = Modifier.size(26.dp),
                )
            }
        }
    }
}

private fun trackFolderAndFile(song: Song): String {
    val folder = song.relativePath.trimEnd('/')
    val file = song.fileName.ifBlank { song.uri.substringAfterLast('/') }
    return listOf(folder, file).filter { it.isNotBlank() }.joinToString("/").ifBlank { "—" }
}

private fun HealthMissingTag.label(): String = when (this) {
    HealthMissingTag.COVER -> tr("missing_covers_cover", "封面")
    HealthMissingTag.TITLE -> tr("library_health_tag_title", "标题")
    HealthMissingTag.ARTIST -> tr("library_health_tag_artist", "艺术家")
    HealthMissingTag.ALBUM -> tr("library_health_tag_album", "专辑")
}
