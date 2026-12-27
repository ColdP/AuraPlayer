// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.playback

import android.content.Context
import android.hardware.usb.UsbDevice
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import btm.m.auraplayer.audio.AudioEngineMode
import btm.m.auraplayer.audio.EffectsRenderersFactory
import btm.m.auraplayer.audio.EffectsStore
import btm.m.auraplayer.audio.usb.UsbExclusiveAudioSink
import btm.m.auraplayer.auramix.AuraMixAudioEngine
import btm.m.auraplayer.sing.AuraSingEngine

/**
 * Default playback backend backed by Media3 ExoPlayer + EffectsRenderersFactory.
 */
@UnstableApi
class Media3PlaybackEngine(
    context: Context,
    dataSourceFactory: DataSource.Factory,
    private val effects: EffectsStore,
    auraSing: AuraSingEngine?,
    auraMix: AuraMixAudioEngine?,
    initialSpeed: Float,
) : AuraPlaybackEngine {

    private var usbAudioSink: UsbExclusiveAudioSink? = null

    val exoPlayer: ExoPlayer

    override val mode: AudioEngineMode = AudioEngineMode.MEDIA3
    override val player: Player get() = exoPlayer

    override val engineAudioSessionId: Int
        get() = exoPlayer.audioSessionId

    override val pauseAtEndOfMediaItems: Boolean
        get() = exoPlayer.pauseAtEndOfMediaItems

    init {
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory, AuraExtractorsFactory())
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 30_000, 1_500, 3_000)
            .setBackBuffer(0, false)
            .build()
        val renderersFactory = EffectsRenderersFactory(
            context = context,
            store = effects,
            auraSing = auraSing,
            auraMix = auraMix,
            onUsbSinkCreated = { usbAudioSink = it },
        )
        exoPlayer = ExoPlayer.Builder(context, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .build()
            .apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                    !effects.state.value.alwaysPlay,
                )
                setHandleAudioBecomingNoisy(true)
                repeatMode = Player.REPEAT_MODE_ALL
                setPlaybackSpeed(initialSpeed)
            }
        exoPlayer.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioSessionIdChanged(eventTime: AnalyticsListener.EventTime, audioSessionId: Int) {
                effects.audioSessionId = audioSessionId
            }
        })
    }

    override fun setPauseAtEndOfMediaItems(enabled: Boolean) {
        exoPlayer.setPauseAtEndOfMediaItems(enabled)
    }

    override fun updateAudioAttributes(audioAttributes: AudioAttributes, handleAudioFocus: Boolean) {
        exoPlayer.setAudioAttributes(audioAttributes, handleAudioFocus)
    }

    override fun onUsbAttached() {
        usbAudioSink?.onUsbAttached() ?: effects.refreshUsbStatus()
    }

    override fun onUsbDetached(device: UsbDevice?) {
        usbAudioSink?.onUsbDetached(device) ?: effects.refreshUsbStatus()
    }

    override fun onUsbExclusiveToggled(enabled: Boolean) {
        usbAudioSink?.onExclusiveToggled(enabled)
    }

    override fun onUsbTuningChanged() {
        usbAudioSink?.onUsbTuningChanged()
    }

    override fun onUsbVolumeChanged(volume: Float) {
        usbAudioSink?.onUsbVolumeChanged(volume)
    }

    override fun onNativeSettingsChanged() = Unit

    override fun releaseEngine() {
        exoPlayer.release()
    }
}
