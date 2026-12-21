package com.pacebeat.app.data.youtube

import com.pacebeat.app.domain.log.DiagnosticLog
import com.pacebeat.app.domain.model.Playlist
import com.pacebeat.app.domain.model.PlaylistWithTracks
import com.pacebeat.app.domain.model.Track
import com.pacebeat.app.domain.model.TrackSourceType
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.ListExtractor.InfoItemsPage
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem

object YouTubeUrlHelper {
    data class Link(val id: String, val isPlaylist: Boolean) {
        val url = if (isPlaylist) "https://www.youtube.com/playlist?list=$id"
            else "https://www.youtube.com/watch?v=$id"
    }

    fun parse(input: String): Link? {
        val text = input.trim()
        val url = (if ("://" in text) text else "https://$text").toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        val short = url.host == "youtu.be"
        if (!short && url.host !in setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com")) {
            return null
        }
        val path = url.encodedPath.trimEnd('/')
        if (!short && path.startsWith("/shorts/")) return videoLink(path.removePrefix("/shorts/"))
        if (!short && path !in setOf("/playlist", "/watch")) return null
        val playlist = url.queryParameter("list")
        if (playlist != null && playlist.matches(Regex("[\\w-]+"))) return Link(playlist, true)
        val video = when {
            short -> path.removePrefix("/")
            path == "/watch" -> url.queryParameter("v")
            else -> null
        }
        return videoLink(video)
    }

    private fun videoLink(id: String?) =
        id?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{11}")) }?.let { Link(it, false) }
}

data class YouTubePlaylistSnapshot(val collection: PlaylistWithTracks, val isComplete: Boolean)

internal class IncompletePlaylistException : IOException("재생목록 전체를 불러오지 못했습니다. 잠시 후 다시 시도하세요.")

class YouTubeExtractorService(private val client: OkHttpClient = OkHttpClient()) {
    private companion object {
        var initialized = false
    }

    init {
        synchronized(Companion) {
            if (!initialized) {
                NewPipe.init(OkHttpDownloader(client))
                initialized = true
            }
        }
    }

    private suspend fun <T> withYouTubeErrors(block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: ReCaptchaException) {
        currentCoroutineContext().ensureActive()
        throw IOException("YouTube 요청이 제한되었습니다. 잠시 후 다시 시도하세요.", e)
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        if (e is IncompletePlaylistException || e is LocalStorageException) throw e
        throw IOException("YouTube에 연결할 수 없습니다. 네트워크 상태를 확인하세요.", e)
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        throw IOException("콘텐츠를 불러올 수 없습니다. 주소와 공개 설정(공개 또는 일부 공개)을 확인하세요.", e)
    }

    suspend fun fetchPlaylistOrVideo(url: String): PlaylistWithTracks = fetchPlaylistSnapshot(url).collection

    suspend fun fetchPlaylistSnapshot(url: String): YouTubePlaylistSnapshot {
        val link = requireNotNull(YouTubeUrlHelper.parse(url)) { "올바른 YouTube 재생목록 또는 영상 주소를 입력하세요." }
        return withYouTubeErrors { OkHttpDownloader.runCancellable { scope ->
            val now = System.currentTimeMillis()
            fun track(id: String, name: String, uploader: String?, duration: Long, images: List<Image>) = Track(
                id = "yt_$id", title = name, artist = uploader.orEmpty(), sourceType = TrackSourceType.YOUTUBE,
                sourceUri = YouTubeUrlHelper.Link(id, false).url, durationMs = duration.coerceAtLeast(0) * 1000,
                thumbnailUrl = images.maxByOrNull { it.width }?.url, addedAtMs = now
            )
            if (!link.isPlaylist) {
                val info = StreamInfo.getInfo(ServiceList.YouTube, link.url)
                val item = track(link.id, info.name, info.uploaderName, info.duration, info.thumbnails)
                val collection = PlaylistWithTracks(
                    Playlist(item.id, item.title, link.url, thumbnailUrl = item.thumbnailUrl, createdAtMs = now),
                    listOf(item)
                )
                YouTubePlaylistSnapshot(collection, info.errors.isEmpty() && !scope.hadUnsuccessfulHttp)
            } else {
                val info = PlaylistInfo.getInfo(ServiceList.YouTube, link.url)
                val (items, complete) = collectPlaylistItems(
                    scope = scope,
                    initialItems = info.relatedItems,
                    initialHadErrors = info.errors.isNotEmpty() || scope.hadUnsuccessfulHttp,
                    initialNextPage = info.nextPage.takeIf { info.hasNextPage() }
                ) { next -> PlaylistInfo.getMoreItems(ServiceList.YouTube, link.url, next) }
                val tracks = items.mapNotNull { item ->
                    val video = YouTubeUrlHelper.parse(item.url)?.takeUnless { it.isPlaylist } ?: return@mapNotNull null
                    track(video.id, item.name, item.uploaderName, item.duration, item.thumbnails)
                }.distinctBy { it.id }
                check(tracks.isNotEmpty())
                val collection = PlaylistWithTracks(
                    Playlist("list_${link.id}", info.name, link.url, createdAtMs = now,
                        thumbnailUrl = info.thumbnails.maxByOrNull { it.width }?.url ?: tracks.first().thumbnailUrl),
                    tracks
                )
                YouTubePlaylistSnapshot(collection, complete)
            }
        } }
    }

