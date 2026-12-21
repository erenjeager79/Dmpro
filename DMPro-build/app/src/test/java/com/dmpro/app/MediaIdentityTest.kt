package com.dmpro.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SniffPass1 fixture tests for the pure sniffing logic (MediaIdentity).
 * Includes reconstructions of the on-device screenshot defects:
 * duplicate rows (E1), gibberish labels (E2), "file" type word (E5),
 * raw-pixel quality (E8), sibling track rows (E6).
 */
class MediaIdentityTest {

    private val ytBase =
        "https://rr1---sn-example.googlevideo.com/videoplayback" +
            "?expire=1700000000&ip=1.2.3.4&itag=136&mime=video%2Fwebm" +
            "&sig=AAAA&clen=24500000&ratebypass=yes"

    // ---------- identity / dedupe (F-03, E1) ----------

    @Test
    fun ytIdentityIgnoresSignatureChurn() {
        val churned = ytBase.replace("sig=AAAA", "sig=ZZZZ")
            .replace("expire=1700000000", "expire=1700009999")
            .replace("ip=1.2.3.4", "ip=5.6.7.8")
            .replace("clen=24500000", "clen=24500001")
        assertEquals(MediaIdentity.ytIdentity(ytBase), MediaIdentity.ytIdentity(churned))
        assertEquals("yt|136|video/webm", MediaIdentity.ytIdentity(ytBase))
    }

    @Test
    fun ytIdentityDiffersByItag() {
        val other = ytBase.replace("itag=136", "itag=137")
        assertFalse(MediaIdentity.ytIdentity(ytBase) == MediaIdentity.ytIdentity(other))
        assertNull(MediaIdentity.ytIdentity("https://example.com/videoplayback?itag=136"))
    }

    @Test
    fun identityIgnoresVolatileQueryChurn() {
        // Screenshot-style CDN URL: same path, rotating Akamai-ish params.
        val a = "https://cdn.example.com/v/526x298.78.t.webm?hdnea=AAA&st=111&e=222"
        val b = "https://cdn.example.com/v/526x298.78.t.webm?hdnea=BBB&st=999&e=333"
        assertEquals(MediaIdentity.identity(a), MediaIdentity.identity(b))
    }

    @Test
    fun identityKeepsStableParamsDistinct() {
        val a = "https://cdn.example.com/v/clip.mp4?id=1&token=x"
        val b = "https://cdn.example.com/v/clip.mp4?id=2&token=y"
        assertFalse(MediaIdentity.identity(a) == MediaIdentity.identity(b))
    }

    // ---------- segments (F-04) ----------

    @Test
    fun segmentDetection() {
        assertFalse(MediaIdentity.isSegment("https://x.example/master.m3u8"))
        assertFalse(MediaIdentity.isSegment("https://x.example/movie.mp4"))
        assertFalse(MediaIdentity.isSegment(ytBase))
        assertTrue(MediaIdentity.isSegment("https://x.example/hls/seg-120.ts"))
        assertTrue(MediaIdentity.isSegment("https://x.example/hls/123.ts"))
        assertTrue(MediaIdentity.isSegment("https://x.example/hls/init.mp4"))
        assertTrue(MediaIdentity.isSegment("https://x.example/v.mp4?range=1024-2048"))
    }

    // ---------- classification words (F-05, E5) ----------

    @Test
    fun mediaTypeByExtensionWhenMimeMissing() {
        // Exactly the screenshot rows: .webm files, no mime captured.
        assertEquals(
            "VIDEO",
            MediaIdentity.mediaTypeOf("", "526x298.78.t.webm", "https://x/526x298.78.t.webm")
        )
        assertEquals(
            "AUDIO",
            MediaIdentity.mediaTypeOf("", "track.mp3", "https://x/track.mp3")
        )
        assertEquals(
            "AUDIO",
            MediaIdentity.mediaTypeOf("audio/mp4", "", "https://x/stream")
        )
        assertEquals(
            "VIDEO",
            MediaIdentity.mediaTypeOf("", "720p (with sound)", "https://x/stream")
        )
        assertEquals(
            "OTHER",
            MediaIdentity.mediaTypeOf("", "mystery", "https://x/noext")
        )
    }

