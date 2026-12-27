// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.content.Context
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.data.AppleMusicArtistLogoManager
import btm.m.auraplayer.data.LocalArtworkThumbnail
import btm.m.auraplayer.data.MusicCollection
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.data.decodeAlbumTrackOrder
import btm.m.auraplayer.data.extractSectionInitial
import btm.m.auraplayer.data.sortLocalAlbumTracks
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.effects.vibrancy
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Album1
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Contacts
import top.yukonga.miuix.kmp.icon.symbol.ConvertFile
import top.yukonga.miuix.kmp.icon.symbol.More
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.Sort1
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.symbol.toImageVector
import ui.feice.mochi.icons.MochiIconStyle
import ui.feice.mochi.icons.MochiIonicon
import java.text.Collator
import kotlin.math.roundToInt

private const val LOCAL_CATALOG_PREFS = "aura_local_catalog_browse"
private const val PREF_ALBUMS_VIEW = "albums_view"
private const val PREF_ARTISTS_VIEW = "artists_view"
private const val PREF_ALBUMS_SORT = "albums_sort"
private const val PREF_ARTISTS_SORT = "artists_sort"

internal enum class LocalCatalogViewMode(val key: String) {
    GRID("grid"),
    LIST("list");

    companion object {
        fun fromKey(raw: String?): LocalCatalogViewMode =
            entries.firstOrNull { it.key == raw } ?: GRID
    }
}

private enum class LocalAlbumSort(val key: String) {
    NAME_ASC("name_asc"),
    NAME_DESC("name_desc"),
    ARTIST("artist"),
    YEAR_DESC("year_desc"),
    TRACK_COUNT_DESC("track_count_desc"),
    RECENT_ADDED("recent_added");

    companion object {
        fun fromKey(raw: String?): LocalAlbumSort =
            entries.firstOrNull { it.key == raw } ?: NAME_ASC
    }
}

private enum class LocalArtistSort(val key: String) {
    NAME_ASC("name_asc"),
    NAME_DESC("name_desc"),
    TRACK_COUNT_DESC("track_count_desc"),
    ALBUM_COUNT_DESC("album_count_desc"),
    RECENT_ADDED("recent_added");

    companion object {
        fun fromKey(raw: String?): LocalArtistSort =
            entries.firstOrNull { it.key == raw } ?: NAME_ASC
    }
}

private data class LocalAlbumEntry(
    val key: String,
    val rawTitle: String,
    val displayTitle: String,
    val artist: String,
    val year: Int,
    val trackCount: Int,
    val totalDurationMs: Long,
    val latestAdded: Long,
    val artwork: String,
    val tracks: List<Song>,
    val collection: MusicCollection,
)

private data class LocalArtistEntry(
    val key: String,
    val rawName: String,
    val displayName: String,
    val albumCount: Int,
    val trackCount: Int,
    val latestAdded: Long,
    val fallbackArtwork: String,
    val albumNames: Set<String>,
    val tracks: List<Song>,
) {
    fun toCollection(resolvedArtwork: String? = null): MusicCollection = MusicCollection(
        key = key,
        title = rawName,
        subtitle = "$trackCount ${tr("song_count", "首歌曲")}",
        songs = tracks,
        artwork = resolvedArtwork?.takeIf { it.isNotBlank() } ?: fallbackArtwork,
    )
}

private data class CatalogBrowsePalette(
    val card: Color,
    val accent: Color,
    val title: Color,
    val subtitle: Color,
    val meta: Color,
    val divider: Color,
    val artworkRim: Color,
    val placeholderTop: Color,
    val placeholderBottom: Color,
    val squircle: Boolean,
)

@Composable
private fun rememberCatalogBrowsePalette(): CatalogBrowsePalette {
    val miuix = MiuixTheme.colorScheme
    val dark = miuix.surface.luminance() < 0.5f
    return when (LocalAppUiStyle.current) {
        AppUiStyle.ONE -> {
            val one = rememberActiveOneUiPalette()
            CatalogBrowsePalette(
                card = Color(one.card),
                accent = Color(one.accentDeep),
                title = Color(one.text),
                subtitle = Color(one.subText),
                meta = Color(one.subText).copy(alpha = 0.82f),
                divider = Color(one.divider).copy(alpha = 0.65f),
                artworkRim = Color(one.text).copy(alpha = if (dark) 0.12f else 0.08f),
                placeholderTop = Color(one.chip),
                placeholderBottom = Color(one.cardAlt),
                squircle = false,
            )
        }
        AppUiStyle.MATERIAL -> {
            val scheme = rememberActiveExpressiveScheme()
            CatalogBrowsePalette(
                card = scheme.surfaceContainerLow,
                accent = scheme.primary,
                title = scheme.onSurface,
                subtitle = scheme.onSurfaceVariant,
                meta = scheme.onSurfaceVariant.copy(alpha = 0.8f),
                divider = scheme.outlineVariant.copy(alpha = 0.55f),
                artworkRim = scheme.onSurface.copy(alpha = if (dark) 0.12f else 0.08f),
                placeholderTop = scheme.primaryContainer,
                placeholderBottom = scheme.surfaceContainerHigh,
                squircle = false,
            )
        }
        AppUiStyle.HYPER -> {
            CatalogBrowsePalette(
                card = miuix.surfaceContainer,
                accent = miuix.primary,
                title = miuix.onSurface,
                subtitle = miuix.onSurfaceVariantSummary,
                meta = miuix.onSurfaceVariantSummary.copy(alpha = 0.78f),
                divider = miuix.dividerLine.copy(alpha = if (dark) 0.55f else 0.7f),
                artworkRim = miuix.onSurface.copy(alpha = if (dark) 0.12f else 0.075f),
                placeholderTop = lerp(miuix.primaryContainer, miuix.surfaceContainer, 0.35f),
                placeholderBottom = miuix.surfaceContainer,
                squircle = true,
            )
        }
    }
}

private fun catalogShape(radius: Dp, squircle: Boolean): Shape =
    if (squircle) SmoothRoundedCornerShape(radius) else RoundedCornerShape(radius)

private fun localAlbumSortLabel(sort: LocalAlbumSort): String = when (sort) {
    LocalAlbumSort.NAME_ASC -> tr("sort_az", "名称 A–Z")
    LocalAlbumSort.NAME_DESC -> tr("sort_za", "名称 Z–A")
    LocalAlbumSort.ARTIST -> tr("sort_artist", "艺术家")
    LocalAlbumSort.YEAR_DESC -> tr("sort_year", "年份")
    LocalAlbumSort.TRACK_COUNT_DESC -> tr("catalog_sort_track_count", "歌曲数")
    LocalAlbumSort.RECENT_ADDED -> tr("sort_added", "添加日期")
}

private fun localArtistSortLabel(sort: LocalArtistSort): String = when (sort) {
    LocalArtistSort.NAME_ASC -> tr("sort_az", "名称 A–Z")
    LocalArtistSort.NAME_DESC -> tr("sort_za", "名称 Z–A")
    LocalArtistSort.TRACK_COUNT_DESC -> tr("catalog_sort_track_count", "歌曲数")
    LocalArtistSort.ALBUM_COUNT_DESC -> tr("catalog_sort_album_count", "专辑数")
    LocalArtistSort.RECENT_ADDED -> tr("sort_added", "添加日期")
}

