// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.data.LocalArtworkThumbnail
import btm.m.auraplayer.data.LocalFolderKind
import btm.m.auraplayer.data.LocalFolderNode
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.data.buildLocalFolderTree
import kotlinx.coroutines.flow.collectLatest
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.ConvertFile
import top.yukonga.miuix.kmp.icon.symbol.FolderFill
import top.yukonga.miuix.kmp.icon.symbol.More
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import ui.feice.mochi.icons.MochiIconStyle
import ui.feice.mochi.icons.MochiIonicon
import kotlin.random.Random

private const val FOLDER_PATH_SEPARATOR = "\u0001"
private const val FOLDER_COVER_LIMIT = 4

internal fun localFolderRoute(pathKeys: List<String>): String =
    if (pathKeys.isEmpty()) "folders" else "folder:" + Uri.encode(pathKeys.joinToString(FOLDER_PATH_SEPARATOR))

internal fun decodeLocalFolderRoute(route: String): List<String> {
    if (!route.startsWith("folder:")) return emptyList()
    val decoded = Uri.decode(route.substringAfter("folder:")).orEmpty()
    return if (decoded.isEmpty()) emptyList() else decoded.split(FOLDER_PATH_SEPARATOR)
}

internal fun localFolderRouteTitle(model: AuraViewModel, route: String): String {
    val path = decodeLocalFolderRoute(route)
    if (path.isEmpty()) return tr("folders", "文件夹")
    val root = buildLocalFolderTree(model.songs)
    val resolved = root.existingPath(path)
    if (resolved.size != path.size) return tr("folders", "文件夹")
    return localFolderDisplayName(root.resolve(resolved))
}

@Composable
internal fun LocalFoldersRoutePage(
    model: AuraViewModel,
    back: () -> Unit,
    open: (String) -> Unit,
    folderPath: List<String> = emptyList(),
) {
    val root = remember(model.songs) { buildLocalFolderTree(model.songs) }
    val resolvedPath = remember(root, folderPath) { root.existingPath(folderPath) }
    val folderMissing = folderPath.isNotEmpty() && resolvedPath.size != folderPath.size
    val current = remember(root, resolvedPath, folderMissing) {
        if (folderMissing) null else root.resolve(resolvedPath)
    }
    var searchExpanded by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val keyboard = LocalSoftwareKeyboardController.current

    fun clearSearch() {
        searchExpanded = false
        searchQuery = ""
        keyboard?.hide()
    }

    fun navigateBack() {
        if (searchExpanded || searchQuery.isNotEmpty()) clearSearch()
        else back()
    }

    BackHandler(enabled = searchExpanded || searchQuery.isNotEmpty()) {
        clearSearch()
    }

    val searching = searchQuery.isNotBlank()
    val searchTerms = remember(searchQuery) {
        searchQuery.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    }
    val visibleFolders = remember(current, searchTerms, searching) {
        val node = current ?: return@remember emptyList()
        if (!searching) node.folders
        else node.searchFolders(searchTerms, ::localFolderDisplayName)
    }
    val visibleSongs = remember(current, searchTerms, searching) {
        val node = current ?: return@remember emptyList()
        if (!searching) node.songs
        else node.searchSongs(searchTerms)
    }
    val playableSongs = remember(current, visibleSongs, searching) {
        val node = current ?: return@remember emptyList()
        if (searching) visibleSongs else node.descendantSongs
    }
    val hasLibrary = root.descendantSongs.isNotEmpty()
    val title = when {
        current == null || current.kind == LocalFolderKind.ROOT -> tr("folders", "文件夹")
        else -> localFolderDisplayName(current)
    }

    val chromeSpace = if (model.current != null) {
        104 + model.settings.value.navigationOffsetDp.coerceAtLeast(0)
    } else 28

    AppPage(
        title = title,
        onBack = ::navigateBack,
        toolbarActionsInset = if (hasLibrary && current != null) MochiToolbarGroupTitleInset else 64.dp,
        actions = {
            val searchAction = if (hasLibrary && current != null) {
                ToolbarAction(
                    icon = MiuixIcons.Symbol.Search.toImageVector(),
                    label = tr("search", "搜索"),
                ) {
                    if (searchExpanded && searchQuery.isEmpty()) {
                        clearSearch()
                    } else {
                        searchExpanded = true
                    }
                }
            } else null

            val menuActions = buildList {
                if (playableSongs.isNotEmpty()) {
                    add(
                        ToolbarMenuItem(
                            label = tr("play", "播放"),
                            icon = MiuixIcons.Symbol.ConvertFile.toImageVector(),
                        ) {
                            model.play(playableSongs, 0)
                        },
                    )
                    add(
                        ToolbarMenuItem(
                            label = tr("shuffle", "随机播放"),
                            icon = MiuixIcons.Symbol.ConvertFile.toImageVector(),
                        ) {
                            model.play(playableSongs, shuffle = true)
                        },
                    )
                }
            }

            MochiToolbarMenu(
                actions = menuActions,
                companion = searchAction,
                icon = MiuixIcons.Symbol.More.toImageVector(),
            )
        },
        header = {
            AnimatedVisibility(
                visible = searchExpanded || searchQuery.isNotEmpty(),
                enter = expandVertically(tween(200, easing = FastOutSlowInEasing)) + fadeIn(tween(180)),
                exit = shrinkVertically(tween(180, easing = FastOutSlowInEasing)) + fadeOut(tween(140)),
            ) {
                PlaylistHeaderSearchBar(
                    query = searchQuery,
                    expanded = searchExpanded,
                    onQueryChange = { searchQuery = it },
                    onExpandedChange = { expanded ->
                        searchExpanded = expanded
                        if (!expanded) searchQuery = ""
                    },
                    onSearch = { keyboard?.hide() },
                    placeholder = tr("folders_search_hint", "搜索文件夹或歌曲"),
                )
            }
        },
    ) { padding, _ ->
        val contentPadding = PaddingValues(
            start = LocalAuraLayout.current.pageMargin,
            top = padding.calculateTopPadding() + 4.dp,
            end = LocalAuraLayout.current.pageMargin,
            bottom = padding.calculateBottomPadding() + chromeSpace.dp,
        )
        LocalFoldersBody(
            model = model,
            hasLibrary = hasLibrary && !folderMissing,
            folders = visibleFolders,
            songs = visibleSongs,
            playQueue = if (searching) visibleSongs else current?.songs.orEmpty(),
            contentPadding = contentPadding,
            searching = searching,
            onOpenFolder = { folder ->
                clearSearch()
                val nextPath = root.pathTo(folder.key) ?: (resolvedPath + folder.key)
                open(localFolderRoute(nextPath))
            },
            onClearSearch = ::clearSearch,
        )
    }
}

