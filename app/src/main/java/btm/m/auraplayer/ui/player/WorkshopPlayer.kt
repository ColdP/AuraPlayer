// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import android.content.res.Configuration
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.data.WorkshopPack
import btm.m.auraplayer.data.WorkshopShortcut
import btm.m.auraplayer.playback.NowPlayingConfig

internal data class WorkshopPlayer(
    val appearance: NowPlayingConfig,
    val pack: WorkshopPack?,
    val shortcuts: List<WorkshopShortcut>,
)

@Composable
internal fun rememberWorkshopPlayer(model: AuraViewModel): WorkshopPlayer {
    val base by model.app.nowPlaying.state.collectAsState()
    val state by model.app.workshop.state.collectAsState()
    val active = remember(state.installed, state.selectedThemePluginId) {
        state.installed.firstOrNull { it.enabled && it.manifest.id == state.selectedThemePluginId }
    }
    val scenes = active?.manifest?.themePayload?.scenes.orEmpty()
    val song = if (scenes.isEmpty()) null else model.current
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val dark = isSystemInDarkTheme()
    return remember(base, active, song, landscape, dark) {
        val scene = song?.let { track -> scenes.firstOrNull { it.matches(track, landscape, dark) } }
        WorkshopPlayer(scene?.resolve(base) ?: base, active?.pack, scene?.shortcuts.orEmpty())
    }
}
