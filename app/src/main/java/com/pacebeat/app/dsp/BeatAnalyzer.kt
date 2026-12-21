package com.pacebeat.app.dsp

import com.pacebeat.app.domain.model.BeatAnalysisResult
import com.pacebeat.app.domain.model.TempoSegment
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

class BeatAnalyzer {
    private companion object {
        const val WINDOW = 1024
        const val THRESHOLD = 2.5
    }

    fun analyzePcm(samples: FloatArray, sampleRate: Int): BeatAnalysisResult =
        StreamingSession(sampleRate).apply { append(samples) }.finish()

    private fun analyzeOnsets(onset: FloatArray, fps: Double, duration: Long): BeatAnalysisResult {
        val global = tempo(onset, fps, 0, onset.size)
        if (global == null) return steady(duration, 120.0, 0.0, 0.0)

        val width = (8 * fps).roundToInt()
        val step = (2 * fps).roundToInt()
        val local = (0..onset.size - width step step).map { start ->
            tempo(onset, fps, start, start + width) ?: global
        }
        val smooth = local.indices.map { i ->
            if (i == 0 || i == local.lastIndex) local[i]
            else local.subList(i - 1, i + 2).sorted()[1]
        }
        val mean = if (smooth.isEmpty()) global else smooth.average()
        val variance = if (smooth.isEmpty()) 0.0 else
            100 * sqrt(smooth.sumOf { (it - mean) * (it - mean) } / smooth.size) / mean
        if (variance < THRESHOLD) {
            val period = 60 * fps / global
            val phase = phase(onset, period)
            return steady(duration, global, phase * 1000 / fps, variance)
        }
        val coarseSegments = segments(smooth, duration, fps, width, step, global)
        val initialBeats = track(onset, fps, coarseSegments, duration)
        val refinedSegments = refineSegments(coarseSegments, initialBeats, onset, fps)
        val beats = if (refinedSegments != coarseSegments) {
            track(onset, fps, refinedSegments, duration)
        } else {
            initialBeats
        }
        val finalSegments = refineBoundaries(refinedSegments, beats)
        val bpm = finalSegments.sumOf { (it.endMs - it.startMs) * it.bpm } / duration
        return BeatAnalysisResult(bpm, beats, finalSegments, true, variance, duration)
    }

    inner class StreamingSession(private val sampleRate: Int) {
        init {
            require(sampleRate > 0)
        }

        private val hop = (sampleRate * 256.0 / 22050).roundToInt().coerceIn(1, WINDOW / 2)
        private val fft = Fft(WINDOW)
        private val hann = fft.hann()
        private val real = DoubleArray(WINDOW)
        private val imaginary = DoubleArray(WINDOW)
        private val previous = DoubleArray(WINDOW / 2)
        private val frame = FloatArray(WINDOW)
        // Positive flux peaks on the rising flank, before the window center reaches the attack.
        private var filled = WINDOW * 3 / 4
        private var sampleCount = 0L
        private var strength = FloatArray(4096)
        private var frames = 0

        fun append(samples: FloatArray, count: Int = samples.size) {
            require(count in 0..samples.size)
            sampleCount += count
            var offset = 0
            while (offset < count) {
                val length = minOf(count - offset, WINDOW - filled)
                samples.copyInto(frame, filled, offset, offset + length)
                filled += length
                offset += length
                if (filled == WINDOW) emitFrame()
            }
        }

        private fun emitFrame() {
            for (i in real.indices) real[i] = hann[i] * frame[i]
            imaginary.fill(0.0)
            fft.transform(real, imaginary)
            var flux = 0.0
            for (k in 1 until previous.size) {
                val magnitude = ln1p(sqrt(real[k] * real[k] + imaginary[k] * imaginary[k]))
                flux += (magnitude - previous[k]).coerceAtLeast(0.0)
                previous[k] = magnitude
            }
            if (frames == strength.size) strength = strength.copyOf(frames + frames / 2)
            strength[frames++] = flux.toFloat()
            frame.copyInto(frame, 0, hop)
            filled = WINDOW - hop
        }

        fun finish(): BeatAnalysisResult {
            val duration = (sampleCount * 1000.0 / sampleRate).roundToLong()
            if (duration < 1000) return steady(duration, 120.0, 0.0, 0.0)
            while (frames.toLong() * hop < sampleCount) {
                frame.fill(0f, filled)
                emitFrame()
            }
            strength = strength.copyOf(frames)
            val baseline = strength.average()
            val peak = strength.max() - baseline
            if (peak <= 0) return steady(duration, 120.0, 0.0, 0.0)
            for (i in strength.indices) {
                strength[i] = ((strength[i] - baseline) / peak).coerceAtLeast(0.0).toFloat()
            }
            return analyzeOnsets(strength, sampleRate.toDouble() / hop, duration)
        }
    }

