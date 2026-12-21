package com.pacebeat.app.dsp

import com.pacebeat.app.domain.bpm.BpmMatcher
import com.pacebeat.app.domain.model.SpeedMatchMode
import com.pacebeat.app.domain.model.TempoSegment
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BeatAnalyzerTest {
    private val rate = 22050
    private val analyzer = BeatAnalyzer()

    private fun clicks(start: Double, end: Int, bpm: Double) =
        generateSequence(0) { it + 1 }.map { start + it * 60000.0 / bpm }.takeWhile { it < end }.toList()

    private fun clicks(start: Int, end: Int, bpm: Int) = clicks(start.toDouble(), end, bpm.toDouble())

    private fun render(times: List<Double>, seconds: Int, gain: (Double) -> Double = { 1.0 }): FloatArray {
        val samples = FloatArray(rate * seconds)
        times.forEachIndexed { beat, ms ->
            val start = (ms * rate / 1000).roundToInt()
            val accent = gain(ms) * if (beat % 4 == 0) 1.0 else 0.72
            for (i in 0 until minOf(rate / 12, samples.size - start)) {
                val t = i.toDouble() / rate
                samples[start + i] = (accent * (0.5 * exp(-60 * t) * sin(2 * PI * 105 * t) +
                    0.45 * exp(-320 * t) * sin(2 * PI * 1900 * t))).toFloat()
            }
        }
        return samples
    }

    private fun alignment(expected: List<Double>, actual: List<Long>, tolerance: Int) {
        assertEquals(expected.size, actual.size)
        expected.forEachIndexed { i, time ->
            assertEquals("beat $i", time, actual[i].toDouble(), tolerance.toDouble())
        }
    }

    private fun steady(bpm: Int) {
        val times = clicks(173, 20000, bpm)
        val result = analyzer.analyzePcm(render(times, 20), rate)
        assertFalse(result.isVariableTempo)
        assertTrue(result.tempoVariancePercent < 2.5)
        assertEquals(bpm.toDouble(), result.detectedBpm, 0.5)
        assertEquals(listOf(TempoSegment(0, 20000, result.detectedBpm)), result.tempoSegments)
        alignment(times, result.beatsMs, 15)
    }

    @Test fun steady95() = steady(95)
    @Test fun steady128() = steady(128)
    @Test fun steady172() = steady(172)

    @Test fun edgeSilenceKeepsTheFullSteadyTimeline() {
        val result = analyzer.analyzePcm(render(clicks(8000, 32000, 120), 36), rate)
        assertEquals(36000L, result.durationMs)
        assertFalse(result.isVariableTempo)
        assertEquals(120.0, result.detectedBpm, 0.0)
        assertEquals(listOf(TempoSegment(0, 36000, 120.0)), result.tempoSegments)
        alignment(clicks(0, 36000, 120), result.beatsMs, 10)
    }

    @Test fun edgeSilenceShiftsBoundariesWithoutChangingActiveTempoWeights() {
        val times = clicks(8000, 24000, 120) + clicks(24000, 42000, 150)
        val result = analyzer.analyzePcm(render(times, 46), rate)
        assertEquals(46000L, result.durationMs)
        assertTrue(result.isVariableTempo)
        assertEquals(150.0, result.detectedBpm, 0.0)
        assertEquals(2, result.tempoSegments.size)
        val (a, b) = result.tempoSegments
        assertEquals(0L, a.startMs)
        assertEquals(a.endMs, b.startMs)
        assertEquals(24000.0, b.startMs.toDouble(), 50.0)
        assertEquals(46000L, b.endMs)
        assertEquals(120.0, a.bpm, 0.0)
        assertEquals(150.0, b.bpm, 0.0)
        alignment(clicks(0, 24000, 120) + clicks(24000, 46000, 150), result.beatsMs, 15)
    }

    @Test fun tresilloAccentsRespectTheTwoAndFourBeatRecurrence() {
        val slots = clicks(80, 48000, 420)
        val accents = slots.filterIndexed { i, _ -> i % 8 in listOf(0, 3, 6) }
        val result = analyzer.analyzePcm(render(accents, 48), rate)
        assertFalse(result.isVariableTempo)
        assertEquals(105.0, result.detectedBpm, 0.0)
        assertEquals(listOf(TempoSegment(0, 48000, 105.0)), result.tempoSegments)
    }

    @Test fun straightFourThirdsPulseKeepsItsTempo() = steady(140)

    private fun tones(times: List<Double>, seconds: Int, pulse: (Int, Double) -> Double): FloatArray {
        val samples = FloatArray(rate * seconds)
        times.forEachIndexed { i, ms ->
            val start = (ms * rate / 1000).roundToInt()
            for (j in 0 until minOf(rate / 8, samples.size - start)) {
                samples[start + j] = pulse(i, j.toDouble() / rate).toFloat()
            }
        }
        return samples
    }

    @Test fun bassEighthNotesDoNotOverrideThePresenceBackbeat() {
        val samples = tones(clicks(100, 36000, 200), 36) { i, t ->
            val bass = 0.8 * exp(-40 * t) * sin(2 * PI * 95 * t)
            val snare = if (i % 2 == 0) 0.035 * exp(-200 * t) * sin(2 * PI * 1900 * t) else 0.0
            bass + snare
        }
        val result = analyzer.analyzePcm(samples, rate)
        assertFalse(result.isVariableTempo)
        assertEquals(100.0, result.detectedBpm, 0.0)
        alignment(clicks(100, 36000, 100), result.beatsMs, 15)
    }

    @Test fun uniformFastBeatsDoNotHitAnIntegerLagCeiling() {
        for (bpm in listOf(185, 192, 200)) {
            val times = clicks(100, 32000, bpm)
            for (hz in listOf(95, 1900)) {
                val samples = tones(times, 32) { _, t -> 0.8 * exp(-120 * t) * sin(2 * PI * hz * t) }
                val result = analyzer.analyzePcm(samples, rate)
                assertEquals("$hz Hz", bpm.toDouble(), result.detectedBpm, 0.0)
                alignment(times, result.beatsMs, 15)
            }
        }
    }

    @Test fun sameTempoPlateausBridgeThePhaseStepGradually() {
        val ramp = generateSequence(36000.0) { it + 60000 / (110 + (it - 36000) / 300) }
            .takeWhile { it < 51000 }.toList()
        for ((before, after, transition) in listOf(Triple(153, 78, ramp), Triple(365, 65, emptyList()))) {
            val first = clicks(before, 36000, 160)
            val last = clicks(51000 + after, 110000, 160)
            val result = analyzer.analyzePcm(render(first + transition + last, 110), rate)
            assertFalse(result.isVariableTempo)
            assertEquals(160.0, result.detectedBpm, 0.0)
            assertEquals(listOf(TempoSegment(0, 110000, 160.0)), result.tempoSegments)
            alignment(first, result.beatsMs.filter { it < 36000 }, 5)
            alignment(last, result.beatsMs.filter { it >= 51000 }, 5)
            result.beatsMs.zipWithNext().forEach { (a, b) -> assertTrue(abs(b - a - 375) <= 3) }
        }
    }

    @Test fun quietIntroAndSmallPhaseJitterKeepOneGrid() {
        val times = clicks(153, 36000, 160) + clicks(51173, 90000, 160)
        val samples = render(times, 90) { if (it < 36000) 0.15 else 1.0 }
        val result = analyzer.analyzePcm(samples, rate)
        assertFalse(result.isVariableTempo)
        assertEquals(160.0, result.detectedBpm, 0.0)
        assertTrue(result.beatsMs.zipWithNext().all { (a, b) -> b - a == 375L })
    }

    @Test fun alternatingAccentsKeepTheFullPulse() {
        val pulse = clicks(173, 40000, 131)
        val samples = render(pulse, 40)
        for (beat in 1 until pulse.size step 2) {
            val start = (pulse[beat] * rate / 1000).roundToInt()
            for (i in start until minOf(start + rate / 12, samples.size)) samples[i] *= 0.29f
        }
        val result = analyzer.analyzePcm(samples, rate)
        assertEquals(131.0, result.detectedBpm, 0.5)
        alignment(pulse, result.beatsMs, 15)
    }

    @Test fun shortIntroAndDottedRhythmsDoNotDisplaceThePulse() {
        for (bpm in listOf(90, 131)) {
            val pulse = clicks(173, 54000, bpm)
            val samples = render(pulse, 54)
            val accents = render(
                clicks(50, 6500, 188) + clicks(18300.0, 25500, bpm * 4.0 / 3) +
                    clicks(37400.0, 44000, bpm * 2.0 / 3),
                54
            )
            for (i in samples.indices) samples[i] = samples[i] * 0.3f + accents[i]
            val result = analyzer.analyzePcm(samples, rate)
            assertFalse("$bpm: ${result.tempoSegments}", result.isVariableTempo)
            assertEquals(bpm.toDouble(), result.detectedBpm, 0.5)
            alignment(pulse, result.beatsMs, 15)
        }
    }

    @Test fun changeUpKeepsOneHalfTimeGrooveAndResetsPhase() {
        val first = clicks(173, 21000, 131)
        val change = clicks(21060.0, 45000, 91.5)
        val last = clicks(45230, 65000, 131)
        val samples = render(first + change + last, 65)
        val subdivisions = render(change.drop(6).map { it + 30000 / 91.5 }, 65)
        for (i in samples.indices) samples[i] += subdivisions[i] * 0.45f
        val result = analyzer.analyzePcm(samples, rate)
        assertTrue(result.isVariableTempo)
        assertEquals(3, result.tempoSegments.size)
        val (a, b, c) = result.tempoSegments
        assertEquals(0L, a.startMs)
        assertEquals(a.endMs, b.startMs)
        assertEquals(b.endMs, c.startMs)
        assertEquals(65000L, c.endMs)
        assertEquals(21000.0, b.startMs.toDouble(), 1500.0)
        assertEquals(45000.0, c.startMs.toDouble(), 1500.0)
        assertEquals(131.0, a.bpm, 0.5)
        assertEquals(91.5, b.bpm, 0.5)
        assertEquals(131.0, c.bpm, 0.5)
        assertEquals(131.0, result.detectedBpm, 0.5)
        for ((times, interior) in listOf(
            first to 0L..19000L, change to 23000L..43000L, last to 47000L..64999L
        )) {
            alignment(times.filter { it.toLong() in interior }, result.beatsMs.filter { it in interior }, 15)
        }
    }

    @Test fun louderSlowBridgeDoesNotExpandIntoQuieterFastSections() {
        val times = clicks(0, 74400, 131) + clicks(74400, 98000, 91) + clicks(98200, 128000, 131)
        val samples = render(times, 128) { if (it in 74400.0..<98200.0) 1.0 else 0.35 }
        val result = analyzer.analyzePcm(samples, rate)
        assertEquals(3, result.tempoSegments.size)
        val (first, bridge, last) = result.tempoSegments
        assertEquals(131.0, first.bpm, 0.5)
        assertEquals(91.0, bridge.bpm, 0.5)
        assertEquals(131.0, last.bpm, 0.5)
        assertEquals(74400.0, bridge.startMs.toDouble(), 450.0)
        assertEquals(98200.0, last.startMs.toDouble(), 450.0)
    }

    @Test fun quieterFastPulseStartsOnTimeAfterLouderSlowIntro() {
        val times = clicks(0, 24000, 91) + clicks(24000, 54000, 131)
        val samples = render(times, 54) { if (it < 24000) 1.0 else 0.35 }
        val result = analyzer.analyzePcm(samples, rate)
        assertEquals(2, result.tempoSegments.size)
        val (intro, fast) = result.tempoSegments
        assertEquals(91.0, intro.bpm, 0.5)
        assertEquals(131.0, fast.bpm, 0.5)
        assertEquals(24000.0, fast.startMs.toDouble(), 450.0)
    }

    @Test fun silentSlotBeforeFastPulseDoesNotStartTheSegment() {
        val times = clicks(0, 24000, 100) + clicks(24300, 48000, 150)
        val result = analyzer.analyzePcm(render(times, 48), rate)
        assertEquals(2, result.tempoSegments.size)
        assertEquals(24300.0, result.tempoSegments.last().startMs.toDouble(), 15.0)
    }

    @Test fun louderSecondBeatDoesNotDelayAnAudibleTransition() {
        val times = clicks(0, 24000, 120) + clicks(24000, 48000, 100)
        val samples = render(times, 48) { if (it == 24600.0) 2.0 else 0.7 }
        val result = analyzer.analyzePcm(samples, rate)
        assertEquals(2, result.tempoSegments.size)
        assertEquals(24000.0, result.tempoSegments.last().startMs.toDouble(), 15.0)
    }

    @Test fun sustainedFourThirdsChangePreservesTheDominantTempoCluster() {
        val times = clicks(0, 20000, 120) + clicks(20000, 50000, 160) + clicks(50000, 67000, 118)
        val result = analyzer.analyzePcm(render(times, 67), rate)
        assertEquals(3, result.tempoSegments.size)
        val (a, b, c) = result.tempoSegments
        assertEquals(120.0, a.bpm, 0.5)
        assertEquals(160.0, b.bpm, 0.5)
        assertEquals(118.0, c.bpm, 0.5)
        assertEquals(120.0, result.detectedBpm, 0.5)
    }

    @Test fun sustainedThreeToTwoChangesDoNotLockToASharedSubharmonic() {
        for (bpm in listOf(80, 180)) {
            val times = clicks(0, 15000, 120) + clicks(15000, 30000, bpm)
            val result = analyzer.analyzePcm(render(times, 30), rate)
            assertEquals(2, result.tempoSegments.size)
            val (a, b) = result.tempoSegments
            assertEquals(120.0, a.bpm, 0.5)
            assertEquals(bpm.toDouble(), b.bpm, 0.5)
            assertEquals(15000.0, b.startMs.toDouble(), 50.0)
            alignment(times, result.beatsMs, 15)
        }
    }

    private fun interiorChange(bpm: Int, seconds: Int) {
        val end = 20000 + seconds * 1000
        val times = clicks(0, 20000, 120) + clicks(20000, end, bpm) + clicks(end, end + 20000, 120)
        val result = analyzer.analyzePcm(render(times, 40 + seconds), rate)
        assertEquals(3, result.tempoSegments.size)
        val (a, b, c) = result.tempoSegments
        assertEquals(120.0, a.bpm, 0.5)
        assertEquals(bpm.toDouble(), b.bpm, 0.5)
        assertEquals(120.0, c.bpm, 0.5)
        assertEquals(20000.0, b.startMs.toDouble(), 50.0)
        assertEquals(end.toDouble(), c.startMs.toDouble(), 50.0)
        assertEquals(120.0, result.detectedBpm, 0.5)
    }

    @Test fun sustainedThreeToTwoIslandSurvivesBothTransitions() = interiorChange(180, 20)

    @Test fun twelveSecondIslandSurvivesBothTransitions() = interiorChange(150, 12)

    @Test fun distinctBridgeRetainsEachBeatGridDespiteLowOverallVariation() {
        val times = clicks(0, 70000, 108) + clicks(70000, 85278, 117) + clicks(85278, 170000, 108)
        val result = analyzer.analyzePcm(render(times, 170), rate)
        assertTrue(result.tempoVariancePercent in 2.0..<2.5)
        assertTrue(result.isVariableTempo)
        assertEquals(listOf(108.0, 117.0, 108.0), result.tempoSegments.map { it.bpm })
        alignment(times, result.beatsMs, 15)
    }

    @Test fun modestInteriorBridgeKeepsTheDominantTempo() {
        val times = clicks(0, 60000, 160) + clicks(60000, 71000, 152) + clicks(71000, 150000, 160)
        val result = analyzer.analyzePcm(render(times, 150), rate)
        assertFalse(result.isVariableTempo)
        assertEquals(listOf(TempoSegment(0, 150000, 160.0)), result.tempoSegments)
    }

    @Test fun unpulsedNoiseBetweenSteadySectionsDoesNotChangeTempo() {
        val times = clicks(173, 72000, 120)
        val samples = render(times.filterNot { it in 30000.0..42000.0 }, 72)
        val random = kotlin.random.Random(42)
        for (i in 30 * rate until 42 * rate) samples[i] = (random.nextFloat() - 0.5f) * 0.2f
        val result = analyzer.analyzePcm(samples, rate)
        assertFalse(result.isVariableTempo)
        assertEquals(listOf(TempoSegment(0, 72000, 120.0)), result.tempoSegments)
        alignment(times, result.beatsMs, 15)
    }

    @Test fun steadyThroughSilentBridgeAndDoubleTimeHats() {
        val times = clicks(173, 40000, 128)
        val samples = render(times.filterNot { it in 10000.0..16000.0 }, 40)
        for (ms in clicks(173, 30000, 256).filter { it >= 22000 }) {
            val start = (ms * rate / 1000).roundToInt()
            for (i in 0 until rate / 20) {
                val t = i.toDouble() / rate
                samples[start + i] += (0.35 * exp(-160 * t) * sin(2 * PI * 6700 * t)).toFloat()
            }
        }
        val result = analyzer.analyzePcm(samples, rate)
        assertFalse(result.isVariableTempo)
        assertEquals(128.0, result.detectedBpm, 0.5)
        alignment(times, result.beatsMs, 15)
    }

    @Test fun exactOctaveBoundariesPlayAtOriginalSpeed() {
        for (bpm in listOf(90, 180)) {
            val result = analyzer.analyzePcm(render(clicks(0, 20000, bpm), 20), rate)
            val match = BpmMatcher().computeMatch(result.detectedBpm, 180, SpeedMatchMode.MATCH_180, true)
            assertEquals(bpm.toDouble(), result.detectedBpm, 0.01)
            assertEquals(1f, match.speed, 0.001f)
        }
    }

    @Test fun belowThresholdVariationKeepsSingleFixedGrid() {
        for (bpm in listOf(122, 124, 125)) {
            val times = clicks(0, 15000, 120) + clicks(15000, 30000, bpm)
            val result = analyzer.analyzePcm(render(times, 30), rate)
            assertTrue(result.tempoVariancePercent < 2.5)
            assertFalse(result.isVariableTempo)
            assertEquals(1, result.tempoSegments.size)
            val intervals = result.beatsMs.zipWithNext { a, b -> b - a }
            assertTrue(intervals.max() - intervals.min() <= 1)
        }
    }

    @Test fun halfTimeEstimatesStayInTheGlobalOctave() {
        val first = clicks(0, 30000, 120)
        val second = generateSequence(30000.0) { it + 60000.0 / 63.4 }.takeWhile { it < 60000 }.toList()
        val result = analyzer.analyzePcm(render(first + second, 60), rate)
        assertTrue(result.isVariableTempo)
        assertEquals(120.0, result.tempoSegments.first().bpm, 0.5)
        assertEquals(126.8, result.tempoSegments.last().bpm, 0.5)
        for (segment in result.tempoSegments) {
            val match = BpmMatcher().computeMatchWithLockedOctave(
                segment.bpm, result.detectedBpm, 180, SpeedMatchMode.MATCH_180, true
            )
            assertTrue("speed ${match.speed}", match.speed in 1.4f..1.51f)
        }
    }

    @Test fun tracksAbruptTempoChange() {
        val slow = clicks(0, 15000, 120)
        val fast = clicks(15000, 30000, 150)
        val result = analyzer.analyzePcm(render(slow + fast, 30), rate)
        assertTrue(result.isVariableTempo)
        assertEquals(2, result.tempoSegments.size)
        val (a, b) = result.tempoSegments
        assertEquals(0L, a.startMs)
        assertEquals(a.endMs, b.startMs)
        assertEquals(15000.0, b.startMs.toDouble(), 1500.0)
        assertEquals(30000L, b.endMs)
        assertTrue(result.tempoVariancePercent >= 2.5)
        assertEquals(120.0, a.bpm, 0.5)
        assertEquals(150.0, b.bpm, 0.5)
        alignment(slow, result.beatsMs.filter { it < 14950 }, 15)
        alignment(fast, result.beatsMs.filter { it >= 14950 }, 15)
        assertTrue(result.beatsMs.any { abs(it - 15000) <= 20 })
    }

    @Test fun refinesOctaveCrossingTransitionBoundaryToTransitionBeat() {
        val first = clicks(0, 16000, 150)
        val second = clicks(16000, 32000, 192)
        val result = analyzer.analyzePcm(render(first + second, 32), rate)
        assertTrue(result.isVariableTempo)
        assertEquals(2, result.tempoSegments.size)
        val (a, b) = result.tempoSegments
        assertEquals(150.0, a.bpm, 0.5)
        assertEquals(192.0, b.bpm, 0.5)
        assertEquals(16000.0, b.startMs.toDouble(), 50.0)
        val track = com.pacebeat.app.domain.model.Track(
            "t", "t", "", com.pacebeat.app.domain.model.TrackSourceType.LOCAL, "t",
            durationMs = result.durationMs, detectedBpm = result.detectedBpm,
            isVariableTempo = result.isVariableTempo, beatsMs = result.beatsMs,
            tempoSegments = result.tempoSegments
        )
        val matcher = BpmMatcher()
        val ticks = matcher.buildMetronomeTicks(track, 180, SpeedMatchMode.MATCH_180)
        fun speed(bpm: Double) = matcher.computeMatchWithLockedOctave(
            bpm, result.detectedBpm, 180, SpeedMatchMode.MATCH_180, true
        ).speed.toDouble()
        val speedA = speed(a.bpm)
        val speedB = speed(b.bpm)
        fun playoutMs(ms: Double): Double =
            if (ms <= b.startMs) ms / speedA else b.startMs / speedA + (ms - b.startMs) / speedB
        val nearTransition = ticks.map { it.mediaTimeUs / 1000.0 }
            .filter { it in 14000.0..18000.0 }
            .zipWithNext { t0, t1 -> playoutMs(t1) - playoutMs(t0) }
        assertTrue(nearTransition.isNotEmpty())
        nearTransition.forEach { dt ->
            assertEquals("playout cadence near transition", 333.33, dt, 20.0)
        }
    }

    @Test fun streamingMatchesBulkEvenWhenChunksSplitOnsets() {
        val samples = render(clicks(0, 15000, 120) + clicks(15000, 30000, 150), 30)
        val session = analyzer.StreamingSession(rate)
        for (i in samples.indices step 997) {
            session.append(samples.copyOfRange(i, minOf(samples.size, i + 997)))
        }
        assertEquals(analyzer.analyzePcm(samples, rate), session.finish())
    }

    @Test fun streamingKeepsBeatsBeyondTwelveMinutes() {
        val session = analyzer.StreamingSession(rate)
        val block = render(clicks(0, 10000, 150), 10)
        repeat(75) { session.append(block) }
        val result = session.finish()
        assertEquals(750000L, result.durationMs)
        assertEquals(750000L, result.tempoSegments.last().endMs)
        assertEquals(150.0, result.detectedBpm, 0.5)
        assertEquals(749600.0, result.beatsMs.last().toDouble(), 15.0)
    }

    @Test fun silenceAndShortInputHaveSafeTempo() {
        for (samples in listOf(floatArrayOf(), floatArrayOf(1f), FloatArray(rate * 3))) {
            val result = analyzer.analyzePcm(samples, rate)
            assertEquals(120.0, result.detectedBpm, 0.0)
            assertFalse(result.isVariableTempo)
            assertEquals(0.0, result.tempoVariancePercent, 0.0)
        }
    }
}
