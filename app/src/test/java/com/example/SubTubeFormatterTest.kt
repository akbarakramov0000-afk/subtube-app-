package com.example

import com.example.data.ExportFormat
import com.example.data.LanguageFilter
import com.example.data.SubtitleCueEntity
import com.example.data.SubtitleFormatter
import com.example.data.YouTubeService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubTubeFormatterTest {

    private val sampleCues = listOf(
        SubtitleCueEntity(
            id = 1,
            projectId = 1,
            orderIndex = 0,
            startMs = 0L,
            endMs = 12_000L,
            uzText = "Assalomu alaykum!",
            arText = "السلام عليكم!",
        ),
        SubtitleCueEntity(
            id = 2,
            projectId = 1,
            orderIndex = 1,
            startMs = 12_000L,
            endMs = 26_500L,
            uzText = "Xush kelibsiz.",
            arText = "أهلا وسهلا.",
        ),
    )

    @Test
    fun `formatSrtTimestamp formats hours minutes seconds millis`() {
        assertEquals("00:00:00,000", SubtitleFormatter.formatSrtTimestamp(0L))
        assertEquals("00:01:26,500", SubtitleFormatter.formatSrtTimestamp(86_500L))
        assertEquals("01:02:03,045", SubtitleFormatter.formatSrtTimestamp(3_723_045L))
    }

    @Test
    fun `buildExportContent handles SRT VTT and TXT with language filters`() {
        val srtBoth = SubtitleFormatter.buildExportContent(sampleCues, ExportFormat.SRT, LanguageFilter.BOTH)
        assertTrue(srtBoth.startsWith("1\n00:00:00,000 --> 00:00:12,000\nAssalomu alaykum!\nالسلام عليكم!"))

        val vttUz = SubtitleFormatter.buildExportContent(sampleCues, ExportFormat.VTT, LanguageFilter.UZ)
        assertTrue(vttUz.startsWith("WEBVTT\n\n00:00:00.000 --> 00:00:12.000\nAssalomu alaykum!"))

        val txtAr = SubtitleFormatter.buildExportContent(sampleCues, ExportFormat.TXT, LanguageFilter.AR)
        assertTrue(txtAr.contains("[00:00] السلام عليكم!"))
        assertTrue(!txtAr.contains("Assalomu"))
    }

    @Test
    fun `parseImportedText splits bilingual SRT cues accurately`() {
        val raw = """
            1
            00:00:00,000 --> 00:00:12,000
            Assalomu alaykum!
            السلام عليكم!

            2
            00:00:12,000 --> 00:00:26,500
            Xush kelibsiz.
            أهلا وسهلا.
        """.trimIndent()

        val parsed = SubtitleFormatter.parseImportedText(raw)
        assertEquals(2, parsed.size)
        assertEquals("Assalomu alaykum!", parsed[0].uzText)
        assertEquals("السلام عليكم!", parsed[0].arText)
        assertEquals(26_500L, parsed[1].endMs)
    }

    @Test
    fun `parseTimestampMs parses MM SS and HH MM SS formats`() {
        assertEquals(12_000L, SubtitleFormatter.parseTimestampMs("00:12"))
        assertEquals(26_500L, SubtitleFormatter.parseTimestampMs("00:00:26,500"))
        assertNull(SubtitleFormatter.parseTimestampMs("not-a-time"))
    }

    @Test
    fun `YouTubeService extracts video ids from supported URLs`() {
        val service = YouTubeService()
        assertEquals("aqz-KE-bpKQ", service.extractVideoId("https://www.youtube.com/watch?v=aqz-KE-bpKQ"))
        assertEquals("aqz-KE-bpKQ", service.extractVideoId("https://youtu.be/aqz-KE-bpKQ?t=5"))
        assertEquals("aqz-KE-bpKQ", service.extractVideoId("https://youtube.com/shorts/aqz-KE-bpKQ"))
        assertNull(service.extractVideoId("https://example.com/video"))
    }
}