@Composable
private fun LocalFoldersBody(
    model: AuraViewModel,
    hasLibrary: Boolean,
    folders: List<LocalFolderNode>,
    songs: List<Song>,
    playQueue: List<Song>,
    contentPadding: PaddingValues,
    searching: Boolean,
    onOpenFolder: (LocalFolderNode) -> Unit,
    onClearSearch: () -> Unit,
) {
    val palette = rememberCatalogBrowsePalette()
    val listState = rememberLazyListState()
    val context = LocalContext.current
    LaunchedEffect(folders, songs, searching) { listState.scrollToItem(0) }
    LaunchedEffect(folders, context) {
        if (folders.isEmpty()) return@LaunchedEffect
        snapshotFlow {
            val info = listState.layoutInfo.visibleItemsInfo
            info.firstOrNull()?.index?.let { it..info.last().index }
        }.collectLatest { range ->
            if (range == null) return@collectLatest
            val start = range.first.coerceAtLeast(0)
            val end = (range.last + 6).coerceAtMost(folders.lastIndex)
            if (start <= end) {
                val upcoming = folders.subList(start, end + 1).flatMap(::folderCoverSongs)
                LocalArtworkThumbnail.prefetchCached(context, upcoming)
            }
        }
    }

    LazyColumn(
        modifier = pageContentModifier(),
        state = listState,
        contentPadding = contentPadding,
    ) {
        if (!hasLibrary) {
            item(key = "folders_empty") {
                EmptyState(
                    title = tr("folders_empty", "没有可浏览的文件夹"),
                    summary = tr("folders_empty_summary", "扫描到的本地音乐会按存储目录显示在这里"),
                )
            }
        } else if (folders.isEmpty() && songs.isEmpty()) {
            item(key = "folders_search_empty") {
                EmptyState(
                    title = tr("folders_no_matching", "没有匹配的文件夹或歌曲"),
                    summary = tr("catalog_search_empty_summary", "换个关键词试试，或清空当前筛选"),
                    action = tr("clear", "清空"),
                    onAction = onClearSearch,
                )
            }
        } else {
            itemsIndexed(
                items = folders,
                key = { _, folder -> folder.key },
                contentType = { _, _ -> "folder_row" },
            ) { index, folder ->
                LocalFolderListRow(
                    folder = folder,
                    isFirst = index == 0,
                    isLast = index == folders.lastIndex,
                    palette = palette,
                    onOpen = { onOpenFolder(folder) },
                    onQuickPlay = {
                        if (folder.descendantSongs.isNotEmpty()) model.play(folder.descendantSongs, 0)
                    },
                )
            }
            if (folders.isNotEmpty() && songs.isNotEmpty()) {
                item(key = "folders_songs_gap") { Spacer(Modifier.height(14.dp)) }
            }
            itemsIndexed(
                items = songs,
                key = { _, song -> song.key },
                contentType = { _, _ -> "folder_song_row" },
            ) { _, song ->
                SongRow(
                    song = song,
                    model = model,
                    onClick = {
                        val index = playQueue.indexOfFirst { it.key == song.key }.coerceAtLeast(0)
                        val queue = playQueue.ifEmpty { listOf(song) }
                        model.play(queue, index.coerceAtMost(queue.lastIndex))
                    },
                    useLocalThumbnail = true,
                )
            }
        }
    }
}

