package app.etv.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pages ("type": "page"): a website's own player in eTV's web view, for players that scramble their video. */
class PageTest {

    private val castify = """{
        "type": "page",
        "url": "https://pervl2.xtremestream.example/player/index.php?data=abc",
        "page": "https://tube.example/some-film/",
        "title": "Some Film",
        "headers": {"Referer": "https://tube.example/"},
        "start": 125,
        "player": "XtremeStream",
        "via": "etv"
    }"""

    @Test
    fun aPageIsAPage() {
        val r = CastRequest.parse(castify)
        assertTrue(r.isPage)
        assertEquals(CastRequest.PAGE_MIME, r.mime)
        assertEquals("https://tube.example/", r.headers["Referer"])
        assertEquals(125_000L, r.startMs)
        assertEquals(Ways.ETV, r.via)
        // Carrying on goes by the film site's page, like any film.
        assertEquals("https://tube.example/some-film/", r.resumeKey)
    }

    @Test
    fun theQueueKeepsItAPage() {
        val back = CastRequest.parse(CastRequest.parse(castify).toJson())
        assertTrue(back.isPage)
        assertEquals("https://pervl2.xtremestream.example/player/index.php?data=abc", back.url)
    }

    @Test
    fun aVideoIsNotAPage() {
        assertFalse(CastRequest.parse("""{"url": "https://cdn.example/master.m3u8"}""").isPage)
        assertFalse(CastRequest.parse("""{"url": "https://cdn.example/film", "type": "mp4"}""").isPage)
    }

    @Test
    fun aPageIsNeverAWayYouChoose() {
        assertEquals(Ways.ETV, Ways.normalize("page"))
        assertFalse(Ways.PAGE in Ways.all)
    }

    @Test
    fun sitesAndClocks() {
        assertEquals("example.com", PageActivity.site("www.cdn.example.com"))
        assertEquals("example.co.uk", PageActivity.site("player.example.co.uk"))
        assertEquals("localhost", PageActivity.site("localhost"))
        assertEquals("4:05", PageActivity.clock(245_000L))
        assertEquals("1:02:03", PageActivity.clock(3_723_000L))
    }
}
