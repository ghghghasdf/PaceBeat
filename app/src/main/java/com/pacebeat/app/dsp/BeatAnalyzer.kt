package com.pacebeat.app.dsp

import com.pacebeat.app.domain.model.BeatAnalysisResult
import com.pacebeat.app.domain.model.TempoSegment
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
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
        const val MAX_BPM = 210.0
        const val BASS_WEIGHT = 2.2
        const val PRESENCE_WEIGHT = 0.5
    }

    private data class Peak(val bpm: Double, val score: Double)

    private class Onsets(
        val combined: FloatArray, val bass: FloatArray, val presence: FloatArray,
        val fps: Double, val activeStart: Int, val activeEnd: Int, val duration: Long
    ) {
        val startMs = (activeStart * 1000.0 / fps).roundToLong()
        val endMs = minOf(duration, (activeEnd * 1000.0 / fps).roundToLong())
        fun frameAt(ms: Long) = if (ms >= endMs) activeEnd else
            (ms * fps / 1000).roundToInt().coerceAtLeast(activeStart)
    }

    fun analyzePcm(samples: FloatArray, sampleRate: Int): BeatAnalysisResult =
        StreamingSession(sampleRate).apply { append(samples) }.finish()

    private fun analyzeOnsets(onsets: Onsets): BeatAnalysisResult {
        val onset = onsets.combined
        val fps = onsets.fps
        val startMs = onsets.startMs
        val endMs = onsets.endMs
        val duration = onsets.duration
        val width = (8 * fps).roundToInt()
        val step = (STEP_SECONDS * fps).roundToInt()
        val starts = (onsets.activeStart..onsets.activeEnd - width step step).toList()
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
            val bpm = tempo(onset, fps, onsets.activeStart, onsets.activeEnd).firstOrNull()?.bpm
                ?: return steady(duration, 120.0, 0.0, 0.0)
            listOf(TempoSegment(startMs, endMs, bpm))
        } else segments(windows, startMs, endMs)
        val refined = refineSegments(coarse, onsets)
        val corrected = refined.map { resolveFourThirds(it, onsets) }
        val merged = consolidate(corrected, onsets, mergeShort = false)
        val final = consolidate(refineBoundaries(merged, onsets), onsets)
        val activeDuration = endMs - startMs
        val mean = final.sumOf { it.length * it.bpm } / activeDuration
        val variance = sqrt(final.sumOf { it.length * (it.bpm - mean) * (it.bpm - mean) } / activeDuration) / mean
        val bpm = dominantTempo(final)
        if (final.size == 1 || variance < THRESHOLD && !hasDistinctTempoSegment(final, bpm, onsets)) {
            val fitted = if (final.size == 1) bpm else measure(TempoSegment(startMs, endMs, bpm), onsets).bpm
            return steadyGrid(onsets, fitted, 100 * variance)
        }
        val full = final.toMutableList()
        full[0] = full.first().copy(startMs = 0)
        full[full.lastIndex] = full.last().copy(endMs = duration)
        return BeatAnalysisResult(bpm, track(onsets, full), full, true, 100 * variance, duration)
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
                in 30.0..<180.0 -> BASS_WEIGHT
                in 180.0..<600.0 -> 1.3
                in 600.0..<3500.0 -> PRESENCE_WEIGHT
                in 3500.0..9000.0 -> 0.7
                else -> 0.0
            }
        }
        private val frame = FloatArray(WINDOW)
        // Positive flux peaks on the rising flank, before the window center reaches the attack.
        private var filled = WINDOW * 3 / 4
        private var sampleCount = 0L
        private var strength = FloatArray(4096)
        private var bass = FloatArray(strength.size)
        private var presence = FloatArray(strength.size)
        private var rms = FloatArray(strength.size)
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
            var energy = 0.0
            for (i in real.indices) {
                val sample = frame[i].toDouble()
                energy += sample * sample
                real[i] = hann[i] * sample
            }
            imaginary.fill(0.0)
            fft.transform(real, imaginary)
            var flux = 0.0
            var bassFlux = 0.0
            var presenceFlux = 0.0
            for (k in 1 until previous.size) {
                val magnitude = ln1p(sqrt(real[k] * real[k] + imaginary[k] * imaginary[k]))
                val increase = (magnitude - previous[k]).coerceAtLeast(0.0)
                flux += weights[k] * increase
                when (weights[k]) {
                    BASS_WEIGHT -> bassFlux += increase
                    PRESENCE_WEIGHT -> presenceFlux += increase
                }
                previous[k] = magnitude
            }
            if (frames == strength.size) {
                val size = frames + frames / 2
                strength = strength.copyOf(size)
                bass = bass.copyOf(size)
                presence = presence.copyOf(size)
                rms = rms.copyOf(size)
            }
            rms[frames] = sqrt(energy / WINDOW).toFloat()
            bass[frames] = bassFlux.toFloat()
            presence[frames] = presenceFlux.toFloat()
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
            val threshold = rms.max() * 0.001
            if (threshold == 0.0) return steady(duration, 120.0, 0.0, 0.0)
            var start = rms.indexOfFirst { it >= threshold }
            var end = rms.indexOfLast { it >= threshold } + 1
            val padding = (0.25 * fps).roundToInt()
            if (start < 0 || end - start < 8 * fps) {
                start = 0
                end = frames
            } else {
                start = if (start >= fps) start - padding else 0
                end = if (frames - end >= fps) end + padding else frames
            }
            val onset = envelope(strength, fps)
            if (onset.none { it > 0 }) return steady(duration, 120.0, 0.0, 0.0)
            return analyzeOnsets(Onsets(onset, envelope(bass, fps), envelope(presence, fps), fps, start, end, duration))
        }

        private fun envelope(flux: FloatArray, fps: Double): FloatArray {
            val radius = (0.175 * fps).roundToInt()
            val onset = FloatArray(frames)
            var sum = 0.0
            var left = 0
            var right = 0
            for (i in onset.indices) {
                while (right < minOf(frames, i + radius + 1)) sum += flux[right++]
                while (left < i - radius) sum -= flux[left++]
                onset[i] = (flux[i] - sum / (right - left)).coerceAtLeast(0.0).toFloat()
            }
            val peak = onset.max()
            if (peak > 0) for (i in onset.indices) onset[i] /= peak
            return onset
        }
    }

    private fun tempo(
        signal: FloatArray, fps: Double, start: Int, end: Int, fit: ((Double) -> Boolean)? = null
    ): List<Peak> {
        val minPeriod = 60.0 * fps / MAX_BPM
        val first = floor(minPeriod).toInt().coerceAtLeast(1)
        val firstQuarter = ceil(4.0 * minPeriod).toInt()
        val last = minOf(fps.roundToInt(), (end - start) / 2)
        if (last < minPeriod) return emptyList()
        val correlation = DoubleArray(minOf(end - start, last * 4 + 3))
        for (lag in maxOf(1, first - 2) until correlation.size) {
            var sum = 0.0
            for (i in start until end - lag) sum += signal[i] * signal[i + lag]
            correlation[lag] = sum
        }
        val scores = DoubleArray(last * 4 + 2)
        // Fractional spacing prevents integer-lag rounding errors from favoring half time.
        for (quarter in firstQuarter..last * 4) {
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
        val maxima = (firstQuarter..last * 4).filter { i ->
            scores[i] > scores[i - 1] && scores[i] >= scores[i + 1]
        }.sortedByDescending { scores[it] }
        val peaks = mutableListOf<Peak>()
        for (i in maxima) {
            val bpm = 240 * fps / i
            if (peaks.any { near(it.bpm, bpm) }) continue
            if (fit != null && !fit(bpm)) continue
            val refined = if (fit == null) bpm else {
                fitTempo(signal, fps, start, end, correlation, i / 4.0, minPeriod, last)
            }
            peaks.add(Peak(refined, scores[i] / scores[maxima.first()]))
        }
        return peaks
    }

    private fun fitTempo(
        signal: FloatArray, fps: Double, start: Int, end: Int, correlation: DoubleArray,
        lagEstimate: Double, minPeriod: Double, last: Int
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
            if (denominator > 0) period = (numerator / denominator).coerceIn(minPeriod, last.toDouble())
            multiple += maxOf(1, multiple / 4)
        }
        val bpm = 60 * fps / period
        val nearest = bpm.roundToInt().toDouble()
        // Stabilize whole-BPM estimates only if rounding moves the final beat less than one hop.
        val drift = abs(bpm - nearest) * (end - start) / bpm
        return if (drift < 1.0) nearest else bpm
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

    private fun displacement(from: Double, to: Double, period: Double) =
        (to - from + period / 2).mod(period) - period / 2

    private fun phase(scores: DoubleArray, period: Double, reference: Double? = null): Double {
        val bins = scores.size
        var best = scores.indices.maxBy { scores[it] }
        if (reference != null) {
            val threshold = 0.95 * scores[best]
            best = scores.indices.filter {
                scores[it] >= threshold && scores[it] >= scores[(it + bins - 1) % bins] &&
                    scores[it] >= scores[(it + 1) % bins]
            }.minBy { abs(displacement(reference, it * period / bins, period)) }
        }
        val offset = peakOffset(scores[(best + bins - 1) % bins], scores[best], scores[(best + 1) % bins])
        return ((best + offset) * period / bins).mod(period)
    }

    private fun steadyGrid(onsets: Onsets, fitted: Double, variance: Double): BeatAnalysisResult {
        val fps = onsets.fps
        val start = onsets.activeStart
        val end = onsets.activeEnd
        var bpm = fitted
        var period = 60 * fps / bpm
        val fold = foldedPulse(onsets.combined, period, start, end)
        var origin = phase(fold, period)
        val integer = fitted.roundToInt().toDouble()
        if (integer != fitted && abs(integer - fitted) <= 0.10) {
            val roundedPeriod = 60 * fps / integer
            val rounded = foldedPulse(onsets.combined, roundedPeriod, start, end)
            if (rounded.max() >= fold.max()) {
                // Preserve the same lobe at the midpoint when two subdivisions are nearly tied.
                val midpoint = (start + end) / 2.0
                val reference = origin + ((midpoint - origin) / period).roundToInt() * period
                origin = phase(rounded, roundedPeriod, reference)
                period = roundedPeriod
                bpm = integer
            }
        }
        val bridged = bridgePlateaus(onsets, period)
        return steady(onsets.duration, bpm, origin * 1000 / fps, variance, bridged)
    }

    private data class Plateau(
        val start: Int, val end: Int, val phase: Double, val fold: DoubleArray, val gapBefore: Boolean
    )

    private fun plateaus(onsets: Onsets, period: Double): List<Plateau> {
        val fps = onsets.fps
        val tolerance = 0.016 * fps
        fun frame(second: Int) = onsets.activeStart + (second * fps).roundToInt()
        val seconds = floor((onsets.activeEnd - onsets.activeStart) / fps).toInt()
        val phases = (0..seconds - 12 step STEP_SECONDS).map { second ->
            val fold = foldedPulse(onsets.combined, period, frame(second), frame(second + 12))
            val best = fold.indices.maxBy { fold[it] }
            val peak = fold[best]
            val rival = (3..fold.size - 3).maxOf { fold[(best + it) % fold.size] }
            if (peak > 0 && peak >= 4 * fold.average() && peak >= 1.5 * rival) phase(fold, period) else null
        }
        fun refit(start: Int, end: Int, gapBefore: Boolean): Plateau {
            val fold = foldedPulse(onsets.combined, period, start, end)
            val mean = fold.average()
            for (i in fold.indices) fold[i] /= mean
            val support = start until end
            val first = support.first { onsets.combined[it] > 0 }
            val last = support.last { onsets.combined[it] > 0 }
            return Plateau(first, last + 1, phase(fold, period), fold, gapBefore)
        }
        fun separate(a: Plateau, b: Plateau): Boolean {
            val delta = abs(displacement(a.phase, b.phase, period))
            if (!b.gapBefore || delta < maxOf(0.045 * fps, 0.12 * period) || delta >= 0.45 * period) return false
            val shared = a.fold.indices.maxOf { a.fold[it] + b.fold[it] }
            return a.fold.max() + b.fold.max() >= 1.25 * shared
        }
        val result = mutableListOf<Plateau>()
        var gap = false
        var i = 0
        while (i < phases.size) {
            val initial = phases[i]
            if (initial == null) {
                gap = true
                i++
                continue
            }
            var low = 0.0
            var high = 0.0
            var j = i + 1
            while (j < phases.size) {
                val delta = displacement(initial, phases[j] ?: break, period)
                low = minOf(low, delta)
                high = maxOf(high, delta)
                if (high - low > tolerance) break
                j++
            }
            if (j - i < 10) {
                i++
                continue
            }
            val start = frame(i * STEP_SECONDS + 5)
            val end = frame((j - 1) * STEP_SECONDS + 7)
            var current = refit(start, end, gap)
            while (result.isNotEmpty() && !separate(result.last(), current)) {
                val previous = result.removeAt(result.lastIndex)
                current = refit(previous.start, end, previous.gapBefore)
            }
            result.add(current)
            gap = false
            i = j
        }
        return result
    }

    private fun bridgePlateaus(onsets: Onsets, period: Double): List<Long>? {
        val plateaus = plateaus(onsets, period)
        if (plateaus.size < 2) return null
        val beats = mutableListOf<Long>()
        var beat = plateaus.first().phase
        fun ms() = (beat * 1000 / onsets.fps).roundToLong()
        for ((left, right) in plateaus.zipWithNext()) {
            val delta = displacement(left.phase, right.phase, period)
            var from = ((left.end - beat) / period).roundToInt()
            var to = ((right.start - beat - delta) / period).roundToInt()
            if (abs(delta) > (to - from) * 0.01 * period) return null
            // Use the window centers instead of their half-step margins if millisecond rounding
            // would push an interval beyond the 1% limit.
            val periodMs = period * 1000 / onsets.fps
            val limitMs = if (delta < 0) periodMs - ceil(0.99 * periodMs) else floor(1.01 * periodMs) - periodMs
            val required = ceil(abs(delta) * 1000 / onsets.fps / limitMs).toInt()
            if (to - from < required) {
                from = floor((left.end - onsets.fps - beat) / period).toInt()
                to = ceil((right.start + onsets.fps - beat - delta) / period).toInt()
                if (to - from < required) return null
            }
            repeat(from) {
                beats.add(ms())
                beat += period
            }
            val count = to - from
            repeat(count) {
                beats.add(ms())
                beat += period + delta / count
            }
        }
        while (ms() < onsets.duration) {
            beats.add(ms())
            beat += period
        }
        return beats
    }

    private fun steady(
        duration: Long, bpm: Double, phase: Double, variance: Double, bridged: List<Long>? = null
    ): BeatAnalysisResult {
        val beats = bridged ?: buildList {
            var beat = phase
            while (beat.roundToLong() < duration) {
                add(beat.roundToLong())
                beat += 60_000 / bpm
            }
        }
        return BeatAnalysisResult(bpm, beats, listOf(TempoSegment(0, duration, bpm)), false, variance, duration)
    }

    private fun near(a: Double, b: Double, tolerance: Double = THRESHOLD) =
        abs(a - b) <= tolerance * minOf(a, b)

    private fun sameFamily(a: Double, b: Double) =
        near(a, b) || near(minOf(a, b) * 2, maxOf(a, b), OCTAVE_TOLERANCE)

    private data class TempoWindow(val centerMs: Double, val peaks: List<Peak>)

    private fun segments(windows: List<TempoWindow>, startMs: Long, endMs: Long): List<TempoSegment> {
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
        var end = endMs
        for (i in windows.lastIndex downTo 1) {
            val from = previous[i][state]
            if (from == state) continue
            val boundary = ((windows[i - 1].centerMs + windows[i].centerMs) / 2).roundToLong()
            result.add(TempoSegment(boundary, end, families[state]))
            state = from
            end = boundary
        }
        result.add(TempoSegment(startMs, end, families[state]))
        return result.asReversed()
    }

    private fun refineSegments(coarse: List<TempoSegment>, onsets: Onsets): List<TempoSegment> {
        val refined = coarse.map { measure(it, onsets) }
        return refined.mapIndexed { i, seg ->
            // A sparse half-time pulse can still describe a small change in the neighboring grid.
            val doubled = seg.bpm * 2
            if (seg.bpm < 120 / sqrt(2.0) && listOfNotNull(refined.getOrNull(i - 1), refined.getOrNull(i + 1))
                    .any { near(it.bpm, doubled, 0.06) }
            ) seg.copy(bpm = doubled) else seg
        }
    }

    private fun hasDistinctTempoSegment(
        segments: List<TempoSegment>, dominant: Double, onsets: Onsets
    ): Boolean = segments.any { segment ->
        if (sameFamily(segment.bpm, dominant) || abs(segment.bpm - dominant) <= 0.06 * dominant) return@any false
        val start = onsets.frameAt(segment.startMs)
        val end = onsets.frameAt(segment.endMs)
        val localFold = foldedPulse(onsets.combined, 60 * onsets.fps / segment.bpm, start, end)
        val localPeak = localFold.max()
        val dominantPeak = foldedPulse(onsets.combined, 60 * onsets.fps / dominant, start, end).max()
        localPeak > 0 && localPeak >= 3.0 * localFold.average() && localPeak >= 1.5 * dominantPeak
    }

    private fun measure(segment: TempoSegment, onsets: Onsets): TempoSegment {
        val start = onsets.frameAt(segment.startMs)
        val end = onsets.frameAt(segment.endMs)
        fun measured(bpm: Double): TempoSegment {
            // Whole-track rounding needs the unsnapped midpoint phase in steadyGrid.
            if (start == onsets.activeStart && end == onsets.activeEnd) return segment.copy(bpm = bpm)
            val nearest = bpm.roundToInt().toDouble()
            if (nearest != bpm && abs(nearest - bpm) <= 0.10) {
                val rawPeak = foldedPulse(onsets.combined, 60 * onsets.fps / bpm, start, end).max()
                val intPeak = foldedPulse(onsets.combined, 60 * onsets.fps / nearest, start, end).max()
                if (intPeak >= rawPeak) return segment.copy(bpm = nearest)
            }
            return segment.copy(bpm = bpm)
        }
        val peaks = tempo(onsets.combined, onsets.fps, start, end) { sameFamily(it, segment.bpm) }
        val best = peaks.firstOrNull() ?: return segment
        val other = peaks.firstOrNull {
            it.score >= 0.8 * best.score && !near(it.bpm, best.bpm) && sameFamily(it.bpm, best.bpm)
        } ?: return measured(best.bpm)
        val fast = maxOf(best.bpm, other.bpm)
        val slow = minOf(best.bpm, other.bpm)
        // Comparable combs are common at double time. Check whether every other pulse is weaker.
        fun evenAccents(signal: FloatArray): Boolean {
            val accents = foldedPulse(signal, 120 * onsets.fps / fast, start, end)
            val strong = accents.indices.maxBy { accents[it] }
            val opposite = strong + accents.size / 2
            val weak = maxOf(accents[opposite % accents.size], accents[(opposite + 1) % accents.size])
            return weak >= 0.8 * accents[strong]
        }
        val preferFast = fast * slow < 120 * 120 ||
            evenAccents(onsets.combined) && evenAccents(onsets.bass) && evenAccents(onsets.presence)
        return measured(if (preferFast) fast else slow)
    }

    private fun resolveFourThirds(segment: TempoSegment, onsets: Onsets): TempoSegment {
        val target = segment.bpm * 0.75
        if (target !in 60.0..MAX_BPM) return segment
        val start = onsets.frameAt(segment.startMs)
        val end = onsets.frameAt(segment.endMs)
        val signal = onsets.combined
        val peaks = tempo(signal, onsets.fps, start, end) { near(it, segment.bpm) || near(it, target) }
        val current = peaks.firstOrNull { near(it.bpm, segment.bpm) } ?: return segment
        val candidate = peaks.firstOrNull { near(it.bpm, target) } ?: return segment
        if (candidate.score < 0.8 * current.score) return segment

        // Tresillo can win the comb at 4:3, but the underlying meter repeats at two and four beats.
        val smoothed = DoubleArray(end - start) {
            val i = start + it
            signal[maxOf(start, i - 1)] + 2.0 * signal[i] + signal[minOf(end - 1, i + 1)]
        }
        for (beats in 2..4 step 2) {
            val spacing = beats * 60 * onsets.fps
            val original = recurrence(smoothed, (spacing / segment.bpm).roundToInt())
            val alternative = recurrence(smoothed, (spacing / candidate.bpm).roundToInt())
            if (alternative <= original) return segment
        }
        return segment.copy(bpm = candidate.bpm)
    }

    private fun recurrence(signal: DoubleArray, lag: Int): Double {
        val n = signal.size - lag
        if (n < 2) return 0.0
        var x = 0.0
        var y = 0.0
        var xx = 0.0
        var yy = 0.0
        var xy = 0.0
        for (i in 0 until n) {
            val a = signal[i]
            val b = signal[i + lag]
            x += a
            y += b
            xx += a * a
            yy += b * b
            xy += a * b
        }
        val vx = xx - x * x / n
        val vy = yy - y * y / n
        return if (vx <= 0 || vy <= 0) 0.0 else (xy - x * y / n) / sqrt(vx * vy)
    }

    private val TempoSegment.length get() = endMs - startMs

    private fun consolidate(
        segments: List<TempoSegment>, onsets: Onsets, mergeShort: Boolean = true
    ): List<TempoSegment> {
        val result = segments.toMutableList()
        while (result.size > 1) {
            var i = (0 until result.lastIndex).firstOrNull { sameFamily(result[it].bpm, result[it + 1].bpm) }
            if (i == null) {
                if (!mergeShort) break
                val short = result.indices.minBy { result[it].length }
                if (result[short].length >= MIN_SEGMENT_MS) break
                i = if (short == 0 || short < result.lastIndex && result[short + 1].length > result[short - 1].length)
                    short else short - 1
            }
            val left = result[i]
            val right = result.removeAt(i + 1)
            val anchor = if (left.length >= right.length) left.bpm else right.bpm
            result[i] = measure(TempoSegment(left.startMs, right.endMs, anchor), onsets)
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

    private fun grid(segment: TempoSegment, onsets: Onsets): Grid {
        val start = onsets.frameAt(segment.startMs)
        val end = onsets.frameAt(segment.endMs)
        val period = 60_000 / segment.bpm
        val frames = period * onsets.fps / 1000
        val origin = phase(foldedPulse(onsets.combined, frames, start, end), frames)
        return Grid(origin * 1000 / onsets.fps, period)
    }

    private fun refineBoundaries(
        segments: List<TempoSegment>, onsets: Onsets
    ): List<TempoSegment> {
        if (segments.size < 2) return segments
        val result = segments.toMutableList()
        val fps = onsets.fps
        val radius = (0.025 * fps).roundToInt()
        fun strength(ms: Double): Double {
            val frame = (ms * fps / 1000).roundToInt()
            val range = maxOf(onsets.activeStart, frame - radius)..minOf(onsets.activeEnd - 1, frame + radius)
            return range.maxOf { onsets.combined[it] }.toDouble()
        }
        fun baseline(segment: TempoSegment): Double {
            val grid = grid(segment, onsets)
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
            val left = grid(before.copy(startMs = lo), onsets)
            val right = grid(after.copy(endMs = hi), onsets)
            var cut = right.atOrAfter(lo.toDouble())
            var beat = left.atOrAfter(cut - left.period / 2)
            var score = 0.0
            var best = Double.NEGATIVE_INFINITY
            var boundary = coarse
            var followsWeakBest = false
            // The new pulse starts at the cut. Until then the nearest old beat represents each instant.
            while (cut <= hi) {
                val incoming = strength(cut)
                if (score > best) {
                    best = score
                    boundary = cut.roundToLong()
                    followsWeakBest = incoming < 0.35 * rightMean
                } else if (followsWeakBest) {
                    if (best - score <= 0.25 * right.period && incoming >= 0.50 * rightMean) {
                        boundary = cut.roundToLong()
                    }
                    followsWeakBest = false
                }
                val next = cut + right.period
                score -= incoming * right.period / rightMean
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

    private fun track(onsets: Onsets, segments: List<TempoSegment>): List<Long> {
        val beats = mutableListOf<Long>()
        for ((i, segment) in segments.withIndex()) {
            val grid = grid(segment, onsets)
            val next = segments.getOrNull(i + 1)
            val stop = if (next == null) segment.endMs.toDouble()
                else segment.endMs - minOf(grid.period, 60_000 / next.bpm) / 2
            val lead = if (i == 0) 1000 / onsets.fps else grid.period / 2
            var beat = grid.atOrAfter(segment.startMs - lead)
            while (beat.roundToLong() < stop) {
                beats.add(beat.roundToLong().coerceAtLeast(segment.startMs))
                beat += grid.period
            }
        }
        return beats
    }
}
