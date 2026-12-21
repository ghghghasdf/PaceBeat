package com.pacebeat.app.domain.bpm

import com.pacebeat.app.domain.contract.BpmMatchCalculator
import com.pacebeat.app.domain.model.BpmMatchComputation
import com.pacebeat.app.domain.model.DefaultSpeedStrategy
import com.pacebeat.app.domain.model.MetronomeTick
import com.pacebeat.app.domain.model.SegmentPlaybackSpec
import com.pacebeat.app.domain.model.SpeedMatchMode
import com.pacebeat.app.domain.model.TempoSegment
import com.pacebeat.app.domain.model.Track
import com.pacebeat.app.domain.model.TrackPlaybackPlan
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToLong
import kotlin.math.sin

class BpmMatcher : BpmMatchCalculator {
    override fun normalizeBpm(rawBpm: Double, targetBpm: Int): Pair<Double, Int> {
        require(targetBpm > 0)
        if (!rawBpm.isFinite() || rawBpm <= 0) return targetBpm.toDouble() to 0
        var bpm = rawBpm
        var exponent = 0
        while (bpm <= targetBpm / 2.0) {
            bpm *= 2
            exponent++
        }
        while (bpm > targetBpm) {
            bpm /= 2
            exponent--
        }
        // Snap the first 0.15% above an octave boundary to avoid doubling playback for estimation noise.
        if (bpm <= targetBpm / 2.0 * 1.0015) return targetBpm.toDouble() to exponent + 1
        return bpm to exponent
    }

    override fun resolveDefaultMode(
        rawBpm: Double, targetBpm: Int, strategy: DefaultSpeedStrategy
    ): SpeedMatchMode {
        if (strategy == DefaultSpeedStrategy.FAST_FIRST) return SpeedMatchMode.MATCH_180
        val fast = targetBpm / normalizeBpm(rawBpm, targetBpm).first
        return if (abs(ln(fast)) <= abs(ln(fast / 2))) SpeedMatchMode.MATCH_180
        else SpeedMatchMode.MATCH_90
    }

    override fun computeMatch(
        rawBpm: Double, targetBpm: Int, mode: SpeedMatchMode, pitchLock: Boolean
    ): BpmMatchComputation {
        val (bpm, exponent) = normalizeBpm(rawBpm, targetBpm)
        return match(rawBpm, bpm, exponent, targetBpm, mode, pitchLock)
    }

    override fun computeMatchWithLockedOctave(
        rawBpm: Double, anchorBpm: Double, targetBpm: Int, mode: SpeedMatchMode, pitchLock: Boolean
    ): BpmMatchComputation {
        val (_, exponent) = normalizeBpm(anchorBpm, targetBpm)
        return match(rawBpm, rawBpm * Math.scalb(1.0, exponent), exponent, targetBpm, mode, pitchLock)
    }

    private fun match(
        rawBpm: Double, bpm: Double, exponent: Int, targetBpm: Int, mode: SpeedMatchMode, pitchLock: Boolean
    ): BpmMatchComputation {
        val desired = if (mode == SpeedMatchMode.MATCH_180) targetBpm.toDouble() else targetBpm / 2.0
        val speed = (desired / bpm).toFloat().coerceIn(0.25f, 4f)
        return BpmMatchComputation(
            rawBpm, bpm, exponent, mode, speed, if (pitchLock) 1f else speed, targetBpm
        )
    }

    private fun <T> List<T>.segmentAt(positionMs: Long, start: (T) -> Long): T {
        val index = binarySearchBy(positionMs, selector = start)
        return this[if (index >= 0) index else (-index - 2).coerceAtLeast(0)]
    }

    override fun bpmAtPosition(track: Track, positionMs: Long) =
        if (track.effectiveVariableTempo) track.tempoSegments.segmentAt(positionMs) { it.startMs }.bpm
        else track.detectedBpm ?: 180.0

    private fun Track.anchorBpm(targetBpm: Int) =
        detectedBpm?.takeIf { it.isFinite() && it > 0 } ?: targetBpm.toDouble()

    private fun Track.mode(targetBpm: Int, strategy: DefaultSpeedStrategy) =
        preferredMatchMode ?: resolveDefaultMode(anchorBpm(targetBpm), targetBpm, strategy)

    override fun computeMatchForTrack(
        track: Track, targetBpm: Int, strategy: DefaultSpeedStrategy,
        pitchLock: Boolean, positionMs: Long
    ): BpmMatchComputation {
        val mode = track.mode(targetBpm, strategy)
        val segments = playbackSegments(track, targetBpm, mode, pitchLock)
        val segment = segments.segmentAt(positionMs) { it.startMs }
        return BpmMatchComputation(
            segment.rawBpm, segment.normalizedBpm, segment.octaveExponent, mode,
            segment.speed, segment.pitch, targetBpm
        )
    }

