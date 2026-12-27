// SPDX-License-Identifier: AGPL-3.0-or-later
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package btm.m.auraplayer.ui

import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.lyrics.BuiltinLyricFont
import btm.m.auraplayer.lyrics.LyricFontConfig
import btm.m.auraplayer.lyrics.LyricFontEntry
import btm.m.auraplayer.lyrics.LyricFontImportBatchResult
import btm.m.auraplayer.ui.player.PlayerNavigationGeometry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.ToolbarPosition
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.icon.symbol.EditSubtitle
import top.yukonga.miuix.kmp.icon.symbol.Import
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.SelectAll
import top.yukonga.miuix.kmp.icon.symbol.Theme
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import ui.feice.mochi.basic.MochiButton
import ui.feice.mochi.basic.MochiButtonStyle
import ui.feice.mochi.basic.MochiChip
import ui.feice.mochi.basic.MochiChipGroup
import ui.feice.mochi.basic.MochiSwitch
import ui.feice.mochi.basic.Text as MochiText
import ui.feice.mochi.basic.parts.MochiGlyphs
import ui.feice.mochi.theme.MochiTheme
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

internal fun builtinLyricFontLabel(font: BuiltinLyricFont): String = when (font) {
    BuiltinLyricFont.FOLLOW_THEME -> tr("lyric_font_builtin_default", "跟随主题 / 系统默认")
    BuiltinLyricFont.SANS_SERIF -> tr("lyric_font_builtin_sans", "无衬线体")
    BuiltinLyricFont.SERIF -> tr("lyric_font_builtin_serif", "典雅衬线体")
    BuiltinLyricFont.ROUNDED -> tr("lyric_font_builtin_rounded", "柔和圆体")
    BuiltinLyricFont.LIGHT -> tr("lyric_font_builtin_light", "轻盈细体")
    BuiltinLyricFont.CONDENSED -> tr("lyric_font_builtin_condensed", "紧凑窄体")
    BuiltinLyricFont.MONOSPACE -> tr("lyric_font_builtin_mono", "等宽字体")
}

internal fun resolveLyricFontDisplayName(
    selectedFontId: String,
    entries: List<LyricFontEntry>,
): String {
    if (selectedFontId.isBlank()) return builtinLyricFontLabel(BuiltinLyricFont.FOLLOW_THEME)
    BuiltinLyricFont.fromId(selectedFontId)?.let { return builtinLyricFontLabel(it) }
    return entries.firstOrNull { it.id == selectedFontId }?.displayName
        ?: builtinLyricFontLabel(BuiltinLyricFont.FOLLOW_THEME)
}

internal fun activeLyricFontSummary(
    config: LyricFontConfig,
    entries: List<LyricFontEntry>,
): String {
    val active = resolveLyricFontDisplayName(config.selectedFontId, entries)
    return if (entries.isNotEmpty()) {
        tr("lyric_font_summary_with_count", "当前：%1\$s · 已导入 %2\$d 款字体").format(active, entries.size)
    } else {
        tr("lyric_font_summary_default", "当前：%s · 支持导入本地 TTF / OTF / TTC 字体").format(active)
    }
}