    @Test
    fun typeWords() {
        assertEquals(
            "video-only (no sound)",
            MediaIdentity.typeWord(
                "FILE", "video/webm", "YouTube 1080p video only - no sound", ytBase
            )
        )
        assertEquals(
            "audio-only",
            MediaIdentity.typeWord("FILE", "", "YouTube audio only (m4a)", "https://x/a")
        )
        assertEquals("HLS", MediaIdentity.typeWord("HLS", "", "HLS stream", "https://x/m.m3u8"))
        assertEquals("DASH", MediaIdentity.typeWord("DASH", "", "DASH stream", "https://x/m.mpd"))
        assertEquals("video", MediaIdentity.typeWord("FILE", "video/mp4", "x", "https://x/v.mp4"))
    }

    // ---------- quality from WxH (F-06, E8) ----------

    @Test
    fun qualityFromWxH() {
        assertEquals("360p", MediaIdentity.qualityFromWxH("526x298.78.t.webm"))
        assertEquals("720p", MediaIdentity.qualityFromWxH("1280x720"))
        assertEquals("1080p", MediaIdentity.qualityFromWxH("1920x1080"))
        assertEquals("2160p", MediaIdentity.qualityFromWxH("3840x2160"))
        assertEquals("", MediaIdentity.qualityFromWxH("no dimensions here"))
        assertEquals("480p", MediaIdentity.qualityFromWxH("plain", "854x480"))
    }

    @Test
    fun pLabelBuckets() {
        assertEquals("144p", MediaIdentity.pLabel(144))
        assertEquals("240p", MediaIdentity.pLabel(240))
        assertEquals("480p", MediaIdentity.pLabel(480))
        assertEquals("1440p", MediaIdentity.pLabel(1440))
        assertEquals("", MediaIdentity.pLabel(0))
        assertEquals("", MediaIdentity.pLabel(-1))
    }

    // ---------- duration (F-07) ----------

    @Test
    fun formatDuration() {
        assertEquals("12:34", MediaIdentity.formatDuration(754))
        assertEquals("1:02:05", MediaIdentity.formatDuration(3725))
        assertEquals("0:59", MediaIdentity.formatDuration(59))
        assertEquals("", MediaIdentity.formatDuration(0))
        assertEquals("", MediaIdentity.formatDuration(-1))
    }

    // ---------- itag table (F-13) ----------

    @Test
    fun itagLabels() {
        assertEquals("360p (with sound)", MediaIdentity.ytItagLabels[18])
        assertEquals("720p (with sound)", MediaIdentity.ytItagLabels[22])
        val av1 = MediaIdentity.ytItagLabels[399].orEmpty()
        assertTrue(av1.contains("1080p") && av1.contains("video only"))
        assertTrue(MediaIdentity.ytItagLabels[251].orEmpty().contains("audio only"))
        assertTrue(MediaIdentity.ytItagLabels[248].orEmpty().contains("video only"))
    }

    @Test
    fun ytLabelFallbacks() {
        assertEquals("YouTube video stream", MediaIdentity.ytLabel(9999, "video/webm"))
        assertEquals("YouTube audio only", MediaIdentity.ytLabel(null, "audio/webm"))
        assertEquals("YouTube stream", MediaIdentity.ytLabel(null, ""))
    }

    @Test
    fun ytParamsParsedPure() {
        assertEquals(136, MediaIdentity.ytItag(ytBase))
        assertEquals("video/webm", MediaIdentity.ytMime(ytBase))
        assertEquals(24500000L, MediaIdentity.ytSize(ytBase))
    }

    // ---------- naming (F-01/F-02/F-12, E2) ----------

    @Test
    fun cleanTitleStripsSiteSuffix() {
        assertEquals("Big Buck Bunny", MediaIdentity.cleanTitle("Big Buck Bunny - YouTube"))
        assertEquals("Some Clip", MediaIdentity.cleanTitle("Some Clip | YouTube"))
        assertEquals("A B", MediaIdentity.cleanTitle("  A   B  "))
    }

