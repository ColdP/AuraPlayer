package btm.m.auraplayer.auramix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** The transition modes exposed by AuraMix. OFF preserves Media3's normal item transition. */
enum class AuraMixMode { OFF, TRADITIONAL, SMART }

enum class TransitionStrategy {
    CUT,
    GAPLESS_PASS,
    CROSSFADE,
    HARMONIC_BLEND,
    BEAT_MATCH_MIX,
}

enum class MixEqProfile {
    NONE,
    EQUAL_POWER,
    BASS_SWAP,
    FILTER_SWEEP,
}

/**
 * Musical key mapped to the Camelot wheel for DJ harmonic compatibility scoring.
 * [pitchClass]: 0 = C, 1 = C#/Db, ..., 11 = B.
 */
data class MusicalKey(
    val pitchClass: Int,
    val isMinor: Boolean,
) {
    private val normalizedPitch: Int = ((pitchClass % 12) + 12) % 12

    val camelotNumber: Int
        get() = if (isMinor) MINOR_TO_CAMELOT[normalizedPitch] else MAJOR_TO_CAMELOT[normalizedPitch]

    val camelotLetter: Char
        get() = if (isMinor) 'A' else 'B'

    val camelotCode: String
        get() = "$camelotNumber$camelotLetter"

    val label: String
        get() = NOTE_NAMES[normalizedPitch] + if (isMinor) "m" else ""

    /**
     * Scores harmonic compatibility between this key and [other] in `[0.20, 1.0]`.
     */
    fun harmonicCompatibility(other: MusicalKey): Double {
        val diff = camelotDistance(camelotNumber, other.camelotNumber)
        return when {
            diff == 0 && isMinor == other.isMinor -> 1.0
            diff == 0 && isMinor != other.isMinor -> 0.95
            diff == 1 && isMinor == other.isMinor -> 0.90
            diff == 1 && isMinor != other.isMinor -> 0.65
            diff == 2 && isMinor == other.isMinor -> 0.70
            diff == 2 && isMinor != other.isMinor -> 0.50
            diff == 3 -> 0.42
            diff == 4 -> 0.32
            else -> 0.20
        }
    }

    private fun camelotDistance(a: Int, b: Int): Int {
        val raw = abs(a - b)
        return min(raw, 12 - raw)
    }

    companion object {
        private val NOTE_NAMES = arrayOf("C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B")

        // Standard Camelot wheel mapping indexed by pitch class (0=C..11=B).
        // Major (B): C=8B, C#=3B, D=10B, Eb=5B, E=12B, F=7B, F#=2B, G=9B, Ab=4B, A=11B, Bb=6B, B=1B
        private val MAJOR_TO_CAMELOT = intArrayOf(8, 3, 10, 5, 12, 7, 2, 9, 4, 11, 6, 1)

        // Minor (A): Cm=5A, C#m=12A, Dm=7A, Ebm=2A, Em=9A, Fm=4A, F#m=11A, Gm=6A, Abm=1A, Am=8A, Bbm=3A, Bm=10A
        private val MINOR_TO_CAMELOT = intArrayOf(5, 12, 7, 2, 9, 4, 11, 6, 1, 8, 3, 10)
    }
}

data class AudioFeatures(
    val durationMs: Long,
    val contentStartMs: Long,
    val contentEndMs: Long,
    val leadingSilenceMs: Long,
    val trailingSilenceMs: Long,
    val rmsDb: Double,
    val peakDb: Double,
    val confidence: Double,
) {
    val analyzable: Boolean get() = confidence >= .45 && durationMs > 0
}

/**
 * Full MIR profile for one analyzed edge (or entire short track) used by AuraMix v2.
 */
data class TrackMixProfile(
    val mediaId: String = "",
    val durationMs: Long,
    val contentStartMs: Long,
    val contentEndMs: Long,
    val leadingSilenceMs: Long,
    val trailingSilenceMs: Long,
    val rmsDb: Double,
    val peakDb: Double,
    val loudnessLufs: Double = rmsDb,
    val bpm: Double = 0.0,
    val beatConfidence: Double = 0.0,
    val beatsMs: List<Long> = emptyList(),
    val downbeatsMs: List<Long> = emptyList(),
    val key: MusicalKey? = null,
    val keyConfidence: Double = 0.0,
    val outroCueMs: Long = contentEndMs,
    val outroVocalEndMs: Long = contentEndMs,
    val introDropMs: Long = contentStartMs,
    val introVocalStartMs: Long = contentStartMs,
    val confidence: Double = 0.0,
) {
    val analyzable: Boolean get() = confidence >= .45 && durationMs > 0

    fun toAudioFeatures(): AudioFeatures = AudioFeatures(
        durationMs = durationMs,
        contentStartMs = contentStartMs,
        contentEndMs = contentEndMs,
        leadingSilenceMs = leadingSilenceMs,
        trailingSilenceMs = trailingSilenceMs,
        rmsDb = rmsDb,
        peakDb = peakDb,
        confidence = confidence,
    )
}

