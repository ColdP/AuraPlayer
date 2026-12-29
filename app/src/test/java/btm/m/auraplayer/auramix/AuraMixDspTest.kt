package btm.m.auraplayer.auramix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

class AuraMixDspTest {
    @Test fun lr4ThreeBandIsolatorReconstructsFlatUnity() {
        val sr = 44_100
        val isolator = ThreeBandIsolator(sr, 1)
        val testFreqs = doubleArrayOf(80.0, 220.0, 1000.0, 2800.0, 8000.0)
        for (freq in testFreqs) {
            isolator.reset()
            var inSq = 0.0
            var outSq = 0.0
            val total = sr / 2
            val warmup = sr / 10
            for (i in 0 until total) {
                val x = 0.5 * sin(2.0 * PI * freq * i / sr)
                val y = isolator.processSample(x, 0, 1.0, 1.0, 1.0)
                if (i >= warmup) {
                    inSq += x * x
                    outSq += y * y
                }
            }
            val ratio = sqrt(outSq / inSq)
            assertEquals("Flat unity mismatch at ${freq}Hz", 1.0, ratio, 0.03)
        }
    }

    @Test fun bassSwapCurveCrossesLowsSmoothlyAndKeepsEndpointsClean() {
        val start = MixChannelDsp.gains(MixEqProfile.BASS_SWAP, 0.0)
        assertEquals(1.0, start.outGains.low, 1e-3)
        assertEquals(0.0, start.inGains.low, 1e-3)

        val mid = MixChannelDsp.gains(MixEqProfile.BASS_SWAP, 0.50)
        assertTrue(mid.outGains.low in 0.65..0.75)
        assertTrue(mid.inGains.low in 0.65..0.75)

        val end = MixChannelDsp.gains(MixEqProfile.BASS_SWAP, 1.0)
        assertEquals(0.0, end.outGains.low, 1e-3)
        assertEquals(1.0, end.inGains.low, 1e-3)
    }

    @Test fun wsolaStretchPreservesLengthAndReportsConsumedSource() {
        val sr = 22_050
        val inFrames = sr * 4
        val input = FloatArray(inFrames * 2)
        for (i in 0 until inFrames) {
            val s = (0.4 * sin(2.0 * PI * 440.0 * i / sr)).toFloat()
            input[i * 2] = s
            input[i * 2 + 1] = s
        }
        val targetOutFrames = sr * 2
        val result = WsolaTimeStretcher.stretchStereo(
            input = input,
            sampleRate = sr,
            targetOverlapFrames = targetOutFrames,
            initialTempoRatio = 1.08,
            glideStartProgress = 0.76,
        )
        assertEquals(targetOutFrames, result.overlapFrames)
        assertTrue("Expected consumed frames > output frames when speeding up", result.consumedInputFrames > targetOutFrames)

        // Check energy preservation (no silent collapse or blowup)
        var energy = 0.0
        for (v in result.pcm) energy += v * v
        val rms = sqrt(energy / result.pcm.size)
        assertTrue("Unexpected stretched RMS: $rms", rms in 0.18..0.42)
    }

    @Test fun featureExtractorDetects120BpmClickTrack() {
        val sr = 22_050
        val seconds = 12
        val totalFrames = sr * seconds
        val samples = FloatArray(totalFrames)
        val beatIntervalFrames = (sr * 0.5) // 120 BPM = 2 beats/sec
        var beatPos = 0.0
        while (beatPos < totalFrames) {
            val start = beatPos.toInt()
            val decayLen = (sr * 0.08).toInt()
            for (k in 0 until decayLen) {
                if (start + k >= totalFrames) break
                val env = exp(-k.toDouble() / (sr * 0.015))
                samples[start + k] += (0.8 * env * sin(2.0 * PI * 110.0 * k / sr)).toFloat()
            }
            beatPos += beatIntervalFrames
        }
        val profile = AudioFeatureExtractor.analyze("click120", samples, sr, 1)
        assertTrue("BPM should be near 120, got ${profile.bpm}", abs(profile.bpm - 120.0) <= 3.0)
        assertTrue("Beat confidence should be meaningful, got ${profile.beatConfidence}", profile.beatConfidence >= 0.40)
        assertTrue("Beat grid should contain multiple beats", profile.beatsMs.size >= 16)
    }

