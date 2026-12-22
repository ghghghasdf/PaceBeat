package com.pacebeat.app.domain.log

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.pacebeat.app.domain.model.AppSettings
import com.pacebeat.app.domain.model.PlaybackUiState
import com.pacebeat.app.domain.model.Track
import java.io.File
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object DiagnosticLog {
    private const val MAX_ENTRIES = 250
    private const val LAST_CRASH_FILE = "last_crash.txt"
    private val handlerInstalled = AtomicBoolean()

    internal data class ProcessExitRecord(
        val timestampMs: Long,
        val reasonCode: Int,
        val reasonName: String,
        val status: Int,
        val importance: Int,
        val description: String?
    )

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
            "Bridge" -> "[Bridge] pad=${a}ms nextFirst=${b}ms period=${"%.2f".format(Locale.US, c)}ms"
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

    internal fun exitReasonName(reason: Int): String = when (reason) {
        0 -> "UNKNOWN"
        1 -> "EXIT_SELF"
        2 -> "SIGNALED"
        3 -> "LOW_MEMORY"
        4 -> "CRASH"
        5 -> "CRASH_NATIVE"
        6 -> "ANR"
        7 -> "INITIALIZATION_FAILURE"
        8 -> "PERMISSION_CHANGE"
        9 -> "EXCESSIVE_RESOURCE_USAGE"
        10 -> "USER_REQUESTED"
        11 -> "USER_STOPPED"
        12 -> "DEPENDENCY_DIED"
        13 -> "OTHER"
        14 -> "FREEZER"
        15 -> "PACKAGE_STATE_CHANGE"
        16 -> "PACKAGE_UPDATED"
        else -> "UNKNOWN"
    }

    internal fun readHistoricalProcessExits(context: Context, maxCount: Int = 5): List<ProcessExitRecord> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return runCatching {
            val manager = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
            manager.getHistoricalProcessExitReasons(context.packageName, 0, maxCount).map {
                ProcessExitRecord(
                    it.timestamp, it.reason, exitReasonName(it.reason), it.status, it.importance, it.description
                )
            }
        }.getOrDefault(emptyList())
    }

    fun installCrashHandler(context: Context) {
        if (!handlerInstalled.compareAndSet(false, true)) return
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                runCatching {
                    writeCrashReport(File(app.filesDir, LAST_CRASH_FILE), thread.name, throwable, snapshot())
                }
            } finally {
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    private fun timestamp(ms: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(ms))

    private val lineBreaks = Regex("""[\r\n\u0085\u2028\u2029]+""")
    private val sensitive = Regex(
        """(?i)(?<![A-Za-z0-9._-])["']?(?:set-)?cookie["']?\s*[:=]\s*(?:"[^"]*"|'[^']*'|[^\s;=]+=[^\s;]+(?:\s*;\s*[^\s;]+)*)|""" +
            """(?<![A-Za-z0-9._-])["']?authorization["']?\s*[:=]\s*(?:"[^"]*"|'[^']*'|(?:(?:bearer|basic)\s+)?[^\s,}\]]+)|""" +
            """\bbearer\s+[^\s,}\]]+|""" +
            """(?<![A-Za-z0-9._-])["']?[A-Za-z0-9._-]*(?:passw(?:or)?d|token|api[_-]?key|secret)["']?\s*[:=]\s*(?:"[^"]*"|'[^']*'|[^\s,}\]]+)|""" +
            """(?<!\S)\S+@\S+"""
    )

    private fun singleLine(value: String): String =
        value.replace(lineBreaks, " ").replace(sensitive, "[redacted]")

    internal fun writeCrashReport(
        file: File,
        threadName: String,
        throwable: Throwable,
        recentEvents: List<String>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val report = ByteBuffer.allocate(8192)
        fun line(text: String, maxBytes: Int) {
            if (maxBytes <= 0 || report.remaining() <= 1) return
            val target = report.slice().apply { limit(minOf(maxBytes, remaining() - 1)) }
            Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(singleLine(text)), target, true)
            report.position(report.position() + target.position())
            report.put('\n'.code.toByte())
        }
        line("${timestamp(nowMs)} thread=$threadName", 200)
        line(throwable.toString(), 400)
        throwable.stackTrace.take(25).forEach { line("  at $it", 140) }
        throwable.cause?.let { line("Caused by: $it", 400) }
        line("--- Recent Events ---", 30)
        val events = recentEvents.takeLast(30)
        if (events.isNotEmpty() && report.remaining() > events.size) {
            val bytesPerEvent = report.remaining() / events.size - 1
            events.forEach { line(it, bytesPerEvent) }
        }
        file.outputStream().use { it.write(report.array(), 0, report.position()) }
    }

    internal fun readLastCrash(filesDir: File?): String? = filesDir?.let {
        runCatching { File(it, LAST_CRASH_FILE).readText() }.getOrNull()
    }

    fun exportReport(
        appVersion: String,
        settings: AppSettings,
        playback: PlaybackUiState,
        allTracks: List<Track>,
        context: Context? = null
    ): String = exportReportWithDiagnostics(
        appVersion, settings, playback, allTracks,
        processExits = context?.let { readHistoricalProcessExits(it) }.orEmpty(),
        lastCrash = readLastCrash(runCatching { context?.filesDir }.getOrNull())
    )

    internal fun exportReportWithDiagnostics(
        appVersion: String,
        settings: AppSettings,
        playback: PlaybackUiState,
        allTracks: List<Track>,
        processExits: List<ProcessExitRecord>,
        lastCrash: String?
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
                "queue=${playback.currentIndex}/${playback.queue.size} repeat=${playback.repeatMode} " +
                "shuffle=${playback.shuffleEnabled} err=${playback.errorMessage?.let(::singleLine)}"
        )
        playback.currentTrack?.let { t ->
            appendLine("--- Current Track ---")
            appendLine(
                "title=${singleLine(t.title)} | source=${t.sourceType} | status=${t.analysisStatus} " +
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
                    "• ${singleLine(t.title)}: bpm=${t.detectedBpm?.let { "%.2f".format(Locale.US, it) }} " +
                        "var=${t.isVariableTempo}(off=${t.disableVariableTempo}) " +
                        "spread=${"%.2f".format(Locale.US, t.tempoVariancePercent)}% " +
                        "segs=${t.tempoSegments.size} v=${t.analysisVersion}"
                )
            }
        }
        if (processExits.isNotEmpty()) {
            appendLine("--- Recent Process Exits (${processExits.size}) ---")
            processExits.forEach { exit ->
                append("${timestamp(exit.timestampMs)} ${exit.reasonName}(${exit.reasonCode}) ")
                append("status=${exit.status} importance=${exit.importance}")
                exit.description?.let { append(" description=${singleLine(it).take(200)}") }
                appendLine()
            }
        }
        if (!lastCrash.isNullOrBlank()) {
            appendLine("--- Last Uncaught Crash ---")
            appendLine(lastCrash.trimEnd())
        }
        val recent = snapshot().takeLast(120)
        appendLine("--- Recent Events (${recent.size}) ---")
        recent.forEach { appendLine(singleLine(it)) }
    }
}