data class TransitionContext(
    val sameAlbumSequential: Boolean = false,
    val repeatOne: Boolean = false,
    val userPlaybackSpeed: Float = 1f,
)

data class TransitionPlan(
    val strategy: TransitionStrategy,
    val overlapMs: Long,
    val fadeOutMs: Long,
    val fadeInMs: Long,
    val reason: String,
    val fadeStartMs: Long? = null,
    val fadeEndMs: Long? = null,
    val nextStartMs: Long = 0L,
    val eqProfile: MixEqProfile = MixEqProfile.EQUAL_POWER,
    val tempoRatio: Double = 1.0,
    val tempoGlideStartProgress: Double = 0.58,
    val nextLoudnessGainDb: Double = 0.0,
    val bassSwapProgress: Double = 0.50,
    val fromBpm: Double? = null,
    val toBpm: Double? = null,
    val fromKey: MusicalKey? = null,
    val toKey: MusicalKey? = null,
    val harmonicScore: Double = 0.5,
    val beatCount: Int = 0,
) {
    val enabled: Boolean
        get() = strategy != TransitionStrategy.CUT &&
            strategy != TransitionStrategy.GAPLESS_PASS &&
            overlapMs > 0L

    companion object {
        val CUT = TransitionPlan(TransitionStrategy.CUT, 0, 0, 0, "cut")
        val GAPLESS = TransitionPlan(
            strategy = TransitionStrategy.GAPLESS_PASS,
            overlapMs = 0,
            fadeOutMs = 0,
            fadeInMs = 0,
            reason = "album-continuity",
            eqProfile = MixEqProfile.NONE,
        )
    }
}

/** Equal-power gains keep perceived loudness steadier than a linear ramp. */
object CrossfadeCurve {
    fun gains(progress: Double): Pair<Double, Double> {
        val p = progress.coerceIn(0.0, 1.0)
        val fadeOut = cos(p * PI * .5)
        val fadeIn = cos((1.0 - p) * PI * .5)
        return fadeOut to fadeIn
    }
}

object TransitionPlanner {
    private const val MIN_BPM = 65.0
    private const val MAX_BPM = 175.0
    private const val MIN_TEMPO_RATIO = 0.91
    private const val MAX_TEMPO_RATIO = 1.095

    /** Legacy Phase-1 planner overload retained for backward compatibility. */
    fun plan(mode: AuraMixMode, configuredMs: Long, current: AudioFeatures?, next: AudioFeatures?): TransitionPlan {
        if (mode == AuraMixMode.OFF) return TransitionPlan.CUT
        val configured = configuredMs.coerceIn(120L, 12_000L)
        if (mode == AuraMixMode.TRADITIONAL) {
            val duration = current?.durationMs ?: 0L
            val effective = if (duration > 0L) min(configured, (duration / 3L).coerceAtLeast(120L)) else configured
            val start = (duration - effective).coerceAtLeast(0L)
            return TransitionPlan(
                strategy = TransitionStrategy.CROSSFADE,
                overlapMs = effective,
                fadeOutMs = effective,
                fadeInMs = effective,
                reason = "traditional",
                fadeStartMs = start,
                fadeEndMs = current?.durationMs,
                nextStartMs = 0L,
                eqProfile = MixEqProfile.EQUAL_POWER,
            )
        }
        if (current == null || next == null || !current.analyzable || !next.analyzable) return TransitionPlan.CUT
        if (current.durationMs < 2_000 || next.durationMs < 1_500) return TransitionPlan.CUT

        val availableCurrent = current.contentEndMs.coerceAtLeast(0L)
        val availableNext = (next.durationMs - next.contentStartMs).coerceAtLeast(0L)
        val silenceWindow = (current.trailingSilenceMs + next.leadingSilenceMs).coerceAtMost(3_200L)
        val effectiveConfigured = max(configured, silenceWindow)
        val overlap = min(effectiveConfigured, min(availableCurrent, availableNext))
        if (overlap < 240L) return TransitionPlan.CUT
        val fadeEnd = current.contentEndMs.coerceIn(0L, current.durationMs)
        val fadeStart = (fadeEnd - overlap).coerceAtLeast(current.contentStartMs)
        val actualFade = (fadeEnd - fadeStart).coerceAtLeast(0L)
        if (actualFade < 240L) return TransitionPlan.CUT
        val nextStart = next.contentStartMs.coerceIn(0L, next.durationMs)
        return TransitionPlan(
            strategy = TransitionStrategy.CROSSFADE,
            overlapMs = actualFade,
            fadeOutMs = actualFade,
            fadeInMs = actualFade,
            reason = "content-boundaries",
            fadeStartMs = fadeStart,
            fadeEndMs = fadeEnd,
            nextStartMs = nextStart,
            eqProfile = MixEqProfile.EQUAL_POWER,
        )
    }