    override fun buildPlaybackPlan(
        track: Track, targetBpm: Int, strategy: DefaultSpeedStrategy, pitchLock: Boolean
    ): TrackPlaybackPlan {
        val mode = track.mode(targetBpm, strategy)
        val segments = playbackSegments(track, targetBpm, mode, pitchLock)
        return TrackPlaybackPlan(mode, targetBpm, pitchLock, segments, ticks(track, mode, segments))
    }

    private fun playbackSegments(
        track: Track, targetBpm: Int, mode: SpeedMatchMode, pitchLock: Boolean
    ): List<SegmentPlaybackSpec> = buildList {
        val anchor = track.anchorBpm(targetBpm)
        val anchorExponent = normalizeBpm(anchor, targetBpm).second
        val subdivision = if (mode == SpeedMatchMode.MATCH_90) 2.0 else 1.0
        var exponent = anchorExponent
        fun ticksPerBeat() = Math.scalb(subdivision, exponent)
        fun spec(start: Long, end: Long, raw: Double): SegmentPlaybackSpec {
            val q = ticksPerBeat()
            val speed = (targetBpm / (raw * q)).toFloat().coerceIn(0.25f, 4f)
            return SegmentPlaybackSpec(
                start, end, raw, Math.scalb(raw, exponent), exponent, q,
                speed, if (pitchLock) 1f else speed
            )
        }
        if (!track.effectiveVariableTempo) {
            add(spec(0, track.durationMs, anchor))
            return@buildList
        }

        val anchorSpeed = targetBpm / (anchor * ticksPerBeat())
        val low = minOf(0.70, anchorSpeed * 0.85)
        val high = maxOf(1.52, minOf(1.95, anchorSpeed / 0.85))
        val segments = track.tempoSegments
        var first = 0
        while (first < segments.size) {
            var min = segments[first].bpm
            var max = min
            var end = first + 1
            while (end < segments.size) {
                val nextMin = minOf(min, segments[end].bpm)
                val nextMax = maxOf(max, segments[end].bpm)
                if (nextMax / nextMin > 1.06) break
                min = nextMin
                max = nextMax
                end++
            }
            val bpm = weightedMedian(segments.subList(first, end))
            if (abs(bpm - anchor) <= anchor * 0.06) {
                exponent = anchorExponent
            } else {
                while (targetBpm / (bpm * ticksPerBeat()) > high && ticksPerBeat() < 16.0) exponent++
                while (targetBpm / (bpm * ticksPerBeat()) < low && ticksPerBeat() > 0.125) exponent--
            }
            // If the octave limits would force Sonic to clamp, cadence takes priority.
            if ((targetBpm / (min * ticksPerBeat())).toFloat() >= 4f ||
                (targetBpm / (max * ticksPerBeat())).toFloat() <= 0.25f
            ) {
                exponent = normalizeBpm(bpm, targetBpm).second
            }
            for (i in first until end) {
                val segment = segments[i]
                add(spec(segment.startMs, segment.endMs, segment.bpm))
            }
            first = end
        }
        if (track.beatsMs.isNotEmpty() && size >= 2) alignCuts(track)
    }

    private val SegmentPlaybackSpec.rate get() = rawBpm * ticksPerRawBeat / 60_000.0
    private val SegmentPlaybackSpec.gridStep get() = minOf(1.0, ticksPerRawBeat)
    private fun SegmentPlaybackSpec.shift(track: Track) = if (track.halfBeatShift) ticksPerRawBeat / 2 else 0.0

    private fun Track.firstBeatIndex(segment: Int): Int {
        val index = beatsMs.binarySearch(tempoSegments[segment].startMs)
        return if (index >= 0) index else -index - 1
    }

    private fun Track.beatAnchor(segment: Int, first: Int = firstBeatIndex(segment)): Long? {
        val original = tempoSegments[segment]
        val b0 = beatsMs.getOrNull(first)?.takeIf { it < original.endMs } ?: return null
        val b1 = beatsMs.getOrNull(first + 1)
        // A stored grid can have its leading beat clamped to the analysis cut.
        return if (segment > 0 && b1 != null && b1 < original.endMs &&
            abs(b1 - b0 - 60_000.0 / original.bpm) > 2.0
        ) b1 else b0
    }

