// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.HEARTBEAT_PLAYBACK_MODE
import btm.m.auraplayer.PERSONAL_FM_PLAYBACK_MODE
import btm.m.auraplayer.R
import btm.m.auraplayer.ROAMING_PLAYBACK_MODE
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.ui.tr

internal fun playbackModeIcon(mode: Int): Int = when (mode) {
    1 -> R.drawable.ic_player_shuffle
    2 -> R.drawable.ic_player_repeat_one
    HEARTBEAT_PLAYBACK_MODE -> R.drawable.ic_player_heartbeat
    ROAMING_PLAYBACK_MODE -> R.drawable.ic_player_roaming
    PERSONAL_FM_PLAYBACK_MODE -> R.drawable.ic_player_personal_fm
    else -> R.drawable.ic_player_repeat
}

internal fun playbackModeLabel(mode: Int): String = when (mode) {
    1 -> tr("shuffle_mode", "随机播放")
    2 -> tr("repeat_one_mode", "单曲循环")
    HEARTBEAT_PLAYBACK_MODE -> tr("heartbeat_mode", "心动模式")
    ROAMING_PLAYBACK_MODE -> tr("roaming_mode", "漫游模式")
    PERSONAL_FM_PLAYBACK_MODE -> tr("personal_fm", "私人 FM")
    else -> tr("repeat_all_mode", "列表循环")
}

@Composable
internal fun rememberVisibleQueue(model: AuraViewModel): List<Song> =
    remember(model.queue, model.queueIndex, model.playbackMode) {
        when (model.playbackMode) {
            ROAMING_PLAYBACK_MODE, PERSONAL_FM_PLAYBACK_MODE ->
                model.queue.take((model.queueIndex + 1).coerceIn(0, model.queue.size))
            else -> model.queue
        }
    }