    private fun tempo(signal: FloatArray, fps: Double, start: Int, end: Int): Double? {
        val first = (fps * 60 / 200).roundToInt().coerceAtLeast(1)
        val last = minOf(fps.roundToInt(), (end - start) / 2)
        if (last < first) return null
        val correlation = DoubleArray(minOf(end - start, last * 4 + 3))
        for (lag in maxOf(1, first - 2) until correlation.size) {
            var sum = 0.0
            for (i in start until end - lag) sum += signal[i] * signal[i + lag]
            correlation[lag] = sum
        }
        var best = 0.0
        var period = 0.0
        // Fractional spacing prevents integer-lag rounding errors from favoring half time.
        for (quarter in first * 4..last * 4) {
            val lag = quarter / 4.0
            var score = 0.0
            for (multiple in 1..4) {
                val center = (lag * multiple).roundToInt()
                if (center + 2 >= correlation.size) break
                for (i in maxOf(1, center - 2)..center + 2) {
                    score += correlation[i] * (1.0 - 0.1 * abs(i - lag * multiple)) / multiple
                }
            }
            score *= 1 - 0.12 * abs(ln(120 * lag / (60 * fps)))
            if (score > best) {
                best = score
                period = lag
            }
        }
        if (best == 0.0) return null

        // Fit the spacing of correlation peaks over progressively longer baselines.
        var numerator = 0.0
        var denominator = 0.0
        var multiple = 1
        while (multiple * period < (end - start) * 0.75) {
            val center = (multiple * period).roundToInt()
            var weight = 0.0
            var moment = 0.0
            for (lag in maxOf(1, center - 2)..center + 2) {
                var value = 0.0
                if (lag < correlation.size) value = correlation[lag]
                else for (i in start until end - lag) value += signal[i] * signal[i + lag]
                weight += value
                moment += value * lag
            }
            numerator += multiple * moment
            denominator += multiple.toDouble() * multiple * weight
            if (denominator > 0) period = (numerator / denominator).coerceIn(first.toDouble(), last.toDouble())
            multiple += maxOf(1, multiple / 4)
        }
        val bpm = 60 * fps / period
        val nearest = bpm.roundToInt().toDouble()
        // Stabilize whole-BPM estimates only if rounding moves the final beat less than half a frame.
        val drift = abs(bpm - nearest) * (end - start) / bpm
        return if (drift < 0.5) nearest else bpm
    }

    private fun phase(signal: FloatArray, period: Double): Double {
        val bins = period.roundToInt()
        val folded = DoubleArray(bins)
        for (i in signal.indices) folded[(i / period * bins).roundToInt() % bins] += signal[i]
        val best = folded.indices.maxBy { i ->
            folded[i] + (folded[(i + 1) % bins] + folded[(i + bins - 1) % bins]) / 2
        }
        return if (best == bins - 1) 0.0 else best * period / bins
    }

    private fun steady(duration: Long, bpm: Double, phase: Double, variance: Double): BeatAnalysisResult {
        val count = ceil((duration - phase) * bpm / 60_000).toInt().coerceAtLeast(0)
        val beats = List(count) { (phase + it * 60_000.0 / bpm).roundToLong() }
        return BeatAnalysisResult(bpm, beats, listOf(TempoSegment(0, duration, bpm)), false, variance, duration)
    }

