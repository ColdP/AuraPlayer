// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

enum class AmbientPreset(
    val id: String,
    val vinyl: Float,
    val rain: Float,
    val fire: Float,
    val ocean: Float,
) {
    VINYL_CAFE("vinyl_cafe", vinyl = 0.65f, rain = 0.25f, fire = 0f, ocean = 0f),
    RAINY_STUDY("rainy_study", vinyl = 0f, rain = 0.72f, fire = 0.22f, ocean = 0f),
    WINTER_HEARTH("winter_hearth", vinyl = 0.25f, rain = 0f, fire = 0.70f, ocean = 0f),
    DEEP_TIDE("deep_tide", vinyl = 0f, rain = 0.18f, fire = 0f, ocean = 0.78f);

    companion object {
        fun fromId(id: String?): AmbientPreset? = entries.firstOrNull { it.id == id }
    }
}

data class AmbientSoundscapeState(
    val enabled: Boolean = false,
    val followPlayback: Boolean = true,
    val masterVolume: Float = 0.45f,
    val vinylLevel: Float = 0f,
    val rainLevel: Float = 0f,
    val fireLevel: Float = 0f,
    val oceanLevel: Float = 0f,
    val activePresetId: String? = null,
    val isOutputting: Boolean = false,
) {
    val activeLayerCount: Int
        get() = (if (vinylLevel > 0.01f) 1 else 0) +
            (if (rainLevel > 0.01f) 1 else 0) +
            (if (fireLevel > 0.01f) 1 else 0) +
            (if (oceanLevel > 0.01f) 1 else 0)

    val hasAnyLevel: Boolean
        get() = vinylLevel > 0.005f || rainLevel > 0.005f || fireLevel > 0.005f || oceanLevel > 0.005f
}

/**
 * Pure-Kotlin procedural ambient soundscape synthesizer (Vinyl crackle, Rain & drops,
 * Fireplace hearth, Ocean tide) mixed silently alongside playback without requesting
 * audio focus or bundling any external audio assets.
 */
