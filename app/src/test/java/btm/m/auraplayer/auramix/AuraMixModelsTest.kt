package btm.m.auraplayer.auramix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuraMixModelsTest {
    private fun feature(duration: Long, head: Long = 0, tail: Long = 0, confidence: Double = 1.0) =
        AudioFeatures(duration, head, duration - tail, head, tail, -14.0, -1.0, confidence)

    private fun profile(
        id: String = "t",
        durationMs: Long = 180_000L,
        headMs: Long = 0L,
        tailMs: Long = 0L,
        bpm: Double = 122.0,
        beatConfidence: Double = 0.85,
        key: MusicalKey? = MusicalKey(9, isMinor = true), // Am (8A)
        keyConfidence: Double = 0.8,
        lufs: Double = -12.0,
    ): TrackMixProfile {
        val beatMs = if (bpm > 0) 60_000.0 / bpm else 0.0
        val beats = if (beatMs > 0) {
            generateSequence(headMs.toDouble()) { it + beatMs }
                .takeWhile { it < durationMs - tailMs }
                .map { it.toLong() }
                .toList()
        } else emptyList()
        val downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 }
        return TrackMixProfile(
            mediaId = id,
            durationMs = durationMs,
            contentStartMs = headMs,
            contentEndMs = durationMs - tailMs,
            leadingSilenceMs = headMs,
            trailingSilenceMs = tailMs,
            rmsDb = lufs - 1.0,
            peakDb = -0.5,
            loudnessLufs = lufs,
            bpm = bpm,
            beatConfidence = beatConfidence,
            beatsMs = beats,
            downbeatsMs = downbeats,
            key = key,
            keyConfidence = keyConfidence,
            outroCueMs = (durationMs - tailMs - 14_000L).coerceAtLeast(headMs),
            outroVocalEndMs = (durationMs - tailMs - 12_000L).coerceAtLeast(headMs),
            introDropMs = headMs + 8_000L,
            introVocalStartMs = headMs + 10_000L,
            confidence = 0.9,
        )
    }

    @Test fun smartUsesContentBoundaries() {
        val plan = TransitionPlanner.plan(AuraMixMode.SMART, 1200, feature(120000, tail = 400), feature(180000, head = 250))
        assertTrue(plan.enabled)
        assertTrue(plan.overlapMs in 240..1200)
    }

    @Test fun unknownOrShortTracksCut() {
        assertEquals(TransitionStrategy.CUT, TransitionPlanner.plan(AuraMixMode.SMART, 1000, null, feature(20000)).strategy)
        assertEquals(TransitionStrategy.CUT, TransitionPlanner.plan(AuraMixMode.SMART, 1000, feature(1000), feature(20000)).strategy)
    }

    @Test fun traditionalKeepsRequestedDuration() {
        val plan = TransitionPlanner.plan(AuraMixMode.TRADITIONAL, 900, null, null)
        assertEquals(900, plan.overlapMs)
    }

    @Test fun equalPowerEndpointsAreStable() {
        val start = CrossfadeCurve.gains(0.0)
        val end = CrossfadeCurve.gains(1.0)
        assertEquals(1.0, start.first, .0001)
        assertEquals(0.0, start.second, .0001)
        assertEquals(0.0, end.first, .0001)
        assertEquals(1.0, end.second, .0001)
    }

    @Test fun camelotHarmonicScoringFollowsWheel() {
        val am = MusicalKey(9, isMinor = true) // 8A
        val cMaj = MusicalKey(0, isMinor = false) // 8B (relative major)
        val em = MusicalKey(4, isMinor = true) // 9A (+1)
        val fSharpMaj = MusicalKey(6, isMinor = false) // 2B (opposite side)
        assertEquals(1.0, am.harmonicCompatibility(am), 1e-4)
        assertEquals(0.95, am.harmonicCompatibility(cMaj), 1e-4)
        assertEquals(0.90, am.harmonicCompatibility(em), 1e-4)
        assertTrue(am.harmonicCompatibility(fSharpMaj) <= 0.30)
    }

    @Test fun beatMatchSelectsCompatibleTempoAndBassSwap() {
        val cfg = AuraMixConfig(enabled = true, mode = AuraMixMode.SMART, autoCalculate = true)
        val a = profile("a", bpm = 122.0, lufs = -10.0)
        val b = profile("b", bpm = 126.0, key = MusicalKey(4, isMinor = true), lufs = -14.0)
        val plan = TransitionPlanner.plan(cfg, a, b)
        assertEquals(TransitionStrategy.BEAT_MATCH_MIX, plan.strategy)
        assertEquals(MixEqProfile.BASS_SWAP, plan.eqProfile)
        assertEquals(122.0 / 126.0, plan.tempoRatio, 1e-3)
        assertEquals(4.0, plan.nextLoudnessGainDb, 1e-3)
        assertTrue(plan.overlapMs in 3_200L..14_000L)
    }

    @Test fun beatMatchHandlesHalfDoubleTempoOctave() {
        val cfg = AuraMixConfig(enabled = true, mode = AuraMixMode.SMART, autoCalculate = true)
        val a = profile("a", bpm = 128.0)
        val b = profile("b", bpm = 65.0) // double-time = 130 BPM
        val plan = TransitionPlanner.plan(cfg, a, b)
        assertEquals(TransitionStrategy.BEAT_MATCH_MIX, plan.strategy)
        assertEquals(128.0 / 130.0, plan.tempoRatio, 1e-3)
    }

    @Test fun incompatibleTemposFallBackToHarmonicBlend() {
        val cfg = AuraMixConfig(enabled = true, mode = AuraMixMode.SMART, autoCalculate = true)
        val a = profile("a", bpm = 90.0)
        val b = profile("b", bpm = 125.0)
        val plan = TransitionPlanner.plan(cfg, a, b)
        assertEquals(TransitionStrategy.HARMONIC_BLEND, plan.strategy)
        assertEquals(MixEqProfile.FILTER_SWEEP, plan.eqProfile)
        assertEquals(1.0, plan.tempoRatio, 1e-4)
    }

    @Test fun loudnessMatchClampsToSafeRange() {
        val cfg = AuraMixConfig(enabled = true, mode = AuraMixMode.SMART, loudnessMatch = true)
        val a = profile("a", lufs = -6.0)
        val b = profile("b", lufs = -22.0)
        val plan = TransitionPlanner.plan(cfg, a, b)
        assertEquals(6.0, plan.nextLoudnessGainDb, 1e-4)
    }

    @Test fun albumContinuityPassesGaplessly() {
        val cfg = AuraMixConfig(enabled = true, mode = AuraMixMode.SMART, respectAlbumContinuity = true)
        val plan = TransitionPlanner.plan(cfg, profile("a"), profile("b"), TransitionContext(sameAlbumSequential = true))
        assertEquals(TransitionStrategy.GAPLESS_PASS, plan.strategy)
        assertTrue(!plan.enabled)
    }

    @Test fun jointTempoPairSelectsCompatibleMultiCandidatePeakAndVocalSafeCue() {
        val cfg = AuraMixConfig(enabled = true, mode = AuraMixMode.SMART, autoCalculate = true)
        val a = profile("a", bpm = 120.0).copy(
            tempoCandidates = listOf(TempoCandidate(120.0, 1.0), TempoCandidate(90.0, 0.85)),
            beatRegularity = 0.90,
            outroVocalSafeEndMs = 172_000L,
        )
        val b = profile("b", bpm = 92.0).copy(
            tempoCandidates = listOf(TempoCandidate(92.0, 1.0), TempoCandidate(122.0, 0.92)),
            beatRegularity = 0.88,
            rhythmCueCandidatesMs = listOf(8_000L),
        )
        val plan = TransitionPlanner.plan(cfg, a, b)
        assertEquals(TransitionStrategy.BEAT_MATCH_MIX, plan.strategy)
        assertEquals(120.0, plan.fromBpm!!, 1e-2)
        assertEquals(122.0, plan.toBpm!!, 1e-2)
        assertTrue(plan.cueProgress in 0.46..0.68)
        assertEquals(0.78, plan.tempoGlideStartProgress, 1e-4)
    }

    @Test fun beatMatchSupportsWiderDjTempoWindowAndDownbeatSnappedCue() {
        val cfg = AuraMixConfig(enabled = true, mode = AuraMixMode.SMART, autoCalculate = true)
        val a = profile("a", bpm = 112.0, beatConfidence = 0.36).copy(beatRegularity = 0.48)
        val b = profile("b", bpm = 124.0, beatConfidence = 0.36).copy(beatRegularity = 0.48)
        val plan = TransitionPlanner.plan(cfg, a, b)
        assertEquals(TransitionStrategy.BEAT_MATCH_MIX, plan.strategy)
        assertEquals(MixEqProfile.BASS_SWAP, plan.eqProfile)
        assertEquals(112.0 / 124.0, plan.tempoRatio, 1e-3)
        assertTrue("Expected multi-bar beat count >= 12, got ${plan.beatCount}", plan.beatCount >= 12)
        assertTrue("Expected cueProgress within bar-snapped range, got ${plan.cueProgress}", plan.cueProgress in 0.46..0.68)
    }
}