    private val AudioStream.kbps: Int
        get() = if (bitrate > 0) bitrate / 1000 else averageBitrate

    suspend fun downloadAudioToCache(videoUrl: String, targetDir: File, fileId: String): File {
        require(fileId.matches(Regex("[\\w-]+")))
        return withYouTubeErrors {
            AudioCacheDownloader(client).save(targetDir, fileId) { extractAudio(videoUrl) }
        }
    }

    private suspend fun extractAudio(videoUrl: String) = OkHttpDownloader.runCancellable {
        StreamInfo.getInfo(ServiceList.YouTube, videoUrl).audioStreams.filter {
            it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP &&
                it.content.toHttpUrlOrNull() != null
        }.map {
            AudioCandidate(it.content, it.format?.suffix ?: "audio", it.kbps,
                it.format == MediaFormat.M4A || it.codec?.startsWith("mp4a") == true)
        }
    }
}

internal data class AudioCandidate(val url: String, val suffix: String, val kbps: Int, val isAac: Boolean)

internal fun collectPlaylistItems(
    scope: OkHttpDownloader.CallScope,
    initialItems: List<StreamInfoItem>,
    initialHadErrors: Boolean,
    initialNextPage: Page?,
    loadMore: (Page) -> InfoItemsPage<StreamInfoItem>
): Pair<List<StreamInfoItem>, Boolean> {
    var hadErrors = initialHadErrors
    val items = initialItems.toMutableList()
    val seen = mutableSetOf<List<Any?>>()
    var next = initialNextPage
    while (next != null) {
        if (!seen.add(listOf(next.url, next.id, next.ids, next.body?.asList()))) {
            throw IncompletePlaylistException()
        }
        check(seen.size <= 2000) { "재생목록 페이지 수가 너무 많습니다." }
        scope.resetUnsuccessfulHttp()
        val page = loadMore(next)
        if (scope.hadUnsuccessfulHttp) throw IncompletePlaylistException()
        if (page.errors.isNotEmpty()) hadErrors = true
        items.addAll(page.items)
        next = page.nextPage.takeIf { page.hasNextPage() }
    }
    return items to !hadErrors
}

internal fun rankAudioCandidates(streams: List<AudioCandidate>) = streams.sortedWith(
    compareBy<AudioCandidate> {
        when {
            !it.isAac -> 2
            it.kbps in 1..192 -> 0
            else -> 1
        }
    }.thenByDescending { it.kbps }
).distinctBy { it.url }

internal class LocalStorageException(cause: IOException) :
    IOException("저장 공간이 부족하거나 오디오 파일을 저장할 수 없습니다.", cause)

private inline fun <T> localStorage(block: () -> T): T = try {
    block()
} catch (e: IOException) {
    throw LocalStorageException(e)
}

internal fun replaceAudioFile(temp: File, target: File) {
    localStorage {
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            if (!temp.renameTo(target)) throw IOException("오디오 파일을 저장할 수 없습니다.")
        }
    }
}