    /** Full AutoMix-level planner supporting beat matching, Camelot key scoring, EQ, loudness, and album continuity. */
    fun plan(
        config: AuraMixConfig,
        current: TrackMixProfile?,
        next: TrackMixProfile?,
        context: TransitionContext = TransitionContext(),
    ): TransitionPlan {
        if (!config.enabled || config.mode == AuraMixMode.OFF || context.repeatOne) {
            return TransitionPlan.CUT
        }
        if (config.respectAlbumContinuity && context.sameAlbumSequential) {
            return TransitionPlan.GAPLESS
        }

        val mode = if (config.autoCalculate) AuraMixMode.SMART else config.mode
        if (mode == AuraMixMode.TRADITIONAL) {
            val durA = current?.durationMs ?: 0L
            val durB = next?.durationMs ?: durA
            val configured = config.durationMs.coerceIn(500L, 12_000L)
            val maxAllowed = if (durA > 0L && durB > 0L) (min(durA, durB) / 3L).coerceAtLeast(500L) else configured
            val overlap = min(configured, maxAllowed)
            if (durA > 0L && durA < 2_000L) return TransitionPlan.CUT
            val fadeEnd = durA.takeIf { it > 0L } ?: overlap
            val fadeStart = (fadeEnd - overlap).coerceAtLeast(0L)
            return TransitionPlan(
                strategy = TransitionStrategy.CROSSFADE,
                overlapMs = overlap,
                fadeOutMs = overlap,
                fadeInMs = overlap,
                reason = "traditional",
                fadeStartMs = fadeStart,
                fadeEndMs = fadeEnd,
                nextStartMs = 0L,
                eqProfile = MixEqProfile.EQUAL_POWER,
            )
        }

        if (current == null || next == null || !current.analyzable || !next.analyzable) {
            return TransitionPlan.CUT
        }
        if (current.durationMs < 2_000L || next.durationMs < 1_500L) {
            return TransitionPlan.CUT
        }

        val nextGainDb = if (config.loudnessMatch) {
            (current.loudnessLufs - next.loudnessLufs).coerceIn(-6.0, 6.0)
        } else {
            0.0
        }

        val hasKeys = current.key != null && next.key != null &&
            current.keyConfidence >= 0.35 && next.keyConfidence >= 0.35
        val harmonicScore = if (hasKeys) current.key!!.harmonicCompatibility(next.key!!) else 0.65

        val availableA = (current.contentEndMs - current.contentStartMs).coerceAtLeast(0L)
        val availableB = (next.contentEndMs - next.contentStartMs).coerceAtLeast(0L)

        // 1. Try beat-matched DJ mix
        if (config.beatMatch &&
            current.durationMs >= 20_000L && next.durationMs >= 20_000L &&
            current.bpm in MIN_BPM..MAX_BPM && next.bpm in MIN_BPM..MAX_BPM &&
            current.beatConfidence >= 0.40 && next.beatConfidence >= 0.40
        ) {
            val matchedBpmB = matchTempoOctave(current.bpm, next.bpm)
            val ratio = current.bpm / matchedBpmB
            if (ratio in MIN_TEMPO_RATIO..MAX_TEMPO_RATIO) {
                val beatMs = 60_000.0 / current.bpm
                val maxOverlap = min(14_000L, (min(availableA, availableB) * 0.4).toLong())
                val outroRoom = (current.contentEndMs - current.outroVocalEndMs).coerceAtLeast(0L)
                val introRoom = (next.introVocalStartMs - next.contentStartMs).coerceAtLeast(0L)

                val preferredBeats = when {
                    harmonicScore >= 0.65 && (outroRoom + introRoom) >= (beatMs * 10.0) -> 16
                    harmonicScore >= 0.50 -> 12
                    else -> 8
                }
                val candidateBeatCounts = listOf(preferredBeats, 12, 8).filter { it <= preferredBeats }
                var chosenBeats = 0
                var overlapMs = 0L
                for (count in candidateBeatCounts) {
                    val candidateMs = (count * beatMs).roundToLong()
                    if (candidateMs in 3_200L..maxOverlap) {
                        chosenBeats = count
                        overlapMs = candidateMs
                        break
                    }
                }
                if (overlapMs == 0L && maxOverlap >= 3_200L) {
                    chosenBeats = max(4, (maxOverlap / beatMs).roundToInt())
                    overlapMs = min(maxOverlap, (chosenBeats * beatMs).roundToLong()).coerceIn(3_200L, 14_000L)
                }

                if (overlapMs >= 3_200L) {
                    val targetOutEnd = current.contentEndMs.coerceIn(overlapMs, current.durationMs)
                    val idealOutStart = min(
                        max(current.outroCueMs, current.outroVocalEndMs - (overlapMs * 0.25).toLong()),
                        targetOutEnd - overlapMs,
                    ).coerceAtLeast(current.contentStartMs)

                    val snappedOutStart = snapToNearestBeat(
                        candidates = current.downbeatsMs.ifEmpty { current.beatsMs },
                        targetMs = idealOutStart,
                        minMs = current.contentStartMs,
                        maxMs = (current.contentEndMs - overlapMs).coerceAtLeast(current.contentStartMs),
                        toleranceMs = (beatMs * 2.5).toLong(),
                    ) ?: idealOutStart
                    val fadeEnd = (snappedOutStart + overlapMs).coerceAtMost(current.contentEndMs)
                    val actualOverlap = (fadeEnd - snappedOutStart).coerceAtLeast(0L)

                    if (actualOverlap >= 3_200L) {
                        val bSourceSpanMs = (actualOverlap * ratio).roundToLong()
                        // Align Track B so its intro vocal (if any) enters near the tail of the overlap.
                        val idealBStart = if (next.introVocalStartMs > next.contentStartMs + 1_200L) {
                            (next.introVocalStartMs - (bSourceSpanMs * 0.80).toLong())
                                .coerceIn(next.contentStartMs, (next.contentEndMs - bSourceSpanMs).coerceAtLeast(next.contentStartMs))
                        } else {
                            next.contentStartMs
                        }
                        val snappedBStart = snapToNearestBeat(
                            candidates = next.downbeatsMs.ifEmpty { next.beatsMs },
                            targetMs = idealBStart,
                            minMs = next.contentStartMs,
                            maxMs = (next.contentEndMs - bSourceSpanMs).coerceAtLeast(next.contentStartMs),
                            toleranceMs = (60_000.0 / next.bpm * 2.5).toLong(),
                        ) ?: idealBStart

                        val eqProfile = if (config.eqTransition) MixEqProfile.BASS_SWAP else MixEqProfile.EQUAL_POWER
                        return TransitionPlan(
                            strategy = TransitionStrategy.BEAT_MATCH_MIX,
                            overlapMs = actualOverlap,
                            fadeOutMs = actualOverlap,
                            fadeInMs = actualOverlap,
                            reason = "beat-match:${current.bpm.roundToInt()}->${matchedBpmB.roundToInt()}",
                            fadeStartMs = snappedOutStart,
                            fadeEndMs = fadeEnd,
                            nextStartMs = snappedBStart,
                            eqProfile = eqProfile,
                            tempoRatio = ratio,
                            tempoGlideStartProgress = 0.58,
                            nextLoudnessGainDb = nextGainDb,
                            bassSwapProgress = 0.50,
                            fromBpm = current.bpm,
                            toBpm = matchedBpmB,
                            fromKey = current.key,
                            toKey = next.key,
                            harmonicScore = harmonicScore,
                            beatCount = chosenBeats,
                        )
                    }
                }
            }
        }

        // 2. Harmonic blend (filter sweep / equal-power phrase blend without stretching)
        if (current.durationMs >= 12_000L && next.durationMs >= 12_000L) {
            val baseOverlap = when {
                harmonicScore >= 0.70 -> 6_500L
                harmonicScore >= 0.50 -> 5_000L
                else -> 3_500L
            }
            val vocalHeadroom = (current.contentEndMs - current.outroVocalEndMs) + (next.introVocalStartMs - next.contentStartMs)
            val targetOverlap = if (vocalHeadroom >= 5_500L) {
                min(8_500L, max(baseOverlap, min(vocalHeadroom, 8_500L)))
            } else {
                baseOverlap.coerceAtMost(4_500L)
            }
            val maxAllowed = (min(availableA, availableB) * 0.35).toLong()
            val overlap = min(targetOverlap, maxAllowed).coerceAtLeast(0L)
            if (overlap >= 1_800L) {
                val maxFadeStart = (current.contentEndMs - overlap).coerceAtLeast(current.contentStartMs)
                val fadeStart = if (current.outroCueMs < current.contentEndMs - 1_500L) {
                    max(current.outroCueMs, current.outroVocalEndMs - (overlap * 0.25).toLong())
                        .coerceIn(current.contentStartMs, maxFadeStart)
                } else {
                    maxFadeStart
                }
                val fadeEnd = (fadeStart + overlap).coerceAtMost(current.contentEndMs.coerceIn(0L, current.durationMs))
                val actualOverlap = (fadeEnd - fadeStart).coerceAtLeast(0L)
                if (actualOverlap >= 1_800L) {
                    val eqProfile = if (config.eqTransition) MixEqProfile.FILTER_SWEEP else MixEqProfile.EQUAL_POWER
                    return TransitionPlan(
                        strategy = TransitionStrategy.HARMONIC_BLEND,
                        overlapMs = actualOverlap,
                        fadeOutMs = actualOverlap,
                        fadeInMs = actualOverlap,
                        reason = if (hasKeys) "harmonic:${current.key!!.camelotCode}->${next.key!!.camelotCode}" else "phrase-blend",
                        fadeStartMs = fadeStart,
                        fadeEndMs = fadeEnd,
                        nextStartMs = next.contentStartMs.coerceIn(0L, next.durationMs),
                        eqProfile = eqProfile,
                        tempoRatio = 1.0,
                        nextLoudnessGainDb = nextGainDb,
                        bassSwapProgress = 0.50,
                        fromBpm = current.bpm.takeIf { it in MIN_BPM..MAX_BPM },
                        toBpm = next.bpm.takeIf { it in MIN_BPM..MAX_BPM },
                        fromKey = current.key,
                        toKey = next.key,
                        harmonicScore = harmonicScore,
                    )
                }
            }
        }

        // 3. Fallback: silence-trimmed crossfade
        val fallbackOverlap = min(
            max(1_200L, (current.trailingSilenceMs + next.leadingSilenceMs).coerceAtMost(3_000L)),
            min(availableA, availableB),
        )
        if (fallbackOverlap < 240L) return TransitionPlan.CUT
        val fadeEnd = current.contentEndMs.coerceIn(0L, current.durationMs)
        val fadeStart = (fadeEnd - fallbackOverlap).coerceAtLeast(current.contentStartMs)
        val actual = (fadeEnd - fadeStart).coerceAtLeast(0L)
        if (actual < 240L) return TransitionPlan.CUT
        return TransitionPlan(
            strategy = TransitionStrategy.CROSSFADE,
            overlapMs = actual,
            fadeOutMs = actual,
            fadeInMs = actual,
            reason = "content-boundaries",
            fadeStartMs = fadeStart,
            fadeEndMs = fadeEnd,
            nextStartMs = next.contentStartMs.coerceIn(0L, next.durationMs),
            eqProfile = MixEqProfile.EQUAL_POWER,
            nextLoudnessGainDb = nextGainDb,
            harmonicScore = harmonicScore,
        )
    }

    private fun matchTempoOctave(bpmA: Double, bpmB: Double): Double {
        val candidates = doubleArrayOf(bpmB, bpmB * 2.0, bpmB * 0.5)
        return candidates.minByOrNull { abs(it - bpmA) } ?: bpmB
    }

    private fun snapToNearestBeat(
        candidates: List<Long>,
        targetMs: Long,
        minMs: Long,
        maxMs: Long,
        toleranceMs: Long,
    ): Long? {
        if (candidates.isEmpty()) return null
        var best: Long? = null
        var bestDist = Long.MAX_VALUE
        for (beat in candidates) {
            if (beat < minMs || beat > maxMs) continue
            val dist = abs(beat - targetMs)
            if (dist <= toleranceMs && dist < bestDist) {
                bestDist = dist
                best = beat
            }
        }
        return best
    }
}