    @Test
    fun displayLabelComposesTitle() {
        assertEquals(
            "Big Buck Bunny - 720p (with sound)",
            MediaIdentity.displayLabel("Big Buck Bunny", "YouTube 720p (with sound)")
        )
        // Screenshot gibberish descriptor is dropped once a title exists.
        assertEquals(
            "Real Video Title",
            MediaIdentity.displayLabel("Real Video Title", "526x298.78.t.webm")
        )
        assertEquals(
            "Real Video Title",
            MediaIdentity.displayLabel("Real Video Title", "Video stream")
        )
        // No title: raw label preserved (honest fallback).
        assertEquals(
            "526x298.78.t.webm",
            MediaIdentity.displayLabel("", "526x298.78.t.webm")
        )
        // Idempotent for already-composed sheet labels.
        val once = MediaIdentity.displayLabel("T", "YouTube 720p (with sound)")
        assertEquals(once, MediaIdentity.displayLabel("T", once))
    }

    @Test
    fun genericLabelsExcludedFromCollapse() {
        assertTrue(MediaIdentity.isGenericLabel("Video stream"))
        assertTrue(MediaIdentity.isGenericLabel("YouTube Video stream"))
        assertTrue(MediaIdentity.isGenericLabel("HLS stream"))
        assertTrue(MediaIdentity.isGenericLabel(""))
        assertFalse(MediaIdentity.isGenericLabel("526x298.78.t.webm"))
        assertFalse(MediaIdentity.isGenericLabel("720p (with sound)"))
    }

    @Test
    fun stripMediaExtOnlyStripsExtension() {
        assertEquals("Title - 720p", MediaIdentity.stripMediaExt("Title - 720p.webm"))
        assertEquals("My.Video.2024", MediaIdentity.stripMediaExt("My.Video.2024.mp4"))
        assertEquals("Mr. Robot - 720p", MediaIdentity.stripMediaExt("Mr. Robot - 720p"))
    }

    @Test
    fun fileNameForHasRealExtension() {
        assertEquals(
            "Big Buck Bunny - 720p (with sound).webm",
            MediaIdentity.fileNameFor(
                "Big Buck Bunny", "YouTube 720p (with sound)", "video/webm", ytBase
            )
        )
        assertEquals(
            "Song Title - audio only (m4a).m4a",
            MediaIdentity.fileNameFor(
                "Song Title", "YouTube audio only (m4a)", "audio/mp4", "https://x/a"
            )
        )
        assertEquals(
            "Clip.mp4",
            MediaIdentity.fileNameFor("", "Clip", "", "https://x/clip.mp4")
        )
    }

    @Test
    fun extForMime() {
        assertEquals("m3u8", MediaIdentity.extForMime("application/vnd.apple.mpegurl"))
        assertEquals("mpd", MediaIdentity.extForMime("application/dash+xml"))
        assertEquals("weba", MediaIdentity.extForMime("audio/webm"))
        assertEquals("m4a", MediaIdentity.extForMime("audio/mp4"))
        assertEquals("mp3", MediaIdentity.extForMime("audio/mpeg"))
        assertEquals("webm", MediaIdentity.extForMime("video/webm"))
        assertEquals("mp4", MediaIdentity.extForMime("video/mp4"))
        assertEquals("", MediaIdentity.extForMime("application/octet-stream"))
    }

    // ---------- screenshot reconstruction (E1/E2/E5/E6/E8 together) ----------

    @Test
    fun screenshotRowsAreIdentifiable() {
        val label = "526x298.94.3.3.t.webm"
        val url = "https://cdn.example.com/$label"
        // E8: human quality derivable from the junk name.
        assertEquals("360p", MediaIdentity.qualityFromWxH(label))
        // E5: type is video, not "file".
        assertEquals("VIDEO", MediaIdentity.mediaTypeOf("", label, url))
        // E2: with the page title present, the row is named by the title.
        assertEquals(
            "SomeEpisodeTitle",
            MediaIdentity.displayLabel("SomeEpisodeTitle", label)
        )
        // E6 siblings: distinct paths stay distinct identities (no false
        // merge), but identical re-requests of one sibling collapse.
        val sibling = "https://cdn.example.com/526x298.94.3.1.t.webm"
        assertFalse(MediaIdentity.identity(url) == MediaIdentity.identity(sibling))
        assertEquals(
            MediaIdentity.identity(url),
            MediaIdentity.identity("$url?hdnea=zzz&st=42")
        )
    }
}