class AmbientSoundscapeEngine(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mutableState = MutableStateFlow(loadInitialState())
    val state: StateFlow<AmbientSoundscapeState> = mutableState.asStateFlow()

    @Volatile private var musicPlaying = false
    @Volatile private var shouldRun = false
    @Volatile private var targetMaster = mutableState.value.masterVolume
    @Volatile private var targetVinyl = mutableState.value.vinylLevel
    @Volatile private var targetRain = mutableState.value.rainLevel
    @Volatile private var targetFire = mutableState.value.fireLevel
    @Volatile private var targetOcean = mutableState.value.oceanLevel

    private val workerLock = Any()
    private var workerThread: Thread? = null

    fun reload() {
        val loaded = loadInitialState()
        val currentlyEnabled = mutableState.value.enabled
        mutableState.value = loaded.copy(enabled = currentlyEnabled, isOutputting = mutableState.value.isOutputting)
        syncTargetsAndWorker()
    }

    private fun loadInitialState(): AmbientSoundscapeState {
        val follow = prefs.getBoolean(KEY_FOLLOW_PLAYBACK, true)
        val master = prefs.getFloat(KEY_MASTER_VOLUME, 0.45f).coerceIn(0f, 1f)
        val vinyl = prefs.getFloat(KEY_VINYL, 0f).coerceIn(0f, 1f)
        val rain = prefs.getFloat(KEY_RAIN, 0f).coerceIn(0f, 1f)
        val fire = prefs.getFloat(KEY_FIRE, 0f).coerceIn(0f, 1f)
        val ocean = prefs.getFloat(KEY_OCEAN, 0f).coerceIn(0f, 1f)
        val presetId = prefs.getString(KEY_PRESET_ID, null)
        // Always start disabled on cold launch so unexpected ambient audio never plays.
        return AmbientSoundscapeState(
            enabled = false,
            followPlayback = follow,
            masterVolume = master,
            vinylLevel = vinyl,
            rainLevel = rain,
            fireLevel = fire,
            oceanLevel = ocean,
            activePresetId = presetId,
            isOutputting = false,
        )
    }

    private fun persist(s: AmbientSoundscapeState) {
        prefs.edit()
            .putBoolean(KEY_FOLLOW_PLAYBACK, s.followPlayback)
            .putFloat(KEY_MASTER_VOLUME, s.masterVolume)
            .putFloat(KEY_VINYL, s.vinylLevel)
            .putFloat(KEY_RAIN, s.rainLevel)
            .putFloat(KEY_FIRE, s.fireLevel)
            .putFloat(KEY_OCEAN, s.oceanLevel)
            .putString(KEY_PRESET_ID, s.activePresetId)
            .apply()
    }

    private fun syncTargetsAndWorker() {
        val s = mutableState.value
        targetMaster = s.masterVolume
        targetVinyl = s.vinylLevel
        targetRain = s.rainLevel
        targetFire = s.fireLevel
        targetOcean = s.oceanLevel
        val wantAudio = s.enabled && s.hasAnyLevel && (!s.followPlayback || musicPlaying)
        shouldRun = wantAudio
        if (wantAudio) {
            synchronized(workerLock) {
                if (workerThread?.isAlive != true) {
                    mutableState.update { it.copy(isOutputting = true) }
                    val thread = Thread(::renderLoop, "AuraAmbientSynth").apply {
                        isDaemon = true
                        start()
                    }
                    workerThread = thread
                }
            }
        }
    }

    fun onMusicPlayingChanged(playing: Boolean) {
        if (musicPlaying == playing) return
        musicPlaying = playing
        syncTargetsAndWorker()
    }

    fun setEnabled(enabled: Boolean) {
        mutableState.update { current ->
            if (enabled && !current.hasAnyLevel) {
                val preset = AmbientPreset.VINYL_CAFE
                current.copy(
                    enabled = true,
                    vinylLevel = preset.vinyl,
                    rainLevel = preset.rain,
                    fireLevel = preset.fire,
                    oceanLevel = preset.ocean,
                    activePresetId = preset.id,
                ).also(::persist)
            } else {
                current.copy(enabled = enabled)
            }
        }
        syncTargetsAndWorker()
    }

    fun setFollowPlayback(follow: Boolean) {
        mutableState.update { it.copy(followPlayback = follow).also(::persist) }
        syncTargetsAndWorker()
    }

    fun setMasterVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        mutableState.update { it.copy(masterVolume = clamped).also(::persist) }
        syncTargetsAndWorker()
    }

    fun setVinylLevel(level: Float) = updateLayer(vinyl = level.coerceIn(0f, 1f))
    fun setRainLevel(level: Float) = updateLayer(rain = level.coerceIn(0f, 1f))
    fun setFireLevel(level: Float) = updateLayer(fire = level.coerceIn(0f, 1f))
    fun setOceanLevel(level: Float) = updateLayer(ocean = level.coerceIn(0f, 1f))

    private fun updateLayer(
        vinyl: Float? = null,
        rain: Float? = null,
        fire: Float? = null,
        ocean: Float? = null,
    ) {
        mutableState.update { s ->
            s.copy(
                vinylLevel = vinyl ?: s.vinylLevel,
                rainLevel = rain ?: s.rainLevel,
                fireLevel = fire ?: s.fireLevel,
                oceanLevel = ocean ?: s.oceanLevel,
                activePresetId = null,
            ).also(::persist)
        }
        syncTargetsAndWorker()
    }

    fun applyPreset(preset: AmbientPreset) {
        mutableState.update { s ->
            s.copy(
                vinylLevel = preset.vinyl,
                rainLevel = preset.rain,
                fireLevel = preset.fire,
                oceanLevel = preset.ocean,
                activePresetId = preset.id,
            ).also(::persist)
        }
        syncTargetsAndWorker()
    }

    fun clearLevels() {
        mutableState.update { s ->
            s.copy(
                enabled = false,
                vinylLevel = 0f,
                rainLevel = 0f,
                fireLevel = 0f,
                oceanLevel = 0f,
                activePresetId = null,
            ).also(::persist)
        }
        syncTargetsAndWorker()
    }

    private fun renderLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        val minBufBytes = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(CHUNK_FRAMES * 4 * 4)

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minBufBytes * 2)
                .build()
        }.getOrNull()

        if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
            track?.release()
            finishWorker()
            return
        }

        val pcm = ShortArray(CHUNK_FRAMES * 2)
        val synth = ProceduralAmbientSynth(SAMPLE_RATE)
        var envelope = 0f
        val envStep = 1f / (SAMPLE_RATE * 0.25f) // 250 ms click-free fade-in/out

        try {
            track.play()
            while (true) {
                val active = shouldRun
                val gMaster = targetMaster
                val gVinyl = targetVinyl
                val gRain = targetRain
                val gFire = targetFire
                val gOcean = targetOcean

                for (i in 0 until CHUNK_FRAMES) {
                    envelope = if (active) {
                        (envelope + envStep).coerceAtMost(1f)
                    } else {
                        (envelope - envStep).coerceAtLeast(0f)
                    }
                    synth.nextStereoSample(gVinyl, gRain, gFire, gOcean, gMaster * envelope)
                    val sL = (fastTanh(synth.outL) * 32767f).toInt().coerceIn(-32768, 32767)
                    val sR = (fastTanh(synth.outR) * 32767f).toInt().coerceIn(-32768, 32767)
                    pcm[i * 2] = sL.toShort()
                    pcm[i * 2 + 1] = sR.toShort()
                }
                val written = track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                if (written < 0) break
                if (!active && envelope <= 0.0001f) break
            }
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
            finishWorker()
        }
    }

    private fun finishWorker() {
        synchronized(workerLock) {
            workerThread = null
            if (shouldRun) {
                // State flipped back to active during fade-out tail; relaunch immediately.
                mutableState.update { it.copy(isOutputting = true) }
                val thread = Thread(::renderLoop, "AuraAmbientSynth").apply {
                    isDaemon = true
                    start()
                }
                workerThread = thread
            } else {
                mutableState.update { it.copy(isOutputting = false) }
            }
        }
    }

    private class ProceduralAmbientSynth(private val sampleRate: Int) {
        var outL = 0f
        var outR = 0f

        private var rngL = 0x5EED_1234
        private var rngR = 0x9E37_79B9.toInt()

        // Vinyl hiss & crackle state
        private var vinylPrevL = 0f
        private var vinylPrevR = 0f
        private var vinylPopEnvL = 0f
        private var vinylPopEnvR = 0f
        private var vinylPopSignL = 1f
        private var vinylPopSignR = 1f

        // Rain pink-noise (Paul Kellet) + droplet pings
        private var rB0L = 0f; private var rB1L = 0f; private var rB2L = 0f
        private var rB0R = 0f; private var rB1R = 0f; private var rB2R = 0f
        private var rainLpL = 0f; private var rainLpR = 0f
        private var dropPhaseL = 0f; private var dropFreqL = 0f; private var dropEnvL = 0f
        private var dropPhaseR = 0f; private var dropFreqR = 0f; private var dropEnvR = 0f

        // Fireplace hearth rumble & ember pops
        private var fireLp1L = 0f; private var fireLp2L = 0f
        private var fireLp1R = 0f; private var fireLp2R = 0f
        private var fireEmberEnvL = 0f; private var fireEmberEnvR = 0f
        private var fireEmberSignL = 1f; private var fireEmberSignR = -1f

        // Ocean slow breathing surf swells (2D unit-circle phasor rotation, zero per-sample trig)
        private var oceanLp1L = 0f; private var oceanLp2L = 0f
        private var oceanLp1R = 0f; private var oceanLp2R = 0f
        private var oceanCosL = 1.0
        private var oceanSinL = 0.0
        private var oceanCosR = cos(1.15)
        private var oceanSinR = sin(1.15)
        private val oceanCosIncL = cos(2.0 * PI * 0.11 / sampleRate)
        private val oceanSinIncL = sin(2.0 * PI * 0.11 / sampleRate)
        private val oceanCosIncR = cos(2.0 * PI * 0.092 / sampleRate)
        private val oceanSinIncR = sin(2.0 * PI * 0.092 / sampleRate)
        private var oceanRenormCounter = 0

        private fun nextWhiteL(): Float {
            var x = rngL
            x = x xor (x shl 13)
            x = x xor (x ushr 17)
            x = x xor (x shl 5)
            rngL = x
            return (x and 0xFFFF) / 32768f - 1f
        }

        private fun nextWhiteR(): Float {
            var x = rngR
            x = x xor (x shl 13)
            x = x xor (x ushr 17)
            x = x xor (x shl 5)
            rngR = x
            return (x and 0xFFFF) / 32768f - 1f
        }

        fun nextStereoSample(
            vinyl: Float,
            rain: Float,
            fire: Float,
            ocean: Float,
            masterGain: Float,
        ) {
            if (masterGain <= 0.0001f) {
                outL = 0f
                outR = 0f
                return
            }
            var sumL = 0f
            var sumR = 0f

            if (vinyl > 0.005f) {
                val wL = nextWhiteL()
                val wR = nextWhiteR()
                // Warm high-pass surface hiss
                val hpL = wL - vinylPrevL * 0.86f
                vinylPrevL = wL * 0.25f + vinylPrevL * 0.75f
                val hpR = wR - vinylPrevR * 0.86f
                vinylPrevR = wR * 0.25f + vinylPrevR * 0.75f
                // Occasional dust pops
                if (wL > 0.9965f) { vinylPopEnvL = 0.55f + (wL - 0.9965f) * 80f; vinylPopSignL = if (wR >= 0f) 1f else -1f }
                if (wR > 0.9968f) { vinylPopEnvR = 0.50f + (wR - 0.9968f) * 75f; vinylPopSignR = if (wL >= 0f) 1f else -1f }
                val popL = vinylPopEnvL * vinylPopSignL
                val popR = vinylPopEnvR * vinylPopSignR
                vinylPopEnvL *= 0.86f
                vinylPopEnvR *= 0.86f
                val gain = vinyl * 0.24f
                sumL += (hpL * 0.09f + popL * 0.42f) * gain
                sumR += (hpR * 0.09f + popR * 0.42f) * gain
            }

            if (rain > 0.005f) {
                val wL = nextWhiteL()
                val wR = nextWhiteR()
                rB0L = 0.99765f * rB0L + wL * 0.0990460f
                rB1L = 0.96300f * rB1L + wL * 0.2965164f
                rB2L = 0.57000f * rB2L + wL * 1.0526913f
                val pinkL = (rB0L + rB1L + rB2L + wL * 0.1848f) * 0.11f
                rB0R = 0.99765f * rB0R + wR * 0.0990460f
                rB1R = 0.96300f * rB1R + wR * 0.2965164f
                rB2R = 0.57000f * rB2R + wR * 1.0526913f
                val pinkR = (rB0R + rB1R + rB2R + wR * 0.1848f) * 0.11f
                rainLpL += 0.34f * (pinkL - rainLpL)
                rainLpR += 0.34f * (pinkR - rainLpR)

                if (dropEnvL < 0.002f && wL > 0.9991f) {
                    dropEnvL = 0.22f
                    dropFreqL = (950f + (wR * 0.5f + 0.5f) * 900f) * (2f * PI.toFloat() / sampleRate)
                    dropPhaseL = 0f
                }
                if (dropEnvR < 0.002f && wR > 0.9992f) {
                    dropEnvR = 0.20f
                    dropFreqR = (1050f + (wL * 0.5f + 0.5f) * 950f) * (2f * PI.toFloat() / sampleRate)
                    dropPhaseR = 0f
                }
                val dL = if (dropEnvL > 0.001f) {
                    dropPhaseL += dropFreqL
                    dropEnvL *= 0.986f
                    sin(dropPhaseL) * dropEnvL
                } else 0f
                val dR = if (dropEnvR > 0.001f) {
                    dropPhaseR += dropFreqR
                    dropEnvR *= 0.986f
                    sin(dropPhaseR) * dropEnvR
                } else 0f
                val gain = rain * 0.52f
                sumL += (rainLpL + dL * 0.35f) * gain
                sumR += (rainLpR + dR * 0.35f) * gain
            }

            if (fire > 0.005f) {
                val wL = nextWhiteL()
                val wR = nextWhiteR()
                fireLp1L += 0.048f * (wL - fireLp1L)
                fireLp2L += 0.024f * (fireLp1L - fireLp2L)
                fireLp1R += 0.048f * (wR - fireLp1R)
                fireLp2R += 0.024f * (fireLp1R - fireLp2R)
                if (wL > 0.9942f) { fireEmberEnvL = 0.45f; fireEmberSignL = if (wR >= 0f) 1f else -1f }
                if (wR > 0.9948f) { fireEmberEnvR = 0.42f; fireEmberSignR = if (wL >= 0f) 1f else -1f }
                val emberL = fireEmberEnvL * fireEmberSignL * (0.4f + 0.6f * wL)
                val emberR = fireEmberEnvR * fireEmberSignR * (0.4f + 0.6f * wR)
                fireEmberEnvL *= 0.93f
                fireEmberEnvR *= 0.93f
                val gain = fire * 0.62f
                sumL += (fireLp2L * 1.15f + emberL * 0.28f) * gain
                sumR += (fireLp2R * 1.15f + emberR * 0.28f) * gain
            }

            if (ocean > 0.005f) {
                val nextCosL = oceanCosL * oceanCosIncL - oceanSinL * oceanSinIncL
                val nextSinL = oceanSinL * oceanCosIncL + oceanCosL * oceanSinIncL
                oceanCosL = nextCosL
                oceanSinL = nextSinL
                val nextCosR = oceanCosR * oceanCosIncR - oceanSinR * oceanSinIncR
                val nextSinR = oceanSinR * oceanCosIncR + oceanCosR * oceanSinIncR
                oceanCosR = nextCosR
                oceanSinR = nextSinR
                if (++oceanRenormCounter >= 1024) {
                    oceanRenormCounter = 0
                    val invL = 1.0 / sqrt(oceanCosL * oceanCosL + oceanSinL * oceanSinL)
                    oceanCosL *= invL
                    oceanSinL *= invL
                    val invR = 1.0 / sqrt(oceanCosR * oceanCosR + oceanSinR * oceanSinR)
                    oceanCosR *= invR
                    oceanSinR *= invR
                }
                val swellL = (0.35 + 0.65 * (0.5 + 0.5 * oceanSinL)).toFloat()
                val swellR = (0.35 + 0.65 * (0.5 + 0.5 * oceanSinR)).toFloat()
                val wL = nextWhiteL()
                val wR = nextWhiteR()
                val cutL = 0.04f + 0.14f * swellL
                val cutR = 0.04f + 0.14f * swellR
                oceanLp1L += cutL * (wL - oceanLp1L)
                oceanLp2L += 0.08f * (oceanLp1L - oceanLp2L)
                oceanLp1R += cutR * (wR - oceanLp1R)
                oceanLp2R += 0.08f * (oceanLp1R - oceanLp2R)
                val gain = ocean * 0.58f
                sumL += oceanLp2L * swellL * gain
                sumR += oceanLp2R * swellR * gain
            }

            outL = sumL * masterGain
            outR = sumR * masterGain
        }
    }

    private companion object {
        const val PREFS_NAME = "aura.ambient_soundscape"
        const val KEY_FOLLOW_PLAYBACK = "follow_playback"
        const val KEY_MASTER_VOLUME = "master_volume"
        const val KEY_VINYL = "vinyl_level"
        const val KEY_RAIN = "rain_level"
        const val KEY_FIRE = "fire_level"
        const val KEY_OCEAN = "ocean_level"
        const val KEY_PRESET_ID = "active_preset_id"
        const val SAMPLE_RATE = 24_000
        const val CHUNK_FRAMES = 512

        fun fastTanh(x: Float): Float = when {
            x >= 3f -> 1f
            x <= -3f -> -1f
            else -> {
                val x2 = x * x
                x * (27f + x2) / (27f + 9f * x2)
            }
        }
    }
}
