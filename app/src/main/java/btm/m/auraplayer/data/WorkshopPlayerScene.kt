// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import btm.m.auraplayer.playback.*
import org.json.JSONObject

sealed interface WorkshopShortcut {
    data class Seek(val seconds: Int) : WorkshopShortcut
    data class Speed(val percent: Int) : WorkshopShortcut
    data class Sleep(val minutes: Int) : WorkshopShortcut
}

enum class SceneSource { LOCAL, CLOUD, WORKSHOP }

data class WorkshopPlayerScene(
    val source: SceneSource?,
    val artist: String?,
    val minSeconds: Int?,
    val landscape: Boolean?,
    val dark: Boolean?,
    val theme: PlayerTheme?,
    val color: PlayerColorTheme?,
    val cover: CoverTheme?,
    val animation: CoverAnimation?,
    val glow: GlowProgressStyle?,
    val materialBackground: MaterialPlayerBackground?,
    val showVolume: Boolean?,
    val showAudioInfo: Boolean?,
    val immersiveLyrics: Boolean?,
    val shortcuts: List<WorkshopShortcut>,
) {
    fun matches(song: Song, isLandscape: Boolean, isDark: Boolean): Boolean {
        if (landscape != null && landscape != isLandscape) return false
        if (dark != null && dark != isDark) return false
        if (minSeconds != null && song.duration < minSeconds * 1000L) return false
        if (artist != null && !song.artist.contains(artist, ignoreCase = true)) return false
        if (source == null) return true
        return source == when {
            song.workshopPluginId != null -> SceneSource.WORKSHOP
            song.cloud -> SceneSource.CLOUD
            else -> SceneSource.LOCAL
        }
    }

    fun resolve(base: NowPlayingConfig): NowPlayingConfig {
        val next = base.copy(
            theme = theme ?: base.theme,
            coverTheme = cover ?: base.coverTheme,
            coverAnimation = animation ?: base.coverAnimation,
            glowProgress = glow ?: base.glowProgress,
            materialBackground = materialBackground ?: base.materialBackground,
            showVolume = showVolume ?: base.showVolume,
            showAudioInfo = showAudioInfo ?: base.showAudioInfo,
            immersiveLyrics = immersiveLyrics ?: base.immersiveLyrics,
        )
        return color?.let { next.withColorTheme(it, next.theme) } ?: next
    }
}

private fun JSONObject.checkFields(vararg allowed: String) {
    require(keys().asSequence().all { it in allowed }) { "UNKNOWN_SCENE_FIELD" }
}

private inline fun <reified T> JSONObject.field(key: String): T? {
    if (!has(key)) return null
    return opt(key) as? T ?: error("INVALID_SCENE_FIELD: $key")
}

private inline fun <reified T : Enum<T>> JSONObject.choice(key: String): T? =
    field<String>(key)?.let { enumValueOf<T>(it) }

internal fun parsePlayerScenes(payload: JSONObject): List<WorkshopPlayerScene> {
    if (!payload.has("scenes")) return emptyList()
    val scenes = payload.getJSONArray("scenes")
    require(scenes.length() in 1..16) { "INVALID_SCENE_COUNT" }
    return List(scenes.length()) { index ->
        val item = scenes.getJSONObject(index)
        item.checkFields("when", "appearance", "shortcuts")
        val condition = item.field<JSONObject>("when") ?: JSONObject()
        condition.checkFields("source", "artist", "minSeconds", "landscape", "dark")
        require(condition.length() > 0 || index == scenes.length() - 1) { "UNREACHABLE_SCENE" }
        val look = item.field<JSONObject>("appearance") ?: JSONObject()
        look.checkFields(
            "playerTheme", "playerColorTheme", "coverTheme", "coverAnimation", "glowProgressStyle",
            "materialBackground", "showVolume", "showAudioInfo", "immersiveLyrics",
        )
        val actions = item.field<org.json.JSONArray>("shortcuts")
        val count = actions?.length() ?: 0
        require(count <= 4 && (look.length() > 0 || count > 0)) { "INVALID_SCENE" }
        val shortcuts = List(count) { i ->
            val action = requireNotNull(actions).getJSONObject(i)
            require(action.length() == 1) { "INVALID_SHORTCUT" }
            when {
                action.has("seekSeconds") -> WorkshopShortcut.Seek(
                    requireNotNull(action.field<Int>("seekSeconds")).also { require(it in -120..120 && it != 0) },
                )
                action.has("speedPercent") -> WorkshopShortcut.Speed(
                    requireNotNull(action.field<Int>("speedPercent")).also { require(it in 50..200) },
                )
                action.has("sleepMinutes") -> WorkshopShortcut.Sleep(
                    requireNotNull(action.field<Int>("sleepMinutes")).also { require(it in 1..120) },
                )
                else -> error("UNKNOWN_SHORTCUT")
            }
        }
        WorkshopPlayerScene(
            source = condition.choice<SceneSource>("source"),
            artist = condition.field<String>("artist")?.trim()?.also { require(it.length in 1..80) },
            minSeconds = condition.field<Int>("minSeconds")?.also { require(it in 1..86400) },
            landscape = condition.field("landscape"),
            dark = condition.field("dark"),
            theme = look.choice<PlayerTheme>("playerTheme"),
            color = look.choice<PlayerColorTheme>("playerColorTheme"),
            cover = look.choice<CoverTheme>("coverTheme"),
            animation = look.choice<CoverAnimation>("coverAnimation"),
            glow = look.choice<GlowProgressStyle>("glowProgressStyle"),
            materialBackground = look.choice<MaterialPlayerBackground>("materialBackground"),
            showVolume = look.field("showVolume"),
            showAudioInfo = look.field("showAudioInfo"),
            immersiveLyrics = look.field("immersiveLyrics"),
            shortcuts = shortcuts.distinct(),
        )
    }
}