private fun formatAlbumDurationSummary(totalDurationMs: Long): String {
    if (totalDurationMs <= 0L) return ""
    val totalMinutes = (totalDurationMs / 60_000L).coerceAtLeast(1L)
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    return if (hours > 0L) {
        tr("catalog_duration_hours_minutes", "%d 小时 %d 分钟").format(hours, minutes)
    } else {
        tr("catalog_duration_minutes", "%d 分钟").format(totalMinutes)
    }
}

@Composable
internal fun rememberAppleMusicArtistAvatar(
    artistName: String,
    enabled: Boolean,
    refreshNonce: Int = 0,
    indexReady: Boolean = true,
): String? {
    val context = LocalContext.current
    val fastScrolling = LocalFastScrolling.current
    val resolvable = remember(artistName, enabled) {
        enabled && AppleMusicArtistLogoManager.isResolvableArtistName(artistName)
    }
    var resolvedUrl by remember(artistName, resolvable, refreshNonce, indexReady) {
        mutableStateOf(
            if (resolvable && indexReady) AppleMusicArtistLogoManager.peekCachedArtistArtworkUrl(artistName)
            else null,
        )
    }
    LaunchedEffect(artistName, resolvable, refreshNonce, indexReady, fastScrolling) {
        if (!resolvable) {
            resolvedUrl = null
            return@LaunchedEffect
        }
        if (!indexReady) return@LaunchedEffect
        val cached = AppleMusicArtistLogoManager.peekCachedArtistArtworkUrl(artistName)
        if (!cached.isNullOrBlank()) {
            resolvedUrl = cached
            return@LaunchedEffect
        }
        if (fastScrolling) return@LaunchedEffect
        val media = AppleMusicArtistLogoManager.resolveArtistMedia(
            context = context,
            artistName = artistName,
            needLogo = false,
            needArtwork = true,
            needMotionVideo = false,
        )
        if (!media.artworkUrl.isNullOrBlank()) {
            resolvedUrl = media.artworkUrl
        }
    }
    return resolvedUrl
}

