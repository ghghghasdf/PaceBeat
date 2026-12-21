package com.pacebeat.app.data

import com.pacebeat.app.data.youtube.AudioCacheDownloader
import com.pacebeat.app.data.youtube.AudioCandidate
import com.pacebeat.app.data.youtube.IncompletePlaylistException
import com.pacebeat.app.data.youtube.LocalStorageException
import com.pacebeat.app.data.youtube.OkHttpDownloader
import com.pacebeat.app.data.youtube.TransientHttpException
import com.pacebeat.app.data.youtube.collectPlaylistItems
import com.pacebeat.app.data.youtube.rankAudioCandidates
import com.pacebeat.app.data.youtube.replaceAudioFile
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.schabi.newpipe.extractor.ListExtractor.InfoItemsPage
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.downloader.Request as ExtractorRequest
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType

class YouTubeDownloadReliabilityTest {
    @get:Rule val folder = TemporaryFolder()
    private val first = AudioCandidate("https://cdn.googlevideo.com/first", "m4a", 192, true)
    private val second = first.copy(url = "https://cdn.googlevideo.com/second", kbps = 128)
    private val requests = mutableListOf<Request>()
    private val delays = mutableListOf<Long>()

    private fun client(audio: String = "audio", status: (Request) -> Int = { 200 }) =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(status(request)).message("offline")
                .body(audio.toResponseBody()).build()
        }.build()
    private fun downloader(audio: String = "audio", status: (Request) -> Int = { 200 }) =
        AudioCacheDownloader(client(audio, status)) { delays += it }

    private val playerRequest = ExtractorRequest.Builder().get("https://www.youtube.com/player")
        .automaticLocalizationHeader(false).build()

    @Test fun player503IsRetryableAndRefreshesExtraction() = runBlocking {
        val player = OkHttpDownloader(client { if (requests.size == 1) 503 else 200 })
        var failure: IOException? = null
        val saved = downloader().save(folder.root, "track") {
            try {
                player.execute(playerRequest)
            } catch (e: IOException) {
                failure = e
                throw e
            }
            listOf(first)
        }
        assertEquals(503, (failure as TransientHttpException).code)
        assertEquals(listOf("/player", "/player", "/first"), requests.map { it.url.encodedPath })
        assertEquals(listOf(500L), delays)
        assertEquals("audio", saved.readText())
    }

    @Test fun player429StopsExtractionImmediately() {
        val player = OkHttpDownloader(client { 429 })
        assertThrows(ReCaptchaException::class.java) {
            runBlocking {
                downloader().save(folder.root, "track") {
                    player.execute(playerRequest)
                    listOf(first)
                }
            }
        }
        assertEquals(1, requests.size)
        assertTrue(delays.isEmpty())
    }

    @Test fun failedDiskWriteStopsBeforeFallbackOrReextraction() {
        val cache = AudioCacheDownloader(client(), openOutput = {
            object : OutputStream() {
                override fun write(b: Int) = throw IOException("disk full")
            }
        }) { delays += it }
        var extractions = 0
        assertThrows(LocalStorageException::class.java) {
            runBlocking {
                cache.save(folder.root, "track") {
                    extractions++
                    listOf(first, second)
                }
            }
        }
        assertEquals(1, extractions)
        assertEquals(1, requests.size)
        assertTrue(delays.isEmpty())
    }

    @Test fun failedMoveKeepsExistingAudio() {
        val target = folder.newFile("track.m4a").apply { writeText("original") }
        assertThrows(LocalStorageException::class.java) {
            replaceAudioFile(folder.root.resolve("missing.part"), target)
        }
        assertEquals("original", target.readText())
    }

    @Test fun cancellingInFlightStopsCallBeforeInterceptorReturns() = runBlocking {
        val started = CompletableDeferred<Call>()
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            started.complete(chain.call())
            release.await()
            throw IOException("interrupted")
        }.build()
        val job = launch {
            AudioCacheDownloader(client) { delays += it }.save(folder.root, "track") { listOf(first, second) }
        }
        try {
            val call = started.await()
            job.cancel()
            assertTrue(call.isCanceled())
        } finally {
            release.countDown()
            job.join()
        }
        assertTrue(job.isCancelled)
        assertEquals(1, requests.size)
        assertTrue(delays.isEmpty())
        assertFalse(folder.root.resolve("track.part").exists())
    }

    @Test fun ranksByFormatThenBitrateAndKeepsBestDuplicate() {
        val high = first.copy(url = "high", kbps = 256)
        val webm = AudioCandidate("opus", "webm", 320, false)
        val slow = webm.copy(url = "slow", kbps = 96)
        val ranked = rankAudioCandidates(listOf(slow, high, second, first.copy(kbps = 64), webm, first))
        assertEquals(listOf(first, second, high, webm, slow), ranked)
    }

    @Test fun forbiddenFallsBackWithoutReextracting() = runBlocking {
        var extractions = 0
        val saved = downloader { if (it.url.encodedPath == "/first") 403 else 200 }
            .save(folder.root, "track") {
                extractions++
                listOf(first, second)
            }
        assertEquals("audio", saved.readText())
        assertEquals(listOf("/first", "/second"), requests.map { it.url.encodedPath })
        assertEquals(1, extractions)
        assertTrue(delays.isEmpty())
    }

    @Test fun exhaustedStreamsRefreshSignedUrls() = runBlocking {
        var extractions = 0
        val saved = downloader { if (it.url.encodedPath == "/fresh") 200 else 503 }
            .save(folder.root, "track") {
                if (++extractions == 1) listOf(first, second)
                else listOf(first.copy(url = "https://cdn.googlevideo.com/fresh"))
            }
        assertEquals("audio", saved.readText())
        assertEquals(listOf("/first", "/second", "/fresh"), requests.map { it.url.encodedPath })
        assertEquals(listOf(500L), delays)
    }

    @Test fun extractionNetworkFailureStopsAfterThreeAttempts() {
        var extractions = 0
        assertThrows(IOException::class.java) {
            runBlocking {
                downloader().save(folder.root, "track") {
                    extractions++
                    throw IOException()
                }
            }
        }
        assertEquals(3, extractions)
        assertEquals(listOf(500L, 1500L), delays)
    }

    @Test fun rateLimitDoesNotTryAnotherStream() {
        assertThrows(ReCaptchaException::class.java) {
            runBlocking { downloader { 429 }.save(folder.root, "track") { listOf(first, second) } }
        }
        assertEquals(1, requests.size)
        assertTrue(delays.isEmpty())
    }

    @Test fun terminalExtractionFailuresAreNeverRetried() {
        for (failure in listOf(
            CancellationException(), IllegalArgumentException(),
            ReCaptchaException("limited", first.url)
        )) {
            var extractions = 0
            val thrown = assertThrows(Exception::class.java) {
                runBlocking {
                    downloader().save(folder.root, "track") {
                        extractions++
                        throw failure
                    }
                }
            }
            assertEquals(failure.javaClass, thrown.javaClass)
            assertEquals(1, extractions)
            assertTrue(delays.isEmpty())
        }
    }

    @Test fun emptyResponsesNeverReplaceExistingFile() {
        val target = folder.newFile("track.m4a").apply { writeText("original") }
        assertThrows(IOException::class.java) {
            runBlocking { downloader(audio = "").save(folder.root, "track") { listOf(first) } }
        }
        assertEquals(3, requests.size)
        assertFalse(folder.root.resolve("track.part").exists())
        assertEquals("original", target.readText())
    }

    @Test fun browserRequestReplacesStaleFile() = runBlocking {
        val target = folder.newFile("track.m4a").apply { writeText("stale content") }
        val result = downloader().save(folder.root, "track") { listOf(first) }
        assertEquals(target, result)
        assertEquals("audio", result.readText())
        assertFalse(folder.root.resolve("track.part").exists())
        val request = requests.single()
        assertTrue(request.header("User-Agent").orEmpty().startsWith("Mozilla/5.0"))
        assertEquals("ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7", request.header("Accept-Language"))
    }

    private data class Reply(
        val code: Int,
        val range: String?,
        val body: ResponseBody,
        val encodings: List<String> = emptyList()
    )

    private fun partial(range: String, audio: String) = Reply(206, range, audio.toResponseBody())

    private fun rangedDownloader(
        chunkSize: Long = 10L,
        openOutput: (File) -> OutputStream = { it.outputStream() },
        respond: (Call) -> Reply
    ): AudioCacheDownloader {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            val reply = respond(chain.call())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(reply.code).message("offline")
                .apply {
                    reply.range?.let { header("Content-Range", it) }
                    reply.encodings.forEach { addHeader("Content-Encoding", it) }
                }
                .body(reply.body).build()
        }.build()
        return AudioCacheDownloader(client, chunkSizeBytes = chunkSize, openOutput = openOutput) { delays += it }
    }

    @Test fun encodedResponsesNeverWriteOrReplaceAudioBeforeIdentityFallback() = runBlocking {
        val target = folder.newFile("track.m4a")
        for (code in listOf(200, 206)) {
            for (encodings in listOf(listOf("gzip"), listOf("gzip, identity"), listOf("gzip", "identity"))) {
                target.writeText("original")
                val cache = rangedDownloader(openOutput = { temp ->
                    assertEquals(0L, temp.length())
                    temp.outputStream()
                }) { call ->
                    if (call.request().url.toString() == first.url) {
                        Reply(code, if (code == 206) "bytes 0-4/5" else null, "wrong".toResponseBody(), encodings)
                    } else {
                        assertEquals("original", target.readText())
                        partial("bytes 0-4/5", "fresh").copy(encodings = listOf("Identity"))
                    }
                }
                val result = cache.save(folder.root, "track") { listOf(first, second) }
                assertEquals("fresh", result.readText())
            }
        }
        assertTrue(requests.all { it.header("Accept-Encoding") == "identity" })
        assertTrue(delays.isEmpty())
    }

    @Test fun oversizedUnknownLengthChunkStopsBeforeExcessWriteAndFallsBack() = runBlocking {
        val cache = rangedDownloader(openOutput = { temp ->
            assertTrue(temp.length() <= 5L)
            temp.outputStream()
        }) { call ->
            if (call.request().url.toString() == first.url) {
                Reply(206, "bytes 0-4/5", Buffer().writeUtf8("excess").asResponseBody(contentLength = -1L))
            } else {
                partial("bytes 0-4/5", "fresh")
            }
        }
        val result = cache.save(folder.root, "track") { listOf(first, second) }
        assertEquals(listOf(first.url, second.url), requests.map { it.url.toString() })
        assertEquals("fresh", result.readText())
        assertTrue(delays.isEmpty())
    }

    @Test fun sequentialRangesAssembleAudioAndClampLastRequest() = runBlocking {
        val cache = rangedDownloader {
            when (requests.size) {
                1 -> partial("bytes 0-9/25", "abcdefghij")
                2 -> partial("bytes 10-19/25", "klmnopqrst")
                3 -> partial("bytes 20-24/25", "uvwxy")
                else -> error("Unexpected extra request")
            }
        }
        val result = cache.save(folder.root, "track") { listOf(first) }
        assertEquals(listOf("bytes=0-9", "bytes=10-19", "bytes=20-24"), requests.map { it.header("Range") })
        assertEquals("abcdefghijklmnopqrstuvwxy", result.readText())
    }

    @Test fun serverClampedSmallFileNeedsOnlyOneRequest() = runBlocking {
        val cache = rangedDownloader { partial("Bytes  0 - 4 / 5", "audio") }
        val result = cache.save(folder.root, "track") { listOf(first) }
        assertEquals("bytes=0-9", requests.single().header("Range"))
        assertEquals("audio", result.readText())
    }

    @Test fun expiredSecondRangeRestartsNextCandidateFromZero() = runBlocking {
        val cache = rangedDownloader {
            when (requests.size) {
                1 -> partial("bytes 0-9/15", "discard-me")
                2 -> Reply(403, null, "".toResponseBody())
                3 -> partial("bytes 0-4/5", "fresh")
                else -> error("Unexpected extra request")
            }
        }
        val result = cache.save(folder.root, "track") { listOf(first, second) }
        assertEquals(listOf(first.url, first.url, second.url), requests.map { it.url.toString() })
        assertEquals(listOf("bytes=0-9", "bytes=10-14", "bytes=0-9"), requests.map { it.header("Range") })
        assertEquals("fresh", result.readText())
        assertTrue(delays.isEmpty())
    }

    @Test fun invalidSecondRangeNeverReplacesExistingAudio() {
        val target = folder.newFile("track.m4a").apply { writeText("original") }
        val invalid = mapOf<String, () -> Reply>(
            "wrong start" to { partial("bytes 4-8/10", "fghij") },
            "changed total" to { partial("bytes 5-9/11", "fghij") },
            "invalid total" to { partial("bytes 5-9/9", "fghij") },
            "malformed header" to { partial("bytes 5-9/10 extra", "fghij") },
            "full response" to { Reply(200, null, "abcdefghij".toResponseBody()) },
            "wrong length" to { partial("bytes 5-9/10", "fghi") },
            "truncated body" to { Reply(206, "bytes 5-9/10", Buffer().writeUtf8("fghi").asResponseBody()) }
        )
        for ((reason, reply) in invalid) {
            val cache = rangedDownloader(5L) { call ->
                if (call.request().header("Range") == "bytes=0-4") partial("bytes 0-4/10", "abcde") else reply()
            }
            assertThrows(reason, IOException::class.java) {
                runBlocking { cache.save(folder.root, "track") { listOf(first) } }
            }
            assertEquals(reason, "original", target.readText())
            assertFalse(reason, folder.root.resolve("track.part").exists())
        }
    }

    @Test fun unknownTotalEndsOnShortChunk() = runBlocking {
        val cache = rangedDownloader(3L) {
            if (requests.size == 1) partial("bytes 0-2/*", "aud") else partial("bytes 3-4/*", "io")
        }
        val result = cache.save(folder.root, "track") { listOf(first) }
        assertEquals("audio", result.readText())
        assertEquals(2, requests.size)
    }

    @Test fun unknownTotalEndsOnMatchingUnsatisfiedRange() = runBlocking {
        val cache = rangedDownloader(5L) {
            if (requests.size == 1) partial("bytes 0-4/*", "audio") else Reply(416, "bytes */5", "".toResponseBody())
        }
        val result = cache.save(folder.root, "track") { listOf(first) }
        assertEquals("audio", result.readText())
        assertEquals(listOf("bytes=0-4", "bytes=5-9"), requests.map { it.header("Range") })
    }

    @Test fun mismatchedUnsatisfiedRangeFailsWithoutRetry() {
        val cache = rangedDownloader(5L) {
            if (requests.size == 1) partial("bytes 0-4/*", "audio") else Reply(416, "bytes */6", "".toResponseBody())
        }
        assertThrows(IOException::class.java) {
            runBlocking { cache.save(folder.root, "track") { listOf(first, second) } }
        }
        assertEquals(2, requests.size)
        assertFalse(folder.root.resolve("track.m4a").exists())
        assertFalse(folder.root.resolve("track.part").exists())
    }

    @Test fun cancellingSecondChunkImmediatelyAbortsCallAndRemovesPartialFile() = runBlocking {
        val started = CompletableDeferred<Call>()
        val release = CountDownLatch(1)
        val cache = rangedDownloader(5L) { call ->
            if (requests.size == 1) partial("bytes 0-4/10", "abcde") else {
                started.complete(call)
                release.await()
                throw IOException("interrupted")
            }
        }
        val job = launch { cache.save(folder.root, "track") { listOf(first, second) } }
        try {
            val call = withTimeout(10_000L) { started.await() }
            assertEquals("bytes=5-9", call.request().header("Range"))
            job.cancel()
            assertTrue(call.isCanceled())
        } finally {
            release.countDown()
            job.join()
        }
        assertTrue(job.isCancelled)
        assertEquals(2, requests.size)
        assertFalse(folder.root.resolve("track.part").exists())
        assertFalse(folder.root.resolve("track.m4a").exists())
    }

    @Test fun continuationHttp400JsonRejectsIncompleteSnapshot() {
        val errorJson = """{"error":{"code":400,"message":"Invalid continuation token","status":"INVALID_ARGUMENT"}}"""
        val browseDownloader = OkHttpDownloader(client(audio = errorJson) {
            if (it.url.encodedPath == "/playlist") 200 else 400
        })
        val page1Item = StreamInfoItem(0, "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "First", StreamType.AUDIO_STREAM)
        val initialRequest = ExtractorRequest.Builder().get("https://www.youtube.com/playlist")
            .automaticLocalizationHeader(false).build()
        val continuationRequest = ExtractorRequest.Builder()
            .post("https://www.youtube.com/youtubei/v1/browse", """{"continuation":"token2"}""".toByteArray())
            .automaticLocalizationHeader(false).build()

        assertThrows(IncompletePlaylistException::class.java) {
            runBlocking {
                OkHttpDownloader.runCancellable { scope ->
                    browseDownloader.execute(initialRequest)
                    assertFalse(scope.hadUnsuccessfulHttp)
                    collectPlaylistItems(
                        scope = scope,
                        initialItems = listOf(page1Item),
                        initialHadErrors = scope.hadUnsuccessfulHttp,
                        initialNextPage = Page("https://www.youtube.com/youtubei/v1/browse", "token2")
                    ) {
                        val response = browseDownloader.execute(continuationRequest)
                        assertEquals(400, response.responseCode())
                        // Simulate NewPipe parsing missing fields as an empty final page without errors.
                        InfoItemsPage(emptyList(), null, emptyList())
                    }
                }
            }
        }
    }

    @Test fun continuationHttp200CompletesCleanly() = runBlocking {
        val browseDownloader = OkHttpDownloader(client(audio = "{}") { 200 })
        val page1Item = StreamInfoItem(0, "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "First", StreamType.AUDIO_STREAM)
        val page2Item = StreamInfoItem(0, "https://www.youtube.com/watch?v=abcdefghijk", "Second", StreamType.AUDIO_STREAM)
        val continuationRequest = ExtractorRequest.Builder()
            .post("https://www.youtube.com/youtubei/v1/browse", """{"continuation":"token2"}""".toByteArray())
            .automaticLocalizationHeader(false).build()

        val (items, complete) = OkHttpDownloader.runCancellable { scope ->
            collectPlaylistItems(
                scope = scope,
                initialItems = listOf(page1Item),
                initialHadErrors = false,
                initialNextPage = Page("https://www.youtube.com/youtubei/v1/browse", "token2")
            ) {
                browseDownloader.execute(continuationRequest)
                InfoItemsPage(listOf(page2Item), null, emptyList())
            }
        }
        assertTrue(complete)
        assertEquals(listOf(page1Item, page2Item), items)
    }
}
