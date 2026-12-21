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
        const val THRESHOLD = 0.025
        const val OCTAVE_TOLERANCE = 0.03
        const val STEP_SECONDS = 2
        const val MIN_SEGMENT_MS = 9_000L
    }

    private data class Peak(val bpm: Double, val score: Double)

    fun analyzePcm(samples: FloatArray, sampleRate: Int): BeatAnalysisResult =
        StreamingSession(sampleRate).apply { append(samples) }.finish()

    private fun analyzeOnsets(onset: FloatArray, fps: Double, duration: Long): BeatAnalysisResult {
        val width = (8 * fps).roundToInt()
        val step = (STEP_SECONDS * fps).roundToInt()
        val starts = (0..onset.size - width step step).toList()
        val energy = starts.map { start ->
            (start until start + width).sumOf { onset[it].toDouble() } / width
        }
        val sorted = energy.sorted()
        val median = if (sorted.isEmpty()) 0.0 else
            (sorted[sorted.lastIndex / 2] + sorted[sorted.size / 2]) / 2
        val windows = starts.mapIndexedNotNull { i, start ->
            if (energy[i] <= 0 || energy[i] < 0.35 * median) return@mapIndexedNotNull null
            val peaks = tempo(onset, fps, start, start + width)
            if (peaks.isEmpty()) null else TempoWindow((start + width / 2) * 1000.0 / fps, peaks)
        }
        val coarse = if (windows.isEmpty()) {
            val bpm = tempo(onset, fps, 0, onset.size).firstOrNull()?.bpm
                ?: return steady(duration, 120.0, 0.0, 0.0)
            listOf(TempoSegment(0, duration, bpm))
        } else segments(windows, duration)
        val refined = refineSegments(coarse, onset, fps)
        val snapped = refineBoundaries(refined, onset, fps)
        val final = consolidate(snapped, onset, fps)
        val mean = final.sumOf { it.length * it.bpm } / duration
        val variance = sqrt(final.sumOf { it.length * (it.bpm - mean) * (it.bpm - mean) } / duration) / mean
        val bpm = dominantTempo(final)
        if (final.size == 1 || variance < THRESHOLD) {
            val fixed = if (final.size == 1) bpm else measure(TempoSegment(0, duration, bpm), onset, fps).bpm
            return steady(duration, fixed, phase(onset, 60 * fps / fixed) * 1000 / fps, 100 * variance)
        }
        return BeatAnalysisResult(bpm, track(onset, fps, final), final, true, 100 * variance, duration)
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
        private val weights = DoubleArray(previous.size) { k ->
            when (k * sampleRate.toDouble() / WINDOW) {
                in 30.0..<180.0 -> 2.2
                in 180.0..<600.0 -> 1.3
                in 600.0..<3500.0 -> 0.5
                in 3500.0..9000.0 -> 0.7
                else -> 0.0
            }
        }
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
                flux += weights[k] * (magnitude - previous[k]).coerceAtLeast(0.0)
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
            val fps = sampleRate.toDouble() / hop
            val radius = (0.175 * fps).roundToInt()
            val onset = FloatArray(frames)
            var sum = 0.0
            var left = 0
            var right = 0
            for (i in onset.indices) {
                while (right < minOf(frames, i + radius + 1)) sum += strength[right++]
                while (left < i - radius) sum -= strength[left++]
                onset[i] = (strength[i] - sum / (right - left)).coerceAtLeast(0.0).toFloat()
            }
            val peak = onset.max()
            if (peak <= 0) return steady(duration, 120.0, 0.0, 0.0)
            for (i in onset.indices) onset[i] /= peak
            return analyzeOnsets(onset, fps, duration)
        }
    }

    private fun tempo(
        signal: FloatArray, fps: Double, start: Int, end: Int, anchor: Double? = null
    ): List<Peak> {
        val first = (fps * 60 / 200).roundToInt().coerceAtLeast(1)
        val last = minOf(fps.roundToInt(), (end - start) / 2)
        if (last < first) return emptyList()
        val correlation = DoubleArray(minOf(end - start, last * 4 + 3))
        for (lag in maxOf(1, first - 2) until correlation.size) {
            var sum = 0.0
            for (i in start until end - lag) sum += signal[i] * signal[i + lag]
            correlation[lag] = sum
        }
        val scores = DoubleArray(last * 4 + 2)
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
            scores[quarter] = score * (1 - 0.12 * abs(ln(120 * lag / (60 * fps))))
        }
        val maxima = (first * 4..last * 4).filter { i ->
            scores[i] > scores[i - 1] && scores[i] >= scores[i + 1]
        }.sortedByDescending { scores[it] }
        val peaks = mutableListOf<Peak>()
        for (i in maxima) {
            val bpm = 240 * fps / i
            if (peaks.any { near(it.bpm, bpm) }) continue
            if (anchor != null && !sameFamily(bpm, anchor)) continue
            val refined = if (anchor == null) bpm else {
                fitTempo(signal, fps, start, end, correlation, i / 4.0, first, last)
            }
            peaks.add(Peak(refined, scores[i] / scores[maxima.first()]))
        }
        return peaks
    }

    private fun fitTempo(
        signal: FloatArray, fps: Double, start: Int, end: Int, correlation: DoubleArray,
        lagEstimate: Double, first: Int, last: Int
    ): Double {
        var period = lagEstimate
        val peak = period.roundToInt()
        if (peak in 1 until correlation.lastIndex) {
            period = peak + peakOffset(correlation[peak - 1], correlation[peak], correlation[peak + 1])
        }
        // Fit the spacing of correlation peaks over progressively longer baselines.
        var numerator = 0.0
        var denominator = 0.0
        var multiple = 1
        val baseline = minOf((end - start) * 0.75, 24.0 * fps)
        while (multiple * period < baseline) {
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
            numerator += if (multiple == 1) period * weight else multiple * moment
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

    private fun peakOffset(left: Double, center: Double, right: Double): Double {
        val curvature = 2 * center - left - right
        return if (curvature <= 0) 0.0 else ((right - left) / (2 * curvature)).coerceIn(-0.5, 0.5)
    }

    private fun foldedPulse(signal: FloatArray, period: Double, start: Int, end: Int): DoubleArray {
        val bins = period.roundToInt()
        val folded = DoubleArray(bins)
        for (i in start until end) folded[(i / period * bins).roundToInt() % bins] += signal[i]
        return DoubleArray(bins) { i ->
            folded[i] + (folded[(i + 1) % bins] + folded[(i + bins - 1) % bins]) / 2
        }
    }

    private fun phase(signal: FloatArray, period: Double, start: Int = 0, end: Int = signal.size): Double {
        val scores = foldedPulse(signal, period, start, end)
        val bins = scores.size
        val best = scores.indices.maxBy { scores[it] }
        val offset = peakOffset(scores[(best + bins - 1) % bins], scores[best], scores[(best + 1) % bins])
        return if (best == bins - 1) 0.0 else (best + offset).coerceAtLeast(0.0) * period / bins
    }

    private fun steady(duration: Long, bpm: Double, phase: Double, variance: Double): BeatAnalysisResult {
        val count = ceil((duration - phase) * bpm / 60_000).toInt().coerceAtLeast(0)
        val beats = List(count) { (phase + it * 60_000.0 / bpm).roundToLong() }
        return BeatAnalysisResult(bpm, beats, listOf(TempoSegment(0, duration, bpm)), false, variance, duration)
    }

    private fun near(a: Double, b: Double, tolerance: Double = THRESHOLD) =
        abs(a - b) <= tolerance * minOf(a, b)

    private fun sameFamily(a: Double, b: Double) =
        near(a, b) || near(minOf(a, b) * 2, maxOf(a, b), OCTAVE_TOLERANCE)

    private data class TempoWindow(val centerMs: Double, val peaks: List<Peak>)

    private fun segments(windows: List<TempoWindow>, duration: Long): List<TempoSegment> {
        val families = mutableListOf<Double>()
        for (peak in windows.flatMap { it.peaks }.sortedByDescending { it.score }) {
            if (families.none { sameFamily(it, peak.bpm) }) families.add(peak.bpm)
        }
        // Each second at one third of the winning pulse contributes one second of loss.
        val switchCost = Array(families.size) { i ->
            DoubleArray(families.size) { j ->
                val ratio = maxOf(families[i], families[j]) / minOf(families[i], families[j])
                when {
                    i == j -> 0.0
                    near(ratio, 4.0 / 3) || near(ratio, 1.5) -> 6.0
                    else -> 4.0
                }
            }
        }
        val previous = Array(windows.size) { IntArray(families.size) }
        var scores = DoubleArray(families.size)
        for ((i, window) in windows.withIndex()) {
            scores = DoubleArray(families.size) { state ->
                val from = families.indices.maxBy { scores[it] - switchCost[it][state] }
                previous[i][state] = from
                // A third subharmonic of the winner (e.g. 60 under 180) also fits the old octave.
                val support = window.peaks.firstOrNull {
                    sameFamily(it.bpm, families[state]) && !near(it.bpm * 3, window.peaks.first().bpm)
                }?.score ?: 0.0
                // Normalize by the two pulses' mean so a collapse costs more without amplifying near ties.
                val relativeLoss = 2 * (1 - support) / (1 + support)
                scores[from] - switchCost[from][state] - STEP_SECONDS * relativeLoss
            }
        }
        val result = mutableListOf<TempoSegment>()
        var state = families.indices.maxBy { scores[it] }
        var end = duration
        for (i in windows.lastIndex downTo 1) {
            val from = previous[i][state]
            if (from == state) continue
            val boundary = ((windows[i - 1].centerMs + windows[i].centerMs) / 2).roundToLong()
            result.add(TempoSegment(boundary, end, families[state]))
            state = from
            end = boundary
        }
        result.add(TempoSegment(0, end, families[state]))
        return result.asReversed()
    }

    private fun refineSegments(
        coarse: List<TempoSegment>, onset: FloatArray, fps: Double
    ): List<TempoSegment> {
        val refined = coarse.map { measure(it, onset, fps) }
        return refined.mapIndexed { i, seg ->
            // A sparse half-time pulse can still describe a small change in the neighboring grid.
            val doubled = seg.bpm * 2
            if (seg.bpm < 120 / sqrt(2.0) && listOfNotNull(refined.getOrNull(i - 1), refined.getOrNull(i + 1))
                    .any { near(it.bpm, doubled, 0.06) }
            ) seg.copy(bpm = doubled) else seg
        }
    }

    private fun measure(segment: TempoSegment, onset: FloatArray, fps: Double): TempoSegment {
        val start = (segment.startMs * fps / 1000).roundToInt()
        val end = (segment.endMs * fps / 1000).roundToInt().coerceAtMost(onset.size)
        val peaks = tempo(onset, fps, start, end, segment.bpm)
        val best = peaks.firstOrNull() ?: return segment
        val other = peaks.firstOrNull {
            it.score >= 0.8 * best.score && !near(it.bpm, best.bpm) && sameFamily(it.bpm, best.bpm)
        } ?: return segment.copy(bpm = best.bpm)
        val fast = maxOf(best.bpm, other.bpm)
        val slow = minOf(best.bpm, other.bpm)
        // Comparable combs are common at double time. Check whether every other pulse is weaker.
        val accents = foldedPulse(onset, 120 * fps / fast, start, end)
        val strong = accents.indices.maxBy { accents[it] }
        val opposite = strong + accents.size / 2
        val weak = maxOf(accents[opposite % accents.size], accents[(opposite + 1) % accents.size])
        val preferFast = fast * slow < 120 * 120 || weak >= 0.8 * accents[strong]
        return segment.copy(bpm = if (preferFast) fast else slow)
    }

    private val TempoSegment.length get() = endMs - startMs

    private fun consolidate(
        segments: List<TempoSegment>, onset: FloatArray, fps: Double
    ): List<TempoSegment> {
        val result = segments.toMutableList()
        while (result.size > 1) {
            var i = (0 until result.lastIndex).firstOrNull { sameFamily(result[it].bpm, result[it + 1].bpm) }
            if (i == null) {
                val short = result.indices.minBy { result[it].length }
                if (result[short].length >= MIN_SEGMENT_MS) break
                i = if (short == 0 || short < result.lastIndex && result[short + 1].length > result[short - 1].length)
                    short else short - 1
            }
            val left = result[i]
            val right = result.removeAt(i + 1)
            val anchor = if (left.length >= right.length) left.bpm else right.bpm
            result[i] = measure(TempoSegment(left.startMs, right.endMs, anchor), onset, fps)
        }
        return result
    }

    private fun dominantTempo(segments: List<TempoSegment>): Double {
        val clusters = mutableListOf<MutableList<TempoSegment>>()
        for (segment in segments.sortedBy { it.bpm }) {
            val last = clusters.lastOrNull()
            if (last == null || !near(segment.bpm, last.first().bpm)) clusters.add(mutableListOf(segment))
            else last.add(segment)
        }
        val dominant = clusters.maxBy { cluster -> cluster.sumOf { it.length } }
        val duration = dominant.sumOf { it.length }
        var covered = 0L
        return dominant.first { covered += it.length; covered * 2 >= duration }.bpm
    }

    private data class Grid(val origin: Double, val period: Double) {
        fun atOrAfter(ms: Double) = origin + ceil((ms - origin) / period) * period
    }

    private fun grid(segment: TempoSegment, signal: FloatArray, fps: Double): Grid {
        val start = (segment.startMs * fps / 1000).roundToInt()
        val end = (segment.endMs * fps / 1000).roundToInt().coerceAtMost(signal.size)
        val period = 60_000 / segment.bpm
        return Grid(phase(signal, period * fps / 1000, start, end) * 1000 / fps, period)
    }

    private fun refineBoundaries(
        segments: List<TempoSegment>, signal: FloatArray, fps: Double
    ): List<TempoSegment> {
        if (segments.size < 2) return segments
        val result = segments.toMutableList()
        val radius = (0.025 * fps).roundToInt()
        fun strength(ms: Double): Double {
            val frame = (ms * fps / 1000).roundToInt()
            val range = maxOf(0, frame - radius)..minOf(signal.lastIndex, frame + radius)
            return range.maxOf { signal[it] }.toDouble()
        }
        fun baseline(segment: TempoSegment): Double {
            val grid = grid(segment, signal, fps)
            var beat = grid.atOrAfter(segment.startMs.toDouble())
            var total = 0.0
            var count = 0
            while (beat < segment.endMs) {
                total += strength(beat)
                count++
                beat += grid.period
            }
            return total / maxOf(1, count)
        }
        for (i in 0 until segments.lastIndex) {
            val before = result[i]
            val after = result[i + 1]
            val coarse = before.endMs
            val lo = maxOf(before.startMs + 2_000, coarse - 6_000)
            val hi = minOf(after.endMs - 2_000, coarse + 6_000)
            if (lo >= coarse || hi <= coarse) continue
            val leftMean = baseline(before.copy(endMs = lo))
            val rightMean = baseline(after.copy(startMs = hi))
            if (leftMean == 0.0 || rightMean == 0.0) continue

            // A small tempo error can move the local phase beyond the onset tolerance.
            val left = grid(before.copy(startMs = lo), signal, fps)
            val right = grid(after.copy(endMs = hi), signal, fps)
            var cut = right.atOrAfter(lo.toDouble())
            var beat = left.atOrAfter(cut - left.period / 2)
            var score = 0.0
            var best = Double.NEGATIVE_INFINITY
            var boundary = coarse
            // The new pulse starts at the cut. Until then the nearest old beat represents each instant.
            while (cut <= hi) {
                if (score > best) {
                    best = score
                    boundary = cut.roundToLong()
                }
                val next = cut + right.period
                score -= strength(cut) * right.period / rightMean
                while (cut < next) {
                    val end = minOf(next, beat + left.period / 2)
                    score += strength(beat) * (end - cut) / leftMean
                    if (end < next) beat += left.period
                    cut = end
                }
            }
            result[i] = before.copy(endMs = boundary)
            result[i + 1] = after.copy(startMs = boundary)
        }
        return result
    }

    private fun track(signal: FloatArray, fps: Double, segments: List<TempoSegment>): List<Long> {
        val beats = mutableListOf<Long>()
        for ((i, segment) in segments.withIndex()) {
            val grid = grid(segment, signal, fps)
            val next = segments.getOrNull(i + 1)
            val stop = if (next == null) segment.endMs.toDouble()
                else segment.endMs - minOf(grid.period, 60_000 / next.bpm) / 2
            val lead = if (i == 0) 1000 / fps else grid.period / 2
            var beat = grid.atOrAfter(segment.startMs - lead)
            while (beat.roundToLong() < stop) {
                beats.add(beat.roundToLong().coerceAtLeast(segment.startMs))
                beat += grid.period
            }
        }
        return beats
    }
}
