package com.pacebeat.app.data.update

import com.pacebeat.app.domain.model.AppReleaseInfo
import java.net.URI
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

sealed interface ReleaseParseResult {
    data class Valid(val release: AppReleaseInfo) : ReleaseParseResult
    data object DraftOrPrerelease : ReleaseParseResult
    data class NoApkAsset(val versionTag: String) : ReleaseParseResult
    data object InvalidPayload : ReleaseParseResult
}

object VersionComparator {
    private val jsonFormat = Json { ignoreUnknownKeys = true }
    private val version = Regex("""[vV]?([0-9]+(?:\.[0-9]+)*)(?:-[\w.-]+)?(?:\+[\w.-]+)?""")

    fun parseVersion(raw: String): List<Int>? {
        val numeric = version.matchEntire(raw.trim())?.groupValues?.get(1) ?: return null
        return numeric.split('.').map { it.toIntOrNull() ?: return null }
    }

    fun isNewer(remoteTag: String, currentVersion: String): Boolean {
        val remote = parseVersion(remoteTag) ?: return false
        val current = parseVersion(currentVersion) ?: return false
        for (index in 0 until maxOf(remote.size, current.size)) {
            val a = remote.getOrElse(index) { 0 }
            val b = current.getOrElse(index) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    internal fun isHttpsUrl(url: String): Boolean = url.startsWith("https://") && try {
        val uri = URI.create(url)
        uri.host != null && uri.port in -1..65535 && uri.port != 0
    } catch (_: IllegalArgumentException) {
        false
    }

    fun parseLatestRelease(json: String): ReleaseParseResult {
        val release = try {
            jsonFormat.decodeFromString<Release>(json)
        } catch (_: IllegalArgumentException) {
            return ReleaseParseResult.InvalidPayload
        }
        if (parseVersion(release.tag) == null) return ReleaseParseResult.InvalidPayload
        if (release.draft || release.prerelease) return ReleaseParseResult.DraftOrPrerelease
        val apk = release.assets.firstOrNull {
            it.name.endsWith(".apk", ignoreCase = true) && isHttpsUrl(it.url)
        } ?: return ReleaseParseResult.NoApkAsset(release.tag)
        val info = AppReleaseInfo(
            versionTag = release.tag,
            title = release.name?.takeIf { it.isNotBlank() } ?: release.tag,
            releaseNotes = release.body.orEmpty(),
            apkDownloadUrl = apk.url,
            apkSizeBytes = apk.size,
            htmlUrl = release.htmlUrl.orEmpty()
        )
        return ReleaseParseResult.Valid(info)
    }

    @Serializable
    private data class Release(
        @SerialName("tag_name") val tag: String,
        val name: String? = null,
        val body: String? = null,
        @SerialName("html_url") val htmlUrl: String? = null,
        val draft: Boolean = false,
        val prerelease: Boolean = false,
        val assets: List<Asset> = emptyList()
    )

    @Serializable
    private data class Asset(
        val name: String = "",
        @SerialName("browser_download_url") val url: String = "",
        val size: Long = 0
    )
}
