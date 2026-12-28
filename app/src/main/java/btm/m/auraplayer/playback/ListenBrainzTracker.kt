// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.playback

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import btm.m.auraplayer.AuraApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.min

/** Submits local and cloud plays to ListenBrainz after a qualified listen. */
internal class ListenBrainzTracker(
    private val app: AuraApplication,
) {
    private data class ActiveTrack(
        val songKey: String,
        val title: String,
        val artist: String,
        val album: String,
        var durationMs: Long,
        var accumulatedPlayMs: Long = 0L,
        var playingSinceElapsedMs: Long = 0L,
        var announced: Boolean = false,
        var reported: Boolean = false,
        val startedAtMs: Long = System.currentTimeMillis(),
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var active: ActiveTrack? = null

    fun syncInitial(player: Player) {
        active = extractTrack(player.currentMediaItem, player.duration, player.isPlaying)
        announceIfNeeded()
    }

    fun onAutoTransition(player: Player) {
        flushCurrent()
        active = extractTrack(player.currentMediaItem, player.duration, player.isPlaying)
        announceIfNeeded()
    }

    fun onMediaItemTransition(player: Player) {
        val nextKey = resolveSongKey(player.currentMediaItem)
        val current = active
        if (current != null && current.songKey == nextKey && !current.reported) {
            updatePlayingState(player)
            announceIfNeeded()
            return
        }
        flushCurrent()
        active = extractTrack(player.currentMediaItem, player.duration, player.isPlaying)
        announceIfNeeded()
    }

    fun onPlaybackStateChanged(player: Player) {
        if (player.playbackState == Player.STATE_ENDED) flushCurrent()
        else {
            updatePlayingState(player)
            announceIfNeeded()
        }
    }

    fun onTick(player: Player) {
        val current = active
        val itemKey = resolveSongKey(player.currentMediaItem)
        if (current == null && !itemKey.isNullOrBlank()) {
            active = extractTrack(player.currentMediaItem, player.duration, player.isPlaying)
            announceIfNeeded()
            return
        }
        if (current != null && current.songKey != itemKey) {
            flushCurrent()
            active = extractTrack(player.currentMediaItem, player.duration, player.isPlaying)
            announceIfNeeded()
            return
        }
        updatePlayingState(player)
        announceIfNeeded()
        maybeSubmitQualified()
    }

    fun flushOnStop() {
        flushCurrent()
    }

    private fun announceIfNeeded() {
        val session = active ?: return
        if (session.announced || session.playingSinceElapsedMs == 0L) return
        val config = app.listenBrainz.state
        val token = app.listenBrainz.token()
        if (!config.enabled || token.isBlank()) return
        session.announced = true
        val track = session.toTrack()
        scope.launch {
            runCatching { ListenBrainzClient.submitPlayingNow(config.apiRoot, token, track) }
                .onFailure { Log.w(TAG, "ListenBrainz playing_now failed", it) }
        }
    }

    private fun maybeSubmitQualified() {
        val session = active ?: return
        if (session.reported) return
        val playedSec = playedSeconds(session)
        val totalSec = (session.durationMs / 1000L).toInt().coerceAtLeast(0)
        if (!isQualified(playedSec, totalSec)) return
        submitListen(session)
    }

    private fun flushCurrent() {
        val session = active ?: return
        if (session.reported) return
        val now = SystemClock.elapsedRealtime()
        if (session.playingSinceElapsedMs > 0L) {
            session.accumulatedPlayMs += (now - session.playingSinceElapsedMs).coerceAtLeast(0L)
            session.playingSinceElapsedMs = 0L
        }
        val playedSec = playedSeconds(session)
        val totalSec = (session.durationMs / 1000L).toInt().coerceAtLeast(0)
        if (isQualified(playedSec, totalSec)) submitListen(session)
    }

    private fun submitListen(session: ActiveTrack) {
        if (session.reported) return
        val config = app.listenBrainz.state
        val token = app.listenBrainz.token()
        if (!config.enabled || token.isBlank()) return
        session.reported = true
        val track = session.toTrack()
        val listenedAt = (session.startedAtMs / 1000L).coerceAtLeast(1L)
        scope.launch {
            runCatching { ListenBrainzClient.submitListen(config.apiRoot, token, track, listenedAt) }
                .onFailure { Log.w(TAG, "ListenBrainz listen failed", it) }
        }
    }

    private fun updatePlayingState(player: Player) {
        val session = active ?: return
        if (player.duration > 0L && session.durationMs <= 0L) session.durationMs = player.duration
        val now = SystemClock.elapsedRealtime()
        if (player.isPlaying) {
            if (session.playingSinceElapsedMs == 0L) session.playingSinceElapsedMs = now
        } else if (session.playingSinceElapsedMs > 0L) {
            session.accumulatedPlayMs += (now - session.playingSinceElapsedMs).coerceAtLeast(0L)
            session.playingSinceElapsedMs = 0L
        }
    }

    private fun playedSeconds(session: ActiveTrack): Int {
        val now = SystemClock.elapsedRealtime()
        val extra = if (session.playingSinceElapsedMs > 0L) {
            (now - session.playingSinceElapsedMs).coerceAtLeast(0L)
        } else 0L
        val raw = ((session.accumulatedPlayMs + extra) / 1000L).toInt()
        val totalSec = (session.durationMs / 1000L).toInt()
        return if (totalSec > 0) raw.coerceAtMost(totalSec) else raw
    }

    private fun extractTrack(item: MediaItem?, playerDurationMs: Long, isPlaying: Boolean): ActiveTrack? {
        val songKey = resolveSongKey(item) ?: return null
        val md = item?.mediaMetadata ?: return null
        val durationMs = (md.durationMs ?: 0L).takeIf { it > 0L } ?: playerDurationMs.coerceAtLeast(0L)
        return ActiveTrack(
            songKey = songKey,
            title = md.title?.toString().orEmpty(),
            artist = md.artist?.toString().orEmpty(),
            album = md.albumTitle?.toString().orEmpty(),
            durationMs = durationMs,
            playingSinceElapsedMs = if (isPlaying) SystemClock.elapsedRealtime() else 0L,
        )
    }

    private fun resolveSongKey(item: MediaItem?): String? {
        if (item == null) return null
        return item.mediaId.ifBlank { item.localConfiguration?.uri?.toString().orEmpty() }.takeIf { it.isNotBlank() }
    }

    private fun ActiveTrack.toTrack() = ListenBrainzTrack(title, artist, album, durationMs)

    companion object {
        private const val TAG = "ListenBrainz"

        internal fun isQualified(playedSec: Int, totalSec: Int): Boolean {
            if (playedSec <= 0) return false
            if (totalSec <= 0) return playedSec >= 240
            return playedSec >= min(240, (totalSec / 2).coerceAtLeast(1))
        }
    }
}
