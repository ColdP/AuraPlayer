// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.data.isQq
import btm.m.auraplayer.data.netease
import btm.m.auraplayer.data.qqMid
import btm.m.auraplayer.lyrics.LyricLine
import btm.m.auraplayer.playback.LyricCopyMode
import btm.m.auraplayer.ui.player.formatLyricsForCopy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.feice.mochi.basic.MochiButton
import ui.feice.mochi.basic.MochiSwitch
import ui.feice.mochi.basic.Text as MochiText

internal fun songShareText(song: Song): String {
    val title = song.title.ifBlank { song.fileName }.ifBlank { song.uri }
    val artist = song.artist.trim()
    val headline = if (artist.isNotBlank()) "$title - $artist" else title
    val link = songShareLink(song)
    return if (link.isNullOrBlank()) headline else "$headline\n$link"
}

internal fun songShareLink(song: Song): String? = when {
    song.isQq -> song.qqMid().takeIf { it.isNotBlank() }?.let { "https://y.qq.com/n/ryqq/songDetail/$it" }
    song.netease && song.id > 0L -> "https://music.163.com/song?id=${song.id}"
    else -> null
}

internal fun shareSong(context: Context, song: Song): Boolean {
    return runCatching {
        val intent = if (!song.cloud && song.uri.isNotBlank()) {
            val uri = Uri.parse(song.uri)
            Intent(Intent.ACTION_SEND).apply {
                type = context.contentResolver.getType(uri) ?: "audio/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, songShareText(song))
                putExtra(Intent.EXTRA_TITLE, song.title)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, songShareText(song))
                putExtra(Intent.EXTRA_TITLE, song.title)
            }
        }
        context.startActivity(Intent.createChooser(intent, tr("share_song", "分享歌曲")))
        true
    }.getOrElse {
        Toast.makeText(context, tr("share_song_failed", "无法打开分享面板，请稍后重试"), Toast.LENGTH_SHORT).show()
        false
    }
}

internal suspend fun loadLyricsForCopy(app: AuraApplication, song: Song): List<LyricLine> =
    withContext(Dispatchers.IO) {
        runCatching {
            app.lyricsRepository.resolveLyrics(song).last()
                .select(btm.m.auraplayer.playback.PlaybackPreferences(app).translationSource)
        }.getOrDefault(emptyList())
    }

internal fun copyLyricsText(context: Context, song: Song, lines: List<LyricLine>, mode: LyricCopyMode): Boolean {
    val text = formatLyricsForCopy(lines, mode)
    if (text.isBlank()) {
        Toast.makeText(context, tr("lyric_copy_all_empty", "这首歌暂无可复制的歌词"), Toast.LENGTH_SHORT).show()
        return false
    }
    copyToClipboard(context, song.title.ifBlank { tr("lyrics", "歌词") }, text)
    Toast.makeText(context, tr("copied", "已复制"), Toast.LENGTH_SHORT).show()
    return true
}

@Composable
internal fun rememberCopyAllLyricsAction(
    model: AuraViewModel,
    song: Song,
): Pair<() -> Unit, @Composable () -> Unit> {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sheetOpen by remember(song.key) { mutableStateOf(false) }
    var pendingLines by remember(song.key) { mutableStateOf<List<LyricLine>>(emptyList()) }
    val start = {
        scope.launch {
            val lines = loadLyricsForCopy(model.app, song)
            val saved = model.app.nowPlaying.state.value.lyricCopyMode
            if (saved == LyricCopyMode.ASK_EVERY_TIME) {
                pendingLines = lines
                sheetOpen = true
            } else {
                copyLyricsText(context, song, lines, saved)
            }
        }
        Unit
    }
    val sheet: @Composable () -> Unit = {
        LyricCopyAllSheet(
            show = sheetOpen,
            onDismiss = { sheetOpen = false },
            onCopy = { mode, rememberChoice ->
                copyLyricsText(context, song, pendingLines, mode)
                if (rememberChoice) model.app.nowPlaying.update { it.copy(lyricCopyMode = mode) }
                sheetOpen = false
            },
        )
    }
    return start to sheet
}

@Composable
internal fun LyricCopyAllSheet(
    show: Boolean,
    onDismiss: () -> Unit,
    onCopy: (LyricCopyMode, Boolean) -> Unit,
) {
    var copyMode by remember(show) { mutableStateOf(LyricCopyMode.ORIGINAL_ONLY) }
    var rememberChoice by remember(show) { mutableStateOf(false) }
    AuraActionSheet(
        show = show,
        title = tr("copy_all_lyrics", "复制全部歌词"),
        showCloseButton = true,
        onDismissRequest = onDismiss,
        initiallyExpanded = true,
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            AuraSheetListCard {
                val copyModes = listOf(
                    LyricCopyMode.ORIGINAL_ONLY to tr("lyric_copy_mode_original_only", "仅原文"),
                    LyricCopyMode.ORIGINAL_AND_TRANSLATION to tr("lyric_copy_mode_original_translation", "原文与翻译"),
                    LyricCopyMode.ORIGINAL_AND_PRONUNCIATION to tr("lyric_copy_mode_original_pronunciation", "原文与发音"),
                    LyricCopyMode.ORIGINAL_PRONUNCIATION_AND_TRANSLATION to tr("lyric_copy_mode_original_pronunciation_translation", "原文与发音与翻译"),
                    LyricCopyMode.PRONUNCIATION_AND_TRANSLATION to tr("lyric_copy_mode_pronunciation_translation", "发音与翻译"),
                )
                copyModes.forEach { (mode, label) ->
                    MochiSheetListRow(title = label, checked = copyMode == mode, onClick = { copyMode = mode })
                }
            }
            AuraSheetListCard {
                MochiSheetListRow(
                    title = tr("remember_choice", "记住选择"),
                    trailing = { MochiSwitch(rememberChoice, { rememberChoice = it }) },
                )
            }
            MochiButton(
                onClick = { onCopy(copyMode, rememberChoice) },
                modifier = Modifier.fillMaxWidth(),
            ) { MochiText(tr("copy", "复制")) }
        }
    }
}
