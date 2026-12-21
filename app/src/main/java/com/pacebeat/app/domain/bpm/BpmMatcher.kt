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
import kotlin.math.cos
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

    private fun Track.segmentIndex(positionMs: Long): Int {
        if (!effectiveVariableTempo) return 0
        val index = tempoSegments.binarySearchBy(positionMs) { it.startMs }
        return if (index >= 0) index else (-index - 2).coerceAtLeast(0)
    }

    override fun bpmAtPosition(track: Track, positionMs: Long) =
        if (track.effectiveVariableTempo) track.tempoSegments[track.segmentIndex(positionMs)].bpm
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
        val segment = playbackSegments(track, targetBpm, mode, pitchLock)[track.segmentIndex(positionMs)]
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

        val low = minOf(0.70, targetBpm / (anchor * ticksPerBeat()) * 0.85)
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
                while (targetBpm / (bpm * ticksPerBeat()) > 1.52 && ticksPerBeat() < 16.0) exponent++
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
        val shift = if (!track.halfBeatShift) 0.0 else if (mode == SpeedMatchMode.MATCH_90) 1.0 else 0.5
        var index = 0
        var next = shift
        var primaryOrigin = 0
        var q = segments.first().ticksPerRawBeat

        // Carry distance to the next runner tick, not a fraction of the old song beat.
        fun interval(start: Double, stop: Double, segment: SegmentPlaybackSpec, count: Double, last: Boolean = false) {
            if (q != segment.ticksPerRawBeat) {
                q = segment.ticksPerRawBeat
                primaryOrigin = index
            }
            val end = if (last) count + shift else count
            while (next < end) {
                val ms = start + (stop - start) * next / count
                val us = (ms * 1000).roundToLong() + track.beatOffsetMs * 1000L
                val primary = q <= 1.0 || (index - primaryOrigin) % q.toInt() == 0
                if (us >= 0) add(MetronomeTick(us, primary, index))
                index++
                next++
            }
            next -= count
        }

        var segmentIndex = 0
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
            // A phase reset can truncate either side of a cut. Two rounded timestamps differ by up to 1 ms.
            val afterCut = segmentIndex > 0 && (beats.getOrNull(i - 1) ?: beat) <= segment.startMs
            val reachesCut = end != null && segmentIndex < segments.lastIndex && segment.endMs <= end
            if (track.effectiveVariableTempo && end == null) {
                integrateUntil(track.durationMs.toDouble())
            } else if (end != null && (reachesCut || afterCut && abs(end - beat - period) > 1.0)) {
                integrateUntil(end.toDouble())
            } else {
                val predicted = start + period
                val stop = when {
                    end == null -> beats.getOrNull(i - 1)?.let { start + (beat - it) } ?: predicted
                    // A mid-beat cut leaves fractional phase; don't add millisecond measurement rounding.
                    next % minOf(segment.ticksPerRawBeat, 0.5) != 0.0 && predicted.roundToLong() == end -> predicted
                    else -> end.toDouble()
                }
                interval(start, stop, segment, segment.ticksPerRawBeat, end == null)
                start = stop
            }
        }
    }
}