    @Test fun featureExtractorDetectsCMajorChordKey() {
        val sr = 22_050
        val totalFrames = sr * 6
        val samples = FloatArray(totalFrames)
        val freqs = doubleArrayOf(261.63, 329.63, 392.00, 523.25) // C4 E4 G4 C5
        for (i in 0 until totalFrames) {
            var sum = 0.0
            for (f in freqs) sum += sin(2.0 * PI * f * i / sr)
            samples[i] = (0.2 * sum).toFloat()
        }
        val profile = AudioFeatureExtractor.analyze("cmaj", samples, sr, 1)
        assertNotNull(profile.key)
        assertEquals(MusicalKey(0, isMinor = false), profile.key)
        assertTrue(profile.keyConfidence >= 0.35)
    }

    @Test fun bassSwapHighsStayWithinEnergyCeiling() {
        for (step in 0..20) {
            val p = step / 20.0
            val g = MixChannelDsp.gains(MixEqProfile.BASS_SWAP, p)
            val highSq = g.outGains.high * g.outGains.high + g.inGains.high * g.inGains.high
            assertTrue("High energy exceeded ceiling at p=$p: $highSq", highSq <= 1.121)
        }
    }

    @Test fun filterSweepMaintainsSmoothMidMixEnergy() {
        val mid = MixChannelDsp.gains(MixEqProfile.FILTER_SWEEP, 0.50, harmonicScore = 0.80)
        val lowEnergy = mid.outGains.low * mid.outGains.low + mid.inGains.low * mid.inGains.low
        val midEnergy = mid.outGains.mid * mid.outGains.mid + mid.inGains.mid * mid.inGains.mid
        val highEnergy = mid.outGains.high * mid.outGains.high + mid.inGains.high * mid.inGains.high
        assertTrue("Expected steady low energy mid-sweep, got $lowEnergy", lowEnergy in 0.75..1.35)
        assertTrue("Expected steady mid energy mid-sweep, got $midEnergy", midEnergy in 0.75..1.35)
        assertTrue("Expected steady high energy mid-sweep, got $highEnergy", highEnergy in 0.75..1.35)
    }

    @Test fun sweepingDjFilterEndpointsAreExactDry() {
        val filter = SweepingDjFilter(44_100, 2)
        val x = 0.42
        assertEquals(x, filter.processOutgoingLowPass(x, 0, 0.0), 0.0)
        assertEquals(x, filter.processOutgoingHighPass(x, 0, 0.0), 0.0)
        assertEquals(x, filter.processIncomingHighPass(x, 1, 0.0), 0.0)
    }

    @Test fun bassSwapHoldsCleanSingleBassOutsideTightSwapWindow() {
        val before = MixChannelDsp.gains(MixEqProfile.BASS_SWAP, 0.35, cueProgress = 0.50)
        assertEquals(1.0, before.outGains.low, 1e-3)
        assertEquals(0.0, before.inGains.low, 1e-3)

        val after = MixChannelDsp.gains(MixEqProfile.BASS_SWAP, 0.65, cueProgress = 0.50)
        assertEquals(0.0, after.outGains.low, 1e-3)
        assertEquals(1.0, after.inGains.low, 1e-3)
    }

    @Test fun beatSyncEchoTailProducesAudiblePingPongAndTapersToZeroInWashMode() {
        val echo = BeatSyncEchoTail(44_100, 2)
        echo.reset(bpm = 120.0)
        var peakWet = 0.0
        var lastL = 0.0
        var lastR = 0.0
        val total = 44_100 * 3
        for (i in 0 until total) {
            val p = (i.toDouble() / total).coerceIn(0.0, 1.0)
            val s = if (p in 0.15..0.55) 0.6 * sin(2.0 * PI * 880.0 * i / 44_100.0) else 0.0
            lastL = echo.processAndFeed(s, 0, p, vocalOutEndProgress = 0.50, intensity = 1.35)
            lastR = echo.processAndFeed(s, 1, p, vocalOutEndProgress = 0.50, intensity = 1.35)
            if (p in 0.56..0.85) {
                peakWet = maxOf(peakWet, abs(lastL), abs(lastR))
            }
        }
        assertTrue("Expected audible echo tail after source stops, got $peakWet", peakWet >= 0.04)
        assertEquals(0.0, lastL, 1e-6)
        assertEquals(0.0, lastR, 1e-6)
    }

