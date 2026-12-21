package com.pacebeat.app.domain.bpm

import com.pacebeat.app.domain.contract.BpmMatchCalculator
import com.pacebeat.app.domain.model.BpmMatchComputation
import com.pacebeat.app.domain.model.DefaultSpeedStrategy
import com.pacebeat.app.domain.model.MetronomeTick
import com.pacebeat.app.domain.model.SpeedMatchMode
import com.pacebeat.app.domain.model.Track
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.roundToLong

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

    private fun Track.localBpm(positionMs: Long): Double? {
        if (effectiveVariableTempo) {
            val index = tempoSegments.binarySearchBy(positionMs) { it.startMs }
            return tempoSegments[if (index >= 0) index else (-index - 2).coerceAtLeast(0)].bpm
        }
        return detectedBpm
    }

    override fun bpmAtPosition(track: Track, positionMs: Long) = track.localBpm(positionMs) ?: 180.0

    override fun computeMatchForTrack(
        track: Track, targetBpm: Int, strategy: DefaultSpeedStrategy,
        pitchLock: Boolean, positionMs: Long
    ): BpmMatchComputation {
        val bpm = track.localBpm(positionMs) ?: targetBpm.toDouble()
        val anchor = track.detectedBpm
        val mode = track.preferredMatchMode ?: resolveDefaultMode(anchor ?: bpm, targetBpm, strategy)
        if (track.effectiveVariableTempo && anchor != null) {
            return computeMatchWithLockedOctave(bpm, anchor, targetBpm, mode, pitchLock)
        }
        return computeMatch(bpm, targetBpm, mode, pitchLock)
    }

    override fun buildMetronomeTicks(
        track: Track, targetBpm: Int, mode: SpeedMatchMode
    ): List<MetronomeTick> = buildList {
        val raw = track.detectedBpm?.takeIf { it > 0 && it.isFinite() } ?: targetBpm.toDouble()
        val beats = track.beatsMs
        val stride = if (mode == SpeedMatchMode.MATCH_90) 0.5 else 1.0
        val shift = if (track.halfBeatShift) 0.5 else 0.0
        var index = 0
        var next = shift

        // Carry fractional beats through segment boundaries without accumulating rounded beat times.
        fun interval(start: Double, length: Double, phase: Double, last: Boolean) {
            val end = if (last) phase + shift else phase
            while (next < end) {
                val ms = start + length * next / phase
                val us = (ms * 1000).roundToLong() + track.beatOffsetMs * 1000L
                val primary = mode == SpeedMatchMode.MATCH_180 || index % 2 == 0
                if (us >= 0) add(MetronomeTick(us, primary, index))
                index++
                next += stride
            }
            next -= phase
        }
        val (normalized, exponent) = normalizeBpm(raw, targetBpm)
        val scale = Math.scalb(1.0, exponent)
        val first = beats.firstOrNull() ?: 0L
        if (track.effectiveVariableTempo && beats.isEmpty()) {
            for (segment in track.tempoSegments) {
                val start = maxOf(first, segment.startMs)
                val length = (segment.endMs - start).toDouble()
                val subNorm = segment.bpm * scale
                if (length > 0) interval(start.toDouble(), length, length * subNorm / 60_000, false)
            }
        } else if (beats.isEmpty() || track.disableVariableTempo) {
            val length = 60_000.0 / if (track.disableVariableTempo) raw * scale else normalized
            val count = ceil((track.durationMs - first) / length).toInt().coerceAtLeast(0)
            repeat(count) { interval(first + it * length, length, 1.0, it == count - 1) }
        } else {
            val segments = if (track.effectiveVariableTempo) track.tempoSegments else emptyList()
            var segment = 0
            var start = first.toDouble()
            beats.forEachIndexed { i, beat ->
                while (segment < segments.lastIndex && segments[segment].endMs <= beat) segment++
                val end = beats.getOrNull(i + 1)
                if (end != null && segment < segments.lastIndex && segments[segment].endMs < end) {
                    while (start < end) {
                        val current = segments[segment]
                        val cut = if (segment == segments.lastIndex) end else minOf(current.endMs, end)
                        val length = cut - start
                        interval(start, length, length * current.bpm * scale / 60_000, false)
                        start = cut.toDouble()
                        if (cut < end) segment++
                    }
                    return@forEachIndexed
                }
                if (segments.isNotEmpty()) {
                    val period = 60_000 / segments[segment].bpm
                    // After a mid-beat cut, avoid adding millisecond rounding jitter to fractional ticks.
                    val predicted = start + period
                    val stop = when {
                        end == null -> predicted
                        next % minOf(scale, 0.5) != 0.0 && predicted.roundToLong() == end -> predicted
                        else -> end.toDouble()
                    }
                    interval(start, stop - start, scale, end == null)
                    start = stop
                    return@forEachIndexed
                }
                val length = beats.getOrNull(i + 1)?.let { (it - beat).toDouble() }
                    ?: beats.getOrNull(i - 1)?.let { (beat - it).toDouble() }
                    ?: (60_000.0 * scale / normalized)
                interval(beat.toDouble(), length, scale, i == beats.lastIndex)
            }
        }
    }
}
