package btm.m.auraplayer.ui.player

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.audio.AmbientPreset
import btm.m.auraplayer.data.WorkshopPack
import btm.m.auraplayer.data.WorkshopShortcut
import btm.m.auraplayer.data.creditedArtists
import btm.m.auraplayer.data.isQq
import btm.m.auraplayer.data.netease
import btm.m.auraplayer.data.workshopPluginId
import btm.m.auraplayer.lyrics.*
import btm.m.auraplayer.playback.*
import btm.m.auraplayer.ui.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Album2
import top.yukonga.miuix.kmp.icon.symbol.Copy
import top.yukonga.miuix.kmp.icon.symbol.AppRecording
import top.yukonga.miuix.kmp.icon.symbol.ContactsCircle
import top.yukonga.miuix.kmp.icon.symbol.EditSubtitle
import top.yukonga.miuix.kmp.icon.symbol.File
import top.yukonga.miuix.kmp.icon.symbol.Hide
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.Merge
import top.yukonga.miuix.kmp.icon.symbol.SearchDevice
import top.yukonga.miuix.kmp.icon.symbol.Timer
import top.yukonga.miuix.kmp.icon.symbol.VolumeUp
import top.yukonga.miuix.kmp.symbol.toImageVector
import ui.feice.mochi.basic.MochiButton
import ui.feice.mochi.basic.MochiButtonStyle
import ui.feice.mochi.basic.MochiSwitch
import ui.feice.mochi.basic.Text as MochiText
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun PlayerActionsSheet(
    model: AuraViewModel,
    show: Boolean,
    appearance: NowPlayingConfig,
    shortcuts: List<WorkshopShortcut>,
    dismiss: () -> Unit,
    openPage: (String) -> Unit,
    closePlayer: () -> Unit,
    onBusy: (Boolean) -> Unit,
    expressive: PlayerExpressiveColors? = null,
) {
    val effectiveExpressive = expressive ?: if (LocalAppUiStyle.current == AppUiStyle.MATERIAL) {
        LocalAuraExpressiveScheme.current?.toPlayerExpressiveColors()
    } else null
    val song = model.current ?: return
    val workshop by model.app.workshop.state.collectAsState()
    var openPack by remember { mutableStateOf<WorkshopPack?>(null) }
    val panels = remember(workshop.installed) {
        workshop.installed.filter { it.enabled && it.pack?.hasPanel == true }
    }
    panels.firstOrNull { it.pack === openPack }?.let { plugin ->
        WorkshopPanel(model, requireNotNull(plugin.pack), plugin.manifest.localizedName(I18n.language)) {
            openPack = null
        }
    }
    val effects = (LocalContext.current.applicationContext as AuraApplication).effects
    val effectsState by effects.state.collectAsState()
    // Both menus include the actual stream when the catalogue has not arrived yet.
    val levels = model.qualityDetails.ifEmpty { streamQuality(model.streamInfo)?.let(::listOf).orEmpty() }
    var artists by remember(song.key) { mutableStateOf(song.creditedArtists()) }
    var audioInfoOpen by remember(song.key) { mutableStateOf(false) }
    val context = LocalContext.current
    val (copyAllLyrics, copyAllSheet) = rememberCopyAllLyricsAction(model, song)
    LaunchedEffect(show, song.key) { if (show) artists = model.resolveSongArtists(song) }
    LaunchedEffect(show, song.key) { if (show && song.cloud) model.refreshQualities() }
    LaunchedEffect(show) { onBusy(show); if (!show) audioInfoOpen = false }
    DisposableEffect(Unit) { onDispose { onBusy(false) } }
    AuraActionSheet(
        show = show,
        onDismissRequest = dismiss,
        dismissEnabled = !audioInfoOpen && !model.downloadBusy,
        contentPadding = PaddingValues(top = 20.dp, bottom = 12.dp),
        spaceShortContent = true,
        containerColor = effectiveExpressive?.surfaceContainerLow ?: Color.Unspecified,
        enableDropdownNavigation = true,
        compactControls = true,
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SheetSongHeader(song, effectiveExpressive)
            if (model.playbackMode == btm.m.auraplayer.PERSONAL_FM_PLAYBACK_MODE && song.netease) {
                SheetActionCard(effectiveExpressive) {
                    SheetActionRow(
                        MiuixIcons.Symbol.Hide.toImageVector(),
                        tr("personal_fm_dismiss", "不感兴趣"),
                        tr("personal_fm_dismiss_hint", "从网易云私人 FM 移除这首歌并切到下一首"),
                        expressive = effectiveExpressive,
                    ) {
                        model.dismissPersonalFmSong(song)
                        dismiss()
                    }
                }
            }
            if (panels.isNotEmpty()) {
                SheetActionCard(effectiveExpressive) {
                    panels.forEach { plugin ->
                        SheetActionRow(
                            MiuixIcons.Symbol.AppRecording.toImageVector(),
                            plugin.manifest.localizedName(I18n.language),
                            tr("workshop_panel_action", "打开 Mod 面板 · 可读取当前曲目并控制播放"),
                            expressive = effectiveExpressive,
                        ) { openPack = plugin.pack }
                    }
                }
            }
            if (shortcuts.isNotEmpty()) {
                SheetActionCard(effectiveExpressive) {
                    for (action in shortcuts) {
                        when (action) {
                            is WorkshopShortcut.Seek -> SheetActionRow(
                                MiuixIcons.Symbol.AppRecording.toImageVector(),
                                if (action.seconds < 0) tr("workshop_back_seconds", "后退 %1\$d 秒").format(-action.seconds)
                                else tr("workshop_forward_seconds", "快进 %1\$d 秒").format(action.seconds),
                                enabled = model.duration > 0,
                                expressive = effectiveExpressive,
                            ) {
                                model.seekTo(model.position + action.seconds * 1000L)
                                dismiss()
                            }
                            is WorkshopShortcut.Speed -> SheetActionRow(
                                MiuixIcons.Symbol.SearchDevice.toImageVector(),
                                tr("playback_speed", "倍速播放"),
                                speedText(action.percent / 100f),
                                expressive = effectiveExpressive,
                            ) {
                                model.changePlaybackSpeed(action.percent / 100f, custom = true)
                                dismiss()
                            }
                            is WorkshopShortcut.Sleep -> SheetActionRow(
                                MiuixIcons.Symbol.Timer.toImageVector(),
                                tr("sleep_timer", "定时关闭"),
                                "${action.minutes} ${tr("minutes", "分钟")}",
                                expressive = effectiveExpressive,
                            ) {
                                model.setSleepTimer(action.minutes)
                                dismiss()
                            }
                        }
                    }
                }
            }
            SheetActionCard(effectiveExpressive) {
                if (model.canDownloadSong(song)) {
                    SongDownloadPreference(model, song, show, expressive = effectiveExpressive)
                }
                if (song.cloud) {
                    val current = model.streamInfo?.let { stream -> levels.firstOrNull { it.quality.level == stream.level } }
                        ?: levels.firstOrNull { it.quality == model.quality }
                    val summary = current?.let { cloudQualityText(it, model.streamInfo?.takeIf { s -> s.level == it.quality.level }, model.audioFormat, song.isQq) }
                        ?: model.streamInfo?.let { stream -> StreamQuality.entries.firstOrNull { it.level == stream.level }?.let { cloudQualityText(CloudQuality(it, AudioDetails()), stream, model.audioFormat, song.isQq) } }
                        ?: if (model.qualityLoading) tr("loading", "加载中…") else qualityName(model.quality, song.isQq)
                    SheetDropdown(MiuixIcons.Symbol.AppRecording.toImageVector(), tr("select_quality", "选择音质"), summary,
                        DropdownEntry(buildList {
                            if (model.qualityError) add(DropdownItem(tr("quality_retry", "获取音质失败，点击重试"), onClick = model::refreshQualities))
                            addAll(qualityDropdownItems(levels, current?.quality ?: model.quality, { cloudQualityText(it, isQq = song.isQq) }) { model.selectQuality(it.quality) })
                            if (isEmpty()) add(DropdownItem(if (model.qualityLoading) tr("loading", "加载中…") else tr("quality_unavailable", "此歌曲暂无可用音质"), enabled = false))
                        }), expressive = effectiveExpressive)
                }
                SheetActionRow(MiuixIcons.Symbol.VolumeUp.toImageVector(), tr("audio_effects", "音效"), presetName(effectsState.current),
                    expressive = effectiveExpressive) { dismiss(); closePlayer(); openPage("audio_effects") }
            }
            fun openCollectionFromSheet(launch: () -> Unit) {
                dismiss()
                val beforeId = model.activeCollectionId
                launch()
                closePlayer()
                val afterId = model.activeCollectionId
                if (afterId > 0L && (afterId != beforeId || model.collection != null)) {
                    openPage("collection:$afterId")
                }
            }
            SheetActionCard(effectiveExpressive) {
                SheetActionRow(MiuixIcons.Symbol.Album2.toImageVector(), tr("album", "专辑"), song.album, !song.cloud || song.albumId > 0,
                    expressive = effectiveExpressive) {
                    openCollectionFromSheet { model.openSongAlbum(song) }
                }
                if (artists.size > 1) {
                    SheetDropdown(MiuixIcons.Symbol.ContactsCircle.toImageVector(), tr("artist", "艺术家"), song.artist,
                        DropdownEntry(artists.map { artist ->
                            DropdownItem(artist.name, enabled = !song.cloud || artist.id > 0,
                                icon = { modifier -> Artwork(artist.artwork, modifier.size(30.dp), circular = true) },
                                onClick = { openCollectionFromSheet { model.openSongArtist(song, artist) } })
                        }), expressive = effectiveExpressive)
                } else SheetActionRow(MiuixIcons.Symbol.ContactsCircle.toImageVector(), tr("artist", "艺术家"), song.artist, !song.cloud || song.artistId > 0,
                    expressive = effectiveExpressive) {
                    openCollectionFromSheet { model.openSongArtist(song) }
                }
                if (song.cloud) {
                    SheetActionRow(
                        MiuixIcons.Symbol.Merge.toImageVector(),
                        tr("production_team", "制作团队"),
                        expressive = effectiveExpressive,
                    ) {
                        model.rememberSongForCredits(song)
                        dismiss()
                        closePlayer()
                        openPage(songCreditsRoute(song))
                    }
                } else {
                    if (song.workshopPluginId == null) {
                        SheetActionRow(MiuixIcons.Symbol.File.toImageVector(), tr("tag_editor", "标签编辑器"),
                            expressive = effectiveExpressive) {
                            dismiss(); closePlayer(); openPage(tagEditorRoute(song))
                        }
                    }
                    SheetActionRow(MiuixIcons.Symbol.Info.toImageVector(), tr("audio_info", "音频信息"),
                        expressive = effectiveExpressive) {
                        audioInfoOpen = true
                    }
                }
            }
            SheetActionCard(effectiveExpressive) {
                val timerEnd = model.sleepTimerEnd
                val timerRunning = model.sleepRemaining > 0
                val trackEnd = tr("sleep_timer_track_end", "当前歌曲播完")
                val albumEnd = tr("sleep_timer_album_end", "当前专辑播完")
                val queueEnd = tr("sleep_timer_queue_end", "当前队列播完")
                SheetDropdown(
                    icon = MiuixIcons.Symbol.Timer.toImageVector(),
                    title = tr("sleep_timer", "定时关闭"),
                    summary = when (timerEnd) {
                        SleepTimerEnd.TRACK -> trackEnd
                        SleepTimerEnd.ALBUM -> albumEnd
                        SleepTimerEnd.QUEUE -> queueEnd
                        null -> if (timerRunning) timerText(model.sleepRemaining) else tr("timer_off", "未开启")
                    },
                    entry = DropdownEntry(buildList {
                        add(DropdownItem(tr("cancel_timer", "取消定时关闭"),
                            selected = !timerRunning && timerEnd == null, onClick = { model.setSleepTimer(0) }))
                        add(DropdownItem(trackEnd, selected = timerEnd == SleepTimerEnd.TRACK,
                            onClick = { model.setSleepTimerEnd(SleepTimerEnd.TRACK) }))
                        add(DropdownItem(albumEnd, selected = timerEnd == SleepTimerEnd.ALBUM,
                            onClick = { model.setSleepTimerEnd(SleepTimerEnd.ALBUM) }))
                        add(DropdownItem(queueEnd, selected = timerEnd == SleepTimerEnd.QUEUE,
                            onClick = { model.setSleepTimerEnd(SleepTimerEnd.QUEUE) }))
                        for (minutes in listOf(5, 10, 15, 30, 45, 60, 90, 120)) {
                            add(DropdownItem("$minutes ${tr("minutes", "分钟")}",
                                selected = timerRunning && model.playbackPreferences.sleepMinutes == minutes,
                                onClick = { model.setSleepTimer(minutes) }))
                        }
                    }),
                    expressive = effectiveExpressive,
                )
                SheetMultiplierPage(
                    icon = MiuixIcons.Symbol.SearchDevice.toImageVector(),
                    title = tr("playback_speed", "倍速播放"),
                    summary = if (model.usesCustomPlaybackSpeed) multiplierText(model.playbackSpeed) else speedText(model.playbackSpeed),
                    expressive = effectiveExpressive,
                ) {
                    AuraSheetListCard {
                        for (speed in PLAYBACK_SPEED_PRESETS) {
                            MochiSheetListRow(
                                title = speedText(speed),
                                checked = !model.usesCustomPlaybackSpeed && speed == model.playbackSpeed,
                                onClick = { model.changePlaybackSpeed(speed, custom = false) },
                            )
                        }
                        MochiSheetListRow(
                            title = tr("custom", "自定义"),
                            checked = model.usesCustomPlaybackSpeed,
                            onClick = model::selectCustomPlaybackSpeed,
                        )
                    }
                    BlurAnimatedVisibility(model.usesCustomPlaybackSpeed, label = "custom-playback-speed") {
                        var draft by remember(model.playbackSpeed) { mutableFloatStateOf(model.playbackSpeed) }
                        SheetMultiplierCard(
                            title = tr("playback_speed", "倍速播放"),
                            value = draft,
                            range = PLAYBACK_SPEED_RANGE,
                            defaultValue = DEFAULT_PLAYBACK_SPEED,
                            onChange = { draft = it },
                            onChangeFinished = { model.changePlaybackSpeed(draft, custom = true) },
                            onReset = { model.changePlaybackSpeed(DEFAULT_PLAYBACK_SPEED, custom = true) },
                        )
                    }
                }
                if (appearance.lyricSizeInMoreSheet) {
                    val lyricFontConfig by model.app.lyricFonts.configState.collectAsState()
                    val lyricFontRevision by model.app.lyricFonts.revision.collectAsState()
                    val previewFontFamily = remember(lyricFontConfig, lyricFontRevision) {
                        if (lyricFontConfig.applyToPlayer && lyricFontConfig.selectedFontId.isNotBlank()) {
                            model.app.lyricFonts.resolveFontFamily(lyricFontConfig.selectedFontId)
                        } else null
                    }
                    SheetMultiplierPage(
                        icon = MiuixIcons.Symbol.EditSubtitle.toImageVector(),
                        title = tr("lyrics_size", "歌词大小"),
                        summary = if (model.usesCustomLyricScale) multiplierText(model.customLyricScale) else lyricSizeLabel(model.lyricSize),
                        expressive = effectiveExpressive,
                    ) {
                        SheetLyricSizePreview(model.playerLyricScale, appearance, effectiveExpressive, previewFontFamily)
                        AuraSheetListCard {
                            for (size in LyricSize.entries) {
                                MochiSheetListRow(
                                    title = lyricSizeLabel(size),
                                    checked = !model.usesCustomLyricScale && size == model.lyricSize,
                                    onClick = { model.changeLyricSize(size) },
                                )
                            }
                            MochiSheetListRow(
                                title = tr("custom", "自定义"),
                                checked = model.usesCustomLyricScale,
                                onClick = { model.changeCustomLyricScale(model.customLyricScale) },
                            )
                        }
                        BlurAnimatedVisibility(model.usesCustomLyricScale, label = "custom-lyric-size") {
                            SheetMultiplierCard(
                                title = tr("lyrics_size", "歌词大小"),
                                value = model.customLyricScale,
                                range = CUSTOM_LYRIC_SCALE_RANGE,
                                defaultValue = DEFAULT_CUSTOM_LYRIC_SCALE,
                                onChange = model::changeCustomLyricScale,
                                onChangeFinished = {},
                                onReset = { model.changeCustomLyricScale(DEFAULT_CUSTOM_LYRIC_SCALE) },
                            )
                        }
                    }
                }
                run {
                    val fontStore = model.app.lyricFonts
                    val fontConfig by fontStore.configState.collectAsState()
                    val fontEntries by fontStore.entriesState.collectAsState()
                    val fontRevision by fontStore.revision.collectAsState()
                    val activeFontName = resolveLyricFontDisplayName(fontConfig.selectedFontId, fontEntries)
                    val activePreviewFamily = remember(fontConfig.selectedFontId, fontRevision) {
                        fontStore.resolveFontFamily(fontConfig.selectedFontId)
                    }
                    MochiSheetPageLink(
                        title = tr("lyric_font", "歌词字体"),
                        enabled = true,
                        anchor = { onClick, enabled ->
                            MochiSheetListRow(
                                title = tr("lyric_font", "歌词字体"),
                                value = activeFontName,
                                leading = {
                                    ui.feice.mochi.icons.MochiIonicon(
                                        "text",
                                        style = ui.feice.mochi.icons.MochiIconStyle.Filled,
                                        tint = effectiveExpressive?.onSurface ?: ui.feice.mochi.theme.MochiTheme.colorScheme.onSurface,
                                    )
                                },
                                chevron = true,
                                enabled = enabled,
                                onClick = onClick,
                            )
                        },
                    ) {
                        val fg = effectiveExpressive?.onSurface ?: sheetForeground()
                        AuraSheetListCard {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                MochiText(
                                    text = fontConfig.previewText.ifBlank {
                                        tr("lyric_font_preview_main", "愿我们能说着「有过这样一首歌呢」")
                                    },
                                    color = fg,
                                    style = TextStyle(
                                        fontFamily = activePreviewFamily,
                                        fontSize = 19.sp,
                                        lineHeight = 25.sp,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                )
                                MochiText(
                                    text = tr("lyric_font_preview_next", "在每一个音符里，细数每一次相遇"),
                                    color = fg.copy(alpha = 0.72f),
                                    style = TextStyle(
                                        fontFamily = activePreviewFamily,
                                        fontSize = 13.sp,
                                        lineHeight = 18.sp,
                                    ),
                                )
                            }
                        }
                        if (fontEntries.isNotEmpty()) {
                            AuraSheetListCard {
                                for (entry in fontEntries) {
                                    MochiSheetListRow(
                                        title = entry.displayName,
                                        subtitle = entry.format,
                                        checked = fontConfig.selectedFontId == entry.id,
                                        onClick = { fontStore.selectFont(entry.id) },
                                    )
                                }
                            }
                        }
                        AuraSheetListCard {
                            for (preset in BuiltinLyricFont.entries) {
                                MochiSheetListRow(
                                    title = builtinLyricFontLabel(preset),
                                    checked = fontConfig.selectedFontId == preset.id,
                                    onClick = { fontStore.selectFont(preset.id) },
                                )
                            }
                        }
                        MochiButton(
                            onClick = {
                                dismiss()
                                closePlayer()
                                openPage("lyric_font_library")
                            },
                            modifier = Modifier.fillMaxWidth(),
                            style = MochiButtonStyle.Tonal,
                        ) {
                            MochiText(tr("lyric_font_open_library", "管理与导入字体"))
                        }
                    }
                }
                MochiSheetListRow(
                    title = tr("view_lyrics", "查看歌词"),
                    leading = { ui.feice.mochi.icons.MochiIonicon("reader", style = ui.feice.mochi.icons.MochiIconStyle.Filled, tint = ui.feice.mochi.theme.MochiTheme.colorScheme.onSurface) },
                    onClick = {
                        model.rememberSongForLyrics(song)
                        dismiss()
                        closePlayer()
                        openPage(btm.m.auraplayer.ui.lyricReaderRoute(song))
                    },
                )
                SheetActionRow(MiuixIcons.Symbol.Copy.toImageVector(), tr("copy_all_lyrics", "复制全部歌词"),
                    expressive = effectiveExpressive) { copyAllLyrics() }
                MochiSheetListRow(
                    title = tr("share_song", "分享歌曲"),
                    leading = { ui.feice.mochi.icons.MochiIonicon("share-social", style = ui.feice.mochi.icons.MochiIconStyle.Filled, tint = effectiveExpressive?.onSurface ?: sheetForeground()) },
                    onClick = { shareSong(context, song); dismiss() },
                )
            }
            SheetActionCard(effectiveExpressive) {
                val loopSongMatches = model.abLoopSongKey == song.key
                val loopA = if (loopSongMatches) model.abLoopStartMs else -1L
                val loopB = if (loopSongMatches) model.abLoopEndMs else -1L
                val abSummary = when {
                    loopA >= 0L && loopB > loopA -> "A ${loopClockText(loopA)} ↔ B ${loopClockText(loopB)}"
                    loopA >= 0L -> "A ${loopClockText(loopA)} …"
                    else -> tr("timer_off", "未开启")
                }
                MochiSheetPageLink(
                    title = tr("ab_loop_title", "A-B 复读"),
                    enabled = model.duration > 0L,
                    anchor = { onClick, enabled ->
                        MochiSheetListRow(
                            title = tr("ab_loop_title", "A-B 复读"),
                            value = abSummary,
                            leading = {
                                ui.feice.mochi.icons.MochiIonicon(
                                    "repeat",
                                    style = ui.feice.mochi.icons.MochiIconStyle.Filled,
                                    tint = effectiveExpressive?.onSurface ?: ui.feice.mochi.theme.MochiTheme.colorScheme.onSurface,
                                )
                            },
                            chevron = true,
                            enabled = enabled,
                            onClick = onClick,
                        )
                    },
                ) {
                    val fg = effectiveExpressive?.onSurface ?: sheetForeground()
                    AuraSheetListCard {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Column {
                                    MochiText(tr("ab_loop_point_a", "起点 A"), color = fg.copy(alpha = 0.65f), style = TextStyle(fontSize = 12.sp))
                                    MochiText(if (loopA >= 0L) loopClockText(loopA) else "--:--", color = fg, style = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold))
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    MochiText(tr("ab_loop_point_b", "终点 B"), color = fg.copy(alpha = 0.65f), style = TextStyle(fontSize = 12.sp))
                                    MochiText(if (loopB > 0L) loopClockText(loopB) else "--:--", color = fg, style = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold))
                                }
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                MochiButton(
                                    onClick = { model.setAbLoopPointA() },
                                    modifier = Modifier.weight(1f),
                                    style = MochiButtonStyle.Filled,
                                ) { MochiText(tr("ab_loop_set_a", "设起点 A")) }
                                MochiButton(
                                    onClick = { model.setAbLoopPointB() },
                                    modifier = Modifier.weight(1f),
                                    style = MochiButtonStyle.Filled,
                                ) { MochiText(tr("ab_loop_set_b", "设终点 B")) }
                            }
                            if (loopA >= 0L) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    MochiButton(onClick = { model.nudgeAbLoopA(-1000L) }, modifier = Modifier.weight(1f), style = MochiButtonStyle.Tonal) { MochiText("A -1s") }
                                    MochiButton(onClick = { model.nudgeAbLoopA(1000L) }, modifier = Modifier.weight(1f), style = MochiButtonStyle.Tonal) { MochiText("A +1s") }
                                    if (loopB > 0L) {
                                        MochiButton(onClick = { model.nudgeAbLoopB(-1000L) }, modifier = Modifier.weight(1f), style = MochiButtonStyle.Tonal) { MochiText("B -1s") }
                                        MochiButton(onClick = { model.nudgeAbLoopB(1000L) }, modifier = Modifier.weight(1f), style = MochiButtonStyle.Tonal) { MochiText("B +1s") }
                                    }
                                }
                            }
                            MochiButton(
                                onClick = { model.loopCurrentLyricLine() },
                                enabled = model.lyrics.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth(),
                                style = MochiButtonStyle.Tonal,
                            ) { MochiText(tr("ab_loop_current_lyric", "循环当前歌词句")) }
                            if (loopA >= 0L || loopB > 0L) {
                                MochiButton(
                                    onClick = { model.clearAbLoop() },
                                    modifier = Modifier.fillMaxWidth(),
                                    style = MochiButtonStyle.Tonal,
                                ) { MochiText(tr("ab_loop_clear", "清除循环")) }
                            }
                        }
                    }
                }
                run {
                    val lyricOffsetRevision = model.app.lyricOffsets.revision
                    val lyricOffsetMs = remember(song.key, lyricOffsetRevision) {
                        model.app.lyricOffsets.offsetMs(song.key)
                    }
                    val offsetSummary = when {
                        lyricOffsetMs > 0 -> tr("lyric_offset_later_value", "延后 %1$.1f 秒").format(lyricOffsetMs / 1000f)
                        lyricOffsetMs < 0 -> tr("lyric_offset_earlier_value", "提前 %1$.1f 秒").format(-lyricOffsetMs / 1000f)
                        else -> tr("timer_off", "未开启")
                    }
                    MochiSheetPageLink(
                        title = tr("lyric_offset", "歌词校准"),
                        enabled = true,
                        anchor = { onClick, enabled ->
                            MochiSheetListRow(
                                title = tr("lyric_offset", "歌词校准"),
                                value = offsetSummary,
                                leading = {
                                    ui.feice.mochi.icons.MochiIonicon(
                                        "timer",
                                        style = ui.feice.mochi.icons.MochiIconStyle.Filled,
                                        tint = effectiveExpressive?.onSurface ?: ui.feice.mochi.theme.MochiTheme.colorScheme.onSurface,
                                    )
                                },
                                chevron = true,
                                enabled = enabled,
                                onClick = onClick,
                            )
                        },
                    ) {
                        val fg = effectiveExpressive?.onSurface ?: sheetForeground()
                        AuraSheetListCard {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                MochiText(
                                    tr("lyric_offset_summary", "歌词比歌声快或慢时，按歌曲单独微调。正值让歌词延后出现，并同步到悬浮歌词、歌词岛和蓝牙歌词。"),
                                    color = fg.copy(alpha = 0.72f),
                                    style = TextStyle(fontSize = 13.sp),
                                )
                                MochiText(
                                    offsetSummary,
                                    color = fg,
                                    style = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold),
                                )
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    MochiButton(
                                        onClick = { model.adjustCurrentLyricOffset(-btm.m.auraplayer.lyrics.LYRIC_OFFSET_COARSE_STEP_MS) },
                                        modifier = Modifier.weight(1f),
                                        style = MochiButtonStyle.Tonal,
                                    ) { MochiText(tr("lyric_offset_earlier_coarse", "提前 0.5 秒")) }
                                    MochiButton(
                                        onClick = { model.adjustCurrentLyricOffset(btm.m.auraplayer.lyrics.LYRIC_OFFSET_COARSE_STEP_MS) },
                                        modifier = Modifier.weight(1f),
                                        style = MochiButtonStyle.Tonal,
                                    ) { MochiText(tr("lyric_offset_later_coarse", "延后 0.5 秒")) }
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    MochiButton(
                                        onClick = { model.adjustCurrentLyricOffset(-btm.m.auraplayer.lyrics.LYRIC_OFFSET_STEP_MS) },
                                        modifier = Modifier.weight(1f),
                                        style = MochiButtonStyle.Filled,
                                    ) { MochiText(tr("lyric_offset_earlier_fine", "提前 0.1 秒")) }
                                    MochiButton(
                                        onClick = { model.adjustCurrentLyricOffset(btm.m.auraplayer.lyrics.LYRIC_OFFSET_STEP_MS) },
                                        modifier = Modifier.weight(1f),
                                        style = MochiButtonStyle.Filled,
                                    ) { MochiText(tr("lyric_offset_later_fine", "延后 0.1 秒")) }
                                }
                                MochiButton(
                                    onClick = { model.resetCurrentLyricOffset() },
                                    enabled = lyricOffsetMs != 0,
                                    modifier = Modifier.fillMaxWidth(),
                                    style = MochiButtonStyle.Tonal,
                                ) { MochiText(tr("lyric_offset_reset", "恢复同步")) }
                            }
                        }
                    }
                }
                run {
                    val ambientEngine = model.app.ambientSoundscape
                    val ambient by ambientEngine.state.collectAsState()
                    val ambientSummary = when {
                        !ambient.enabled -> tr("timer_off", "未开启")
                        ambient.activePresetId != null -> ambientPresetLabel(ambient.activePresetId)
                        ambient.activeLayerCount > 0 -> tr("ambient_layers_active", "%d 层氛围").format(ambient.activeLayerCount)
                        else -> tr("timer_off", "未开启")
                    }
                    MochiSheetPageLink(
                        title = tr("ambient_title", "伴听氛围"),
                        enabled = true,
                        anchor = { onClick, enabled ->
                            MochiSheetListRow(
                                title = tr("ambient_title", "伴听氛围"),
                                value = ambientSummary,
                                leading = {
                                    ui.feice.mochi.icons.MochiIonicon(
                                        "rainy",
                                        style = ui.feice.mochi.icons.MochiIconStyle.Filled,
                                        tint = effectiveExpressive?.onSurface ?: ui.feice.mochi.theme.MochiTheme.colorScheme.onSurface,
                                    )
                                },
                                chevron = true,
                                enabled = enabled,
                                onClick = onClick,
                            )
                        },
                    ) {
                        AuraSheetListCard {
                            MochiSheetListRow(
                                title = tr("ambient_enable", "开启伴听氛围"),
                                subtitle = tr("ambient_enable_hint", "实时合成环境声，不占用音频焦点"),
                                trailing = { MochiSwitch(checked = ambient.enabled, onCheckedChange = ambientEngine::setEnabled) },
                                onClick = { ambientEngine.setEnabled(!ambient.enabled) },
                            )
                            MochiSheetListRow(
                                title = tr("ambient_follow_playback", "跟随音乐启停"),
                                trailing = { MochiSwitch(checked = ambient.followPlayback, onCheckedChange = ambientEngine::setFollowPlayback) },
                                onClick = { ambientEngine.setFollowPlayback(!ambient.followPlayback) },
                            )
                        }
                        AuraSheetListCard {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    for (preset in listOf(AmbientPreset.VINYL_CAFE, AmbientPreset.RAINY_STUDY)) {
                                        MochiButton(
                                            onClick = {
                                                ambientEngine.applyPreset(preset)
                                                if (!ambient.enabled) ambientEngine.setEnabled(true)
                                            },
                                            modifier = Modifier.weight(1f),
                                            style = if (ambient.activePresetId == preset.id) MochiButtonStyle.Filled else MochiButtonStyle.Tonal,
                                        ) { MochiText(ambientPresetLabel(preset.id)) }
                                    }
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    for (preset in listOf(AmbientPreset.WINTER_HEARTH, AmbientPreset.DEEP_TIDE)) {
                                        MochiButton(
                                            onClick = {
                                                ambientEngine.applyPreset(preset)
                                                if (!ambient.enabled) ambientEngine.setEnabled(true)
                                            },
                                            modifier = Modifier.weight(1f),
                                            style = if (ambient.activePresetId == preset.id) MochiButtonStyle.Filled else MochiButtonStyle.Tonal,
                                        ) { MochiText(ambientPresetLabel(preset.id)) }
                                    }
                                }
                            }
                        }
                        AuraSheetListCard {
                            Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                                EditableSliderPreference(
                                    title = tr("ambient_master", "氛围总音量"),
                                    value = ambient.masterVolume,
                                    valueText = "${(ambient.masterVolume * 100f).roundToInt()}%",
                                    valueRange = 0f..1f,
                                    steps = 0,
                                    defaultValue = 0.45f,
                                    onValueChange = ambientEngine::setMasterVolume,
                                    onValueChangeFinished = {},
                                )
                                EditableSliderPreference(
                                    title = tr("ambient_vinyl", "黑胶底噪"),
                                    value = ambient.vinylLevel,
                                    valueText = "${(ambient.vinylLevel * 100f).roundToInt()}%",
                                    valueRange = 0f..1f,
                                    steps = 0,
                                    defaultValue = 0f,
                                    onValueChange = ambientEngine::setVinylLevel,
                                    onValueChangeFinished = {},
                                )
                                EditableSliderPreference(
                                    title = tr("ambient_rain", "窗外细雨"),
                                    value = ambient.rainLevel,
                                    valueText = "${(ambient.rainLevel * 100f).roundToInt()}%",
                                    valueRange = 0f..1f,
                                    steps = 0,
                                    defaultValue = 0f,
                                    onValueChange = ambientEngine::setRainLevel,
                                    onValueChangeFinished = {},
                                )
                                EditableSliderPreference(
                                    title = tr("ambient_fire", "壁炉噼啪"),
                                    value = ambient.fireLevel,
                                    valueText = "${(ambient.fireLevel * 100f).roundToInt()}%",
                                    valueRange = 0f..1f,
                                    steps = 0,
                                    defaultValue = 0f,
                                    onValueChange = ambientEngine::setFireLevel,
                                    onValueChangeFinished = {},
                                )
                                EditableSliderPreference(
                                    title = tr("ambient_ocean", "深海潮汐"),
                                    value = ambient.oceanLevel,
                                    valueText = "${(ambient.oceanLevel * 100f).roundToInt()}%",
                                    valueRange = 0f..1f,
                                    steps = 0,
                                    defaultValue = 0f,
                                    onValueChange = ambientEngine::setOceanLevel,
                                    onValueChangeFinished = {},
                                )
                            }
                        }
                    }
                }
                MochiSheetListRow(
                    title = tr("beat_lab_title", "律动实验室"),
                    subtitle = tr("beat_lab_subtitle", "音符捕手 · 拍速雷达 · 今日乐签"),
                    leading = {
                        ui.feice.mochi.icons.MochiIonicon(
                            "sparkles",
                            style = ui.feice.mochi.icons.MochiIconStyle.Filled,
                            tint = effectiveExpressive?.onSurface ?: ui.feice.mochi.theme.MochiTheme.colorScheme.onSurface,
                        )
                    },
                    chevron = true,
                    onClick = {
                        dismiss()
                        closePlayer()
                        openPage("aura_beat_lab")
                    },
                )
            }
        }
    }
    copyAllSheet()
    if (!song.cloud) {
        AudioInfoDialog(
            song = song,
            show = show && audioInfoOpen,
            playingFormat = model.audioFormat.takeIf { model.current?.key == song.key },
            onDismissRequest = { audioInfoOpen = false },
        )
    }

}