@Composable
internal fun LocalAlbumsRoutePage(
    model: AuraViewModel,
    back: () -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences(LOCAL_CATALOG_PREFS, Context.MODE_PRIVATE) }
    var viewMode by rememberSaveable {
        mutableStateOf(LocalCatalogViewMode.fromKey(prefs.getString(PREF_ALBUMS_VIEW, null)))
    }
    var sortOrder by rememberSaveable {
        mutableStateOf(LocalAlbumSort.fromKey(prefs.getString(PREF_ALBUMS_SORT, null)))
    }
    var searchExpanded by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val keyboard = LocalSoftwareKeyboardController.current

    fun updateViewMode(mode: LocalCatalogViewMode) {
        viewMode = mode
        prefs.edit().putString(PREF_ALBUMS_VIEW, mode.key).apply()
    }

    fun updateSort(sort: LocalAlbumSort) {
        sortOrder = sort
        prefs.edit().putString(PREF_ALBUMS_SORT, sort.key).apply()
    }

    val unknownAlbumLabel = tr("unknown_album", "未知专辑")
    val unknownArtistLabel = tr("unknown_artist", "未知艺术家")
    val allAlbums = remember(model.songs, unknownAlbumLabel, unknownArtistLabel) {
        model.songs
            .groupBy { "${it.volume}:${it.albumId}:${it.album}" }
            .map { (groupKey, rawTracks) ->
                val sortedTracks = sortLocalAlbumTracks(rawTracks)
                val first = sortedTracks.first()
                val rawTitle = first.album
                val displayTitle = rawTitle.trim().ifEmpty { unknownAlbumLabel }
                val primaryArtist = sortedTracks
                    .map { it.albumArtist.trim().ifEmpty { it.artist.trim() } }
                    .firstOrNull { it.isNotEmpty() }
                    ?: unknownArtistLabel
                val year = sortedTracks.maxOfOrNull { it.year }?.takeIf { it > 0 } ?: 0
                val latestAdded = sortedTracks.maxOfOrNull { it.added } ?: 0L
                val totalDuration = sortedTracks.sumOf { it.duration.coerceAtLeast(0L) }
                val artwork = sortedTracks.firstOrNull { it.artwork.isNotBlank() }?.artwork.orEmpty()
                LocalAlbumEntry(
                    key = "album:$groupKey",
                    rawTitle = rawTitle,
                    displayTitle = displayTitle,
                    artist = primaryArtist,
                    year = year,
                    trackCount = sortedTracks.size,
                    totalDurationMs = totalDuration,
                    latestAdded = latestAdded,
                    artwork = artwork,
                    tracks = sortedTracks,
                    collection = MusicCollection(
                        key = "album:$groupKey",
                        title = rawTitle,
                        subtitle = primaryArtist,
                        songs = sortedTracks,
                        artwork = artwork,
                    ),
                )
            }
    }

    val filteredAlbums = remember(allAlbums, sortOrder, searchQuery) {
        val terms = searchQuery.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val matched = if (terms.isEmpty()) {
            allAlbums
        } else {
            allAlbums.filter { album ->
                terms.all { term ->
                    album.displayTitle.contains(term, ignoreCase = true) ||
                        album.artist.contains(term, ignoreCase = true) ||
                        (album.year > 0 && album.year.toString().contains(term))
                }
            }
        }
        val collator = Collator.getInstance()
        val byTitle = Comparator<LocalAlbumEntry> { a, b -> collator.compare(a.displayTitle, b.displayTitle) }
        val byArtist = Comparator<LocalAlbumEntry> { a, b -> collator.compare(a.artist, b.artist) }
        when (sortOrder) {
            LocalAlbumSort.NAME_ASC -> matched.sortedWith(byTitle.then(byArtist))
            LocalAlbumSort.NAME_DESC -> matched.sortedWith(byTitle.reversed().then(byArtist))
            LocalAlbumSort.ARTIST -> matched.sortedWith(byArtist.then(byTitle))
            LocalAlbumSort.YEAR_DESC -> matched.sortedWith(
                compareByDescending<LocalAlbumEntry> { it.year }.then(byTitle),
            )
            LocalAlbumSort.TRACK_COUNT_DESC -> matched.sortedWith(
                compareByDescending<LocalAlbumEntry> { it.trackCount }.then(byTitle),
            )
            LocalAlbumSort.RECENT_ADDED -> matched.sortedWith(
                compareByDescending<LocalAlbumEntry> { it.latestAdded }.then(byTitle),
            )
        }
    }

    BackHandler(enabled = searchExpanded || searchQuery.isNotEmpty()) {
        searchExpanded = false
        searchQuery = ""
        keyboard?.hide()
    }

    val chromeSpace = if (model.current != null) {
        104 + model.settings.value.navigationOffsetDp.coerceAtLeast(0)
    } else 28

    AppPage(
        title = tr("albums", "专辑"),
        onBack = back,
        toolbarActionsInset = if (allAlbums.isNotEmpty()) MochiToolbarGroupTitleInset else 64.dp,
        actions = {
            val searchAction = if (allAlbums.isNotEmpty()) {
                ToolbarAction(
                    icon = MiuixIcons.Symbol.Search.toImageVector(),
                    label = tr("search", "搜索"),
                ) {
                    if (searchExpanded && searchQuery.isEmpty()) {
                        searchExpanded = false
                        keyboard?.hide()
                    } else {
                        searchExpanded = true
                    }
                }
            } else null

            val menuActions = buildList {
                add(
                    ToolbarMenuItem(
                        label = if (viewMode == LocalCatalogViewMode.GRID) {
                            tr("catalog_switch_to_list", "切换为列表视图")
                        } else {
                            tr("catalog_switch_to_grid", "切换为网格视图")
                        },
                        icon = MiuixIcons.Symbol.Album1.toImageVector(),
                    ) {
                        updateViewMode(
                            if (viewMode == LocalCatalogViewMode.GRID) LocalCatalogViewMode.LIST
                            else LocalCatalogViewMode.GRID,
                        )
                    },
                )
                if (filteredAlbums.isNotEmpty()) {
                    add(
                        ToolbarMenuItem(
                            label = tr("shuffle", "随机播放"),
                            icon = MiuixIcons.Symbol.ConvertFile.toImageVector(),
                        ) {
                            val tracks = filteredAlbums.flatMap { it.tracks }
                            if (tracks.isNotEmpty()) model.play(tracks, shuffle = true)
                        },
                    )
                }
            }

            MochiToolbarMenu(
                actions = menuActions,
                companion = searchAction,
                selections = listOf(
                    ToolbarMenuSelection(
                        label = tr("sort", "排序"),
                        icon = MiuixIcons.Symbol.Sort1.toImageVector(),
                        options = LocalAlbumSort.entries.map { option ->
                            ToolbarMenuItem(localAlbumSortLabel(option)) { updateSort(option) }
                        },
                        selectedIndex = LocalAlbumSort.entries.indexOf(sortOrder),
                    ),
                ),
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
                    placeholder = tr("catalog_albums_search_hint", "搜索本地专辑、艺术家或年份"),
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
        LocalAlbumsBody(
            model = model,
            allCount = allAlbums.size,
            albums = filteredAlbums,
            viewMode = viewMode,
            sortOrder = sortOrder,
            contentPadding = contentPadding,
            onClearSearch = {
                searchQuery = ""
                searchExpanded = false
                keyboard?.hide()
            },
        )
    }
}

@Composable
internal fun LocalArtistsRoutePage(
    model: AuraViewModel,
    back: () -> Unit,
) {
    val context = LocalContext.current
    val nowPlayingStore = model.app.nowPlaying
    val nowPlayingConfig by nowPlayingStore.state.collectAsState()
    val appleMusicAvatarEnabled = nowPlayingConfig.appleMusicArtistArtwork

    val prefs = remember(context) { context.getSharedPreferences(LOCAL_CATALOG_PREFS, Context.MODE_PRIVATE) }
    var viewMode by rememberSaveable {
        mutableStateOf(LocalCatalogViewMode.fromKey(prefs.getString(PREF_ARTISTS_VIEW, null)))
    }
    var sortOrder by rememberSaveable {
        mutableStateOf(LocalArtistSort.fromKey(prefs.getString(PREF_ARTISTS_SORT, null)))
    }
    var searchExpanded by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var avatarRefreshNonce by remember { mutableIntStateOf(0) }
    var indexReady by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val haptics = LocalHapticFeedback.current

    LaunchedEffect(appleMusicAvatarEnabled, avatarRefreshNonce) {
        if (appleMusicAvatarEnabled) {
            AppleMusicArtistLogoManager.preloadIndex(context)
            indexReady = true
        }
    }

    fun updateViewMode(mode: LocalCatalogViewMode) {
        viewMode = mode
        prefs.edit().putString(PREF_ARTISTS_VIEW, mode.key).apply()
    }

    fun updateSort(sort: LocalArtistSort) {
        sortOrder = sort
        prefs.edit().putString(PREF_ARTISTS_SORT, sort.key).apply()
    }

    fun toggleAppleMusicAvatars() {
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        val next = !appleMusicAvatarEnabled
        nowPlayingStore.update { it.copy(appleMusicArtistArtwork = next) }
    }

    val unknownArtistLabel = tr("unknown_artist", "未知艺术家")
    val allArtists = remember(model.songs, unknownArtistLabel) {
        model.songs
            .groupBy { "${it.volume}:${it.artistId}:${it.artist}" }
            .map { (groupKey, rawTracks) ->
                val collator = Collator.getInstance()
                val sortedTracks = rawTracks.sortedWith { a, b ->
                    val albumCmp = collator.compare(a.album, b.album)
                    if (albumCmp != 0) albumCmp
                    else {
                        val orderA = decodeAlbumTrackOrder(a.track)
                        val orderB = decodeAlbumTrackOrder(b.track)
                        when {
                            (orderA != null) != (orderB != null) -> if (orderA != null) -1 else 1
                            orderA != null && orderB != null && orderA.disc != orderB.disc -> orderA.disc.compareTo(orderB.disc)
                            orderA != null && orderB != null && orderA.track != orderB.track -> orderA.track.compareTo(orderB.track)
                            else -> {
                                val titleCmp = collator.compare(a.title, b.title)
                                if (titleCmp != 0) titleCmp else collator.compare(a.fileName, b.fileName)
                            }
                        }
                    }
                }
                val first = sortedTracks.first()
                val rawName = first.artist
                val displayName = rawName.trim().ifEmpty { unknownArtistLabel }
                val albumKeys = HashSet<String>()
                val albumNames = HashSet<String>()
                for (song in sortedTracks) {
                    albumKeys.add("${song.volume}:${song.albumId}:${song.album}")
                    val albumName = song.album.trim()
                    if (albumName.isNotEmpty()) albumNames.add(albumName)
                }
                val latestAdded = sortedTracks.maxOfOrNull { it.added } ?: 0L
                val fallbackArtwork = sortedTracks.firstOrNull { it.artwork.isNotBlank() }?.artwork.orEmpty()
                LocalArtistEntry(
                    key = "artist:$groupKey",
                    rawName = rawName,
                    displayName = displayName,
                    albumCount = albumKeys.size,
                    trackCount = sortedTracks.size,
                    latestAdded = latestAdded,
                    fallbackArtwork = fallbackArtwork,
                    albumNames = albumNames,
                    tracks = sortedTracks,
                )
            }
    }

    val filteredArtists = remember(allArtists, sortOrder, searchQuery) {
        val terms = searchQuery.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val matched = if (terms.isEmpty()) {
            allArtists
        } else {
            allArtists.filter { artist ->
                terms.all { term ->
                    artist.displayName.contains(term, ignoreCase = true) ||
                        artist.albumNames.any { it.contains(term, ignoreCase = true) }
                }
            }
        }
        val collator = Collator.getInstance()
        val byName = Comparator<LocalArtistEntry> { a, b -> collator.compare(a.displayName, b.displayName) }
        when (sortOrder) {
            LocalArtistSort.NAME_ASC -> matched.sortedWith(byName)
            LocalArtistSort.NAME_DESC -> matched.sortedWith(byName.reversed())
            LocalArtistSort.TRACK_COUNT_DESC -> matched.sortedWith(
                compareByDescending<LocalArtistEntry> { it.trackCount }.then(byName),
            )
            LocalArtistSort.ALBUM_COUNT_DESC -> matched.sortedWith(
                compareByDescending<LocalArtistEntry> { it.albumCount }.then(byName),
            )
            LocalArtistSort.RECENT_ADDED -> matched.sortedWith(
                compareByDescending<LocalArtistEntry> { it.latestAdded }.then(byName),
            )
        }
    }

    BackHandler(enabled = searchExpanded || searchQuery.isNotEmpty()) {
        searchExpanded = false
        searchQuery = ""
        keyboard?.hide()
    }

    val chromeSpace = if (model.current != null) {
        104 + model.settings.value.navigationOffsetDp.coerceAtLeast(0)
    } else 28

    AppPage(
        title = tr("artists", "艺术家"),
        onBack = back,
        toolbarActionsInset = if (allArtists.isNotEmpty()) MochiToolbarGroupTitleInset else 64.dp,
        actions = {
            val searchAction = if (allArtists.isNotEmpty()) {
                ToolbarAction(
                    icon = MiuixIcons.Symbol.Search.toImageVector(),
                    label = tr("search", "搜索"),
                ) {
                    if (searchExpanded && searchQuery.isEmpty()) {
                        searchExpanded = false
                        keyboard?.hide()
                    } else {
                        searchExpanded = true
                    }
                }
            } else null

            val menuActions = buildList {
                add(
                    ToolbarMenuItem(
                        label = tr("catalog_apple_music_artist_avatars", "从 Apple Music 获取艺术家头像"),
                        checked = appleMusicAvatarEnabled,
                        onClick = ::toggleAppleMusicAvatars,
                    ),
                )
                if (appleMusicAvatarEnabled) {
                    add(
                        ToolbarMenuItem(
                            label = tr("catalog_refresh_artist_avatars", "刷新艺术家头像"),
                            icon = MiuixIcons.Symbol.Refresh.toImageVector(),
                        ) {
                            scope.launch {
                                AppleMusicArtistLogoManager.clearMissCache(context)
                                avatarRefreshNonce++
                                Toast.makeText(
                                    context,
                                    tr("catalog_refreshing_artist_avatars", "正在重新获取艺术家头像"),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                    )
                }
                add(
                    ToolbarMenuItem(
                        label = if (viewMode == LocalCatalogViewMode.GRID) {
                            tr("catalog_switch_to_list", "切换为列表视图")
                        } else {
                            tr("catalog_switch_to_grid", "切换为网格视图")
                        },
                        icon = MiuixIcons.Symbol.Contacts.toImageVector(),
                    ) {
                        updateViewMode(
                            if (viewMode == LocalCatalogViewMode.GRID) LocalCatalogViewMode.LIST
                            else LocalCatalogViewMode.GRID,
                        )
                    },
                )
                if (filteredArtists.isNotEmpty()) {
                    add(
                        ToolbarMenuItem(
                            label = tr("shuffle", "随机播放"),
                            icon = MiuixIcons.Symbol.ConvertFile.toImageVector(),
                        ) {
                            val tracks = filteredArtists.flatMap { it.tracks }
                            if (tracks.isNotEmpty()) model.play(tracks, shuffle = true)
                        },
                    )
                }
            }

            MochiToolbarMenu(
                actions = menuActions,
                companion = searchAction,
                selections = listOf(
                    ToolbarMenuSelection(
                        label = tr("sort", "排序"),
                        icon = MiuixIcons.Symbol.Sort1.toImageVector(),
                        options = LocalArtistSort.entries.map { option ->
                            ToolbarMenuItem(localArtistSortLabel(option)) { updateSort(option) }
                        },
                        selectedIndex = LocalArtistSort.entries.indexOf(sortOrder),
                    ),
                ),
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
                    placeholder = tr("catalog_artists_search_hint", "搜索本地艺术家或专辑"),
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
        LocalArtistsBody(
            model = model,
            allCount = allArtists.size,
            artists = filteredArtists,
            viewMode = viewMode,
            sortOrder = sortOrder,
            appleMusicAvatarEnabled = appleMusicAvatarEnabled,
            indexReady = indexReady,
            avatarRefreshNonce = avatarRefreshNonce,
            contentPadding = contentPadding,
            onClearSearch = {
                searchQuery = ""
                searchExpanded = false
                keyboard?.hide()
            },
        )
    }
}

@Composable
private fun LocalAlbumsBody(
    model: AuraViewModel,
    allCount: Int,
    albums: List<LocalAlbumEntry>,
    viewMode: LocalCatalogViewMode,
    sortOrder: LocalAlbumSort,
    contentPadding: PaddingValues,
    onClearSearch: () -> Unit,
) {
    val palette = rememberCatalogBrowsePalette()
    val layout = LocalAuraLayout.current
    val columns = if (viewMode == LocalCatalogViewMode.GRID) layout.gridColumns else 1
    val listState = rememberLazyListState()
    var isFastScrolling by remember { mutableStateOf(false) }
    val currentSong = model.current
    val context = LocalContext.current

    LaunchedEffect(albums, viewMode, context) {
        if (viewMode != LocalCatalogViewMode.LIST || albums.isEmpty()) return@LaunchedEffect
        snapshotFlow {
            val info = listState.layoutInfo.visibleItemsInfo
            info.firstOrNull()?.index?.let { it..info.last().index }
        }.collectLatest { range ->
            if (range == null) return@collectLatest
            val start = range.first.coerceAtLeast(0)
            val end = (range.last + 8).coerceAtMost(albums.size)
            if (start < end) {
                val upcoming = albums.subList(start, end).mapNotNull { it.tracks.firstOrNull() }
                LocalArtworkThumbnail.prefetchCached(context, upcoming)
            }
        }
    }

    val sectionLabels = remember(albums, sortOrder) {
        albums.map { album ->
            when (sortOrder) {
                LocalAlbumSort.NAME_ASC, LocalAlbumSort.NAME_DESC -> extractSectionInitial(album.displayTitle)
                LocalAlbumSort.ARTIST -> extractSectionInitial(album.artist)
                LocalAlbumSort.YEAR_DESC -> if (album.year > 0) album.year.toString() else "—"
                LocalAlbumSort.TRACK_COUNT_DESC -> "${album.trackCount}"
                LocalAlbumSort.RECENT_ADDED -> extractSectionInitial(album.displayTitle)
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalFastScrolling provides isFastScrolling) {
            LazyColumn(
                modifier = pageContentModifier(),
                state = listState,
                contentPadding = contentPadding,
                verticalArrangement = Arrangement.spacedBy(if (viewMode == LocalCatalogViewMode.GRID) 18.dp else 0.dp),
            ) {
                if (allCount == 0) {
                    item(key = "albums_empty") {
                        EmptyState(
                            title = tr("no_collections", "暂无内容"),
                            summary = tr("library_content_hint", "本地音乐会自动归类到这里"),
                        )
                    }
                } else if (albums.isEmpty()) {
                    item(key = "albums_search_empty") {
                        EmptyState(
                            title = tr("catalog_no_matching_albums", "没有匹配的专辑"),
                            summary = tr("catalog_search_empty_summary", "换个关键词试试，或清空当前筛选"),
                            action = tr("clear", "清空"),
                            onAction = onClearSearch,
                        )
                    }
                } else if (viewMode == LocalCatalogViewMode.GRID) {
                    val rows = albums.chunked(columns)
                    itemsIndexed(
                        items = rows,
                        key = { _, row -> row.first().key },
                        contentType = { _, _ -> "album_grid_row" },
                    ) { _, row ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            row.forEach { album ->
                                val isPlaying = currentSong != null &&
                                    !currentSong.cloud &&
                                    currentSong.albumId == album.tracks.first().albumId &&
                                    currentSong.album == album.rawTitle
                                LocalAlbumGridTile(
                                    album = album,
                                    isPlaying = isPlaying,
                                    palette = palette,
                                    modifier = Modifier.weight(1f),
                                    onOpen = { model.openCollection(album.collection) },
                                    onQuickPlay = { model.play(album.tracks, 0) },
                                )
                            }
                            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                } else {
                    itemsIndexed(
                        items = albums,
                        key = { _, album -> album.key },
                        contentType = { _, _ -> "album_list_row" },
                    ) { index, album ->
                        val isPlaying = currentSong != null &&
                            !currentSong.cloud &&
                            currentSong.albumId == album.tracks.first().albumId &&
                            currentSong.album == album.rawTitle
                        LocalAlbumListRow(
                            album = album,
                            isPlaying = isPlaying,
                            isFirst = index == 0,
                            isLast = index == albums.lastIndex,
                            palette = palette,
                            onOpen = { model.openCollection(album.collection) },
                            onQuickPlay = { model.play(album.tracks, 0) },
                        )
                    }
                }
            }
        }

        LocalCatalogFastScroller(
            listState = listState,
            itemCount = albums.size,
            columns = columns,
            headerCount = 0,
            labels = sectionLabels,
            subtitles = remember(albums) { albums.map { it.displayTitle } },
            contentPadding = contentPadding,
            palette = palette,
            onDraggingChange = { isFastScrolling = it },
        )
    }
}

@Composable
private fun LocalArtistsBody(
    model: AuraViewModel,
    allCount: Int,
    artists: List<LocalArtistEntry>,
    viewMode: LocalCatalogViewMode,
    sortOrder: LocalArtistSort,
    appleMusicAvatarEnabled: Boolean,
    indexReady: Boolean,
    avatarRefreshNonce: Int,
    contentPadding: PaddingValues,
    onClearSearch: () -> Unit,
) {
    val palette = rememberCatalogBrowsePalette()
    val layout = LocalAuraLayout.current
    val columns = if (viewMode == LocalCatalogViewMode.GRID) layout.gridColumns else 1
    val listState = rememberLazyListState()
    var isFastScrolling by remember { mutableStateOf(false) }
    val currentSong = model.current
    val context = LocalContext.current

    LaunchedEffect(artists, viewMode, appleMusicAvatarEnabled, context) {
        if (viewMode != LocalCatalogViewMode.LIST || artists.isEmpty()) return@LaunchedEffect
        snapshotFlow {
            val info = listState.layoutInfo.visibleItemsInfo
            info.firstOrNull()?.index?.let { it..info.last().index }
        }.collectLatest { range ->
            if (range == null) return@collectLatest
            val start = range.first.coerceAtLeast(0)
            val end = (range.last + 8).coerceAtMost(artists.size)
            if (start < end) {
                val upcoming = artists.subList(start, end).mapNotNull { it.tracks.firstOrNull() }
                LocalArtworkThumbnail.prefetchCached(context, upcoming)
            }
        }
    }

    val sectionLabels = remember(artists, sortOrder) {
        artists.map { artist ->
            when (sortOrder) {
                LocalArtistSort.NAME_ASC, LocalArtistSort.NAME_DESC -> extractSectionInitial(artist.displayName)
                LocalArtistSort.TRACK_COUNT_DESC -> "${artist.trackCount}"
                LocalArtistSort.ALBUM_COUNT_DESC -> "${artist.albumCount}"
                LocalArtistSort.RECENT_ADDED -> extractSectionInitial(artist.displayName)
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalFastScrolling provides isFastScrolling) {
            LazyColumn(
                modifier = pageContentModifier(),
                state = listState,
                contentPadding = contentPadding,
                verticalArrangement = Arrangement.spacedBy(if (viewMode == LocalCatalogViewMode.GRID) 18.dp else 0.dp),
            ) {
                if (allCount == 0) {
                    item(key = "artists_empty") {
                        EmptyState(
                            title = tr("no_collections", "暂无内容"),
                            summary = tr("library_content_hint", "本地音乐会自动归类到这里"),
                        )
                    }
                } else if (artists.isEmpty()) {
                    item(key = "artists_search_empty") {
                        EmptyState(
                            title = tr("catalog_no_matching_artists", "没有匹配的艺术家"),
                            summary = tr("catalog_search_empty_summary", "换个关键词试试，或清空当前筛选"),
                            action = tr("clear", "清空"),
                            onAction = onClearSearch,
                        )
                    }
                } else if (viewMode == LocalCatalogViewMode.GRID) {
                    val rows = artists.chunked(columns)
                    itemsIndexed(
                        items = rows,
                        key = { _, row -> row.first().key },
                        contentType = { _, _ -> "artist_grid_row" },
                    ) { _, row ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            row.forEach { artist ->
                                val isPlaying = currentSong != null &&
                                    !currentSong.cloud &&
                                    currentSong.artistId == artist.tracks.first().artistId &&
                                    currentSong.artist == artist.rawName
                                LocalArtistGridTile(
                                    artist = artist,
                                    isPlaying = isPlaying,
                                    appleMusicAvatarEnabled = appleMusicAvatarEnabled,
                                    indexReady = indexReady,
                                    refreshNonce = avatarRefreshNonce,
                                    palette = palette,
                                    modifier = Modifier.weight(1f),
                                    onOpen = { resolvedArt -> model.openCollection(artist.toCollection(resolvedArt)) },
                                    onQuickPlay = { model.play(artist.tracks, shuffle = true) },
                                )
                            }
                            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                } else {
                    itemsIndexed(
                        items = artists,
                        key = { _, artist -> artist.key },
                        contentType = { _, _ -> "artist_list_row" },
                    ) { index, artist ->
                        val isPlaying = currentSong != null &&
                            !currentSong.cloud &&
                            currentSong.artistId == artist.tracks.first().artistId &&
                            currentSong.artist == artist.rawName
                        LocalArtistListRow(
                            artist = artist,
                            isPlaying = isPlaying,
                            isFirst = index == 0,
                            isLast = index == artists.lastIndex,
                            appleMusicAvatarEnabled = appleMusicAvatarEnabled,
                            indexReady = indexReady,
                            refreshNonce = avatarRefreshNonce,
                            palette = palette,
                            onOpen = { resolvedArt -> model.openCollection(artist.toCollection(resolvedArt)) },
                            onQuickPlay = { model.play(artist.tracks, shuffle = true) },
                        )
                    }
                }
            }
        }

        LocalCatalogFastScroller(
            listState = listState,
            itemCount = artists.size,
            columns = columns,
            headerCount = 0,
            labels = sectionLabels,
            subtitles = remember(artists) { artists.map { it.displayName } },
            contentPadding = contentPadding,
            palette = palette,
            onDraggingChange = { isFastScrolling = it },
        )
    }
}

@Composable
private fun LocalAlbumGridTile(
    album: LocalAlbumEntry,
    isPlaying: Boolean,
    palette: CatalogBrowsePalette,
    modifier: Modifier = Modifier,
    onOpen: () -> Unit,
    onQuickPlay: () -> Unit,
) {
    val coverRadius = 16.dp
    val coverShape = remember(palette.squircle) { catalogShape(coverRadius, palette.squircle) }
    val (sourceModifier, seamlessClick) = rememberSeamlessClick(
        cornerRadius = coverRadius,
        squircle = palette.squircle,
        containerColor = palette.card,
        onClick = onOpen,
    )
    val titleColor by animateColorAsState(
        targetValue = if (isPlaying) palette.accent else palette.title,
        animationSpec = tween(180),
        label = "albumGridTitle",
    )
    val metaText = remember(album.year, album.trackCount) {
        val trackText = tr("catalog_track_count_short", "%d 首").format(album.trackCount)
        if (album.year > 0) "${album.year} · $trackText" else trackText
    }
    val playBackdrop = rememberLayerBackdrop {
        drawRect(palette.card)
        drawContent()
    }

    Column(
        modifier = modifier
            .then(sourceModifier)
            .clip(catalogShape(18.dp, palette.squircle))
            .clickable(onClick = seamlessClick),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(coverShape)
                .border(0.5.dp, palette.artworkRim, coverShape),
        ) {
            Box(Modifier.fillMaxSize().layerBackdrop(playBackdrop)) {
                AlbumSquareArtwork(
                    uri = album.artwork,
                    shape = coverShape,
                    palette = palette,
                    useLocalThumbnail = false,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            GlassQuickPlayButton(
                backdrop = playBackdrop,
                squircle = palette.squircle,
                description = tr("play", "播放"),
                onClick = onQuickPlay,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp),
            )
        }
        Text(
            text = album.displayTitle,
            color = titleColor,
            fontSize = 15.sp,
            lineHeight = 19.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 9.dp, start = 2.dp, end = 2.dp),
        )
        Text(
            text = album.artist,
            color = palette.subtitle,
            fontSize = 13.sp,
            lineHeight = 17.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp, start = 2.dp, end = 2.dp),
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
            modifier = Modifier.padding(top = 2.dp, bottom = 2.dp, start = 2.dp, end = 2.dp),
        )
    }
}

@Composable
private fun LocalAlbumListRow(
    album: LocalAlbumEntry,
    isPlaying: Boolean,
    isFirst: Boolean,
    isLast: Boolean,
    palette: CatalogBrowsePalette,
    onOpen: () -> Unit,
    onQuickPlay: () -> Unit,
) {
    val containerShape = remember(isFirst, isLast, palette.squircle) {
        groupedListRowShape(isFirst = isFirst, isLast = isLast, radius = 22.dp, squircle = palette.squircle)
    }
    val coverShape = remember(palette.squircle) { catalogShape(13.dp, palette.squircle) }
    val (sourceModifier, seamlessClick) = rememberSeamlessClick(
        cornerRadius = 18.dp,
        squircle = palette.squircle,
        containerColor = palette.card,
        onClick = onOpen,
    )
    val titleColor by animateColorAsState(
        targetValue = if (isPlaying) palette.accent else palette.title,
        animationSpec = tween(180),
        label = "albumListTitle",
    )
    val metaText = remember(album.year, album.trackCount, album.totalDurationMs) {
        val parts = mutableListOf<String>()
        if (album.year > 0) parts += album.year.toString()
        parts += tr("catalog_track_count_short", "%d 首").format(album.trackCount)
        val duration = formatAlbumDurationSummary(album.totalDurationMs)
        if (duration.isNotEmpty()) parts += duration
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
            Box(
                modifier = Modifier
                    .size(62.dp)
                    .clip(coverShape)
                    .border(0.5.dp, palette.artworkRim, coverShape),
            ) {
                AlbumSquareArtwork(
                    uri = album.artwork,
                    shape = coverShape,
                    palette = palette,
                    useLocalThumbnail = true,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 13.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = album.displayTitle,
                    color = titleColor,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = album.artist,
                    color = palette.subtitle,
                    fontSize = 13.sp,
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
private fun LocalArtistGridTile(
    artist: LocalArtistEntry,
    isPlaying: Boolean,
    appleMusicAvatarEnabled: Boolean,
    indexReady: Boolean,
    refreshNonce: Int,
    palette: CatalogBrowsePalette,
    modifier: Modifier = Modifier,
    onOpen: (String?) -> Unit,
    onQuickPlay: () -> Unit,
) {
    val appleArtworkUrl = rememberAppleMusicArtistAvatar(
        artistName = artist.rawName,
        enabled = appleMusicAvatarEnabled,
        refreshNonce = refreshNonce,
        indexReady = indexReady,
    )
    // Rounded-rectangle artist portrait (distinct from circular avatars and square album sleeves).
    val portraitRadius = 20.dp
    val portraitShape = remember(palette.squircle) { catalogShape(portraitRadius, palette.squircle) }
    val (sourceModifier, seamlessClick) = rememberSeamlessClick(
        cornerRadius = portraitRadius,
        squircle = palette.squircle,
        containerColor = palette.card,
        onClick = { onOpen(appleArtworkUrl) },
    )
    val nameColor by animateColorAsState(
        targetValue = if (isPlaying) palette.accent else palette.title,
        animationSpec = tween(180),
        label = "artistGridName",
    )
    val metaText = remember(artist.albumCount, artist.trackCount) {
        tr("catalog_artist_counts", "%d 张专辑 · %d 首").format(artist.albumCount, artist.trackCount)
    }
    val playBackdrop = rememberLayerBackdrop {
        drawRect(palette.card)
        drawContent()
    }

    Column(
        modifier = modifier
            .then(sourceModifier)
            .clip(catalogShape(20.dp, palette.squircle))
            .clickable(onClick = seamlessClick),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.92f)
                .clip(portraitShape)
                .border(0.5.dp, palette.artworkRim, portraitShape),
        ) {
            Box(Modifier.fillMaxSize().layerBackdrop(playBackdrop)) {
                ArtistRoundedRectPortrait(
                    artistName = artist.displayName,
                    appleArtworkUrl = appleArtworkUrl,
                    fallbackArtworkUri = artist.fallbackArtwork,
                    shape = portraitShape,
                    palette = palette,
                    useLocalThumbnail = false,
                    monogramSize = 34.sp,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            GlassQuickPlayButton(
                backdrop = playBackdrop,
                squircle = palette.squircle,
                description = tr("shuffle", "随机播放"),
                onClick = onQuickPlay,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp),
            )
        }
        Text(
            text = artist.displayName,
            color = nameColor,
            fontSize = 15.sp,
            lineHeight = 19.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 9.dp, start = 2.dp, end = 2.dp),
        )
        Text(
            text = metaText,
            color = palette.subtitle,
            style = MiuixTheme.textStyles.body2.copy(
                fontSize = 12.5.sp,
                fontFeatureSettings = "tnum",
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp, bottom = 2.dp, start = 2.dp, end = 2.dp),
        )
    }
}

@Composable
private fun LocalArtistListRow(
    artist: LocalArtistEntry,
    isPlaying: Boolean,
    isFirst: Boolean,
    isLast: Boolean,
    appleMusicAvatarEnabled: Boolean,
    indexReady: Boolean,
    refreshNonce: Int,
    palette: CatalogBrowsePalette,
    onOpen: (String?) -> Unit,
    onQuickPlay: () -> Unit,
) {
    val appleArtworkUrl = rememberAppleMusicArtistAvatar(
        artistName = artist.rawName,
        enabled = appleMusicAvatarEnabled,
        refreshNonce = refreshNonce,
        indexReady = indexReady,
    )
    val containerShape = remember(isFirst, isLast, palette.squircle) {
        groupedListRowShape(isFirst = isFirst, isLast = isLast, radius = 22.dp, squircle = palette.squircle)
    }
    // Rounded-rectangle artist avatar in list mode as well (never circular).
    val portraitShape = remember(palette.squircle) { catalogShape(15.dp, palette.squircle) }
    val (sourceModifier, seamlessClick) = rememberSeamlessClick(
        cornerRadius = 18.dp,
        squircle = palette.squircle,
        containerColor = palette.card,
        onClick = { onOpen(appleArtworkUrl) },
    )
    val nameColor by animateColorAsState(
        targetValue = if (isPlaying) palette.accent else palette.title,
        animationSpec = tween(180),
        label = "artistListName",
    )
    val metaText = remember(artist.albumCount, artist.trackCount) {
        tr("catalog_artist_counts", "%d 张专辑 · %d 首").format(artist.albumCount, artist.trackCount)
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
            Box(
                modifier = Modifier
                    .size(58.dp)
                    .clip(portraitShape)
                    .border(0.5.dp, palette.artworkRim, portraitShape),
            ) {
                ArtistRoundedRectPortrait(
                    artistName = artist.displayName,
                    appleArtworkUrl = appleArtworkUrl,
                    fallbackArtworkUri = artist.fallbackArtwork,
                    shape = portraitShape,
                    palette = palette,
                    useLocalThumbnail = true,
                    monogramSize = 22.sp,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 13.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = artist.displayName,
                    color = nameColor,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = metaText,
                    color = palette.subtitle,
                    style = MiuixTheme.textStyles.body2.copy(
                        fontSize = 13.sp,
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
                    .padding(start = 85.dp, end = 16.dp)
                    .height(0.5.dp)
                    .background(palette.divider),
            )
        }
    }
}

@Composable
private fun AlbumSquareArtwork(
    uri: String,
    shape: Shape,
    palette: CatalogBrowsePalette,
    useLocalThumbnail: Boolean,
    modifier: Modifier = Modifier,
) {
    if (uri.isBlank()) {
        Box(
            modifier = modifier
                .clip(shape)
                .background(Brush.linearGradient(listOf(palette.placeholderTop, palette.placeholderBottom))),
            contentAlignment = Alignment.Center,
        ) {
            MochiIonicon(
                name = "disc",
                style = MochiIconStyle.Filled,
                tint = palette.accent.copy(alpha = 0.55f),
                size = 28.dp,
            )
        }
    } else {
        Artwork(
            uri = uri,
            modifier = modifier,
            circular = false,
            adaptIrregular = false,
            shape = shape,
            useMemoryPlaceholderScan = false,
            useLocalThumbnail = useLocalThumbnail,
        )
    }
}

@Composable
internal fun ArtistRoundedRectPortrait(
    artistName: String,
    appleArtworkUrl: String?,
    fallbackArtworkUri: String,
    shape: Shape,
    modifier: Modifier = Modifier,
    useLocalThumbnail: Boolean = false,
    monogramSize: androidx.compose.ui.unit.TextUnit = 30.sp,
) {
    ArtistRoundedRectPortrait(
        artistName = artistName,
        appleArtworkUrl = appleArtworkUrl,
        fallbackArtworkUri = fallbackArtworkUri,
        shape = shape,
        palette = rememberCatalogBrowsePalette(),
        useLocalThumbnail = useLocalThumbnail,
        monogramSize = monogramSize,
        modifier = modifier,
    )
}

@Composable
private fun ArtistRoundedRectPortrait(
    artistName: String,
    appleArtworkUrl: String?,
    fallbackArtworkUri: String,
    shape: Shape,
    palette: CatalogBrowsePalette,
    useLocalThumbnail: Boolean,
    monogramSize: androidx.compose.ui.unit.TextUnit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val fastScrolling = LocalFastScrolling.current
    val initial = remember(artistName) { extractSectionInitial(artistName) }
    val remoteUrl = appleArtworkUrl?.takeIf { it.isNotBlank() }

    Box(
        modifier = modifier
            .clip(shape)
            .background(Brush.linearGradient(listOf(palette.placeholderTop, palette.placeholderBottom))),
        contentAlignment = Alignment.Center,
    ) {
        Crossfade(
            targetState = remoteUrl,
            animationSpec = tween(260),
            label = "artistPortraitSource",
        ) { activeRemote ->
            if (activeRemote != null) {
                var loadFailed by remember(activeRemote) { mutableStateOf(false) }
                if (loadFailed) {
                    ArtistFallbackVisual(
                        initial = initial,
                        fallbackArtworkUri = fallbackArtworkUri,
                        shape = shape,
                        palette = palette,
                        useLocalThumbnail = useLocalThumbnail,
                        monogramSize = monogramSize,
                    )
                } else {
                    val request = remember(activeRemote, context, fastScrolling) {
                        if (fastScrolling) null
                        else ImageRequest.Builder(context)
                            .data(activeRemote)
                            .build()
                    }
                    Box(Modifier.fillMaxSize()) {
                        // Keep local fallback underneath while remote portrait decodes to prevent any blank flash.
                        ArtistFallbackVisual(
                            initial = initial,
                            fallbackArtworkUri = fallbackArtworkUri,
                            shape = shape,
                            palette = palette,
                            useLocalThumbnail = useLocalThumbnail,
                            monogramSize = monogramSize,
                        )
                        if (request != null) {
                            AsyncImage(
                                model = request,
                                contentDescription = artistName,
                                contentScale = ContentScale.Crop,
                                alignment = BiasAlignment(0f, -0.25f),
                                onError = { loadFailed = true },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            } else {
                ArtistFallbackVisual(
                    initial = initial,
                    fallbackArtworkUri = fallbackArtworkUri,
                    shape = shape,
                    palette = palette,
                    useLocalThumbnail = useLocalThumbnail,
                    monogramSize = monogramSize,
                )
            }
        }
    }
}

@Composable
private fun ArtistFallbackVisual(
    initial: String,
    fallbackArtworkUri: String,
    shape: Shape,
    palette: CatalogBrowsePalette,
    useLocalThumbnail: Boolean,
    monogramSize: androidx.compose.ui.unit.TextUnit,
) {
    if (fallbackArtworkUri.isNotBlank()) {
        Artwork(
            uri = fallbackArtworkUri,
            modifier = Modifier.fillMaxSize(),
            circular = false,
            adaptIrregular = false,
            shape = shape,
            useMemoryPlaceholderScan = false,
            useLocalThumbnail = useLocalThumbnail,
        )
    } else {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Brush.linearGradient(listOf(palette.placeholderTop, palette.placeholderBottom))),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = initial,
                fontSize = monogramSize,
                fontWeight = FontWeight.SemiBold,
                color = palette.accent.copy(alpha = 0.72f),
            )
        }
    }
}

@Composable
private fun GlassQuickPlayButton(
    backdrop: com.kyant.backdrop.backdrops.LayerBackdrop,
    squircle: Boolean,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = remember(squircle) { catalogShape(11.dp, squircle) }
    val bgModifier = if (LocalAdvancedMaterialEnabled.current) {
        Modifier.drawAppGlassPlainBackdrop(
            backdrop = backdrop,
            shape = { shape },
            effects = {
                vibrancy()
                materialBlur(12.dp.toPx(), it)
            },
            onDrawSurface = { drawRect(Color.Black.copy(alpha = it.alpha(0.28f))) },
        )
    } else {
        Modifier.background(Color.Black.copy(alpha = 0.50f), shape)
    }
    Box(
        modifier = modifier
            .size(34.dp)
            .clip(shape)
            .then(bgModifier)
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        MochiIonicon(
            name = "play",
            style = MochiIconStyle.Filled,
            tint = Color.White,
            size = 15.dp,
        )
    }
}

private fun groupedListRowShape(
    isFirst: Boolean,
    isLast: Boolean,
    radius: Dp,
    squircle: Boolean,
): Shape = when {
    isFirst && isLast -> catalogShape(radius, squircle)
    isFirst -> RoundedCornerShape(topStart = radius, topEnd = radius, bottomStart = 0.dp, bottomEnd = 0.dp)
    isLast -> RoundedCornerShape(topStart = 0.dp, topEnd = 0.dp, bottomStart = radius, bottomEnd = radius)
    else -> RoundedCornerShape(0.dp)
}

@Composable
private fun LocalCatalogFastScroller(
    listState: LazyListState,
    itemCount: Int,
    columns: Int,
    headerCount: Int,
    labels: List<String>,
    subtitles: List<String>,
    contentPadding: PaddingValues,
    palette: CatalogBrowsePalette,
    onDraggingChange: (Boolean) -> Unit,
) {
    if (itemCount < 18) return
    val rowCount = remember(itemCount, columns) {
        ((itemCount + columns - 1) / columns).coerceAtLeast(1)
    }
    if (rowCount < 6) return

    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val view = LocalView.current

    var isDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    var activeItemIndex by remember { mutableIntStateOf(0) }
    var trackHeightPx by remember { mutableIntStateOf(0) }
    var railVisible by remember { mutableStateOf(false) }

    val scrollTargets = remember { Channel<Int>(Channel.CONFLATED) }
    val latestRowCount by rememberUpdatedState(rowCount)
    val latestItemCount by rememberUpdatedState(itemCount)
    val latestColumns by rememberUpdatedState(columns)
    val latestHeaderCount by rememberUpdatedState(headerCount)
    val latestLabels by rememberUpdatedState(labels)
    val latestOnDraggingChange by rememberUpdatedState(onDraggingChange)

    val listFraction by remember(rowCount, headerCount) {
        derivedStateOf {
            val maxRow = (rowCount - 1).coerceAtLeast(1)
            val currentRow = (listState.firstVisibleItemIndex - headerCount).coerceIn(0, maxRow)
            (currentRow.toFloat() / maxRow.toFloat()).coerceIn(0f, 1f)
        }
    }

    LaunchedEffect(listState.isScrollInProgress, isDragging) {
        if (listState.isScrollInProgress || isDragging) {
            railVisible = true
        } else {
            delay(1300L)
            railVisible = false
        }
    }

    LaunchedEffect(listState) {
        for (targetRow in scrollTargets) {
            withFrameNanos { }
            listState.scrollToItem(targetRow)
        }
    }

    val effectiveFraction = if (isDragging) dragFraction else listFraction
    val activeLabel = labels.getOrElse(activeItemIndex) { "#" }
    val activeSubtitle = subtitles.getOrElse(activeItemIndex) { "" }

    val topPadding = contentPadding.calculateTopPadding() + 8.dp
    val bottomPadding = contentPadding.calculateBottomPadding() + 8.dp
    val endPadding = contentPadding.calculateEndPadding(layoutDirection)
    val railAlpha by animateFloatAsState(
        targetValue = if (railVisible || isDragging) 1f else 0f,
        animationSpec = tween(if (railVisible || isDragging) 150 else 260),
        label = "catalogScrollerAlpha",
    )
    val thumbWidth by animateDpAsState(
        targetValue = if (isDragging) 6.dp else 4.dp,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "catalogThumbWidth",
    )
    val thumbColor by animateColorAsState(
        targetValue = if (isDragging) palette.accent else palette.subtitle.copy(alpha = 0.45f),
        animationSpec = tween(160),
        label = "catalogThumbColor",
    )
    val thumbHeightDp = 42.dp
    val thumbHeightPx = with(density) { thumbHeightDp.toPx() }
    val usableHeightPx = (trackHeightPx - thumbHeightPx).coerceAtLeast(1f)
    val thumbCenterY = (effectiveFraction * usableHeightPx + thumbHeightPx * 0.5f).roundToInt()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = topPadding, bottom = bottomPadding),
    ) {
        AnimatedVisibility(
            visible = isDragging && activeLabel.isNotBlank(),
            enter = fadeIn(tween(120)) + scaleIn(tween(140), initialScale = 0.88f, transformOrigin = TransformOrigin(1f, 0.5f)),
            exit = fadeOut(tween(160)) + scaleOut(tween(160), targetScale = 0.9f, transformOrigin = TransformOrigin(1f, 0.5f)),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(end = (endPadding + 28.dp).coerceAtLeast(36.dp))
                .offset {
                    val bubbleHalfPx = with(density) { 26.dp.roundToPx() }
                    val maxY = (trackHeightPx - bubbleHalfPx * 2).coerceAtLeast(0)
                    IntOffset(0, (thumbCenterY - bubbleHalfPx).coerceIn(0, maxY))
                },
        ) {
            Row(
                modifier = Modifier
                    .defaultMinSize(minHeight = 46.dp)
                    .widthIn(min = 52.dp, max = 210.dp)
                    .shadow(8.dp, RoundedCornerShape(16.dp), clip = false)
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.card)
                    .border(0.6.dp, palette.divider, RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = activeLabel,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = palette.accent,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )
                if (activeSubtitle.isNotBlank()) {
                    Text(
                        text = activeSubtitle,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = palette.title,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .width(26.dp)
                .onSizeChanged { trackHeightPx = it.height }
                .semantics { contentDescription = tr("fast_scroll_scrollbar", "快速滚动条") }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        var lastSection = ""
                        fun seekToY(y: Float) {
                            val height = size.height.toFloat().coerceAtLeast(1f)
                            val frac = (y / height).coerceIn(0f, 1f)
                            dragFraction = frac
                            val idx = (frac * (latestItemCount - 1).coerceAtLeast(0)).roundToInt()
                                .coerceIn(0, (latestItemCount - 1).coerceAtLeast(0))
                            activeItemIndex = idx
                            val label = latestLabels.getOrElse(idx) { "#" }
                            if (label != lastSection) {
                                lastSection = label
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            val targetRow = (idx / latestColumns).coerceIn(0, (latestRowCount - 1).coerceAtLeast(0))
                            scrollTargets.trySend(latestHeaderCount + targetRow)
                        }
                        isDragging = true
                        latestOnDraggingChange(true)
                        seekToY(down.position.y)
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull() ?: break
                            if (!change.pressed) {
                                change.consume()
                                break
                            }
                            change.consume()
                            seekToY(change.position.y)
                        }
                        isDragging = false
                        latestOnDraggingChange(false)
                    }
                },
        ) {
            if (railAlpha > 0.01f) {
                Canvas(Modifier.fillMaxSize()) {
                    val thumbW = thumbWidth.toPx()
                    val thumbH = thumbHeightPx.coerceAtMost(size.height)
                    val thumbTop = (effectiveFraction * (size.height - thumbH).coerceAtLeast(0f))
                    val rightInset = 5.dp.toPx()
                    val left = size.width - rightInset - thumbW
                    drawRoundRect(
                        color = thumbColor.copy(alpha = thumbColor.alpha * railAlpha),
                        topLeft = Offset(left, thumbTop),
                        size = Size(thumbW, thumbH),
                        cornerRadius = CornerRadius(thumbW * 0.5f, thumbW * 0.5f),
                    )
                }
            }
        }
    }
}