    private data class RunnerClock(var next: Double, var residual: Double = 0.0) {
        fun advance() {
            val pull = residual.coerceIn(-0.04, 0.04)
            next += 1.0 + pull
            residual -= pull
        }

        fun retarget(anchorDistance: Double, step: Double, shift: Double): Int {
            val phase = anchorDistance - next
            val error = phase - shift % step
            val wrapped = error - ceil(error / step - 0.5) * step
            residual = if (abs(wrapped) > 0.002) wrapped else 0.0
            return (phase + shift - wrapped).roundToLong().toInt()
        }
    }

    private fun MutableList<SegmentPlaybackSpec>.alignCuts(track: Track) {
        val beats = track.beatsMs
        val clock = RunnerClock(0.0)
        for (i in 0 until lastIndex) {
            val left = this[i]
            val right = this[i + 1]
            val cut = left.endMs
            if (cut <= beats.first()) continue
            val first = track.firstBeatIndex(i + 1)
            val a = beats[first - 1]
            val anchor = track.beatAnchor(i + 1, first)
            clock.next = if (left.startMs <= beats.first()) {
                left.shift(track) - (first - 1) * left.ticksPerRawBeat - (cut - a) * left.rate
            } else clock.next - (cut - left.startMs) * left.rate
            val start = if (anchor != null && a >= left.startMs && abs(left.rate - right.rate) > 1e-9) {
                val maxShift = (60_000.0 / left.rawBpm + 60_000.0 / right.rawBpm).toLong()
                val lo = maxOf(a + 1, left.startMs + 1, cut - maxShift)
                val hi = minOf(beats[first], right.endMs - 1, cut + maxShift)
                closestCut(left, right, anchor, right.shift(track), lo, hi, clock.copy())
            } else cut
            if (start != cut) {
                this[i] = left.copy(endMs = start)
                this[i + 1] = right.copy(startMs = start)
                clock.next -= (start - cut) * left.rate
            }
            while (clock.next < 0.0 && clock.residual != 0.0) clock.advance()
            if (clock.next < 0.0) clock.next += ceil(-clock.next)
            if (anchor != null) clock.retarget((anchor - start) * right.rate, right.gridStep, right.shift(track))
        }
    }

    private fun closestCut(
        left: SegmentPlaybackSpec, right: SegmentPlaybackSpec, anchor: Long, shift: Double,
        lo: Long, hi: Long, clock: RunnerClock
    ): Long {
        val cut = left.endMs
        val step = right.gridStep
        val slope = (left.rate - right.rate) / step
        var best: Long? = null
        var lower = lo
        // Between pending pulls the anchor phase is affine in the cut. Only integral levels lock.
        while (lower <= hi) {
            val upper = if (clock.residual == 0.0) hi else minOf(hi, floor(cut + clock.next / left.rate).toLong())
            val level = ((anchor - cut) * right.rate - clock.next - shift % step) / step
            val atLo = level + (lower - cut) * slope
            val atHi = level + (upper - cut) * slope
            val min = ceil(minOf(atLo, atHi))
            val max = floor(maxOf(atLo, atHi))
            if (lower <= upper && min <= max) {
                val n = level.roundToLong().toDouble().coerceIn(min, max)
                val candidate = (cut + (n - level) / slope).roundToLong().coerceIn(lower, upper)
                if (best == null || abs(candidate - cut) < abs(best - cut)) best = candidate
            }
            if (upper == hi) break
            lower = maxOf(lower, upper + 1)
            clock.advance()
        }
        return best ?: cut
    }

    private fun weightedMedian(regime: List<TempoSegment>): Double {
        var remaining = (regime.sumOf { it.endMs - it.startMs } + 1) / 2
        return regime.sortedBy { it.bpm }.first {
            remaining -= it.endMs - it.startMs
            remaining <= 0
        }.bpm
    }

    override fun buildMetronomeTicks(
        track: Track, targetBpm: Int, mode: SpeedMatchMode
    ): List<MetronomeTick> = ticks(track, mode, playbackSegments(track, targetBpm, mode, pitchLock = true))

    private fun fixedPhase(track: Track, anchor: Double): Double {
        val period = 60_000.0 / anchor
        var segment = 0
        val nearAnchor = track.beatsMs.filter { beat ->
            while (segment < track.tempoSegments.size && beat >= track.tempoSegments[segment].endMs) segment++
            val current = track.tempoSegments.getOrNull(segment)
            current != null && beat >= current.startMs && abs(current.bpm - anchor) <= anchor * 0.06
        }
        var x = 0.0
        var y = 0.0
        for (beat in nearAnchor.ifEmpty { track.beatsMs }) {
            val angle = 2 * PI * (beat % period) / period
            x += cos(angle)
            y += sin(angle)
        }
        val phase = atan2(y, x) * period / (2 * PI)
        val wrapped = if (phase < 0) phase + period else phase
        return if (wrapped >= period - 2.0) 0.0 else wrapped
    }

