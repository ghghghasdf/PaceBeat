package com.pacebeat.app.domain.log

import android.os.Build
import com.pacebeat.app.domain.model.AppSettings
import com.pacebeat.app.domain.model.PlaybackUiState
import com.pacebeat.app.domain.model.Track
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

object DiagnosticLog {
    private const val MAX_ENTRIES = 250

    private sealed interface Entry {
        val timestampMs: Long
        fun formatBody(): String
    }

    private class TextEntry(
        override val timestampMs: Long,
        val tag: String,
        val message: String
    ) : Entry {
        override fun formatBody(): String = "[$tag] $message"
    }

    private class AudioNumericEntry(
        override val timestampMs: Long,
        val tag: String,
        val a: Long,
        val b: Long,
        val c: Double,
        val d: Double
    ) : Entry {
        override fun formatBody(): String = when (tag) {
            "Sink" -> "[Sink] anchor=${a}ms rawPts=${b}ms offset=${c.toLong()}ms"
            "Tempo" -> "[Tempo] pos=${a}ms segStart=${b}ms bpm=${"%.2f".format(Locale.US, c)} speed=${"%.4f".format(Locale.US, d)}"
            "Audio" -> "[Audio] applyParams speed=${"%.4f".format(Locale.US, c)} pitch=${"%.4f".format(Locale.US, d)}"
            else -> "[$tag] $a $b $c $d"
        }
    }

    private val entries = ConcurrentLinkedQueue<Entry>()
    private val approxSize = AtomicInteger(0)

    private fun enqueue(entry: Entry) {
        entries.add(entry)
        if (approxSize.incrementAndGet() > MAX_ENTRIES) {
            if (entries.poll() != null) approxSize.decrementAndGet()
        }
    }

    fun record(tag: String, message: String) {
        enqueue(TextEntry(System.currentTimeMillis(), tag, message))
    }

    /** Lock-free, format-free recording safe to invoke on real-time audio threads. */
    fun recordAudioEvent(tag: String, a: Long = 0L, b: Long = 0L, c: Double = 0.0, d: Double = 0.0) {
        enqueue(AudioNumericEntry(System.currentTimeMillis(), tag, a, b, c, d))
    }

    fun snapshot(): List<String> {
        val formatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        return entries.map { entry ->
            "${formatter.format(Date(entry.timestampMs))} ${entry.formatBody()}"
        }
    }

    fun clear() {
        entries.clear()
        approxSize.set(0)
    }

    fun exportReport(
        appVersion: String,
        settings: AppSettings,
        playback: PlaybackUiState,
        allTracks: List<Track>
    ): String = buildString {
        val model = runCatching { "${Build.MANUFACTURER} ${Build.MODEL}" }.getOrDefault("unknown")
        val androidVer = runCatching { "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})" }
            .getOrDefault("unknown")
        appendLine("=== PaceBeat Diagnostic Report ===")
        appendLine("appVersion=$appVersion | device=$model | os=$androidVer")
        appendLine(
            "settings: targetBpm=${settings.targetBpm} strategy=${settings.defaultSpeedStrategy} " +
                "pitchLock=${settings.defaultPitchLock} metro=${settings.metronomeEnabled} " +
                "songVol=${"%.2f".format(Locale.US, settings.songVolume)} " +
                "metroVol=${"%.2f".format(Locale.US, settings.metronomeVolume)} " +
                "sound=${settings.metronomeSound} accent=${settings.accentPattern}"
        )
        appendLine(
            "playback: playing=${playback.isPlaying} posMs=${playback.positionMs}/${playback.durationMs} " +
                "mode=${playback.activeMode} speed=${"%.4f".format(Locale.US, playback.currentSpeed)} " +
                "pitch=${"%.4f".format(Locale.US, playback.currentPitch)} " +
                "pitchLock=${playback.pitchLock} segBpm=${playback.activeSegmentBpm} " +
                "err=${playback.errorMessage}"
        )
        playback.currentTrack?.let { t ->
            appendLine("--- Current Track ---")
            appendLine(
                "title=${t.title} | source=${t.sourceType} | status=${t.analysisStatus} " +
                    "| v=${t.analysisVersion} | durMs=${t.durationMs}"
            )
            appendLine(
                "detectedBpm=${t.detectedBpm} | varTempo=${t.isVariableTempo} " +
                    "| disableVar=${t.disableVariableTempo} | variance=${"%.2f".format(Locale.US, t.tempoVariancePercent)}%"
            )
            appendLine(
                "overrides: prefMode=${t.preferredMatchMode} offsetMs=${t.beatOffsetMs} " +
                    "halfBeat=${t.halfBeatShift} beatsCount=${t.beatsMs.size}"
            )
            appendLine("firstBeatsMs=${t.beatsMs.take(12)}")
            appendLine(
                "segments=${t.tempoSegments.joinToString { "${it.startMs}..${it.endMs}:${"%.2f".format(Locale.US, it.bpm)}" }}"
            )
        }
        val analyzedSummary = allTracks.filter { it.isAnalyzed }.take(15)
        if (analyzedSummary.isNotEmpty()) {
            appendLine("--- Analyzed Tracks (${analyzedSummary.size}/${allTracks.size}) ---")
            analyzedSummary.forEach { t ->
                appendLine(
                    "• ${t.title}: bpm=${t.detectedBpm?.let { "%.2f".format(Locale.US, it) }} " +
                        "var=${t.isVariableTempo}(off=${t.disableVariableTempo}) " +
                        "spread=${"%.2f".format(Locale.US, t.tempoVariancePercent)}% " +
                        "segs=${t.tempoSegments.size} v=${t.analysisVersion}"
                )
            }
        }
        val recent = snapshot().takeLast(120)
        appendLine("--- Recent Events (${recent.size}) ---")
        recent.forEach { appendLine(it) }
    }
}

