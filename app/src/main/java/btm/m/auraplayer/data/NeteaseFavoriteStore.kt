package btm.m.auraplayer.data

import android.content.Context
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.util.UnstableApi
import btm.m.auraplayer.playback.PlaybackService
import btm.m.auraplayer.widget.WidgetUpdateCoordinator

/** Shared NetEase liked-song state synchronized across UI, media notification, and widgets. */
class NeteaseFavoriteStore(context: Context) {
    private val appContext = context.applicationContext
    var userId by mutableStateOf(0L); private set
    var ids by mutableStateOf<Set<Long>>(emptySet()); private set
    var ready by mutableStateOf(false); private set

    fun isReadyFor(activeUserId: Long): Boolean = activeUserId > 0L && userId == activeUserId && ready

    fun isLiked(activeUserId: Long, songId: Long): Boolean =
        activeUserId > 0L && userId == activeUserId && songId in ids

    fun update(activeUserId: Long, likedIds: Set<Long>) {
        userId = activeUserId
        ids = likedIds
        ready = activeUserId > 0L
        notifySurfaces()
    }

    fun setLiked(activeUserId: Long, songId: Long, liked: Boolean) {
        if (activeUserId <= 0L) return
        val base = if (userId == activeUserId) ids else emptySet()
        userId = activeUserId
        ids = if (liked) base + songId else base - songId
        notifySurfaces()
    }

    fun removeAll(activeUserId: Long, songIds: Set<Long>) {
        if (activeUserId <= 0L || userId != activeUserId || songIds.isEmpty()) return
        ids = ids - songIds
        notifySurfaces()
    }

    fun clear() {
        val hadState = userId != 0L || ids.isNotEmpty() || ready
        userId = 0L
        ids = emptySet()
        ready = false
        if (hadState) notifySurfaces()
    }

    @OptIn(UnstableApi::class)
    private fun notifySurfaces() {
        PlaybackService.activeInstance?.syncMediaButtonPreferences()
        WidgetUpdateCoordinator.requestUpdate(appContext)
    }
}
