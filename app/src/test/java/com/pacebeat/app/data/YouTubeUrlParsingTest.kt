package com.pacebeat.app.data

import com.pacebeat.app.data.db.TrackAnalysisCodec
import com.pacebeat.app.data.youtube.YouTubeUrlHelper
import com.pacebeat.app.domain.model.TempoSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class YouTubeUrlParsingTest {
    @Test fun playlistDropsSharingParameters() {
        val link = YouTubeUrlHelper.parse("youtube.com/playlist?list=PL_12-3&si=test")
        assertEquals("https://www.youtube.com/playlist?list=PL_12-3", link?.url)
    }

    @Test fun musicPlaylistUsesStandardHost() {
        val link = YouTubeUrlHelper.parse("https://music.youtube.com/playlist?list=OLAK5uy_abc")
        assertEquals("https://www.youtube.com/playlist?list=OLAK5uy_abc", link?.url)
    }

    @Test fun watchWithListImportsPlaylist() {
        val link = YouTubeUrlHelper.parse("https://m.youtube.com/watch?v=AbC01234567&list=PL123")
        assertEquals(YouTubeUrlHelper.Link("PL123", true), link)
    }

    @Test fun watchWithoutListImportsSingleVideo() {
        val link = YouTubeUrlHelper.parse("https://www.youtube.com/watch?v=AbC01234567&t=10")
        assertEquals(YouTubeUrlHelper.Link("AbC01234567", false), link)
    }

    @Test fun shortLinkExpandsToWatchUrl() {
        val link = YouTubeUrlHelper.parse("https://youtu.be/AbC01234567?si=test")
        assertEquals("https://www.youtube.com/watch?v=AbC01234567", link?.url)
    }

    @Test fun shortsExpandToCanonicalVideo() {
        val link = YouTubeUrlHelper.parse("https://www.youtube.com/shorts/AbC01234567")
        assertEquals("https://www.youtube.com/watch?v=AbC01234567", link?.url)
    }

    @Test fun mobileShortsIgnoreSharingParameters() {
        val link = YouTubeUrlHelper.parse("https://m.youtube.com/shorts/AbC01234567/?si=abc")
        assertEquals(YouTubeUrlHelper.Link("AbC01234567", false), link)
    }

    @Test fun invalidShortsCannotFallBackToPlaylist() {
        assertNull(YouTubeUrlHelper.parse("https://youtube.com/shorts/abc?list=PL123"))
        assertNull(YouTubeUrlHelper.parse("https://music.youtube.com/shorts/AbC01234567/more"))
    }

    @Test fun invalidAddressesAreRejected() {
        listOf(
            "not a URL", "https://youtube.com.example/watch?v=AbC01234567",
            "https://youtube.com/playlist?list=", "https://youtu.be/abc",
            "https://youtube.com/watch?v=bad", "https://youtube.com/channel?list=PL123"
        ).forEach { assertNull(it, YouTubeUrlHelper.parse(it)) }
    }

    @Test fun beatTimesPreserveLongValues() {
        val beats = listOf(0L, 500L, 3_000_000_000L)
        assertEquals(beats, TrackAnalysisCodec.decodeBeats(TrackAnalysisCodec.encodeBeats(beats)))
    }

    @Test fun segmentsPreserveOrderAndFractionalTempo() {
        val segments = listOf(TempoSegment(0, 5000, 119.75), TempoSegment(5000, 9000, 135.5))
        assertEquals(segments, TrackAnalysisCodec.decodeSegments(TrackAnalysisCodec.encodeSegments(segments)))
    }

    @Test fun damagedAnalysisReadsAsEmptyLists() {
        assertEquals(emptyList<Long>(), TrackAnalysisCodec.decodeBeats("[1,"))
        assertEquals(emptyList<TempoSegment>(), TrackAnalysisCodec.decodeSegments("""[{"bpm":90}]"""))
    }
}