internal class AudioCacheDownloader(
    private val client: OkHttpClient,
    private val openOutput: (File) -> OutputStream = { it.outputStream() },
    private val backoff: suspend (Long) -> Unit = { delay(it) }
) {
    private class HttpFailure(val code: Int) : IOException("오디오 다운로드 실패 (HTTP $code)")

    private suspend fun transientFailure(e: Exception, attempt: Int, stage: String): Boolean {
        currentCoroutineContext().ensureActive()
        val causes = generateSequence<Throwable>(e) { it.cause }.toList()
        causes.filterIsInstance<CancellationException>().firstOrNull()?.let { throw it }
        val http = causes.filterIsInstance<HttpFailure>().firstOrNull()
        val transientHttp = causes.filterIsInstance<TransientHttpException>().firstOrNull()
        val limited = causes.any { it is ReCaptchaException }
        val reason = when {
            limited -> "HTTP 429"
            transientHttp != null -> "HTTP ${transientHttp.code}"
            http != null -> "HTTP ${http.code}"
            else -> causes.last().javaClass.simpleName
        }
        DiagnosticLog.record("YouTube", "attempt=$attempt $stage $reason")
        if (limited || causes.any { it is IllegalArgumentException }) return false
        return if (http != null) http.code in setOf(403, 404, 408, 410) || http.code in 500..599
            else causes.any { it is IOException }
    }

    suspend fun save(targetDir: File, fileId: String, extract: suspend () -> List<AudioCandidate>): File =
        withContext(Dispatchers.IO) {
            localStorage { Files.createDirectories(targetDir.toPath()) }
            val temp = File(targetDir, "$fileId.part")
            try {
                for (attempt in 1..3) {
                    if (attempt > 1) backoff(if (attempt == 2) 500L else 1500L)
                    currentCoroutineContext().ensureActive()
                    val streams = try {
                        rankAudioCandidates(extract())
                    } catch (e: Exception) {
                        if (!transientFailure(e, attempt, "extract") || attempt == 3) throw e
                        continue
                    }
                    check(streams.isNotEmpty()) { "다운로드할 수 있는 오디오가 없습니다." }
                    for ((index, stream) in streams.withIndex()) {
                        try {
                            download(stream.url, temp)
                        } catch (e: LocalStorageException) {
                            currentCoroutineContext().ensureActive()
                            DiagnosticLog.record("YouTube", "attempt=$attempt ${stream.suffix} ${stream.kbps}kbps LocalStorageException")
                            throw e
                        } catch (e: Exception) {
                            if (!transientFailure(e, attempt, "${stream.suffix} ${stream.kbps}kbps") ||
                                (attempt == 3 && index == streams.lastIndex)) throw e
                            continue
                        }
                        currentCoroutineContext().ensureActive()
                        val target = File(targetDir, "$fileId.${stream.suffix}")
                        replaceAudioFile(temp, target)
                        return@withContext target
                    }
                }
                error("다운로드할 수 있는 오디오가 없습니다.")
            } finally {
                temp.delete()
            }
        }

    private suspend fun download(url: String, temp: File) = OkHttpDownloader.runCancellable { scope ->
        val call = client.newCall(Request.Builder().url(url)
            .header("User-Agent", OkHttpDownloader.USER_AGENT)
            .header("Accept-Language", "ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7")
            .build())
        scope.register(call)
        try {
            call.execute().use { response ->
                if (response.code == 429) throw ReCaptchaException("요청이 너무 많습니다.", response.request.url.host)
                if (!response.isSuccessful) throw HttpFailure(response.code)
                val body = response.body ?: throw IOException("오디오 응답이 없습니다.")
                val input = body.byteStream()
                val output = localStorage { openOutput(temp) }
                try {
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        localStorage { output.write(buffer, 0, count) }
                    }
                    localStorage { output.flush() }
                } finally {
                    localStorage { output.close() }
                }
                if (temp.length() == 0L || (body.contentLength() >= 0 && temp.length() != body.contentLength())) {
                    throw IOException("오디오 다운로드가 완료되지 않았습니다.")
                }
            }
        } finally {
            scope.unregister(call)
        }
    }
}
