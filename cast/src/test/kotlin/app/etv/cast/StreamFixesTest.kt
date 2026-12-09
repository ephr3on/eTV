package app.etv.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The streams some websites disguise: tokens on every request, and pictures in front of the video. */
class StreamFixesTest {

    @Test
    fun carriesTheTokenToTheSameServer() {
        val c = StreamFixes.TokenCarry.from("https://cdn.example.com/plp/AbC123/9f8e?token=eyJ.a-b_c&x=1")!!
        assertEquals("https://cdn.example.com/plp/AbC123/seg-1.jpg?token=eyJ.a-b_c", c.apply("https://cdn.example.com/plp/AbC123/seg-1.jpg"))
        assertEquals("https://cdn.example.com/a.ts?n=2&token=eyJ.a-b_c", c.apply("https://cdn.example.com/a.ts?n=2"))
        // Already there, or another server: as it is.
        assertEquals("https://cdn.example.com/a.ts?token=other", c.apply("https://cdn.example.com/a.ts?token=other"))
        assertEquals("https://other.net/a.ts", c.apply("https://other.net/a.ts"))
        // The cast token, too.
        val cast = StreamFixes.TokenCarry.from("https://h.example/plc/x?cast_token=JWT")!!
        assertEquals("https://h.example/1.ts?cast_token=JWT#t", cast.apply("https://h.example/1.ts#t"))
        // Nothing to carry.
        assertNull(StreamFixes.TokenCarry.from("https://cdn.example.com/master.m3u8?quality=hd"))
        assertEquals("sig", StreamFixes.TokenCarry.from("https://a.b/m.m3u8?sig=1", listOf("sig"))!!.params[0].first)
    }

    private fun ts(packets: Int): ByteArray = ByteArray(packets * 188).also { b -> for (i in 0 until packets) b[i * 188] = 0x47 }

    @Test
    fun findsTheVideoAfterAPicture() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(5000) { (it % 7).toByte() }
        val seg = png + ts(10)
        assertTrue(StreamFixes.startsWithPicture(seg, seg.size))
        assertEquals(png.size, StreamFixes.videoStart(seg, seg.size))
        assertEquals("video/mp2t", StreamFixes.videoType(seg, seg.size, png.size))

        // A JPEG with an MP4 piece after it.
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(300)
        val moof = byteArrayOf(0, 0, 0, 24) + "moof".toByteArray() + ByteArray(16)
        val seg2 = jpeg + moof
        assertEquals(jpeg.size, StreamFixes.videoStart(seg2, seg2.size))
        assertEquals("video/mp4", StreamFixes.videoType(seg2, seg2.size, jpeg.size))

        // A GIF (it starts with 0x47 too).
        val gif = "GIF89a".toByteArray() + ByteArray(1000)
        val seg3 = gif + ts(6)
        assertEquals(gif.size, StreamFixes.videoStart(seg3, seg3.size))

        // Plain video: as it is. A picture with no video after it: not found.
        val plain = ts(8)
        assertFalse(StreamFixes.startsWithPicture(plain, plain.size))
        assertEquals(0, StreamFixes.videoStart(plain, plain.size))
        assertEquals(-1, StreamFixes.videoStart(png, png.size))
    }
}
