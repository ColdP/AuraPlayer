// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.playback

import android.hardware.usb.UsbDevice
import androidx.media3.common.AudioAttributes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import btm.m.auraplayer.audio.AudioEngineMode

/**
 * Engine abstraction separating Media3 control/session infrastructure from the
 * underlying audio decoding, DSP, and output backend.
 */
@UnstableApi
interface AuraPlaybackEngine {
    val mode: AudioEngineMode
    val player: Player
    val engineAudioSessionId: Int
    val pauseAtEndOfMediaItems: Boolean

    fun setPauseAtEndOfMediaItems(enabled: Boolean)
    fun updateAudioAttributes(audioAttributes: AudioAttributes, handleAudioFocus: Boolean)
    fun onUsbAttached()
    fun onUsbDetached(device: UsbDevice?)
    fun onUsbExclusiveToggled(enabled: Boolean)
    fun onUsbTuningChanged()
    fun onUsbVolumeChanged(volume: Float)
    fun onNativeSettingsChanged()
    fun outputLatencyMs(): Long = 180L
    fun preloadNextForMix(index: Int, mediaId: String, startPositionMs: Long) {}
    fun cancelMixPreload() {}
    fun releaseEngine()
}