@Composable
private fun SheetMultiplierPage(
    icon: ImageVector,
    title: String,
    summary: String,
    expressive: PlayerExpressiveColors?,
    content: @Composable () -> Unit,
) {
    MochiSheetPageLink(
        title = title,
        enabled = true,
        anchor = { onClick, enabled ->
            SheetActionRow(icon, title, summary, enabled = enabled, expressive = expressive, onClick = onClick)
        },
    ) { content() }
}

@Composable
private fun SheetMultiplierCard(
    title: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    defaultValue: Float,
    onChange: (Float) -> Unit,
    onChangeFinished: () -> Unit,
    onReset: () -> Unit,
) {
    AuraSheetListCard {
        Column(Modifier.fillMaxWidth().padding(bottom = 14.dp)) {
            EditableSliderPreference(
                title = title,
                value = value,
                valueText = multiplierText(value),
                valueRange = range,
                steps = 0,
                defaultValue = defaultValue,
                onValueChange = { onChange((it * 100f).roundToInt() / 100f) },
                onValueChangeFinished = onChangeFinished,
            )
            MochiButton(
                onClick = onReset,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                style = MochiButtonStyle.Tonal,
            ) { MochiText(tr("恢复默认数值", "恢复默认数值")) }
        }
    }
}

@Composable
private fun SheetLyricSizePreview(
    scale: Float,
    appearance: NowPlayingConfig,
    expressive: PlayerExpressiveColors?,
    fontFamily: androidx.compose.ui.text.font.FontFamily? = null,
) {
    val previewScale = scale * .8f
    val mainScale = previewScale * lyricScaleMultiplier(appearance.mainLyricScalePercent)
    val secondaryScale = previewScale * lyricScaleMultiplier(appearance.bgLyricScalePercent)
    val foreground = expressive?.onSurface ?: sheetForeground()
    val spec = lyricThemeSpec(appearance.lyricTheme)
    AuraSheetListCard {
        Column(
            Modifier.fillMaxWidth()
                .height(168.dp)
                .verticalScroll(rememberScrollState())
                .horizontalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp, androidx.compose.ui.Alignment.CenterVertically),
        ) {
            if (mainScale > 0f) {
                MochiText(
                    tr("lyric_size_preview_original", "「こんな歌あったね」って\n出会いを数えられるように"),
                    color = foreground,
                    style = TextStyle(
                        fontFamily = fontFamily,
                        fontSize = (PLAYER_MAIN_LYRIC_SP * mainScale).sp,
                        lineHeight = (PLAYER_MAIN_LYRIC_SP * mainScale * 1.2f).sp,
                        fontWeight = FontWeight(spec.mainWeight),
                    ),
                )
            }
            if (secondaryScale > 0f) {
                val size = PLAYER_SECONDARY_LYRIC_SP * secondaryScale
                val pronunciation = tr("lyric_size_preview_pronunciation", "“Konna uta atta ne” tte,\ndeai o kazoerareru yō ni")
                val translation = tr("lyric_size_preview_translation", "愿我们能说着「有过这样一首歌呢」\n细数每一次相遇")
                MochiText(
                    text = "$pronunciation\n$translation",
                    color = foreground.copy(alpha = .75f),
                    style = TextStyle(
                        fontFamily = fontFamily,
                        fontSize = size.sp,
                        lineHeight = (size * 1.25f).sp,
                        fontWeight = FontWeight(spec.subWeight),
                    ),
                )
            }
        }
    }
}

