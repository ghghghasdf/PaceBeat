package com.pacebeat.app.data.local

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.pacebeat.app.domain.model.Track
import com.pacebeat.app.domain.model.TrackSourceType
import java.io.File
import java.util.UUID

class LocalAudioImporter(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    private val directory = File(context.filesDir, "local_audio")

    fun displayName(uri: Uri): String =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null
        }?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "알 수 없는 파일"

    fun importAudio(uri: Uri): Track {
        val name = displayName(uri)
        val id = "local_${UUID.randomUUID()}"
        val extension = name.substringAfterLast('.', "").takeIf { it.matches(Regex("[a-zA-Z0-9]+")) } ?: "audio"
        directory.mkdirs()
        val file = File(directory, "$id.$extension")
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
                    durationMs = metadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L,
                    cachedFilePath = file.absolutePath,
                    addedAtMs = System.currentTimeMillis()
                )
            } finally {
                retriever.release()
            }
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }
}
