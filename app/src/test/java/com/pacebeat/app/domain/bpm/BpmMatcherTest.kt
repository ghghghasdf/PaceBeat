package com.pacebeat.app.domain.bpm

import com.pacebeat.app.domain.model.DefaultSpeedStrategy.FAST_FIRST
import com.pacebeat.app.domain.model.DefaultSpeedStrategy.NATURAL_CLOSEST
import com.pacebeat.app.domain.model.SpeedMatchMode.MATCH_180
import com.pacebeat.app.domain.model.SpeedMatchMode.MATCH_90
import com.pacebeat.app.domain.model.TempoSegment
import com.pacebeat.app.domain.model.Track
import com.pacebeat.app.domain.model.TrackSourceType
import kotlin.math.roundToLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BpmMatcherTest {
    private val matcher = BpmMatcher()
    private val track = Track(
        "id", "song", "artist", TrackSourceType.LOCAL, "song.wav",
        durationMs = 1500, detectedBpm = 120.0, beatsMs = listOf(0, 500, 1000)
    )
    private val dice = track.copy(
        durationMs = 165_000, detectedBpm = 131.0, isVariableTempo = true, beatsMs = emptyList(),
        tempoSegments = listOf(
            TempoSegment(0, 74_000, 131.0), TempoSegment(74_000, 98_000, 91.5),
            TempoSegment(98_000, 165_000, 131.0)
        )
    )

    @Test fun diceReturnsToTheAnchorOctaveAfterTheBridge() {
        val speeds = listOf(0L, 75_000L, 98_000L).map {
            matcher.computeMatchForTrack(dice, 180, FAST_FIRST, true, it).speed
        }
        assertEquals(listOf(180f / 131f, 180f / 183f, 180f / 131f), speeds)
        val fast = matcher.buildPlaybackPlan(dice, 180, FAST_FIRST, true)
        assertEquals(MATCH_180, fast.mode)
        assertEquals(speeds, fast.segments.map { it.speed })
        assertEquals(listOf(1.0, 2.0, 1.0), fast.segments.map { it.ticksPerRawBeat })
        assertEquals(listOf(0, 1, 0), fast.segments.map { it.octaveExponent })
        assertEquals(listOf(131.0, 183.0, 131.0), fast.segments.map { it.normalizedBpm })
        assertEquals(listOf(1f, 1f, 1f), fast.segments.map { it.pitch })

        val slow = matcher.buildPlaybackPlan(dice.copy(preferredMatchMode = MATCH_90), 180, FAST_FIRST, false)
        assertEquals(MATCH_90, slow.mode)
        assertEquals(listOf(2.0, 2.0, 2.0), slow.segments.map { it.ticksPerRawBeat })
        assertEquals(listOf(180f / 262f, 180f / 183f, 180f / 262f), slow.segments.map { it.speed })
        assertEquals(slow.segments.map { it.speed }, slow.segments.map { it.pitch })
    }

    @Test fun anchorOctaveReturnsAtAllRunningPresetsInBothModes() {
        val song = dice.copy(tempoSegments = dice.tempoSegments.mapIndexed { i, segment ->
            if (i == 1) segment.copy(bpm = 91.09) else segment
        })
        for (target in listOf(180, 185, 190)) {
            for ((mode, anchorQ) in listOf(MATCH_180 to 1.0, MATCH_90 to 2.0)) {
                val plan = matcher.buildPlaybackPlan(song.copy(preferredMatchMode = mode), target, FAST_FIRST, true)
                assertEquals("$target $mode", listOf(anchorQ, 2.0, anchorQ), plan.segments.map { it.ticksPerRawBeat })
                val anchorSpeed = (target / (131 * anchorQ)).toFloat()
                assertEquals(listOf(anchorSpeed, (target / 182.18).toFloat(), anchorSpeed), plan.segments.map { it.speed })
            }
        }
    }

    @Test fun fastIntroDoesNotClampTheDominantSlowOctave() {
        val song = dice.copy(
            detectedBpm = 65.0, preferredMatchMode = MATCH_90,
            tempoSegments = listOf(TempoSegment(0, 10_000, 185.0), TempoSegment(10_000, 165_000, 65.0))
        )
        val plan = matcher.buildPlaybackPlan(song, 160, FAST_FIRST, true)
        assertEquals(listOf(1.0, 4.0), plan.segments.map { it.ticksPerRawBeat })
        assertEquals(listOf(160f / 185, 160f / 260), plan.segments.map { it.speed })
        for (segment in plan.segments) {
            assertEquals(160.0, segment.rawBpm * segment.ticksPerRawBeat * segment.speed, 0.00001)
        }
    }

    @Test fun slowIntroUsesTwoTicksPerBeatBeforeReachingTheAnchor() {
        val song = dice.copy(
            preferredMatchMode = MATCH_180,
            tempoSegments = listOf(TempoSegment(0, 10_000, 91.0), TempoSegment(10_000, 165_000, 131.0))
        )
        val plan = matcher.buildPlaybackPlan(song, 180, FAST_FIRST, true)
        assertEquals(listOf(2.0, 1.0), plan.segments.map { it.ticksPerRawBeat })
        assertEquals(listOf(180f / 182, 180f / 131), plan.segments.map { it.speed })
    }

    @Test fun octaveLimitsNeverForceAnAchievableCadenceToClamp() {
        for ((target, intro) in listOf(10 to 400.0, 195 to 3.0)) {
            val song = dice.copy(
                detectedBpm = target.toDouble(),
                tempoSegments = listOf(TempoSegment(0, 2_000, intro), TempoSegment(2_000, 165_000, target.toDouble()))
            )
            val opening = matcher.buildPlaybackPlan(song, target, FAST_FIRST, true).segments.first()
            org.junit.Assert.assertTrue(opening.speed > 0.25f && opening.speed < 4f)
            assertEquals(target.toDouble(), intro * opening.ticksPerRawBeat * opening.speed, 0.00001)
        }
    }

    @Test fun phaseResetsAtAndJustAfterCutsKeepEachPlayoutIntervalOnTempo() {
        val song = dice.copy(
            durationMs = 100_000,
            beatsMs = listOf(73_359L, 73_817L, 74_000L) +
                List(36) { (74_450 + it * 60_000.0 / 91.5).roundToLong() } +
                listOf(98_000L, 98_605L, 99_063L)
        )
        val ticks = matcher.buildMetronomeTicks(song, 180, MATCH_180)
        fun playout(ms: Double): Double {
            val bridge = (ms - 74_000).coerceIn(0.0, 24_000.0)
            return ((ms - bridge) * 131 + bridge * 183) / 180
        }
        org.junit.Assert.assertTrue(ticks.first().mediaTimeUs < 74_000_000 && ticks.last().mediaTimeUs > 98_000_000)
        ticks.zipWithNext { a, b ->
            val dt = playout(b.mediaTimeUs / 1000.0) - playout(a.mediaTimeUs / 1000.0)
            assertEquals("interval after ${a.mediaTimeUs}us", 1000.0 / 3, dt, 1.0)
        }
    }

    @Test fun runnerPhaseAndFootstepsAreContinuousAcrossBothDiceOctaveChanges() {
        val plan = matcher.buildPlaybackPlan(dice, 180, FAST_FIRST, true)
        assertEquals(plan.ticks, matcher.buildMetronomeTicks(dice, 180, MATCH_180))
        assertEquals(382, plan.ticks.size)
        plan.ticks.forEachIndexed { i, tick ->
            val ms = tick.mediaTimeUs / 1000.0
            val slowSection = (ms - 74_000).coerceIn(0.0, 24_000.0)
            val playout = ((ms - slowSection) * 131 + slowSection * 183) / 180
            assertEquals(i, tick.tickIndex)
            assertEquals(i * 1000.0 / 3, playout, 0.001)
        }
        val measured = dice.copy(beatsMs = listOf(73_542L, 74_000L, 74_656L, 75_311L))
        val ticks = matcher.buildMetronomeTicks(measured, 180, MATCH_180).take(5)
        listOf(73_542_000L, 74_000_000L, 74_328_000L, 74_656_000L, 74_983_500L).forEachIndexed { i, us ->
            assertEquals(us.toDouble(), ticks[i].mediaTimeUs.toDouble(), 500.0)
        }
        assertEquals(listOf(true, true, false, true, false), ticks.map { it.isPrimaryBeat })
    }

    @Test fun regimesSuppressOctaveFlipsAroundNoisyAndModerateTempoChanges() {
        fun check(anchor: Double, expectedQ: Double, vararg bpms: Double) {
            val variable = track.copy(
                detectedBpm = anchor, isVariableTempo = true, durationMs = bpms.size * 1_000L,
                beatsMs = emptyList(), tempoSegments = bpms.mapIndexed { i, bpm ->
                    TempoSegment(i * 1_000L, (i + 1) * 1_000L, bpm)
                }
            )
            val segments = matcher.buildPlaybackPlan(variable, 180, FAST_FIRST, true).segments
            assertEquals(List(bpms.size) { expectedQ }, segments.map { it.ticksPerRawBeat })
            assertEquals(bpms.map { (180 / (it * expectedQ)).toFloat() }, segments.map { it.speed })
        }
        check(90.0, 2.0, 89.5, 91.5, 89.5, 91.5)
        check(120.0, 1.0, 120.0, 150.0)
        check(150.0, 1.0, 150.0, 192.0)
        check(95.0, 1.0, 95.0, 95.5)
    }

    @Test fun regimeUsesDurationWeightedMedianButKeepsExactLocalSpeeds() {
        val variable = dice.copy(durationMs = 5_000, tempoSegments = listOf(
            TempoSegment(0, 1_000, 131.0), TempoSegment(1_000, 2_000, 116.0),
            TempoSegment(2_000, 5_000, 121.0)
        ))
        val plan = matcher.buildPlaybackPlan(variable, 180, FAST_FIRST, true)
        assertEquals(listOf(1.0, 1.0, 1.0), plan.segments.map { it.ticksPerRawBeat })
        assertEquals(180f / 116f, plan.segments[1].speed, 0f)
        assertEquals(180f / 121f, plan.segments[2].speed, 0f)
    }

    @Test fun circularPhaseAtZeroKeepsTheOpeningDownbeatDespiteTimestampRounding() {
        val fixed = dice.copy(
            durationMs = 60_000, disableVariableTempo = true,
            beatsMs = List(131) { (it * 60_000.0 / 131).roundToLong() }
        )
        val ticks = matcher.buildMetronomeTicks(fixed, 180, MATCH_180)
        assertEquals(0L, ticks.first().mediaTimeUs)
        assertEquals(0, ticks.first().tickIndex)
        assertEquals(131, ticks.size)
    }

    @Test fun fixedGridUsesTheDominantBeatPhaseInsteadOfTheNoisyIntro() {
        val intro = List(14) { (697 + it * 60_000.0 / 158).roundToLong() }
        val verse = (22..359).map { (176 + it * 60_000.0 / 131).roundToLong() }
        val fixed = dice.copy(
            disableVariableTempo = true, beatsMs = intro + verse,
            tempoSegments = listOf(TempoSegment(0, 10_000, 158.0), TempoSegment(10_000, 165_000, 131.0))
        )
        val ticks = matcher.buildMetronomeTicks(fixed, 180, MATCH_180)
        assertEquals(176_000.0, ticks.first().mediaTimeUs.toDouble(), 50.0)
        assertEquals(360, ticks.size)
        assertEquals(164_603_481.0, ticks.last().mediaTimeUs.toDouble(), 50.0)
    }

    @Test fun normalizesAcrossOctavesAndTargetBoundaries() {
        val inputs = listOf(45, 60, 90, 95, 127, 128, 172, 180, 200, 360)
        fun check(target: Int, bpms: List<Int>, powers: List<Int>) {
            inputs.forEachIndexed { i, raw ->
                assertEquals("$raw at $target", bpms[i].toDouble() to powers[i],
                    matcher.normalizeBpm(raw.toDouble(), target))
            }
        }
        check(180, listOf(180,120,180,95,127,128,172,180,100,180), listOf(2,1,1,0,0,0,0,0,-1,-1))
        check(170, listOf(90,120,90,95,127,128,86,90,100,90), listOf(1,1,0,0,0,0,-1,-1,-1,-2))
        for (invalid in listOf(-1.0, 0.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertEquals(170.0 to 0, matcher.normalizeBpm(invalid, 170))
        }
    }

    @Test fun octaveToleranceAbsorbsSmallPositiveErrorsOnly() {
        for (bpm in listOf(90.000403, 90.13, 180.000172, 180.26)) {
            assertEquals(1f, matcher.computeMatch(bpm, 180, MATCH_180, true).speed, 0f)
        }
        assertEquals(91.0 to 0, matcher.normalizeBpm(91.0, 180))
        assertEquals(91.0 to -1, matcher.normalizeBpm(182.0, 180))
    }

    @Test fun naturalModeUsesRatioDistance() {
        for (raw in listOf(95.0, 126.0, 127.27, 127.28, 128.0)) {
            assertEquals(MATCH_180, matcher.resolveDefaultMode(raw, 180, FAST_FIRST))
            assertEquals(if (raw < 127.28) MATCH_90 else MATCH_180,
                matcher.resolveDefaultMode(raw, 180, NATURAL_CLOSEST))
        }
    }

    @Test fun matchesSpeedAndLocksPitchIndependently() {
        val fast = matcher.computeMatch(95.0, 180, MATCH_180, true)
        val slow = matcher.computeMatch(95.0, 180, MATCH_90, false)
        assertEquals(1.89474f, fast.speed, 0.00001f)
        assertEquals(1f, fast.pitch, 0f)
        assertEquals(0.94737f, slow.speed, 0.00001f)
        assertEquals(slow.speed, slow.pitch, 0f)
    }

    @Test fun lockedOctaveKeepsSpeedNearUnityAcrossBoundaries() {
        for ((anchor, before, after) in listOf(Triple(180.0, 179.0, 181.0), Triple(90.0, 89.8, 90.5))) {
            for (raw in listOf(before, after)) {
                val match = matcher.computeMatchWithLockedOctave(raw, anchor, 180, MATCH_180, false)
                assertEquals((anchor / raw).toFloat(), match.speed, 0.00001f)
                assertEquals(match.speed, match.pitch, 0f)
            }
        }
    }

    @Test fun disabledVariableTempoFallsBackToAllBeatPhasesAndKeepsFixedSpeed() {
        val fixed = track.copy(isVariableTempo = true, disableVariableTempo = true,
            beatsMs = listOf(75, 475, 875, 1175),
            tempoSegments = listOf(TempoSegment(0, 875, 150.0), TempoSegment(875, 1500, 200.0)))
        for (position in listOf(0L, 1000L)) {
            assertEquals(120.0, matcher.bpmAtPosition(fixed, position), 0.0)
            assertEquals(1.5f, matcher.computeMatchForTrack(fixed, 180, FAST_FIRST, true, position).speed, 0f)
        }
        assertEquals(listOf(25000L, 525000L, 1025000L),
            matcher.buildMetronomeTicks(fixed, 180, MATCH_180).map { it.mediaTimeUs })
    }

    @Test fun choosesLocalTempoAndRespectsOverride() {
        val variable = track.copy(isVariableTempo = true, preferredMatchMode = MATCH_90,
            tempoSegments = listOf(TempoSegment(0, 500, 95.0), TempoSegment(500, 1500, 150.0)))
        assertEquals(95.0, matcher.bpmAtPosition(variable, -10), 0.0)
        assertEquals(150.0, matcher.bpmAtPosition(variable, 2500), 0.0)
        val match = matcher.computeMatchForTrack(variable, 180, FAST_FIRST, true, 500)
        assertEquals(MATCH_90, match.mode)
        assertEquals(1.2f, match.speed, 0f)
        assertEquals(0.6f, matcher.computeMatchForTrack(
            variable.copy(detectedBpm = 131.0), 180, FAST_FIRST, true, 500
        ).speed, 0f)
        assertEquals(1f, matcher.computeMatchForTrack(track.copy(detectedBpm = null),
            170, FAST_FIRST, true).speed, 0f)
    }

    @Test fun steadyPhaseBridgeSurvivesStaleVariableTempoOverride() {
        val beats = List(294) { i -> 153L + 375L * i - ((i - 98) * 2).coerceIn(0, 75) }
        val steady = track.copy(
            durationMs = 110_000, detectedBpm = 160.0, beatsMs = beats,
            tempoSegments = listOf(TempoSegment(0, 110_000, 160.0)),
            disableVariableTempo = true
        )
        for (mode in listOf(MATCH_180, MATCH_90)) {
            val subdivision = if (mode == MATCH_90) 2 else 1
            for (shift in listOf(false, true)) {
                val adjusted = steady.copy(halfBeatShift = shift, beatOffsetMs = 17)
                val ticks = matcher.buildMetronomeTicks(adjusted, 180, mode)
                assertEquals(beats.size * subdivision, ticks.size)
                ticks.forEachIndexed { i, tick ->
                    assertEquals(i, tick.tickIndex)
                    if (i > 0) assertTrue(tick.mediaTimeUs > ticks[i - 1].mediaTimeUs)
                    val beat = i.toDouble() / subdivision + if (shift) 0.5 else 0.0
                    val phase = when {
                        beat <= 98 -> 153
                        beat >= 136 -> 78
                        else -> return@forEachIndexed
                    }
                    assertEquals(beat * 375 + phase + 17, tick.mediaTimeUs / 1000.0, 1.0)
                }
            }
        }
    }

    @Test fun halfSpeedAddsSecondaryTicks() {
        val fast = matcher.buildMetronomeTicks(track, 180, MATCH_180)
        assertEquals(listOf(0L, 500000L, 1000000L), fast.map { it.mediaTimeUs })
        assertEquals(fast, matcher.buildMetronomeTicks(track.copy(beatsMs = emptyList()), 180, MATCH_180))
        val slow = matcher.buildMetronomeTicks(track, 180, MATCH_90)
        assertEquals(6, slow.size)
        slow.forEachIndexed { i, tick ->
            assertEquals(i * 250000L, tick.mediaTimeUs)
            assertEquals(i % 2 == 0, tick.isPrimaryBeat)
        }
    }

    @Test fun shiftsLocallyThenFiltersWithoutRenumbering() {
        val shifted = track.copy(beatsMs = listOf(0, 500, 900), halfBeatShift = true, beatOffsetMs = -260)
        val ticks = matcher.buildMetronomeTicks(shifted, 180, MATCH_180)
        assertEquals(listOf(440000L, 840000L), ticks.map { it.mediaTimeUs })
        assertEquals(listOf(1, 2), ticks.map { it.tickIndex })
    }

    @Test fun negativeOffsetKeepsMusicalAccents() {
        val ticks = matcher.buildMetronomeTicks(track.copy(beatOffsetMs = -10), 180, MATCH_90)
        assertEquals(listOf(1, 2, 3, 4, 5), ticks.map { it.tickIndex })
        assertEquals(listOf(2, 4), ticks.filter { it.isPrimaryBeat }.map { it.tickIndex })
    }

    @Test fun keepsDecimationAcrossOddBeatBoundary() {
        val variable = track.copy(
            detectedBpm = 190.0,
            durationMs = 2100, isVariableTempo = true, beatsMs = listOf(0, 300, 600, 900, 1300, 1700),
            tempoSegments = listOf(TempoSegment(0, 900, 200.0), TempoSegment(900, 2100, 150.0))
        )
        val fast = matcher.buildMetronomeTicks(variable, 110, MATCH_180)
        val slow = matcher.buildMetronomeTicks(variable, 110, MATCH_90)
        assertEquals(listOf(0L, 600L, 1300L), fast.map { it.mediaTimeUs / 1000 })
        assertEquals(listOf(0L, 300L, 600L, 900L, 1300L, 1700L),
            slow.map { it.mediaTimeUs / 1000 })
        assertEquals(slow, slow.filter { it.isPrimaryBeat })
        assertEquals(listOf(0L, 600L, 1100L, 1500L, 1900L),
            matcher.buildMetronomeTicks(variable, 180, MATCH_180).map { it.mediaTimeUs / 1000 })
        checkCadence(variable, 900)
    }

    @Test fun subdividesSlowSongsAndDecimatesFastSongs() {
        val slow = track.copy(detectedBpm = 60.0, beatsMs = listOf(0, 1000))
        val fast = track.copy(detectedBpm = 240.0, beatsMs = (0..7).map { it * 250L })
        val ticks = matcher.buildMetronomeTicks(slow, 180, MATCH_180)
        assertEquals(listOf(0L, 500000L, 1000000L, 1500000L), ticks.map { it.mediaTimeUs })
        val decimated = matcher.buildMetronomeTicks(fast, 180, MATCH_180)
        assertEquals(ticks.map { it.mediaTimeUs }, decimated.map { it.mediaTimeUs })
        assertEquals(listOf(0, 2), ticks.filter { it.isPrimaryBeat }.map { it.tickIndex })
        assertEquals(listOf(0, 1, 2, 3), decimated.filter { it.isPrimaryBeat }.map { it.tickIndex })
        val speed = matcher.computeMatch(60.0, 180, MATCH_180, true).speed
        assertEquals(333333.33, ticks[1].mediaTimeUs / speed.toDouble(), 0.01)
    }

    @Test fun measuredBeatsReanchorAfterBridgePhaseJump() {
        val beats = listOf(0L, 400L, 800L, 1320L, 1720L, 2033L, 2345L, 2658L)
        val variable = track.copy(
            durationMs = 2970, detectedBpm = 168.0, isVariableTempo = true, beatsMs = beats,
            tempoSegments = listOf(TempoSegment(0, 1720, 150.0), TempoSegment(1720, 2970, 192.0))
        )
        val fast = matcher.buildMetronomeTicks(variable, 180, MATCH_180)
        val slow = matcher.buildMetronomeTicks(variable, 180, MATCH_90)
        assertEquals(beats.map { it * 1000 }, fast.map { it.mediaTimeUs })
        assertEquals(fast.map { it.mediaTimeUs }, slow.filter { it.isPrimaryBeat }.map { it.mediaTimeUs })
    }

    @Test fun midIntervalSegmentBoundaryPreservesSteadyPlayoutCadence() {
        val boundary = 14977L
        val variable = track.copy(
            durationMs = 17000,
            detectedBpm = 150.0,
            isVariableTempo = true,
            beatsMs = listOf(14000L, 14400L, 14800L, 15200L, 15513L, 15825L, 16138L, 16450L),
            tempoSegments = listOf(
                TempoSegment(0, boundary, 150.0),
                TempoSegment(boundary, 17000, 192.0)
            )
        )
        checkCadence(variable, boundary)
    }

    private fun checkCadence(variable: Track, boundary: Long) {
        val ticks = matcher.buildMetronomeTicks(variable, 180, MATCH_180)
        val speedA = matcher.computeMatchForTrack(variable, 180, FAST_FIRST, true, 0).speed.toDouble()
        val speedB = matcher.computeMatchForTrack(variable, 180, FAST_FIRST, true, boundary).speed.toDouble()
        org.junit.Assert.assertTrue(ticks.first().mediaTimeUs < boundary * 1000 && ticks.last().mediaTimeUs > boundary * 1000)
        fun playoutMs(ms: Double) =
            if (ms <= boundary) ms / speedA else boundary / speedA + (ms - boundary) / speedB
        val intervals = ticks.map { it.mediaTimeUs / 1000.0 }
            .zipWithNext { t0, t1 -> playoutMs(t1) - playoutMs(t0) }
        intervals.forEach { dt ->
            assertEquals("playout interval across segment boundary", 1000.0 / 3, dt, 0.002)
        }
    }
}
