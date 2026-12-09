package app.etv.launcher

import app.etv.cast.CastRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** eTV Cast: what a phone sends (the web server's own test is in cast/src/test). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CastTest {

    @Test
    fun readsWhatCastifySends() {
        val r = CastRequest.parse(
            """
            {
              "url": "https://cdn.example/hls/abc/index.m3u8?token=1",
              "title": "  A Film  ",
              "page": "https://site.example/watch/a-film",
              "headers": {
                "referer": "https://embed.example/e/xyz",
                "ORIGIN": "https://embed.example",
                "user-agent": "Mozilla/5.0 (iPhone)",
                "Range": "bytes=0-",
                "Host": "cdn.example",
                "X-Bad": "a\r\nInjected: yes"
              },
              "subtitles": [
                { "url": "https://cdn.example/subs/en.vtt", "lang": "en" },
                { "url": "https://cdn.example/subs/ar.srt", "label": "العربية" },
                { "url": "blob:https://site.example/1" }
              ]
            }
            """.trimIndent(),
        )
        assertEquals("application/x-mpegURL", r.mime)
        assertEquals("A Film", r.title)
        assertEquals("https://embed.example/e/xyz", r.headers["Referer"])
        assertEquals("https://embed.example", r.headers["Origin"])
        // The browser's name is the player's own setting, not a copied header.
        assertEquals("Mozilla/5.0 (iPhone)", r.userAgent)
        assertFalse(r.headers.containsKey("User-Agent"))
        // Headers the player sets itself, and anything that could smuggle another header, are dropped.
        assertFalse(r.headers.containsKey("Range"))
        assertFalse(r.headers.containsKey("Host"))
        assertFalse(r.headers.containsKey("X-Bad"))
        assertEquals(2, r.subtitles.size)
        assertEquals("English", r.subtitles[0].label)
        assertEquals("text/vtt", r.subtitles[0].mime)
        assertEquals("application/x-subrip", r.subtitles[1].mime)
        assertEquals("العربية", r.subtitles[1].label)
        // Carrying on goes by the page, not the link (which changes every visit).
        assertEquals("https://site.example/watch/a-film", r.resumeKey)
        assertEquals("site.example", r.site)
        assertNull(r.startMs)
    }

    @Test
    fun guessesTheKindOfVideo() {
        assertEquals("application/dash+xml", CastRequest.videoMime(null, "https://x.example/a/manifest.mpd"))
        assertEquals("video/mp4", CastRequest.videoMime(null, "https://x.example/film.MP4?sig=1"))
        assertEquals("application/x-mpegURL", CastRequest.videoMime("hls", "https://x.example/playlist?id=3"))
        assertNull(CastRequest.videoMime(null, "https://x.example/playlist?id=3"))
        assertEquals("text/x-ssa", CastRequest.subtitleMime(null, "https://x.example/s.ass"))
    }

    @Test
    fun withoutAPageCarryingOnIgnoresTheToken() {
        val r = CastRequest.parse("""{"url": "https://cdn.example/film.mp4?expires=1&sig=2", "start": 90}""")
        assertEquals("https://cdn.example/film.mp4", r.resumeKey)
        assertEquals(90_000L, r.startMs)
    }

    @Test(expected = IllegalArgumentException::class)
    fun refusesABlobLink() {
        CastRequest.parse("""{"url": "blob:https://site.example/5d1"}""")
    }
}
