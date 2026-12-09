package app.etv.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

/** eTV's own subtitles: reading the formats and old text encodings, and what shows when. */
class SubtitlesTest {

    @Test
    fun readsSubRip() {
        val srt = "1\r\n00:00:01,000 --> 00:00:03,500\r\n<i>Hello</i> there\r\nsecond line\r\n\r\n2\r\n00:00:04,000 --> 00:00:05,000\r\n{\\an8}Top\r\n\r\n"
        val cues = SubtitleParser.parse(srt)
        assertEquals(2, cues.size)
        assertEquals(SubCue(1000, 3500, "Hello there\nsecond line"), cues[0])
        assertEquals("Top", cues[1].text)
    }

    @Test
    fun readsWebVtt() {
        val vtt = "WEBVTT\n\nNOTE a comment\n\n00:01.000 --> 00:02.000 align:start\n<v Bob>Hi <c.yellow>you</c></v>\n\n01:00:00.500 --> 01:00:01.000\nAn hour in\n"
        val cues = SubtitleParser.parse(vtt)
        assertEquals(listOf(SubCue(1000, 2000, "Hi you"), SubCue(3_600_500, 3_601_000, "An hour in")), cues)
    }

    @Test
    fun readsSubStationAlpha() {
        val ass = """
            [Script Info]
            Title: x

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.50,0:00:03.00,Default,,0,0,0,,{\i1}First{\i0}\Nline, with comma
            Comment: 0,0:00:02.00,0:00:03.00,Default,,0,0,0,,not shown
        """.trimIndent()
        val cues = SubtitleParser.parse(ass)
        assertEquals(listOf(SubCue(1500, 3000, "First\nline, with comma")), cues)
    }

    @Test
    fun arabicInAnOldEncodingReadsRight() {
        val text = "1\n00:00:01,000 --> 00:00:02,000\nمرحبا بكم\n"
        val bytes = text.toByteArray(Charset.forName("windows-1256"))
        assertEquals(text, SubtitleParser.decode(bytes, null))
        assertEquals(text, SubtitleParser.decode(bytes, "ar"))
        // UTF-8 stays UTF-8, with or without a byte-order mark.
        assertEquals(text, SubtitleParser.decode(text.toByteArray(Charsets.UTF_8), "ar"))
        assertEquals(text, SubtitleParser.decode(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + text.toByteArray(), null))
        // A French file in the old Western encoding.
        val fr = "Déjà vu"
        assertEquals(fr, SubtitleParser.decode(fr.toByteArray(Charset.forName("windows-1252")), null))
    }

    @Test
    fun showsWhatsOnAtEachMoment() {
        val t = SubtitleTrack("a", "A", null, "page", listOf(
            SubCue(5000, 9000, "long"),
            SubCue(1000, 2000, "one"),
            SubCue(6000, 7000, "overlap"),
        ))
        assertEquals("", t.textAt(500))
        assertEquals("one", t.textAt(1000))
        assertEquals("", t.textAt(2000))
        assertEquals("long", t.textAt(5500))
        assertEquals("long\noverlap", t.textAt(6500))
        assertEquals("long", t.textAt(8999))
        assertEquals("", t.textAt(9000))
        assertTrue(SubtitleTrack("b", "B", null, "page", emptyList()).textAt(100).isEmpty())
    }
}