@Composable
private fun LocalFolderListRow(
    folder: LocalFolderNode,
    isFirst: Boolean,
    isLast: Boolean,
    palette: CatalogBrowsePalette,
    onOpen: () -> Unit,
    onQuickPlay: () -> Unit,
) {
    val containerShape = remember(isFirst, isLast, palette.squircle) {
        groupedListRowShape(isFirst = isFirst, isLast = isLast, radius = 22.dp, squircle = palette.squircle)
    }
    val iconShape = remember(palette.squircle) { catalogShape(13.dp, palette.squircle) }
    val (sourceModifier, seamlessClick) = rememberSeamlessClick(
        cornerRadius = 18.dp,
        squircle = palette.squircle,
        containerColor = palette.card,
        onClick = onOpen,
    )
    val metaText = remember(folder.folders.size, folder.descendantSongs.size) {
        val parts = mutableListOf<String>()
        if (folder.folders.isNotEmpty()) {
            parts += "%d %s".format(folder.folders.size, tr("folder_count", "个文件夹"))
        }
        parts += tr("catalog_track_count_short", "%d 首").format(folder.descendantSongs.size)
        parts.joinToString(" · ")
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(sourceModifier)
            .clip(containerShape)
            .background(palette.card)
            .clickable(onClick = seamlessClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LocalFolderCover(
                folder = folder,
                shape = iconShape,
                palette = palette,
                modifier = Modifier.size(62.dp),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 13.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = localFolderDisplayName(folder),
                    color = palette.title,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = metaText,
                    color = palette.meta,
                    style = MiuixTheme.textStyles.footnote1.copy(
                        fontSize = 12.sp,
                        fontFeatureSettings = "tnum",
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = onQuickPlay,
                modifier = Modifier.size(36.dp),
            ) {
                MochiIonicon(
                    name = "play",
                    style = MochiIconStyle.Filled,
                    tint = palette.accent,
                    size = 18.dp,
                )
            }
            Image(
                imageVector = MiuixIcons.Symbol.ChevronForward.toImageVector(),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                colorFilter = ColorFilter.tint(palette.meta.copy(alpha = 0.7f)),
            )
        }
        if (!isLast) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 89.dp, end = 16.dp)
                    .height(0.5.dp)
                    .background(palette.divider),
            )
        }
    }
}

