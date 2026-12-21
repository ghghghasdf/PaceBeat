package com.pacebeat.app.data.local

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.pacebeat.app.domain.model.Track
import com.pacebeat.app.domain.model.TrackSourceType
import java.io.File
import java.util.UUID

private fun validatedId(id: String): String {
    require(id.matches(Regex("[a-zA-Z0-9_-]+")))
    return id
}

internal fun localTrackId(trackId: String?): String =
    trackId?.let(::validatedId) ?: "local_${UUID.randomUUID()}"

internal fun artworkFile(cacheDir: File, id: String): File =
    File(cacheDir, "artwork/${validatedId(id)}.img")

internal suspend fun deleteArtworkIfOrphaned(cacheDir: File, id: String, stillReferenced: suspend () -> Boolean) {
    val file = runCatching { artworkFile(cacheDir, id).takeIf { it.isFile } }.getOrNull() ?: return
    if (!stillReferenced()) runCatching { file.delete() }
}

internal fun MediaMetadataRetriever.cacheArtwork(target: File): Uri? {
    val picture = embeddedPicture?.takeIf { it.isNotEmpty() } ?: return null
    val directory = checkNotNull(target.parentFile)
    directory.mkdirs()
    val temp = File.createTempFile("cover", ".tmp", directory)
    try {
        temp.writeBytes(picture)
        check(temp.renameTo(target))
        return Uri.fromFile(target)
    } finally {
        temp.delete()
    }
}

class LocalAudioImporter(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    private val directory = File(context.filesDir, "local_audio")
    private val app = context.applicationContext

    fun displayName(uri: Uri): String =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null
        }?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "알 수 없는 파일"

    fun importAudio(uri: Uri, trackId: String? = null): Track {
        val name = displayName(uri)
        val id = localTrackId(trackId)
        val extension = name.substringAfterLast('.', "").takeIf { it.matches(Regex("[a-zA-Z0-9]+")) } ?: "audio"
        directory.mkdirs()
        val file = File(directory, "$id.$extension")
        var artwork: File? = null
        try {
            val input = checkNotNull(resolver.openInputStream(uri)) { "음원 파일을 열 수 없습니다." }
            input.use { source -> file.outputStream().use { source.copyTo(it) } }
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                fun metadata(key: Int) = retriever.extractMetadata(key)?.takeIf { it.isNotBlank() }
                check(metadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes") { "음원이 없는 파일입니다." }
                return Track(
                    id = id,
                    title = metadata(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: name.substringBeforeLast('.'),
                    artist = metadata(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: "알 수 없는 아티스트",
                    sourceType = TrackSourceType.LOCAL,
                    sourceUri = uri.toString(),
                    thumbnailUrl = runCatching {
                        val target = artworkFile(app.cacheDir, id)
                        artwork = target
                        retriever.cacheArtwork(target)?.toString()
                    }.getOrNull(),
                    durationMs = metadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L,
                    cachedFilePath = file.absolutePath,
                    addedAtMs = System.currentTimeMillis()
                )
            } finally {
                retriever.release()
            }
        } catch (e: Exception) {
            runCatching { artwork?.delete() }
            file.delete()
            throw e
        }
    }
}
