package btm.m.auraplayer.auramix

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AuraMixConfig(
    val enabled: Boolean = false,
    val mode: AuraMixMode = AuraMixMode.SMART,
    val durationMs: Long = 4_000L,
    val autoCalculate: Boolean = true,
    val beatMatch: Boolean = true,
    val eqTransition: Boolean = true,
    val loudnessMatch: Boolean = true,
    val respectAlbumContinuity: Boolean = true,
)

data class AuraMixVisualTransition(
    val fromArtwork: String,
    val fromTitle: String,
    val fromArtist: String,
    val toArtwork: String,
    val toTitle: String,
    val toArtist: String,
    val progress: Float,
    val strategy: TransitionStrategy = TransitionStrategy.CROSSFADE,
    val fromBpm: Double? = null,
    val toBpm: Double? = null,
    val beatMatched: Boolean = false,
    val harmonicMatch: Boolean = false,
    val fromMediaId: String = "",
    val toMediaId: String = "",
)

data class AuraMixUpcomingHint(
    val strategy: TransitionStrategy,
    val fromBpm: Double?,
    val toBpm: Double?,
    val reason: String,
)

class AuraMixSettings(context: Context) {
    private val prefs = context.getSharedPreferences("aura.mix.v1", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(load())
    val state = mutable.asStateFlow()
    private val visualMutable = MutableStateFlow<AuraMixVisualTransition?>(null)
    val visual = visualMutable.asStateFlow()
    private val upcomingMutable = MutableStateFlow<AuraMixUpcomingHint?>(null)
    val upcoming = upcomingMutable.asStateFlow()

    fun reload() {
        mutable.value = load()
    }

    fun update(change: (AuraMixConfig) -> AuraMixConfig) {
        val changed = change(mutable.value)
        val next = changed.copy(durationMs = changed.durationMs.coerceIn(120L, 12_000L))
        mutable.value = next
        prefs.edit()
            .putBoolean("enabled", next.enabled)
            .putString("mode", next.mode.name)
            .putLong("duration", next.durationMs)
            .putBoolean("auto", next.autoCalculate)
            .putBoolean("beat_match", next.beatMatch)
            .putBoolean("eq_transition", next.eqTransition)
            .putBoolean("loudness_match", next.loudnessMatch)
            .putBoolean("album_continuity", next.respectAlbumContinuity)
            .apply()
    }

    fun publishVisual(value: AuraMixVisualTransition?) {
        visualMutable.value = value
    }

    fun publishUpcoming(value: AuraMixUpcomingHint?) {
        upcomingMutable.value = value
    }

    private fun load() = AuraMixConfig(
        enabled = prefs.getBoolean("enabled", false),
        mode = runCatching {
            AuraMixMode.valueOf(prefs.getString("mode", AuraMixMode.SMART.name)!!)
        }.getOrDefault(AuraMixMode.SMART),
        durationMs = prefs.getLong("duration", 4_000L).coerceIn(120L, 12_000L),
        autoCalculate = prefs.getBoolean("auto", true),
        beatMatch = prefs.getBoolean("beat_match", true),
        eqTransition = prefs.getBoolean("eq_transition", true),
        loudnessMatch = prefs.getBoolean("loudness_match", true),
        respectAlbumContinuity = prefs.getBoolean("album_continuity", true),
    )
}