internal fun qualityDropdownItems(
    levels: List<CloudQuality>,
    selected: StreamQuality,
    label: (CloudQuality) -> String,
    onSelected: (CloudQuality) -> Unit,
): List<DropdownItem> = levels.map { level ->
    DropdownItem(label(level), selected = level.quality == selected, onClick = { onSelected(level) })
}

internal fun cloudQualityText(value: CloudQuality, stream: StreamInfo? = null, format: androidx.media3.common.Format? = null, isQq: Boolean = false): String {
    var audio = value.audio
    if (stream != null) audio = audio.copy(codec = stream.codec.ifBlank { audio.codec }, sampleRate = stream.sampleRate.takeIf { it > 0 } ?: audio.sampleRate,
        bitrate = stream.bitrate.takeIf { it > 0 } ?: audio.bitrate, bits = stream.bits.takeIf { it > 0 } ?: audio.bits).withFormat(format)
    return buildList {
        add(qualityName(value.quality, isQq)); if (audio.codec.isNotBlank()) add(audio.codec.uppercase())
        val specs = buildList {
            if (audio.sampleRate > 0) add("${java.text.DecimalFormat("0.###").format(audio.sampleRate / 1000.0)} ${tr("khz", "kHz")}")
            if (audio.bits > 0) add("${audio.bits}-${tr("bit", "bit")}")
            if (audio.bitrate > 0) add("${audio.bitrate / 1000}${tr("kbps", "kb/s")}")
        }
        if (specs.isNotEmpty()) add(specs.joinToString(" / "))
    }.joinToString(" · ")
}

internal fun cloudDownloadText(value: CloudQuality, song: btm.m.auraplayer.data.Song): String {
    val bytes = if (value.audio.bitrate > 0 && song.duration > 0)
        value.audio.bitrate.toLong() * song.duration / 1000L / 8L else 0L
    val size = if (bytes > 0) String.format(Locale.US, "%.1f MB", bytes / (1024f * 1024f)) else "—"
    return "${qualityName(value.quality)} · $size"
}
private fun timerText(ms: Long) = "${(ms + 999) / 60_000}:${((ms + 999) / 1000 % 60).toString().padStart(2, '0')}"
private fun loopClockText(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L)
    return "${totalSec / 60}:${(totalSec % 60).toString().padStart(2, '0')}"
}
internal fun ambientPresetLabel(id: String?): String = when (id) {
    AmbientPreset.VINYL_CAFE.id -> tr("ambient_preset_vinyl_cafe", "黑胶咖啡馆")
    AmbientPreset.RAINY_STUDY.id -> tr("ambient_preset_rainy_study", "雨夜书房")
    AmbientPreset.WINTER_HEARTH.id -> tr("ambient_preset_winter_hearth", "炉火冬夜")
    AmbientPreset.DEEP_TIDE.id -> tr("ambient_preset_deep_tide", "深海潮汐")
    else -> tr("ambient_title", "伴听氛围")
}
private fun speedText(speed: Float) = speed.toString().removeSuffix(".0") + "×"
private fun multiplierText(value: Float) = String.format(Locale.US, "%.2f×", value)