    private fun segments(
        bpms: List<Double>, duration: Long, fps: Double, width: Int, step: Int, global: Double
    ): List<TempoSegment> = buildList {
        var start = 0L
        var sum = 0.0
        var count = 0
        for ((i, bpm) in bpms.withIndex()) {
            val current = if (count > 0) sum / count else bpm
            val change = bpm - current
            val nextChange = (bpms.getOrNull(i + 1) ?: current) - current
            if (count >= 2 && change * nextChange > 0 &&
                minOf(abs(change), abs(nextChange)) * 100 >= THRESHOLD * current
            ) {
                val boundary = ((width / 2 + (i - 0.5) * step) * 1000 / fps).roundToLong()
                add(TempoSegment(start, boundary, current))
                start = boundary
                sum = 0.0
                count = 0
            }
            sum += bpm
            count++
        }
        add(TempoSegment(start, duration, if (count > 0) sum / count else global))
    }

    private fun refineSegments(
        coarse: List<TempoSegment>, beats: List<Long>, onset: FloatArray, fps: Double
    ): List<TempoSegment> {
        val snapped = refineBoundaries(coarse, beats)
        if (snapped.size < 2) return snapped
        return snapped.map { seg ->
            val sFrame = (seg.startMs * fps / 1000.0).roundToInt().coerceIn(0, onset.size)
            val eFrame = (seg.endMs * fps / 1000.0).roundToInt().coerceIn(sFrame, onset.size)
            val refinedBpm = tempo(onset, fps, sFrame, eFrame)
            if (refinedBpm != null && abs(refinedBpm - seg.bpm) / seg.bpm < 0.15) {
                seg.copy(bpm = refinedBpm)
            } else {
                seg
            }
        }
    }

    private fun refineBoundaries(
        segments: List<TempoSegment>, beats: List<Long>
    ): List<TempoSegment> {
        if (segments.size < 2 || beats.size < 4) return segments
        val mutable = segments.toMutableList()
        for (s in 0 until mutable.lastIndex) {
            val left = mutable[s]
            val right = mutable[s + 1]
            val pLeft = 60_000.0 / left.bpm
            val pRight = 60_000.0 / right.bpm
            val coarse = left.endMs
            val minMs = maxOf(left.startMs + 1_000L, coarse - 6_000L)
            val maxMs = minOf(right.endMs - 1_000L, coarse + 6_000L)
            val lo = beats.indexOfFirst { it >= minMs }.takeIf { it >= 0 } ?: continue
            val hi = beats.indexOfLast { it <= maxMs }.takeIf { it > lo + 1 } ?: continue
            var bestIdx = -1
            var bestCost = Double.POSITIVE_INFINITY
            for (k in (lo + 1) until hi) {
                var cost = 0.0
                for (j in lo until hi) {
                    val ibi = (beats[j + 1] - beats[j]).toDouble()
                    val target = if (j < k) pLeft else pRight
                    val err = ibi - target
                    cost += err * err
                }
                if (cost < bestCost) {
                    bestCost = cost
                    bestIdx = k
                }
            }
            if (bestIdx > 0) {
                val boundary = beats[bestIdx].coerceIn(left.startMs + 1L, right.endMs - 1L)
                mutable[s] = left.copy(endMs = boundary)
                mutable[s + 1] = right.copy(startMs = boundary)
            }
        }
        return mutable
    }

    private fun track(
        signal: FloatArray, fps: Double, segments: List<TempoSegment>, duration: Long
    ): List<Long> {
        val scores = DoubleArray(signal.size)
        val previous = IntArray(signal.size) { -1 }
        var segment = 0
        for (i in signal.indices) {
            if (segment < segments.lastIndex && i * 1000 / fps >= segments[segment].endMs) segment++
            val period = 60 * fps / segments[segment].bpm
            var best = 0.0
            for (lag in maxOf(1, (period * 0.5).toInt())..minOf(i, (period * 2).toInt())) {
                val error = ln(lag / period)
                val candidate = scores[i - lag] - 8 * error * error
                if (candidate > best) {
                    best = candidate
                    previous[i] = i - lag
                }
            }
            scores[i] = best + signal[i]
        }
        var i = scores.indices.maxBy { scores[it] }
        val beats = mutableListOf<Long>()
        while (i >= 0) {
            val ms = (i * 1000 / fps).roundToLong()
            if (ms < duration) beats.add(ms)
            i = previous[i]
        }
        beats.reverse()
        return beats
    }
}
