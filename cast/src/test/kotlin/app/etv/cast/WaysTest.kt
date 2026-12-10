package app.etv.cast

import org.junit.Assert.assertEquals
import org.junit.Test

/** The ways (eTV, Chromecast, AirPlay), Cast V2's packets, and language codes. */
class WaysTest {

    @Test
    fun waysAreNormalised() {
        assertEquals(Ways.ETV, Ways.normalize(null))
        assertEquals(Ways.ETV, Ways.normalize("direct"))
        assertEquals(Ways.CHROMECAST, Ways.normalize("Chromecast"))
        assertEquals(Ways.AIRPLAY, Ways.normalize("airplay"))
    }

    @Test
    fun castV2PacketsGoBothWays() {
        val payload = "{\"type\":\"LAUNCH\",\"appId\":\"CC1AD845\",\"requestId\":2,\"title\":\"ف\"}"
        val framed = CastV2.frame("sender-etv", "receiver-0", LocalCast.NS_RECEIVER, payload)
        val n = ((framed[0].toInt() and 0xFF) shl 24) or ((framed[1].toInt() and 0xFF) shl 16) or
            ((framed[2].toInt() and 0xFF) shl 8) or (framed[3].toInt() and 0xFF)
        assertEquals(framed.size - 4, n)
        val f = CastV2.decode(framed.copyOfRange(4, framed.size))
        assertEquals("sender-etv", f[2])
        assertEquals("receiver-0", f[3])
        assertEquals(LocalCast.NS_RECEIVER, f[4])
        assertEquals(payload, f[6])
    }

    @Test
    fun languageCodes() {
        assertEquals("ar", SubtitleSearch.code("ara"))
        assertEquals("ar", SubtitleSearch.code("ar-EG"))
        assertEquals("en", SubtitleSearch.code("English"))
        assertEquals(null, SubtitleSearch.code(""))
    }
}
