package com.pacebeat.app.data.youtube

import com.pacebeat.app.domain.model.Playlist
import com.pacebeat.app.domain.model.PlaylistWithTracks
import com.pacebeat.app.domain.model.Track
import com.pacebeat.app.domain.model.TrackSourceType
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo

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

    private suspend fun <T> extract(block: () -> T): T = try {
        OkHttpDownloader.runCancellable(block)
    } catch (e: CancellationException) {
        throw e
    } catch (e: ReCaptchaException) {
        currentCoroutineContext().ensureActive()
        throw IOException("YouTube 요청이 제한되었습니다. 잠시 후 다시 시도하세요.", e)
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        throw IOException("YouTube에 연결할 수 없습니다. 네트워크 상태를 확인하세요.", e)
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        throw IOException("콘텐츠를 불러올 수 없습니다. 주소와 공개 설정(공개 또는 일부 공개)을 확인하세요.", e)
    }

    suspend fun fetchPlaylistOrVideo(url: String): PlaylistWithTracks {
        val link = requireNotNull(YouTubeUrlHelper.parse(url)) { "올바른 YouTube 재생목록 또는 영상 주소를 입력하세요." }
        return extract {
            val now = System.currentTimeMillis()
            fun track(id: String, name: String, uploader: String?, duration: Long, images: List<Image>) = Track(
                id = "yt_$id", title = name, artist = uploader.orEmpty(), sourceType = TrackSourceType.YOUTUBE,
                sourceUri = YouTubeUrlHelper.Link(id, false).url, durationMs = duration.coerceAtLeast(0) * 1000,
                thumbnailUrl = images.maxByOrNull { it.width }?.url, addedAtMs = now
            )
            if (!link.isPlaylist) {
                val info = StreamInfo.getInfo(ServiceList.YouTube, link.url)
                val item = track(link.id, info.name, info.uploaderName, info.duration, info.thumbnails)
                PlaylistWithTracks(
                    Playlist(item.id, item.title, link.url, thumbnailUrl = item.thumbnailUrl, createdAtMs = now),
                    listOf(item)
                )
            } else {
                val info = PlaylistInfo.getInfo(ServiceList.YouTube, link.url)
                val items = info.relatedItems.toMutableList()
                val seen = mutableSetOf<List<Any?>>()
                var next = info.nextPage.takeIf { info.hasNextPage() }
                while (next != null) {
                    if (!seen.add(listOf(next.url, next.id, next.ids, next.body?.asList()))) break
                    check(seen.size <= 2000) { "재생목록 페이지 수가 너무 많습니다." }
                    val page = PlaylistInfo.getMoreItems(ServiceList.YouTube, link.url, next)
                    items.addAll(page.items)
                    next = page.nextPage.takeIf { page.hasNextPage() }
                }
                val tracks = items.mapNotNull { item ->
                    val video = YouTubeUrlHelper.parse(item.url)?.takeUnless { it.isPlaylist } ?: return@mapNotNull null
                    track(video.id, item.name, item.uploaderName, item.duration, item.thumbnails)
                }.distinctBy { it.id }
                check(tracks.isNotEmpty())
                PlaylistWithTracks(
                    Playlist("list_${link.id}", info.name, link.url, createdAtMs = now,
                        thumbnailUrl = info.thumbnails.maxByOrNull { it.width }?.url ?: tracks.first().thumbnailUrl),
                    tracks
                )
            }
        }
    }

    private val AudioStream.kbps: Int
        get() = if (bitrate > 0) bitrate / 1000 else averageBitrate

    suspend fun downloadAudioToCache(videoUrl: String, targetDir: File, fileId: String): File {
        require(fileId.matches(Regex("[\\w-]+")))
        val stream = extract {
            val streams = StreamInfo.getInfo(ServiceList.YouTube, videoUrl).audioStreams.filter {
                it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP
            }
            streams.filter {
                it.kbps in 1..192 && (it.format == MediaFormat.M4A || it.codec?.startsWith("mp4a") == true)
            }.maxByOrNull { it.kbps } ?: streams.maxByOrNull { it.kbps }
        } ?: error("다운로드할 수 있는 오디오가 없습니다.")

        return withContext(Dispatchers.IO) {
            targetDir.mkdirs()
            val target = File(targetDir, "$fileId.${stream.format?.suffix ?: "audio"}")
            val temp = File(targetDir, "$fileId.part")
            try {
                download(stream.content, temp)
                currentCoroutineContext().ensureActive()
                check(temp.renameTo(target)) { "오디오 파일을 저장할 수 없습니다." }
                target
            } finally {
                temp.delete()
            }
        }
    }

    private suspend fun download(url: String, temp: File) = suspendCancellableCoroutine<Unit> { continuation ->
        val call = client.newCall(Request.Builder().url(url).build())
        continuation.invokeOnCancellation { call.cancel() }
        continuation.resumeWith(runCatching {
            call.execute().use { response ->
                check(response.isSuccessful) { "오디오 다운로드 실패 (HTTP ${response.code})" }
                val body = checkNotNull(response.body) { "오디오 응답이 없습니다." }
                temp.outputStream().use { body.byteStream().copyTo(it) }
                check(temp.length() > 0 && (body.contentLength() < 0 || temp.length() == body.contentLength())) {
                    "오디오 다운로드가 완료되지 않았습니다."
                }
            }
        })
    }
}
