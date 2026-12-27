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
}
