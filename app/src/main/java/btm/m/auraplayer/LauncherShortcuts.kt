// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.PersistableBundle
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import btm.m.auraplayer.data.ItemOrderLayout
import btm.m.auraplayer.ui.tr
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Album1
import top.yukonga.miuix.kmp.icon.symbol.Book
import top.yukonga.miuix.kmp.icon.symbol.Bookmark
import top.yukonga.miuix.kmp.icon.symbol.Contacts
import top.yukonga.miuix.kmp.icon.symbol.Data
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.icon.symbol.EditSubtitle
import top.yukonga.miuix.kmp.icon.symbol.Favorites
import top.yukonga.miuix.kmp.icon.symbol.Financial
import top.yukonga.miuix.kmp.icon.symbol.Playlist
import top.yukonga.miuix.kmp.icon.symbol.Report
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.icon.symbol.SoundWave
import top.yukonga.miuix.kmp.icon.symbol.Theme
import top.yukonga.miuix.kmp.icon.symbol.Widget
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.symbol.VariableSymbolPainter

internal const val MUSIC_SEARCH_ROUTE = "music_search"
internal const val LAUNCHER_SHORTCUT_SETTINGS_ROUTE = "launcher_shortcuts"

private const val ICON_VERSION_KEY = "iconVersion"
private const val ICON_VERSION = 1

internal enum class LauncherShortcut(
    val id: String,
    val route: String,
    private val labelKey: String,
    private val fallback: String,
    val icon: VariableSymbol,
    val requiresCloud: Boolean = false,
) {
    SEARCH("search", MUSIC_SEARCH_ROUTE, "category_search_title", "搜索", MiuixIcons.Symbol.Search),
    DOWNLOADS("downloads", "downloads", "downloaded_music", "已下载的音乐", MiuixIcons.Symbol.Download),
    BOOKMARKS("lyric_bookmarks", "lyric_bookmarks", "lyric_bookmarks", "歌词收藏夹", MiuixIcons.Symbol.Bookmark),
    AUDIO_EFFECTS("audio_effects", "audio_effects", "audio_effects", "音效", MiuixIcons.Symbol.SoundWave),
    PLAYLISTS("playlists", "localPlaylists", "playback_lists", "播放列表", MiuixIcons.Symbol.Playlist),
    ALBUMS("albums", "albums", "albums", "专辑", MiuixIcons.Symbol.Album1),
    ARTISTS("artists", "artists", "artists", "艺术家", MiuixIcons.Symbol.Contacts),
    LYRIC_LIBRARY("lyric_library", "lyric_library", "lyric_library", "歌词库", MiuixIcons.Symbol.Book),
    FLOATING_LYRICS("floating_lyrics", "floating_lyrics", "floating_lyrics_title", "悬浮歌词", MiuixIcons.Symbol.EditSubtitle),
    THEME("theme", "theme", "theme_color", "主题与颜色", MiuixIcons.Symbol.Theme),
    WIDGETS("widgets", "desktop_widget_settings", "desktop_widgets", "桌面小部件", MiuixIcons.Symbol.Widget),
    SETTINGS("settings", "settings", "settings", "设置", MiuixIcons.Symbol.Settings),
    NETEASE_RECOMMENDED(
        "netease_recommended", "cloud_recommended", "launcher_shortcuts_netease_recommended", "网易云音乐推荐歌单",
        MiuixIcons.Symbol.Favorites, requiresCloud = true,
    ),
    NETEASE_CHARTS(
        "netease_charts", "cloud_charts", "launcher_shortcuts_netease_charts", "网易云音乐排行榜",
        MiuixIcons.Symbol.Data, requiresCloud = true,
    ),
    QQ_CHARTS(
        "qq_charts", "qq_charts", "launcher_shortcuts_qq_charts", "QQ 音乐排行榜",
        MiuixIcons.Symbol.Data, requiresCloud = true,
    ),
    NETEASE_REPORT(
        "netease_report", "cloud_report", "launcher_shortcuts_netease_report", "网易云音乐听歌报告",
        MiuixIcons.Symbol.Report, requiresCloud = true,
    ),
    NETEASE_PURCHASED(
        "netease_purchased", "cloud_purchased", "launcher_shortcuts_netease_purchased", "网易云音乐已购",
        MiuixIcons.Symbol.Financial, requiresCloud = true,
    ),
    QQ_PURCHASED(
        "qq_purchased", "qq_purchased", "launcher_shortcuts_qq_purchased", "QQ 音乐已购",
        MiuixIcons.Symbol.Financial, requiresCloud = true,
    );

    fun label(): String = tr(labelKey, fallback)

    fun intent(context: Context) = Intent(context, MainActivity::class.java)
        .setAction(ACTION_OPEN)
        .putExtra(EXTRA_ID, id)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    companion object {
        private const val ACTION_OPEN = "btm.m.auraplayer.OPEN_LAUNCHER_SHORTCUT"
        private const val EXTRA_ID = "launcherShortcutId"
        private val byId = entries.associateBy { it.id }
        val ids = byId.keys.toList()

        fun fromId(id: String?): LauncherShortcut? = byId[id]

        fun fromIntent(intent: Intent?): LauncherShortcut? =
            intent?.takeIf { it.action == ACTION_OPEN }?.getStringExtra(EXTRA_ID)?.let(::fromId)
    }
}