private enum class FontLibraryFilter { ALL, IMPORTED, BUILTIN }

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LyricFontLibraryPage(
    model: AuraViewModel,
    back: () -> Unit,
) {
    val context = LocalContext.current
    val app = context.applicationContext as AuraApplication
    val store = app.lyricFonts
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current

    val entries by store.entriesState.collectAsState()
    val config by store.configState.collectAsState()
    val revision by store.revision.collectAsState()

    val isAppDark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    var specimenDark by rememberSaveable(isAppDark) { mutableStateOf(isAppDark) }
    var filter by rememberSaveable { mutableStateOf(FontLibraryFilter.ALL) }
    var busyImporting by remember { mutableStateOf(false) }

    var showImportSheet by remember { mutableStateOf(false) }
    var showScopeSheet by remember { mutableStateOf(false) }
    var showPreviewTextSheet by remember { mutableStateOf(false) }
    var previewTextDraft by remember { mutableStateOf("") }

    var inspectedFontId by remember { mutableStateOf<String?>(null) }
    var renamingEntry by remember { mutableStateOf<LyricFontEntry?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var pendingDeleteEntry by remember { mutableStateOf<LyricFontEntry?>(null) }
    var pendingReplaceId by remember { mutableStateOf<String?>(null) }
    var pendingExportSingleEntry by remember { mutableStateOf<LyricFontEntry?>(null) }

    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(emptySet<String>()) }
    var confirmBatchDelete by remember { mutableStateOf(false) }
    var pendingExportZip by remember { mutableStateOf<List<LyricFontEntry>>(emptyList()) }

    var importNoticeTitle by remember { mutableStateOf<String?>(null) }
    var importNoticeSummary by remember { mutableStateOf<String?>(null) }

    val inspectedEntry = inspectedFontId?.let { id -> entries.firstOrNull { it.id == id } }

    fun closeSelection() {
        selectionMode = false
        selectedIds = emptySet()
    }

    fun toggleSelection(id: String) {
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }

    fun handleBatchImportResult(
        result: LyricFontImportBatchResult,
        autoSelectFirst: Boolean,
        emptyScanHint: Boolean = false,
    ) {
        if (autoSelectFirst && result.imported.size == 1 && result.failedNames.isEmpty() && result.skippedDuplicates == 0) {
            val single = result.imported.first()
            store.selectFont(single.id)
            Toast.makeText(
                context,
                tr("lyric_font_imported_and_applied", "已导入并应用「%s」").format(single.displayName),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        if (result.totalProcessed == 0) {
            if (emptyScanHint) {
                importNoticeTitle = tr("lyric_font_scan_empty_title", "未发现新字体")
                importNoticeSummary = tr(
                    "lyric_font_scan_empty_summary",
                    "请将 .ttf、.otf 或 .ttc 字体文件放入 Download/Aura Player/Fonts 目录后重试。",
                )
            }
            return
        }
        if (result.imported.isNotEmpty() && autoSelectFirst) {
            store.selectFont(result.imported.first().id)
        }
        if (result.failedNames.isEmpty() && result.skippedDuplicates == 0) {
            Toast.makeText(
                context,
                tr("lyric_font_imported_count", "已成功导入 %d 款字体").format(result.imported.size),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        val lines = buildList {
            if (result.imported.isNotEmpty()) {
                add(tr("lyric_font_import_summary_ok", "成功导入：%d 款").format(result.imported.size))
            }
            if (result.skippedDuplicates > 0) {
                add(tr("lyric_font_import_summary_dup", "已存在并跳过：%d 款").format(result.skippedDuplicates))
            }
            if (result.failedNames.isNotEmpty()) {
                val previewFailed = result.failedNames.take(3).joinToString("、")
                val extra = if (result.failedNames.size > 3) "…" else ""
                add(
                    tr("lyric_font_import_summary_fail", "格式无效或读取失败（%1\$d）：%2\$s")
                        .format(result.failedNames.size, "$previewFailed$extra"),
                )
            }
        }
        importNoticeTitle = tr("lyric_font_import_result_title", "字体导入结果")
        importNoticeSummary = lines.joinToString("\n")
    }

    val multiFontPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty() || busyImporting) return@rememberLauncherForActivityResult
        scope.launch {
            busyImporting = true
            try {
                val result = withContext(Dispatchers.IO) { store.importFromUris(uris) }
                handleBatchImportResult(result, autoSelectFirst = true)
            } finally {
                busyImporting = false
            }
        }
    }

    val zipImporter = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null || busyImporting) return@rememberLauncherForActivityResult
        scope.launch {
            busyImporting = true
            try {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.use(store::importZip)
                            ?: error("unable to open zip")
                    }
                }
                result.onSuccess { batch ->
                    handleBatchImportResult(batch, autoSelectFirst = true)
                }.onFailure {
                    Toast.makeText(
                        context,
                        tr("lyric_font_zip_import_failed", "字体压缩包导入失败，请确认包内包含有效的 TTF / OTF / TTC 字体"),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            } finally {
                busyImporting = false
            }
        }
    }

    val replaceFontPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val targetId = pendingReplaceId
        pendingReplaceId = null
        if (uri == null || targetId == null || busyImporting) return@rememberLauncherForActivityResult
        scope.launch {
            busyImporting = true
            try {
                val result = withContext(Dispatchers.IO) { store.replaceFontFile(targetId, uri) }
                result.onSuccess {
                    Toast.makeText(context, tr("lyric_font_replaced", "字体文件已更新"), Toast.LENGTH_SHORT).show()
                }.onFailure {
                    Toast.makeText(
                        context,
                        tr("lyric_font_invalid_file", "无法读取该字体文件，请选择有效的 TTF / OTF / TTC 字体"),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            } finally {
                busyImporting = false
            }
        }
    }

    val singleFontExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        val entry = pendingExportSingleEntry
        pendingExportSingleEntry = null
        if (uri == null || entry == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        store.writeFontFile(entry.id, out)
                    } ?: error("unable to create file")
                }
            }
            result.onSuccess {
                Toast.makeText(context, tr("lyric_font_exported", "字体已导出"), Toast.LENGTH_SHORT).show()
            }.onFailure {
                Toast.makeText(context, tr("lyric_font_export_failed", "字体导出失败"), Toast.LENGTH_SHORT).show()
            }
        }
    }

    val zipExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        val selected = pendingExportZip
        pendingExportZip = emptyList()
        if (uri == null || selected.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        store.writeZip(selected, out)
                    } ?: error("unable to create zip")
                }
            }
            result.onSuccess {
                Toast.makeText(context, tr("lyric_font_exported", "字体已导出"), Toast.LENGTH_SHORT).show()
                closeSelection()
            }.onFailure {
                Toast.makeText(context, tr("lyric_font_export_failed", "字体导出失败"), Toast.LENGTH_SHORT).show()
            }
        }
    }

    BackHandler(enabled = selectionMode) { closeSelection() }

    val playerClearance = if (model.current != null) {
        PlayerNavigationGeometry.miniHeight + PlayerNavigationGeometry.bottomSpacing + 14.dp
    } else {
        0.dp
    }

    val activeFontFamily = remember(config.selectedFontId, revision) {
        store.resolveFontFamily(config.selectedFontId)
    }
    val activeEntry = remember(config.selectedFontId, entries) {
        entries.firstOrNull { it.id == config.selectedFontId }
    }
    val activeFontName = resolveLyricFontDisplayName(config.selectedFontId, entries)
    val activeFontSubtitle = remember(activeEntry, config.selectedFontId, context) {
        if (activeEntry != null) {
            val sizeText = Formatter.formatShortFileSize(context, activeEntry.sizeBytes)
            "${activeEntry.format} · $sizeText"
        } else if (config.selectedFontId.isBlank()) {
            tr("lyric_font_active_follow_theme", "自动匹配歌词主题")
        } else {
            tr("lyric_font_builtin_source", "系统预设字体")
        }
    }

    AppPage(
        title = tr("lyric_font_library", "歌词字体库"),
        onBack = back,
        toolbarActionsInset = if (selectionMode) 64.dp else MochiToolbarGroupTitleInset,
        actions = {
            AnimatedVisibility(
                visible = !selectionMode,
                enter = fadeIn(tween(180)) + scaleIn(tween(180), initialScale = .9f),
                exit = fadeOut(tween(140)) + scaleOut(tween(140), targetScale = .9f),
            ) {
                MochiToolbarMenu(
                    companion = ToolbarAction(
                        icon = MiuixIcons.Symbol.Add.toImageVector(),
                        label = tr("lyric_font_import", "导入字体"),
                        onClick = { showImportSheet = true },
                    ),
                    actions = buildList {
                        add(
                            ToolbarMenuItem(
                                label = tr("lyric_font_import_files", "选择本地字体文件"),
                                icon = MiuixIcons.Symbol.Import.toImageVector(),
                            ) {
                                multiFontPicker.launch(arrayOf("*/*"))
                            },
                        )
                        add(
                            ToolbarMenuItem(
                                label = tr("lyric_font_edit_preview", "自定义预览文案"),
                                icon = MiuixIcons.Symbol.EditSubtitle.toImageVector(),
                            ) {
                                previewTextDraft = config.previewText
                                showPreviewTextSheet = true
                            },
                        )
                        add(
                            ToolbarMenuItem(
                                label = tr("lyric_font_scope_sheet_title", "生效范围与偏好"),
                                icon = MiuixIcons.Symbol.Theme.toImageVector(),
                            ) {
                                showScopeSheet = true
                            },
                        )
                        if (entries.isNotEmpty()) {
                            add(
                                ToolbarMenuItem(
                                    label = tr("lyric_font_batch_manage", "批量管理"),
                                    icon = MiuixIcons.Symbol.SelectAll.toImageVector(),
                                ) {
                                    selectionMode = true
                                    selectedIds = emptySet()
                                },
                            )
                        }
                    },
                )
            }
        },
        floatingToolbarPosition = ToolbarPosition.BottomCenter,
        floatingToolbar = {
            Box(Modifier.padding(bottom = playerClearance)) {
                AnimatedVisibility(
                    visible = selectionMode,
                    enter = fadeIn(tween(180)) + scaleIn(tween(220), initialScale = .86f),
                    exit = fadeOut(tween(140)) + scaleOut(tween(160), targetScale = .9f),
                ) {
                    GlassLyricFloatingToolbar {
                        Row(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = {
                                selectedIds = if (selectedIds.size == entries.size) {
                                    emptySet()
                                } else {
                                    entries.mapTo(linkedSetOf(), LyricFontEntry::id)
                                }
                            }) {
                                Icon(
                                    MiuixIcons.Symbol.SelectAll.toImageVector(),
                                    tr("lyric_library_select_all", "全选"),
                                    Modifier.size(26.4.dp),
                                )
                            }
                            IconButton(
                                enabled = selectedIds.isNotEmpty(),
                                onClick = {
                                    pendingExportZip = entries.filter { it.id in selectedIds }
                                    val stamp = SimpleDateFormat("yyyyMMddHHmm", Locale.US).format(Date())
                                    zipExporter.launch("AuraPlayer_Fonts_$stamp.zip")
                                },
                            ) {
                                Icon(
                                    MiuixIcons.Symbol.Download.toImageVector(),
                                    tr("export", "导出"),
                                    Modifier.size(26.4.dp),
                                )
                            }
                            IconButton(
                                enabled = selectedIds.isNotEmpty(),
                                onClick = { confirmBatchDelete = true },
                            ) {
                                Icon(
                                    MiuixIcons.Symbol.Delete.toImageVector(),
                                    tr("delete", "删除"),
                                    Modifier.size(26.4.dp),
                                    tint = if (selectedIds.isNotEmpty()) {
                                        Color(0xFFD32F2F)
                                    } else {
                                        MiuixTheme.colorScheme.disabledOnSecondaryVariant
                                    },
                                )
                            }
                            IconButton(onClick = ::closeSelection) {
                                Icon(
                                    MiuixIcons.Symbol.Close1.toImageVector(),
                                    tr("close", "关闭"),
                                    Modifier.size(26.4.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
    ) { padding, scroll ->
        val pageMargin = LocalAuraLayout.current.pageMargin
        val bottomExtra = (if (selectionMode) 112.dp else 28.dp) +
            if (model.current != null) 76.dp else 0.dp
        val contentPadding = PaddingValues(
            start = pageMargin,
            top = padding.calculateTopPadding() + 4.dp,
            end = pageMargin,
            bottom = padding.calculateBottomPadding() + bottomExtra,
        )

        val showImported = filter == FontLibraryFilter.ALL || filter == FontLibraryFilter.IMPORTED
        val showBuiltin = filter == FontLibraryFilter.ALL || filter == FontLibraryFilter.BUILTIN
        val specimenMain = config.previewText.ifBlank {
            tr("lyric_font_preview_main", "愿我们能说着「有过这样一首歌呢」")
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(scroll.nestedScrollConnection),
            contentPadding = contentPadding,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "lyric_font_specimen_stage") {
                LyricFontSpecimenStage(
                    fontFamily = activeFontFamily,
                    fontName = activeFontName,
                    fontSubtitle = activeFontSubtitle,
                    mainLine = specimenMain,
                    darkStage = specimenDark,
                    onToggleStageTone = { specimenDark = !specimenDark },
                    onEditPreviewText = {
                        previewTextDraft = config.previewText
                        showPreviewTextSheet = true
                    },
                )
            }

            if (entries.isNotEmpty()) {
                item(key = "lyric_font_filter_chips") {
                    AuraMochiTheme {
                        MochiChipGroup(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectableGroup(),
                            contentPadding = PaddingValues(0.dp),
                            bleed = pageMargin,
                        ) {
                            MochiChip(
                                label = tr("all", "全部"),
                                selected = filter == FontLibraryFilter.ALL,
                                onClick = { filter = FontLibraryFilter.ALL },
                            )
                            MochiChip(
                                label = tr("lyric_font_filter_imported", "已导入 (%d)").format(entries.size),
                                selected = filter == FontLibraryFilter.IMPORTED,
                                onClick = { filter = FontLibraryFilter.IMPORTED },
                            )
                            MochiChip(
                                label = tr("lyric_font_filter_builtin", "系统预设"),
                                selected = filter == FontLibraryFilter.BUILTIN,
                                onClick = { filter = FontLibraryFilter.BUILTIN },
                            )
                        }
                    }
                }
            }

            if (showImported) {
                item(key = "lyric_font_imported_header") {
                    SmallTitle(
                        text = tr("lyric_font_imported_group", "已导入字体"),
                        insideMargin = PaddingValues(start = 12.dp, top = 4.dp, end = 12.dp, bottom = 0.dp),
                    )
                }

                if (entries.isEmpty()) {
                    item(key = "lyric_font_imported_empty") {
                        SeamlessCard(
                            modifier = Modifier.fillMaxWidth(),
                            cornerRadius = 26.dp,
                            insideMargin = PaddingValues(horizontal = 20.dp, vertical = 22.dp),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = tr("lyric_font_empty_title", "导入本地字体文件"),
                                    style = MiuixTheme.textStyles.title4,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = tr(
                                        "lyric_font_empty_hint",
                                        "支持 TTF、OTF、TTC 字体文件与 ZIP 字体包，实时应用于播放器、悬浮歌词与歌词阅读页。",
                                    ),
                                    style = MiuixTheme.textStyles.body2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                                Spacer(Modifier.height(4.dp))
                                AuraMochiTheme {
                                    MochiButton(
                                        style = MochiButtonStyle.Filled,
                                        enabled = !busyImporting,
                                        onClick = { showImportSheet = true },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        MochiText(
                                            if (busyImporting) {
                                                tr("lyric_font_importing", "正在导入字体…")
                                            } else {
                                                tr("lyric_font_import", "导入字体")
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    items(entries, key = LyricFontEntry::id) { entry ->
                        val entryFamily = remember(entry.id, revision) { store.resolveFontFamily(entry.id) }
                        val isActive = config.selectedFontId == entry.id
                        val isChecked = entry.id in selectedIds
                        val sizeText = remember(entry.sizeBytes, context) {
                            Formatter.formatShortFileSize(context, entry.sizeBytes)
                        }
                        val metaLine = remember(entry.format, sizeText, entry.styleName) {
                            buildList {
                                add(entry.format)
                                add(sizeText)
                                if (entry.styleName.isNotBlank()) add(entry.styleName)
                            }.joinToString(" · ")
                        }
                        ImportedFontCard(
                            entry = entry,
                            fontFamily = entryFamily,
                            sampleText = specimenMain,
                            metaLine = metaLine,
                            active = isActive,
                            selectionMode = selectionMode,
                            checked = isChecked,
                            onClick = {
                                if (selectionMode) {
                                    toggleSelection(entry.id)
                                } else {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    store.selectFont(entry.id)
                                }
                            },
                            onLongPress = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                selectionMode = true
                                selectedIds = selectedIds + entry.id
                            },
                            onInspect = { inspectedFontId = entry.id },
                        )
                    }
                }
            }

            if (showBuiltin) {
                item(key = "lyric_font_builtin_section") {
                    Group(tr("lyric_font_builtin_group", "系统与内置字体")) {
                        BuiltinLyricFont.entries.forEachIndexed { index, preset ->
                            val presetFamily = remember(preset) { store.resolveFontFamily(preset.id) }
                            val isActive = config.selectedFontId == preset.id
                            BuiltinFontRow(
                                label = builtinLyricFontLabel(preset),
                                sampleText = tr("lyric_font_builtin_sample", "音乐让此刻更有温度 · Aura 0123"),
                                fontFamily = presetFamily,
                                selected = isActive,
                                onClick = {
                                    if (!selectionMode) {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        store.selectFont(preset.id)
                                    }
                                },
                            )
                            if (index < BuiltinLyricFont.entries.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 18.dp),
                                    thickness = 0.5.dp,
                                    color = MiuixTheme.colorScheme.dividerLine.copy(alpha = 0.55f),
                                )
                            }
                        }
                    }
                }
            }

            item(key = "lyric_font_scope_section") {
                Group(tr("lyric_font_scope_group", "应用范围")) {
                    SwitchPreference(
                        title = tr("lyric_font_override_theme", "覆盖歌词主题字体"),
                        summary = tr(
                            "lyric_font_override_theme_summary",
                            "开启后，即使选择了带有专属字体的歌词主题，仍优先使用此处选定的歌词字体",
                        ),
                        checked = config.overrideThemeFont,
                    ) { checked ->
                        store.updateConfig { it.copy(overrideThemeFont = checked) }
                    }
                    SwitchPreference(
                        title = tr("lyric_font_apply_player", "播放器与背屏歌词"),
                        summary = tr("lyric_font_apply_player_summary", "应用于正在播放页面及小米背屏滚动歌词"),
                        checked = config.applyToPlayer,
                    ) { checked ->
                        store.updateConfig { it.copy(applyToPlayer = checked) }
                    }
                    SwitchPreference(
                        title = tr("lyric_font_apply_floating", "悬浮歌词"),
                        summary = tr("lyric_font_apply_floating_summary", "应用于桌面悬浮歌词窗口"),
                        checked = config.applyToFloatingLyrics,
                    ) { checked ->
                        store.updateConfig { it.copy(applyToFloatingLyrics = checked) }
                    }
                    SwitchPreference(
                        title = tr("lyric_font_apply_reader", "查看歌词页面"),
                        summary = tr("lyric_font_apply_reader_summary", "应用于全屏静态查看歌词页面"),
                        checked = config.applyToLyricReader,
                    ) { checked ->
                        store.updateConfig { it.copy(applyToLyricReader = checked) }
                    }
                }
            }
        }
    }

    // 1. Import Options Mochi Action Sheet
    AuraActionSheet(
        show = showImportSheet,
        onDismissRequest = { showImportSheet = false },
        title = tr("lyric_font_import", "导入字体"),
        summary = tr(
            "lyric_font_import_sheet_summary",
            "导入的字体会安全保存在应用字体库中，删除源文件后仍可正常使用。",
        ),
        showCloseButton = true,
    ) {
        AuraSheetListCard {
            MochiSheetListRow(
                title = tr("lyric_font_import_files", "选择本地字体文件"),
                subtitle = tr("lyric_font_import_files_sub", "支持 .ttf / .otf / .ttc，可一次多选导入"),
                leading = {
                    Icon(
                        MiuixIcons.Symbol.Import.toImageVector(),
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                        tint = MochiTheme.colorScheme.primary,
                    )
                },
                chevron = true,
                onClick = {
                    showImportSheet = false
                    multiFontPicker.launch(arrayOf("*/*"))
                },
            )
            MochiSheetListRow(
                title = tr("lyric_font_import_scan_downloads", "扫描下载目录字体"),
                subtitle = "Download/Aura Player/Fonts",
                leading = {
                    Icon(
                        MiuixIcons.Symbol.Refresh.toImageVector(),
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                        tint = MochiTheme.colorScheme.primary,
                    )
                },
                chevron = true,
                onClick = {
                    showImportSheet = false
                    if (busyImporting) return@MochiSheetListRow
                    scope.launch {
                        busyImporting = true
                        try {
                            val result = withContext(Dispatchers.IO) { store.importFromDownloadsFolder() }
                            handleBatchImportResult(result, autoSelectFirst = false, emptyScanHint = true)
                        } finally {
                            busyImporting = false
                        }
                    }
                },
            )
            MochiSheetListRow(
                title = tr("lyric_font_import_zip", "导入字体压缩包"),
                subtitle = tr("lyric_font_import_zip_sub", "支持 Aura 字体库备份包或包含 TTF / OTF 的普通 ZIP"),
                leading = {
                    Icon(
                        MiuixIcons.Symbol.Download.toImageVector(),
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                        tint = MochiTheme.colorScheme.primary,
                    )
                },
                chevron = true,
                onClick = {
                    showImportSheet = false
                    zipImporter.launch(arrayOf("application/zip", "application/x-zip-compressed"))
                },
            )
        }
    }

    // 2. Scope & Preferences Mochi Sheet (quick access from top menu)
    AuraMochiSheet(
        show = showScopeSheet,
        onDismissRequest = { showScopeSheet = false },
        extendContentBehindNavigationBar = false,
    ) {
        AuraMochiSheetScaffold(
            modifier = Modifier
                .fillMaxSize()
                .auraSheetPageBackground(),
            contentPadding = PaddingValues(16.dp),
            header = {
                AuraMochiSheetHeader(
                    title = tr("lyric_font_scope_sheet_title", "生效范围与偏好"),
                    onClose = { showScopeSheet = false },
                    onConfirm = null,
                )
            },
        ) {
            AuraSheetListCard {
                MochiSheetListRow(
                    title = tr("lyric_font_override_theme", "覆盖歌词主题字体"),
                    subtitle = tr("lyric_font_override_theme_short", "优先使用所选歌词字体"),
                    trailing = {
                        MochiSwitch(
                            checked = config.overrideThemeFont,
                            onCheckedChange = { checked ->
                                store.updateConfig { it.copy(overrideThemeFont = checked) }
                            },
                        )
                    },
                    onClick = { store.updateConfig { it.copy(overrideThemeFont = !it.overrideThemeFont) } },
                )
                MochiSheetListRow(
                    title = tr("lyric_font_apply_player", "播放器与背屏歌词"),
                    trailing = {
                        MochiSwitch(
                            checked = config.applyToPlayer,
                            onCheckedChange = { checked ->
                                store.updateConfig { it.copy(applyToPlayer = checked) }
                            },
                        )
                    },
                    onClick = { store.updateConfig { it.copy(applyToPlayer = !it.applyToPlayer) } },
                )
                MochiSheetListRow(
                    title = tr("lyric_font_apply_floating", "悬浮歌词"),
                    trailing = {
                        MochiSwitch(
                            checked = config.applyToFloatingLyrics,
                            onCheckedChange = { checked ->
                                store.updateConfig { it.copy(applyToFloatingLyrics = checked) }
                            },
                        )
                    },
                    onClick = { store.updateConfig { it.copy(applyToFloatingLyrics = !it.applyToFloatingLyrics) } },
                )
                MochiSheetListRow(
                    title = tr("lyric_font_apply_reader", "查看歌词页面"),
                    trailing = {
                        MochiSwitch(
                            checked = config.applyToLyricReader,
                            onCheckedChange = { checked ->
                                store.updateConfig { it.copy(applyToLyricReader = checked) }
                            },
                        )
                    },
                    onClick = { store.updateConfig { it.copy(applyToLyricReader = !it.applyToLyricReader) } },
                )
            }
        }
    }

    // 3. Font Inspector & Detail Mochi Sheet
    if (inspectedEntry != null) {
        val inspectedFamily = remember(inspectedEntry.id, revision) { store.resolveFontFamily(inspectedEntry.id) }
        val isInspectedActive = config.selectedFontId == inspectedEntry.id
        var inspectorSizeSp by remember(inspectedEntry.id) { mutableFloatStateOf(22f) }
        val formattedDate = remember(inspectedEntry.addedAt) {
            if (inspectedEntry.addedAt > 0L) {
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(inspectedEntry.addedAt))
            } else {
                "—"
            }
        }
        val sizeText = remember(inspectedEntry.sizeBytes, context) {
            Formatter.formatShortFileSize(context, inspectedEntry.sizeBytes)
        }

        AuraMochiSheet(
            show = pendingDeleteEntry == null && renamingEntry == null,
            onDismissRequest = { inspectedFontId = null },
            initiallyExpanded = true,
            extendContentBehindNavigationBar = false,
        ) {
            AuraMochiSheetScaffold(
                modifier = Modifier
                    .fillMaxSize()
                    .auraSheetPageBackground(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                header = {
                    AuraMochiSheetHeader(
                        title = inspectedEntry.displayName,
                        onClose = { inspectedFontId = null },
                        onConfirm = null,
                    )
                },
            ) {
                // Interactive specimen card for the inspected font
                AuraSheetListCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MochiText(
                            text = config.previewText.ifBlank {
                                tr("lyric_font_preview_main", "愿我们能说着「有过这样一首歌呢」")
                            },
                            color = MochiTheme.colorScheme.onSurface,
                            style = TextStyle(
                                fontFamily = inspectedFamily,
                                fontSize = inspectorSizeSp.sp,
                                lineHeight = (inspectorSizeSp * 1.32f).sp,
                                fontWeight = FontWeight.Bold,
                            ),
                        )
                        MochiText(
                            text = tr("lyric_font_preview_sub", "So we can count every song and meeting · 0123"),
                            color = MochiTheme.colorScheme.onSurfaceVariant,
                            style = TextStyle(
                                fontFamily = inspectedFamily,
                                fontSize = (inspectorSizeSp * 0.62f).sp,
                                lineHeight = (inspectorSizeSp * 0.88f).sp,
                            ),
                        )
                    }
                    EditableSliderPreference(
                        title = tr("lyric_font_inspector_size", "预览字号"),
                        value = inspectorSizeSp,
                        valueText = "${inspectorSizeSp.roundToInt()} sp",
                        valueRange = 14f..32f,
                        steps = 17,
                        defaultValue = 22f,
                        onValueChange = { inspectorSizeSp = it },
                        onValueChangeFinished = {},
                    )
                }

                MochiButton(
                    style = if (isInspectedActive) MochiButtonStyle.Tonal else MochiButtonStyle.Filled,
                    enabled = !isInspectedActive,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        store.selectFont(inspectedEntry.id)
                        Toast.makeText(
                            context,
                            tr("lyric_font_applied_toast", "已切换歌词字体为「%s」").format(inspectedEntry.displayName),
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    MochiText(
                        if (isInspectedActive) {
                            tr("lyric_font_in_use", "当前正在使用")
                        } else {
                            tr("lyric_font_apply_now", "设为当前歌词字体")
                        },
                    )
                }

                // Font metadata
                AuraSheetListCard {
                    MochiSheetListRow(
                        title = tr("lyric_font_meta_name", "显示名称"),
                        value = inspectedEntry.displayName,
                        chevron = true,
                        onClick = {
                            renameDraft = inspectedEntry.displayName
                            renamingEntry = inspectedEntry
                        },
                    )
                    MochiSheetListRow(
                        title = tr("lyric_font_meta_file", "原始文件名"),
                        subtitle = inspectedEntry.fileName,
                    )
                    if (inspectedEntry.familyName.isNotBlank() || inspectedEntry.styleName.isNotBlank()) {
                        MochiSheetListRow(
                            title = tr("lyric_font_meta_family", "字族信息"),
                            value = listOf(inspectedEntry.familyName, inspectedEntry.styleName)
                                .filter { it.isNotBlank() }
                                .joinToString(" · "),
                        )
                    }
                    MochiSheetListRow(
                        title = tr("lyric_font_meta_format_size", "格式与大小"),
                        value = "${inspectedEntry.format} · $sizeText",
                    )
                    MochiSheetListRow(
                        title = tr("lyric_font_meta_added_at", "导入时间"),
                        value = formattedDate,
                    )
                }

                // Font management actions
                AuraSheetListCard {
                    MochiSheetListRow(
                        title = tr("lyric_font_replace_file", "替换字体文件"),
                        subtitle = tr("lyric_font_replace_file_sub", "保留名称与当前选中状态，仅替换底层字体文件"),
                        chevron = true,
                        onClick = {
                            pendingReplaceId = inspectedEntry.id
                            replaceFontPicker.launch(arrayOf("*/*"))
                        },
                    )
                    MochiSheetListRow(
                        title = tr("lyric_font_export_single", "导出字体文件"),
                        chevron = true,
                        onClick = {
                            pendingExportSingleEntry = inspectedEntry
                            singleFontExporter.launch(inspectedEntry.fileName)
                        },
                    )
                    MochiSheetListRow(
                        title = tr("lyric_font_delete", "删除字体"),
                        destructive = true,
                        onClick = { pendingDeleteEntry = inspectedEntry },
                    )
                }
            }
        }
    }

    // 4. Rename Font Mochi Input Sheet
    val targetRename = renamingEntry
    if (targetRename != null) {
        AuraInputSheet(
            show = true,
            title = tr("lyric_font_rename_title", "重命名字体"),
            onDismissRequest = { renamingEntry = null },
            onConfirm = {
                if (store.rename(targetRename.id, renameDraft)) {
                    renamingEntry = null
                }
            },
            confirmEnabled = renameDraft.isNotBlank(),
            confirmLabel = tr("save", "保存"),
        ) {
            MochiFormField(
                value = renameDraft,
                onValueChange = { renameDraft = it.take(120) },
                label = tr("lyric_font_meta_name", "显示名称"),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    // 5. Custom Preview Text Mochi Input Sheet
    if (showPreviewTextSheet) {
        AuraInputSheet(
            show = true,
            title = tr("lyric_font_edit_preview", "自定义预览文案"),
            summary = tr("lyric_font_edit_preview_summary", "输入你常听的歌词或字符，实时对比各款字体的渲染效果"),
            onDismissRequest = { showPreviewTextSheet = false },
            onConfirm = {
                store.updateConfig { it.copy(previewText = previewTextDraft.trim()) }
                showPreviewTextSheet = false
            },
            confirmLabel = tr("save", "保存"),
        ) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                MochiFormField(
                    value = previewTextDraft,
                    onValueChange = { previewTextDraft = it.take(240) },
                    label = tr("lyric_font_preview_placeholder", "留空则使用默认歌词样例"),
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (previewTextDraft.isNotBlank()) {
                    MochiButton(
                        style = MochiButtonStyle.Tonal,
                        onClick = { previewTextDraft = "" },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        MochiText(tr("lyric_font_preview_reset", "恢复默认样例"))
                    }
                }
            }
        }
    }

    // 6. Single Font Delete Confirmation Dialog (Aura + Mochi Glass Dialog)
    val deleteTarget = pendingDeleteEntry
    if (deleteTarget != null) {
        AuraConfirmationDialog(
            show = true,
            title = tr("lyric_font_delete_confirm_title", "删除「%s」？").format(deleteTarget.displayName),
            summary = if (config.selectedFontId == deleteTarget.id) {
                tr("lyric_font_delete_active_summary", "该字体正在使用中，删除后歌词将自动恢复为默认字体。")
            } else {
                tr("lyric_font_delete_confirm_summary", "将从应用字体库中永久移除此字体文件，不影响原始文件。")
            },
            confirmLabel = tr("delete", "删除"),
            destructive = true,
            blurTransition = true,
            onDismissRequest = { pendingDeleteEntry = null },
            onConfirm = {
                store.delete(deleteTarget.id)
                pendingDeleteEntry = null
                if (inspectedFontId == deleteTarget.id) inspectedFontId = null
            },
        )
    }

    // 7. Batch Delete Confirmation Dialog
    if (confirmBatchDelete) {
        AuraConfirmationDialog(
            show = true,
            title = tr("lyric_font_batch_delete_title", "删除所选 %d 款字体？").format(selectedIds.size),
            summary = tr("lyric_font_delete_confirm_summary", "将从应用字体库中永久移除此字体文件，不影响原始文件。"),
            confirmLabel = tr("delete", "删除"),
            destructive = true,
            blurTransition = true,
            onDismissRequest = { confirmBatchDelete = false },
            onConfirm = {
                store.delete(selectedIds)
                confirmBatchDelete = false
                closeSelection()
            },
        )
    }

    // 8. Batch Import Summary Notice Dialog
    if (importNoticeTitle != null) {
        AuraNoticeDialog(
            show = true,
            title = importNoticeTitle.orEmpty(),
            summary = importNoticeSummary,
            onDismissRequest = {
                importNoticeTitle = null
                importNoticeSummary = null
            },
        )
    }
}

@Composable
private fun LyricFontSpecimenStage(
    fontFamily: FontFamily?,
    fontName: String,
    fontSubtitle: String,
    mainLine: String,
    darkStage: Boolean,
    onToggleStageTone: () -> Unit,
    onEditPreviewText: () -> Unit,
) {
    val accent = MiuixTheme.colorScheme.primary
    val stageTop by animateColorAsState(
        targetValue = if (darkStage) Color(0xFF141720) else Color(0xFFF6F7FB),
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "specimenTop",
    )
    val stageBottom by animateColorAsState(
        targetValue = if (darkStage) Color(0xFF1C2030) else Color(0xFFECEFF6),
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "specimenBottom",
    )
    val primaryInk by animateColorAsState(
        targetValue = if (darkStage) Color(0xFFF6F8FC) else Color(0xFF14161F),
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "specimenPrimaryInk",
    )
    val secondaryInk by animateColorAsState(
        targetValue = if (darkStage) Color(0xFFA7B0C4) else Color(0xFF565D70),
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "specimenSecondaryInk",
    )
    val accentTint by animateColorAsState(
        targetValue = if (darkStage) Color(0xFF8AB4FF) else accent,
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "specimenAccentTint",
    )
    val dividerColor by animateColorAsState(
        targetValue = if (darkStage) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.08f),
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "specimenDivider",
    )

    SeamlessCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 26.dp,
        insideMargin = PaddingValues(0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.linearGradient(listOf(stageTop, stageBottom))),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 22.dp, vertical = 22.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = mainLine,
                    fontFamily = fontFamily,
                    fontSize = 23.sp,
                    lineHeight = 31.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.3).sp,
                    color = primaryInk,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = tr("lyric_font_preview_sub", "So we can count every song and meeting · 0123"),
                    fontFamily = fontFamily,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.Medium,
                    color = accentTint,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = tr("lyric_font_preview_next", "在每一个音符里，细数每一次相遇"),
                    fontFamily = fontFamily,
                    fontSize = 15.sp,
                    lineHeight = 21.sp,
                    fontWeight = FontWeight.Normal,
                    color = secondaryInk,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(dividerColor),
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = fontName,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = primaryInk,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = fontSubtitle,
                        fontSize = 12.sp,
                        color = secondaryInk,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(
                    onClick = onToggleStageTone,
                    modifier = Modifier.size(38.dp),
                ) {
                    Icon(
                        MiuixIcons.Symbol.Theme.toImageVector(),
                        contentDescription = if (darkStage) {
                            tr("lyric_font_stage_light", "切换浅色预览背景")
                        } else {
                            tr("lyric_font_stage_dark", "切换深色预览背景")
                        },
                        modifier = Modifier.size(20.dp),
                        tint = primaryInk.copy(alpha = 0.85f),
                    )
                }
                IconButton(
                    onClick = onEditPreviewText,
                    modifier = Modifier.size(38.dp),
                ) {
                    Icon(
                        MiuixIcons.Symbol.EditSubtitle.toImageVector(),
                        contentDescription = tr("lyric_font_edit_preview", "自定义预览文案"),
                        modifier = Modifier.size(20.dp),
                        tint = primaryInk.copy(alpha = 0.85f),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ImportedFontCard(
    entry: LyricFontEntry,
    fontFamily: FontFamily?,
    sampleText: String,
    metaLine: String,
    active: Boolean,
    selectionMode: Boolean,
    checked: Boolean,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    onInspect: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val borderColor by animateColorAsState(
        targetValue = if (active && !selectionMode) colors.primary else Color.Transparent,
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "fontCardBorder",
    )
    val cardModifier = Modifier
        .fillMaxWidth()
        .then(
            if (active && !selectionMode) {
                Modifier.border(
                    border = BorderStroke(1.5.dp, borderColor),
                    shape = RoundedCornerShape(22.dp),
                )
            } else {
                Modifier
            },
        )
        .semantics { selected = active }

    SeamlessCard(
        modifier = cardModifier,
        cornerRadius = 22.dp,
        insideMargin = PaddingValues(start = 18.dp, top = 14.dp, end = 10.dp, bottom = 14.dp),
        onClick = onClick,
        onLongPress = onLongPress,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = entry.displayName,
                    fontFamily = fontFamily,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (active) colors.primary else colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = sampleText,
                    fontFamily = fontFamily,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = colors.onSurface.copy(alpha = 0.84f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = metaLine,
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (selectionMode) {
                AnimatedVisibility(
                    visible = true,
                    enter = fadeIn(tween(180)) + slideInHorizontally(tween(220)) { it / 2 },
                    exit = fadeOut(tween(120)) + slideOutHorizontally(tween(160)) { it / 2 },
                ) {
                    Checkbox(
                        state = if (checked) ToggleableState.On else ToggleableState.Off,
                        onClick = onClick,
                        modifier = Modifier.padding(start = 10.dp, end = 6.dp),
                    )
                }
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (active) {
                        Box(
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .size(24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            MochiGlyphs.Check(colors.primary, size = 18.dp)
                        }
                    }
                    IconButton(
                        onClick = onInspect,
                        modifier = Modifier.size(38.dp),
                    ) {
                        Icon(
                            AuraMoreHorizontalIcon,
                            contentDescription = tr("lyric_font_details", "字体详情与管理"),
                            modifier = Modifier.size(20.dp),
                            tint = colors.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BuiltinFontRow(
    label: String,
    sampleText: String,
    fontFamily: FontFamily?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = label,
                fontFamily = fontFamily,
                fontSize = 15.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) colors.primary else colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = sampleText,
                fontFamily = fontFamily,
                fontSize = 13.sp,
                color = colors.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) {
            Spacer(Modifier.width(12.dp))
            MochiGlyphs.Check(colors.primary, size = 18.dp)
        }
    }
}
