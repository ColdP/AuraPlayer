// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.app.Activity
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.data.MissingCoverEngine
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.data.TagCompletionMatch
import btm.m.auraplayer.data.TagGap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import ui.feice.mochi.basic.MochiButton
import ui.feice.mochi.basic.MochiButtonStyle
import ui.feice.mochi.basic.Text as MochiText

@Composable
internal fun MissingCoversPage(
    model: AuraViewModel,
    padding: PaddingValues,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var scanning by remember { mutableStateOf(false) }
    var matching by remember { mutableStateOf(false) }
    var applying by remember { mutableStateOf(false) }
    var scanDone by remember { mutableIntStateOf(0) }
    var scanTotal by remember { mutableIntStateOf(0) }
    var gaps by remember { mutableStateOf<List<TagGap>>(emptyList()) }
    var matches by remember { mutableStateOf<Map<String, TagCompletionMatch>>(emptyMap()) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var scanned by remember { mutableStateOf(false) }
    var pendingApply by remember { mutableStateOf<List<TagCompletionMatch>>(emptyList()) }

    fun toast(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    fun reportProgress(done: Int, total: Int) {
        mainHandler.post {
            scanDone = done
            scanTotal = total
        }
    }

    fun latestSong(song: Song): Song = model.songs.firstOrNull { it.key == song.key } ?: song

    suspend fun refreshGaps(current: List<Song>): List<TagGap> = withContext(Dispatchers.IO) {
        MissingCoverEngine.inspectSongs(context, current.map(::latestSong))
    }

    fun gapSummary(gap: TagGap): String {
        val names = buildList {
            if (gap.missingCover) add(tr("missing_covers_cover", "封面"))
            gap.blankFields.forEach { add(tagFieldTitle(it)) }
        }
        return if (names.isEmpty()) tr("missing_covers_unmatched", "尚未匹配")
        else tr("missing_covers_gaps", "缺少：%s").format(names.joinToString("、"))
    }

    fun matchSummary(match: TagCompletionMatch): String {
        if (!match.hasChanges) return tr("missing_covers_no_match", "未找到可补全的信息")
        val names = buildList {
            if (match.coverUrl.isNotBlank()) add(tr("missing_covers_cover", "封面"))
            match.fields.keys.forEach { add(tagFieldTitle(it)) }
        }
        val source = tr(
            match.candidate?.source?.labelKey ?: "missing_covers",
            match.candidate?.source?.fallbackLabel.orEmpty(),
        )
        return tr("missing_covers_match_from", "来自 %s · %s").format(
            source,
            tr("missing_covers_will_fill", "将补全 %s").format(names.joinToString("、")),
        )
    }

    suspend fun applyMatches(targets: List<TagCompletionMatch>, mayRequestPermission: Boolean) {
        applying = true
        var succeeded = 0
        var failed = 0
        val retry = mutableListOf<TagCompletionMatch>()
        val permissionUris = mutableListOf<Uri>()
        val appliedKeys = mutableSetOf<String>()
        for (match in targets) {
            if (!match.hasChanges) {
                failed++
                continue
            }
            try {
                val draft = MissingCoverEngine.applyTags(context, match)
                model.localTagsSaved(match.song, draft)
                succeeded++
                appliedKeys += match.song.key
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                retry += match
                permissionUris += Uri.parse(match.song.uri)
            } catch (_: Exception) {
                failed++
            }
        }
        applying = false
        if (retry.isNotEmpty() && mayRequestPermission && permissionUris.isNotEmpty()) {
            pendingApply = retry
            if (succeeded > 0) {
                gaps = refreshGaps(gaps.map { it.song }.filterNot { it.key in appliedKeys })
                selected = selected.intersect(gaps.map { it.song.key }.toSet())
            }
            return
        }
        if (retry.isNotEmpty()) failed += retry.size
        pendingApply = emptyList()
        gaps = refreshGaps(gaps.map { it.song }.filterNot { it.key in appliedKeys })
        selected = selected.intersect(gaps.map { it.song.key }.toSet())
        toast(
            when {
                succeeded > 0 && failed == 0 -> tr("missing_covers_applied", "已补全 %d 首歌曲的标签").format(succeeded)
                succeeded > 0 -> tr("missing_covers_applied_partial", "已补全 %d 首，%d 首失败").format(succeeded, failed)
                else -> tr("missing_covers_apply_failed", "标签写入失败，请检查文件权限和音频格式")
            },
        )
    }

    val writePermission = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val retry = pendingApply
        pendingApply = emptyList()
        if (result.resultCode == Activity.RESULT_OK && retry.isNotEmpty()) {
            scope.launch { applyMatches(retry, mayRequestPermission = false) }
        } else if (retry.isNotEmpty()) {
            toast(tr("tag_permission_denied", "未获得修改权限，标签尚未保存"))
        }
    }

    LaunchedEffect(pendingApply) {
        val uris = pendingApply.map { Uri.parse(it.song.uri) }.distinct()
        if (uris.isEmpty()) return@LaunchedEffect
        runCatching {
            writePermission.launch(
                IntentSenderRequest.Builder(MediaStore.createWriteRequest(context.contentResolver, uris).intentSender).build(),
            )
        }.onFailure {
            pendingApply = emptyList()
            toast(tr("tag_permission_denied", "未获得修改权限，标签尚未保存"))
        }
    }

    fun startScan() {
        if (scanning || matching || applying) return
        scope.launch {
            scanning = true
            scanned = false
            matches = emptyMap()
            selected = emptySet()
            try {
                gaps = MissingCoverEngine.songsNeedingTags(context, model.songs, ::reportProgress)
                selected = gaps.map { it.song.key }.toSet()
                scanned = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toast(tr("missing_covers_scan_failed", "扫描歌曲标签失败，请稍后重试"))
            } finally {
                scanning = false
            }
        }
    }

    fun toggleSong(key: String, canSelect: Boolean) {
        if (!canSelect || scanning || matching || applying) return
        selected = if (key in selected) selected - key else selected + key
    }

    fun startMatch() {
        if (scanning || matching || applying || gaps.isEmpty()) return
        val targets = gaps.filter { it.song.key in selected }
        if (targets.isEmpty()) {
            toast(tr("missing_covers_select_songs", "请先选择要匹配的歌曲"))
            return
        }
        scope.launch {
            matching = true
            try {
                val found = MissingCoverEngine.matchTags(targets, ::reportProgress)
                matches = found.associateBy { it.song.key }
                selected = found.filter { it.hasChanges }.map { it.song.key }.toSet()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toast(tr("missing_covers_match_failed", "匹配标签失败，请检查网络后重试"))
            } finally {
                matching = false
            }
        }
    }

    AuraMochiTheme {
        LazyColumn(
            modifier = pageContentModifier(),
            contentPadding = padding,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item("intro") {
                Group(tr("missing_covers", "补全歌曲标签")) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            tr(
                                "missing_covers_summary",
                                "扫描本地歌曲中缺失的封面、艺术家、专辑、年份、音轨号和专辑艺术家，联网匹配后只补空白项，并顺带补全作曲、作词和发行日期。写入前会请求系统文件修改权限。",
                            ),
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        MochiButton(
                            onClick = { startScan() },
                            enabled = !scanning && !matching && !applying && model.songs.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            MochiText(
                                when {
                                    scanning -> tr("missing_covers_scanning", "正在扫描 %d / %d").format(scanDone, scanTotal.coerceAtLeast(1))
                                    else -> tr("missing_covers_scan", "扫描待补全歌曲")
                                },
                            )
                        }
                        if (scanned && gaps.isNotEmpty()) {
                            MochiButton(
                                onClick = { startMatch() },
                                enabled = !scanning && !matching && !applying && selected.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth(),
                                style = MochiButtonStyle.Tonal,
                            ) {
                                MochiText(
                                    if (matching) tr("missing_covers_matching", "正在匹配 %d / %d").format(scanDone, scanTotal.coerceAtLeast(1))
                                    else tr("missing_covers_match", "联网匹配标签"),
                                )
                            }
                        }
                    }
                }
            }
            if (scanned && gaps.isEmpty() && !scanning) {
                item("empty") {
                    EmptyState(
                        tr("missing_covers_empty", "没有需要补全的歌曲"),
                        tr("missing_covers_empty_summary", "当前本地曲库的封面和主要标签都已填写"),
                    )
                }
            }
            if (gaps.isNotEmpty()) {
                item("count") {
                    Text(
                        tr("missing_covers_found", "找到 %d 首标签不完整的歌曲").format(gaps.size),
                        modifier = Modifier.padding(horizontal = 8.dp),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                items(gaps, key = { it.song.key }) { gap ->
                    val song = gap.song
                    val match = matches[song.key]
                    val checked = song.key in selected
                    val canSelect = match == null || match.hasChanges
                    SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.dp) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable(enabled = canSelect && !scanning && !matching && !applying) {
                                    toggleSong(song.key, canSelect)
                                }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Artwork(match?.coverUrl?.ifBlank { song.artwork } ?: song.artwork, Modifier.size(52.dp), cornerRadius = 12.dp)
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(song.title.ifBlank { tr("unknown_title", "未命名歌曲") }, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(song.artist.ifBlank { tr("unknown_artist", "未知艺术家") }, fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    if (match == null) gapSummary(gap) else matchSummary(match),
                                    fontSize = 12.sp,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            AuraCheckbox(
                                checked = checked,
                                enabled = canSelect && !scanning && !matching && !applying,
                                onCheckedChange = { toggleSong(song.key, canSelect) },
                                modifier = Modifier.size(28.dp),
                            )
                        }
                    }
                }
                item("apply") {
                    MochiButton(
                        onClick = {
                            val targets = selected.mapNotNull { matches[it] }.filter { it.hasChanges }
                            if (targets.isEmpty()) {
                                toast(tr("missing_covers_select_first", "请先匹配并选择要写入的歌曲"))
                            } else {
                                scope.launch { applyMatches(targets, mayRequestPermission = true) }
                            }
                        },
                        enabled = !scanning && !matching && !applying && selected.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp),
                    ) {
                        MochiText(
                            if (applying) tr("saving", "正在保存…")
                            else tr("missing_covers_apply_selected", "写入所选标签（%d）").format(selected.size),
                        )
                    }
                }
            }
        }
    }
}
