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
        val desired = if (mode == SpeedMatchMode.MATCH_180) targetBpm.toDouble() else targetBpm / 2.0
        val speed = (desired / bpm).toFloat().coerceIn(0.25f, 4f)
        return BpmMatchComputation(
            rawBpm, bpm, exponent, mode, speed, if (pitchLock) 1f else speed, targetBpm
        )
    }

    private fun Track.localBpm(positionMs: Long): Double? {
        if (isVariableTempo && tempoSegments.isNotEmpty()) {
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
        val mode = track.preferredMatchMode ?: resolveDefaultMode(bpm, targetBpm, strategy)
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

        // Carry the remaining fraction of a normalized beat across changes in octave.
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
        if (beats.isEmpty()) {
            val length = 60_000.0 / normalizeBpm(raw, targetBpm).first
            val count = ceil(track.durationMs / length).toInt().coerceAtLeast(0)
            repeat(count) { interval(it * length, length, 1.0, it == count - 1) }
        } else {
            val segments = if (track.isVariableTempo) track.tempoSegments else emptyList()
            beats.forEachIndexed { i, beat ->
                val beatStart = beat.toDouble()
                val nextBeat = beats.getOrNull(i + 1)?.toDouble()
                val last = i == beats.lastIndex
                if (nextBeat == null || segments.size < 2) {
                    val bpm = track.localBpm(beat) ?: raw
                    val (normalized, exponent) = normalizeBpm(bpm, targetBpm)
                    val phase = Math.scalb(1.0, exponent)
                    val length = nextBeat?.let { it - beatStart }
                        ?: beats.getOrNull(i - 1)?.let { (beat - it).toDouble() }
                        ?: (60_000.0 * phase / normalized)
                    interval(beatStart, length, phase, last)
                } else {
                    val cuts = segments.asSequence()
                        .map { it.endMs.toDouble() }
                        .filter { it > beatStart && it < nextBeat }
                        .toList()
                    if (cuts.isEmpty()) {
                        val bpm = track.localBpm(beat) ?: raw
                        val (_, exponent) = normalizeBpm(bpm, targetBpm)
                        interval(beatStart, nextBeat - beatStart, Math.scalb(1.0, exponent), false)
                    } else {
                        var cursor = beatStart
                        for (cut in cuts + nextBeat) {
                            val subLen = cut - cursor
                            val samplePos = ((cursor + cut) * 0.5).toLong()
                            val subBpm = track.localBpm(samplePos) ?: raw
                            val (subNorm, _) = normalizeBpm(subBpm, targetBpm)
                            val subPhase = subLen * subNorm / 60_000.0
                            if (subPhase > 0.0) interval(cursor, subLen, subPhase, false)
                            cursor = cut
                        }
                    }
                }
            }
        }
    }
}
