package com.pacebeat.app.data

import com.pacebeat.app.data.update.ReleaseParseResult
import com.pacebeat.app.data.update.VersionComparator.isNewer
import com.pacebeat.app.data.update.VersionComparator.parseLatestRelease
import com.pacebeat.app.data.update.VersionComparator.parseVersion
import com.pacebeat.app.data.update.compatibleSigners
import com.pacebeat.app.domain.model.AppReleaseInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionComparatorTest {
    @Test
    fun parsesTrimmedVersionWithoutPrereleaseOrBuildMetadata() {
        assertEquals(listOf(1, 10, 0), parseVersion(" V1.10.0-rc.2+build.7 "))
    }

    @Test
    fun comparesNumericComponentsRatherThanText() {
        assertTrue(isNewer("v1.1.0", "1.0.0"))
        assertTrue(isNewer("v1.10.0", "1.2.0"))
        assertTrue(isNewer("1.2.1", "1.2"))
        assertFalse(isNewer("1.9.9", "2.0.0"))
    }

    @Test
    fun equalVersionsAreNotNewer() {
        assertFalse(isNewer("v1.1.0", "1.1.0"))
        assertFalse(isNewer("1.1", "1.1.0"))
        assertFalse(isNewer("1.1.0-beta", "1.1.0"))
        assertFalse(isNewer("1.1.0+42", "1.1.0"))
    }

    @Test
    fun malformedVersionsDoNotTriggerUpdates() {
        for (tag in listOf("", "v", "latest", "2..1", "2.-1", "2.0x", "2.", "2147483648")) {
            assertNull(tag, parseVersion(tag))
            assertFalse(tag, isNewer(tag, "1.0"))
        }
        assertFalse(isNewer("v2.0", "unknown"))
    }

    @Test
    fun extractsReleaseMetadataAndFirstValidApk() {
        val json = """
            {
              "id": 17, "tag_name": "v2.1", "name": "Update", "body": "Notes",
              "html_url": "https://example.org/release",
              "assets": [
                {"name":"notes.txt","browser_download_url":"https://example.org/notes"},
                {"name":"bad.apk","browser_download_url":"http://example.org/bad.apk"},
                {"name":"app.APK","browser_download_url":"https://example.org/app","size":321},
                {"name":"other.apk","browser_download_url":"https://example.org/other"}
              ]
            }
        """
        assertEquals(
            ReleaseParseResult.Valid(
                AppReleaseInfo("v2.1", "Update", "Notes", "https://example.org/app", 321, "https://example.org/release")
            ),
            parseLatestRelease(json)
        )
    }

    private val release = """
        {"tag_name":"v2","draft":false,"prerelease":false,
         "assets":[{"name":"app.apk","browser_download_url":"https://example.org/app"}]}
    """

    @Test
    fun ignoresDraftsAndPrereleases() {
        val expected = ReleaseParseResult.DraftOrPrerelease
        assertEquals(expected, parseLatestRelease(release.replaceFirst("false", "true")))
        assertEquals(expected, parseLatestRelease(release.replace("\"prerelease\":false", "\"prerelease\":true")))
    }

    @Test
    fun requiresAnApkWithAValidHttpsUrl() {
        val expected = ReleaseParseResult.NoApkAsset("v2")
        assertEquals(expected, parseLatestRelease(release.replace("app.apk", "app.zip")))
        assertEquals(expected, parseLatestRelease(release.replace("https:", "http:")))
        assertEquals(expected, parseLatestRelease(release.replace("example.org", "")))
        assertEquals(expected, parseLatestRelease("""{"tag_name":"v2","assets":[]}"""))
    }

    @Test
    fun rejectsMalformedOrIncompleteResponses() {
        val expected = ReleaseParseResult.InvalidPayload
        assertEquals(expected, parseLatestRelease("{bad json"))
        assertEquals(expected, parseLatestRelease("{}"))
        assertEquals(expected, parseLatestRelease("[]"))
        assertEquals(expected, parseLatestRelease(release.replace("v2", " ")))
        assertEquals(expected, parseLatestRelease(release.replace("v2", "latest")))
    }

    @Test
    fun acceptsMatchingCertificatesAndForwardRotation() {
        val installed = listOf(byteArrayOf(1))
        val rotated = listOf(byteArrayOf(2))
        assertTrue(compatibleSigners(installed, listOf(byteArrayOf(1)), emptyList()))
        assertTrue(compatibleSigners(installed, rotated, installed + rotated))
        assertFalse(compatibleSigners(rotated, installed, installed))
    }

    @Test
    fun rejectsUnsignedAndUnrelatedArchives() {
        val installed = listOf(byteArrayOf(1))
        assertFalse(compatibleSigners(installed, emptyList(), installed))
        assertFalse(compatibleSigners(emptyList(), emptyList(), emptyList()))
        assertFalse(compatibleSigners(installed, listOf(byteArrayOf(2)), emptyList()))
    }

    @Test
    fun requiresAllMultipleSignersRegardlessOfOrder() {
        val installed = listOf(byteArrayOf(1), byteArrayOf(2))
        assertTrue(compatibleSigners(installed, installed.reversed(), emptyList()))
        assertFalse(compatibleSigners(installed, listOf(byteArrayOf(1), byteArrayOf(3)), emptyList()))
    }
}