@Composable
private fun LocalFolderCover(
    folder: LocalFolderNode,
    shape: androidx.compose.ui.graphics.Shape,
    palette: CatalogBrowsePalette,
    modifier: Modifier = Modifier,
) {
    val covers = remember(folder.key, folder.descendantSongs) { folderCoverArtworks(folder) }
    Box(
        modifier = modifier
            .clip(shape)
            .background(Brush.verticalGradient(listOf(palette.placeholderTop, palette.placeholderBottom)))
            .border(0.5.dp, palette.artworkRim, shape),
        contentAlignment = Alignment.Center,
    ) {
        when (covers.size) {
            0 -> Image(
                imageVector = MiuixIcons.Symbol.FolderFill.toImageVector(),
                contentDescription = null,
                modifier = Modifier.size(28.dp),
                colorFilter = ColorFilter.tint(palette.accent),
            )
            1 -> FolderCoverTile(covers[0], Modifier.fillMaxSize())
            2 -> Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                FolderCoverTile(covers[0], Modifier.weight(1f).fillMaxHeight())
                FolderCoverTile(covers[1], Modifier.weight(1f).fillMaxHeight())
            }
            3 -> Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                FolderCoverTile(covers[0], Modifier.weight(1f).fillMaxHeight())
                Column(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    FolderCoverTile(covers[1], Modifier.weight(1f).fillMaxWidth())
                    FolderCoverTile(covers[2], Modifier.weight(1f).fillMaxWidth())
                }
            }
            else -> Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    FolderCoverTile(covers[0], Modifier.weight(1f).fillMaxHeight())
                    FolderCoverTile(covers[1], Modifier.weight(1f).fillMaxHeight())
                }
                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    FolderCoverTile(covers[2], Modifier.weight(1f).fillMaxHeight())
                    FolderCoverTile(covers[3], Modifier.weight(1f).fillMaxHeight())
                }
            }
        }
    }
}

@Composable
private fun FolderCoverTile(uri: String, modifier: Modifier = Modifier) {
    Artwork(
        uri = uri,
        modifier = modifier,
        circular = false,
        adaptIrregular = false,
        shape = RectangleShape,
        useMemoryPlaceholderScan = false,
        useLocalThumbnail = true,
    )
}

private fun folderCoverSongs(folder: LocalFolderNode): List<Song> {
    val unique = LinkedHashMap<String, Song>()
    folder.descendantSongs.forEach { song ->
        if (song.artwork.isNotBlank() && song.artwork !in unique) unique[song.artwork] = song
    }
    val songs = unique.values.toList()
    if (songs.size <= FOLDER_COVER_LIMIT) return songs
    return songs.shuffled(Random(folder.key.hashCode())).take(FOLDER_COVER_LIMIT)
}

private fun folderCoverArtworks(folder: LocalFolderNode): List<String> =
    folderCoverSongs(folder).map { it.artwork }

private fun localFolderDisplayName(folder: LocalFolderNode): String = when (folder.kind) {
    LocalFolderKind.ROOT -> tr("folders", "文件夹")
    LocalFolderKind.VOLUME -> localFolderVolumeLabel(folder.volume)
    LocalFolderKind.UNFILED -> tr("folders_unfiled", "未归类")
    LocalFolderKind.DIRECTORY -> folder.name
}

private fun localFolderVolumeLabel(volume: String): String = when {
    volume == "external_primary" || volume == "primary" -> tr("internal_storage", "内部存储")
    volume.startsWith("workshop:") -> tr("folders_workshop_source", "工坊音源")
    else -> tr("storage_card", "存储卡")
}

private fun LocalFolderNode.searchFolders(
    terms: List<String>,
    displayName: (LocalFolderNode) -> String,
): List<LocalFolderNode> {
    val matched = ArrayList<LocalFolderNode>()
    fun walk(node: LocalFolderNode) {
        node.folders.forEach { child ->
            val haystack = listOf(displayName(child), child.name, child.path, child.volume).joinToString(" ")
            if (terms.all { haystack.contains(it, ignoreCase = true) }) matched += child
            walk(child)
        }
    }
    walk(this)
    return matched
}

private fun LocalFolderNode.searchSongs(terms: List<String>): List<Song> {
    val matched = ArrayList<Song>()
    fun walk(node: LocalFolderNode) {
        node.songs.forEach { song ->
            val haystack = listOf(song.title, song.artist, song.album, song.fileName, song.relativePath).joinToString(" ")
            if (terms.all { haystack.contains(it, ignoreCase = true) }) matched += song
        }
        node.folders.forEach(::walk)
    }
    walk(this)
    return matched
}