    @Test fun wsolaStretchReturnsNonEmptyColaTail() {
        val sr = 22_050
        val inFrames = sr * 4
        val input = FloatArray(inFrames * 2)
        for (i in 0 until inFrames) {
            val s = (0.35 * sin(2.0 * PI * 330.0 * i / sr)).toFloat()
            input[i * 2] = s
            input[i * 2 + 1] = s
        }
        val result = WsolaTimeStretcher.stretchStereo(
            input = input,
            sampleRate = sr,
            targetOverlapFrames = sr * 2,
            initialTempoRatio = 1.05,
        )
        assertTrue("Expected non-empty COLA tailPcm", result.tailPcm.isNotEmpty())
        assertTrue("Expected even stereo tailPcm", result.tailPcm.size % 2 == 0)
    }

    @Test fun alignHandoffHandlesMultiChunkPrerollWithoutPrematureSplice() {
        val sr = 48_000
        val overlapFrames = 10
        val totalFrames = sr
        val deck = PreparedMixDeck(
            currentMediaId = "a",
            nextMediaId = "b",
            plan = TransitionPlan(
                strategy = TransitionStrategy.CROSSFADE,
                overlapMs = 1L,
                fadeOutMs = 1L,
                fadeInMs = 1L,
                reason = "test",
                fadeStartMs = 0L,
                fadeEndMs = 1L,
            ),
            sampleRate = sr,
            pcmStereo = FloatArray(totalFrames * 2),
            overlapFrames = overlapFrames,
            totalFrames = totalFrames,
            mixOutStartUs = 0L,
            handoffTrackBSourceUs = 1_000_000L,
            nextGainLinear = 1.0,
        )
        val engine = AuraMixAudioEngine()
        engine.armDeck(deck)
        val buf = java.nio.ByteBuffer.allocate(overlapFrames * 2 * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        engine.processAudioChunk(
            chunk = buf,
            chunkTimeUs = 0L,
            encoding = androidx.media3.common.C.ENCODING_PCM_FLOAT,
            channels = 2,
            sampleRate = sr,
            ptsIsSongTime = true,
        )
        assertTrue("Expected beginHandoff to succeed", engine.beginHandoff())

        val chunkFrames = 2_400 // 50 ms at 48 kHz
        val skip1 = engine.alignHandoff(firstTrackBPtsUs = 900_000L, sampleRate = sr, chunkFrames = chunkFrames)
        assertEquals(chunkFrames, skip1)
        assertEquals(AuraMixAudioEngine.State.HANDOFF_FLUSHED, engine.currentState)

        val skip2 = engine.alignHandoff(firstTrackBPtsUs = 950_000L, sampleRate = sr, chunkFrames = chunkFrames)
        assertEquals(chunkFrames, skip2)
        assertEquals(AuraMixAudioEngine.State.HANDOFF_FLUSHED, engine.currentState)

        val skip3 = engine.alignHandoff(firstTrackBPtsUs = 980_000L, sampleRate = sr, chunkFrames = chunkFrames)
        assertEquals(960, skip3)
        assertEquals(AuraMixAudioEngine.State.HANDOFF_SPLICING, engine.currentState)
    }

    @Test fun beatSyncEchoTailProducesFiniteOutputAndTapersToZero() {
        val echo = BeatSyncEchoTail(44_100, 2)
        echo.reset(bpm = 120.0)
        var lastL = 0.0
        var lastR = 0.0
        for (i in 0 until 44_100 * 2) {
            val p = (i.toDouble() / (44_100 * 2)).coerceIn(0.0, 1.0)
            val s = 0.5 * sin(2.0 * PI * 440.0 * i / 44_100.0)
            lastL = echo.processAndFeed(s, 0, p, vocalOutEndProgress = 0.55)
            lastR = echo.processAndFeed(s, 1, p, vocalOutEndProgress = 0.55)
            assertTrue(lastL.isFinite() && lastR.isFinite())
        }
        assertEquals(0.0, lastL, 1e-6)
        assertEquals(0.0, lastR, 1e-6)
    }

    @Test fun autoMixLoudnessLevelerKeepsUnityEndpointsAndBoundedGain() {
        val leveler = AutoMixLoudnessLeveler(44_100)
        leveler.reset(trackARms = 0.15, trackBRms = 0.15)
        assertEquals(1.0, leveler.nextGain(0.02, 0.0), 1e-6)
        var midGain = 1.0
        for (i in 0 until 8_000) {
            midGain = leveler.nextGain(0.005, 0.5)
        }
        assertTrue("Expected bounded positive boost, got $midGain", midGain in 1.0..1.42)
        assertEquals(1.0, leveler.nextGain(0.02, 1.0), 1e-6)
    }
}
