// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Preferences for the Bluetooth lyric feature.
 *
 * The feature replaces the MediaSession title with the currently sung line while playing, so
 * Bluetooth/AVRCP receivers (car head units, Bluetooth displays) show lyrics in their title field.
 * The real song title is restored on pause, track change or when the feature is turned off.
 *
 * @property bluetoothLyricsEnabled whether to publish the current lyric line as the session title.
 * @property showTranslation whether to append the line's translation/romanization in parentheses.
 */
data class BluetoothLyricsConfig(
    val bluetoothLyricsEnabled: Boolean = false,
    val showTranslation: Boolean = true,
)

/**
 * Small SharedPreferences-backed store for [BluetoothLyricsConfig].
 *
 * A dedicated store keeps the feature independent from the appearance/playback settings and lets
 * [btm.m.auraplayer.playback.PlaybackService] observe changes without touching the whole
 * application settings object.
 */
class BluetoothLyricsSettings(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("aura.bluetooth_lyrics", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(read())

    /** Current configuration; collected by the playback service and the settings screen. */
    val state: StateFlow<BluetoothLyricsConfig> = mutable.asStateFlow()

    private fun read(): BluetoothLyricsConfig = BluetoothLyricsConfig(
        bluetoothLyricsEnabled = prefs.getBoolean("bluetoothLyricsEnabled", false),
        showTranslation = prefs.getBoolean("showTranslation", true),
    )

    /**
     * Atomically updates the in-memory state and persists the result.
     *
     * Persisting all fields (rather than only the changed one) keeps the store simple and avoids
     * partial updates if the caller changes multiple values at once.
     */
    fun update(transform: (BluetoothLyricsConfig) -> BluetoothLyricsConfig) {
        val next = transform(mutable.value)
        mutable.value = next
        prefs.edit()
            .putBoolean("bluetoothLyricsEnabled", next.bluetoothLyricsEnabled)
            .putBoolean("showTranslation", next.showTranslation)
            .apply()
    }
}
