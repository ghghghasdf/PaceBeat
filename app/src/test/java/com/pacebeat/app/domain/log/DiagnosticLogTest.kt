package com.pacebeat.app.domain.log

import com.pacebeat.app.domain.model.AppSettings
import com.pacebeat.app.domain.model.PlaybackUiState
import com.pacebeat.app.domain.model.RepeatMode
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagnosticLogTest {
    @get:Rule val folder = TemporaryFolder()
    private val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(123L))

    @Test fun defaultExportIncludesPlaybackAndRecentEventsWithoutAndroid() {
        val playback = PlaybackUiState(repeatMode = RepeatMode.ONE, shuffleEnabled = true)
        val report = DiagnosticLog.exportReport("test", AppSettings(), playback, emptyList())

        val header = report.lineSequence().single { it.startsWith("playback:") }
        assertTrue(header.contains("queue=-1/0 repeat=ONE shuffle=true"))
        assertTrue(report.contains("--- Recent Events ("))
        assertFalse(report.contains("--- Recent Process Exits"))
        assertFalse(report.contains("--- Last Uncaught Crash"))
    }

    @Test fun exportIncludesExitDetailsOnOneBoundedLineAndLastCrash() {
        val exit = DiagnosticLog.ProcessExitRecord(123L, 6, "ANR", 9, 300, "input\r\n" + "x".repeat(210))
        val report = DiagnosticLog.exportReportWithDiagnostics(
            "test", AppSettings(), PlaybackUiState(), emptyList(), listOf(exit), "previous crash"
        )

        val section = report.substringAfter("--- Recent Process Exits (1) ---\n")
            .substringBefore("\n--- Last Uncaught Crash ---")
        assertEquals("$timestamp ANR(6) status=9 importance=300 description=input " + "x".repeat(194), section)
        assertTrue(report.contains("--- Last Uncaught Crash ---\nprevious crash\n"))
    }

    @Test fun crashFileKeepsTopFramesCauseAndLastThirtyEventsWithinEightKiB() {
        val file = File(folder.root, "last_crash.txt")
        assertNull(DiagnosticLog.readLastCrash(folder.root))
        val error = IllegalStateException("failed", IllegalArgumentException("invalid")).apply {
            stackTrace = Array(26) { StackTraceElement("Player", "play", "Player.kt", it + 1) }
        }
        val events = (1..31).map { "event-$it " + "가".repeat(300) }
        DiagnosticLog.writeCrashReport(file, "audio", error, events, nowMs = 123L)

        val crash = requireNotNull(DiagnosticLog.readLastCrash(folder.root))
        assertTrue(file.length() <= 8192L)
        assertTrue(crash.contains("$timestamp thread=audio"))
        assertTrue(crash.contains("java.lang.IllegalStateException: failed"))
        assertTrue(crash.contains("at Player.play(Player.kt:1)"))
        assertTrue(crash.contains("at Player.play(Player.kt:25)"))
        assertFalse(crash.contains("Player.kt:26"))
        assertTrue(crash.contains("Caused by: java.lang.IllegalArgumentException: invalid"))
        assertFalse(crash.contains("event-1 "))
        assertTrue(crash.contains("event-2 "))
        assertTrue(crash.contains("event-31 "))
        assertFalse(crash.contains('\uFFFD'))
    }

    @Test fun crashFileRedactsCredentialsButKeepsFollowingFields() {
        val file = File(folder.root, "last_crash.txt")
        val events = listOf(
            "client_secret=abc123 next=ok",
            "accessToken=tok_xyz foo=bar",
            "Authorization: Basic dXNlcjpwYXNz",
            "Authorization: Bearer tok_123",
            "Cookie: sid=123; a=b",
            "Set-Cookie: sid=123; Secure",
            "x-api-key: key999",
            "refreshToken='two words' password=\"more words\" done=true",
            "{\"accessToken\":\"json_tok\",\"client_secret\":\"json_sec\",\"ok\":true}"
        )
        DiagnosticLog.writeCrashReport(
            file, "main", IllegalStateException("Bearer super-secret-value user@example.com"), events
        )
        val crash = file.readText()
        assertFalse(crash.contains("super-secret-value"))
        assertFalse(crash.contains("user@example.com"))
        assertFalse(crash.contains("json_tok"))
        assertFalse(crash.contains("json_sec"))
        assertEquals(
            listOf("[redacted] next=ok", "[redacted] foo=bar") +
                List(5) { "[redacted]" } +
                listOf("[redacted] [redacted] done=true", "{[redacted],[redacted],\"ok\":true}"),
            crash.substringAfter("--- Recent Events ---\n").trimEnd().lines()
        )
    }

    @Test fun crashAndExportKeepOrdinarySongTitlesAndPlaybackFields() {
        val file = File(folder.root, "last_crash.txt")
        val events = listOf(
            "[Player] STATE_ENDED title=Secret Garden repeat=ALL index=1/3 playWhenReady=true",
            "[Player] title=Basic Instinct pos=10ms",
            "[Player] STATE_ENDED title=Cookie: Live repeat=ALL index=1/3"
        )
        DiagnosticLog.writeCrashReport(file, "main", IllegalStateException(), events)
        assertEquals(events, file.readLines().takeLast(events.size))

        try {
            events.forEach { DiagnosticLog.record("Player", it.removePrefix("[Player] ")) }
            val report = DiagnosticLog.exportReportWithDiagnostics(
                "test", AppSettings(), PlaybackUiState(), emptyList(), emptyList(), null
            )
            events.forEach { event -> assertTrue(report.contains(event)) }
        } finally {
            DiagnosticLog.clear()
        }
    }

    @Test fun exitReasonNamesMatchAndroidCodesAndHandleFutureValues() {
        assertEquals("CRASH", DiagnosticLog.exitReasonName(4))
        assertEquals("LOW_MEMORY", DiagnosticLog.exitReasonName(3))
        assertEquals("ANR", DiagnosticLog.exitReasonName(6))
        assertEquals("EXCESSIVE_RESOURCE_USAGE", DiagnosticLog.exitReasonName(9))
        assertEquals("FREEZER", DiagnosticLog.exitReasonName(14))
        assertEquals("UNKNOWN", DiagnosticLog.exitReasonName(999))
    }
}