    private fun ticks(
        track: Track, mode: SpeedMatchMode, segments: List<SegmentPlaybackSpec>
    ): List<MetronomeTick> = buildList {
        val beats = track.beatsMs
        val lockPhase = track.effectiveVariableTempo && beats.isNotEmpty() && segments.size >= 2
        val shift = when {
            !track.halfBeatShift -> 0.0
            lockPhase -> segments.first().shift(track)
            mode == SpeedMatchMode.MATCH_90 -> 1.0
            else -> 0.5
        }
        var index = 0
        val clock = RunnerClock(shift)
        var primaryOrigin = 0
        var q = segments.first().ticksPerRawBeat
        var segmentIndex = 0
        var activeSegment = 0

        // Carry distance to the next runner tick, not a fraction of the old song beat.
        fun interval(start: Double, stop: Double, segment: SegmentPlaybackSpec, count: Double, last: Boolean = false) {
            if (activeSegment != segmentIndex) {
                activeSegment = segmentIndex
                if (q != segment.ticksPerRawBeat) {
                    q = segment.ticksPerRawBeat
                    primaryOrigin = index
                }
                val anchor = if (lockPhase) track.beatAnchor(segmentIndex) else null
                if (anchor != null) {
                    primaryOrigin = index + clock.retarget(
                        (anchor - start) * segment.rate, segment.gridStep, segment.shift(track)
                    )
                }
            }
            val end = if (last) count + shift else count
            while (clock.next < end) {
                val ms = start + (stop - start) * clock.next / count
                val us = (ms * 1000).roundToLong() + track.beatOffsetMs * 1000L
                val primary = q <= 1.0 || (index - primaryOrigin) % q.toInt() == 0
                if (us >= 0) add(MetronomeTick(us, primary, index))
                index++
                clock.advance()
            }
            clock.next -= count
        }

        val useFixedPhase = track.isVariableTempo && track.disableVariableTempo
        var start = when {
            beats.isEmpty() -> 0.0
            useFixedPhase -> fixedPhase(track, segments.first().rawBpm)
            else -> beats.first().toDouble()
        }
        fun integrateUntil(end: Double) {
            while (start < end) {
                val segment = segments[segmentIndex]
                val cut = if (segmentIndex == segments.lastIndex) end else minOf(end, segment.endMs.toDouble())
                val count = (cut - start) * segment.rawBpm * segment.ticksPerRawBeat / 60_000
                interval(start, cut, segment, count)
                start = cut
                if (cut < end) segmentIndex++
            }
        }
        if (beats.isEmpty() || useFixedPhase) {
            integrateUntil(track.durationMs.toDouble())
            return@buildList
        }
        beats.forEachIndexed { i, beat ->
            while (segmentIndex < segments.lastIndex && segments[segmentIndex].endMs <= beat) segmentIndex++
            val segment = segments[segmentIndex]
            val end = beats.getOrNull(i + 1)
            val period = 60_000.0 / segment.rawBpm
            val afterCut = segmentIndex > 0 && (beats.getOrNull(i - 1) ?: beat) <= segment.startMs
            val reachesCut = end != null && segmentIndex < segments.lastIndex && segment.endMs <= end
            // Once a cut leaves fractional phase, rounded or clamped beat intervals must not overwrite it.
            val offGrid = afterCut && (track.beatAnchor(segmentIndex) != segment.startMs ||
                (clock.next - segment.shift(track)) % segment.gridStep != 0.0)
            if (lockPhase && (offGrid || end == null)) {
                integrateUntil(track.durationMs.toDouble())
                return@buildList
            } else if (end != null && (reachesCut || afterCut && abs(end - beat - period) > 1.0)) {
                integrateUntil(end.toDouble())
            } else {
                val predicted = start + period
                val stop = when {
                    end == null -> beats.getOrNull(i - 1)?.let { start + (beat - it) } ?: predicted
                    // A mid-beat cut leaves fractional phase; don't add millisecond measurement rounding.
                    clock.next % minOf(segment.ticksPerRawBeat, 0.5) != 0.0 && predicted.roundToLong() == end -> predicted
                    else -> end.toDouble()
                }
                interval(start, stop, segment, segment.ticksPerRawBeat, end == null)
                start = stop
            }
        }
    }
}