internal class LauncherShortcuts(
    private val context: Context,
    private val cloudEnabled: () -> Boolean,
) {
    private val manager = context.getSystemService(ShortcutManager::class.java)
    private val prefs = context.getSharedPreferences("aura.launcher_shortcuts", Context.MODE_PRIVATE)
    private val icons = mutableMapOf<LauncherShortcut, Icon>()
    val maxVisibleCount = manager.maxShortcutCountPerActivity

    var layout by mutableStateOf(
        ItemOrderLayout(
            order = prefs.getString("order", "").orEmpty().split(','),
            hidden = LauncherShortcut.ids.toSet() - prefs.getStringSet("enabled", emptySet()).orEmpty(),
        ).normalized(LauncherShortcut.ids),
    )
        private set

    fun update(next: ItemOrderLayout): Boolean {
        val normalized = next.normalized(LauncherShortcut.ids)
        if (!publish(normalized)) return false
        prefs.edit()
            .putString("order", normalized.order.joinToString(","))
            .putStringSet("enabled", normalized.order.toSet() - normalized.hidden)
            .apply()
        layout = normalized
        return true
    }

    fun refresh() {
        publish(layout)
    }

    fun visibleShortcuts(layout: ItemOrderLayout = this.layout): List<LauncherShortcut> =
        layout.order.asSequence()
            .filterNot { it in layout.hidden }
            .mapNotNull(LauncherShortcut::fromId)
            .filter { !it.requiresCloud || cloudEnabled() }
            .take(maxVisibleCount)
            .toList()

    private fun publish(layout: ItemOrderLayout): Boolean = runCatching {
        val desired = visibleShortcuts(layout)
        val current = manager.dynamicShortcuts.sortedBy { it.rank }
        if (desired.isEmpty() && current.isEmpty()) return true
        val activity = if (desired.isEmpty()) null else activeLauncher() ?: return false
        val labels = desired.map { it.label() }
        if (current.size == desired.size && current.indices.all { index ->
                val shortcut = current[index]
                shortcut.id == desired[index].id && shortcut.activity == activity &&
                    shortcut.shortLabel?.toString() == labels[index] &&
                    shortcut.extras?.getInt(ICON_VERSION_KEY) == ICON_VERSION
            }
        ) return true

        manager.setDynamicShortcuts(desired.mapIndexed { rank, shortcut ->
            ShortcutInfo.Builder(context, shortcut.id)
                .setActivity(checkNotNull(activity))
                .setIntent(shortcut.intent(context))
                .setShortLabel(labels[rank])
                .setIcon(icons.getOrPut(shortcut) { createIcon(shortcut.icon) })
                .setExtras(PersistableBundle().apply { putInt(ICON_VERSION_KEY, ICON_VERSION) })
                .setRank(rank)
                .build()
        })
    }.onFailure { Log.w("AuraLauncherShortcuts", "Could not publish launcher shortcuts", it) }.getOrDefault(false)

    private fun activeLauncher(): ComponentName? {
        val launcherIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(context.packageName)
        return context.packageManager.queryIntentActivities(launcherIntent, 0)
            .firstOrNull()?.activityInfo?.let { ComponentName(it.packageName, it.name) }
    }

    private fun createIcon(symbol: VariableSymbol): Icon {
        val size = minOf(manager.iconMaxWidth, manager.iconMaxHeight)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val glyphHeight = size * 0.72f / maxOf(1f, symbol.widthRatio)
        val glyphWidth = glyphHeight * symbol.widthRatio
        val painter = VariableSymbolPainter(symbol, glyphHeight)
        CanvasDrawScope().draw(
            density = Density(1f),
            layoutDirection = LayoutDirection.Ltr,
            canvas = Canvas(bitmap.asImageBitmap()),
            size = Size(size.toFloat(), size.toFloat()),
        ) {
            drawCircle(Color(0xFF4557BA))
            translate((size - glyphWidth) / 2, (size - glyphHeight) / 2) {
                with(painter) {
                    draw(Size(glyphWidth, glyphHeight), colorFilter = ColorFilter.tint(Color.White))
                }
            }
        }
        return Icon.createWithBitmap(bitmap)
    }
}
