package app.etv.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The queue: playing now, adding, the same film sent twice, ⏭ / ⏮, removing and moving. */
class CastQueueTest {

    private fun film(page: String, url: String = "https://cdn.example/$page.m3u8?token=1") =
        CastRequest(url, null, page, "https://site.example/$page", emptyMap(), null, emptyList(), null, null)

    private fun CastQueue.titles() = items.map { it.request.title }

    @Test
    fun playNowAndAdd() {
        val q = CastQueue()
        val a = q.playNow(film("a"))
        q.add(film("b"))
        q.add(film("c"))
        assertEquals(listOf("a", "b", "c"), q.titles())
        assertEquals(a.id, q.currentId)
        assertEquals("b", q.nextToPlay()?.request?.title)

        // "Play now" goes straight after what's playing; the rest still follows.
        val d = q.playNow(film("d"))
        assertEquals(listOf("a", "d", "b", "c"), q.titles())
        assertEquals(d.id, q.currentId)
        assertEquals(QueueItem.State.PLAYED, a.state)
        assertEquals("a", q.previous()?.request?.title)
        assertEquals("b", q.next()?.request?.title)
    }

    @Test
    fun sendingTheSameFilmAgainUpdatesItsLink() {
        val q = CastQueue()
        q.playNow(film("a"))
        val (b, _) = q.add(film("b"))
        b.state = QueueItem.State.FAILED
        val (again, how) = q.add(film("b", "https://cdn.example/b-fresh.m3u8"))
        assertEquals(Added.RENEWED, how)
        assertEquals(b.id, again.id)
        assertEquals("https://cdn.example/b-fresh.m3u8", again.request.url)
        assertEquals(QueueItem.State.WAITING, again.state)
        assertEquals(2, q.items.size)

        // "Play now" of a film that was waiting moves it rather than copying it.
        q.add(film("c"))
        q.playNow(film("c"))
        assertEquals(listOf("a", "c", "b"), q.titles())
    }

    @Test
    fun aFailedFilmIsSkippedWhenGoingOnByItself() {
        val q = CastQueue()
        q.playNow(film("a"))
        val (b, _) = q.add(film("b"))
        q.add(film("c"))
        b.state = QueueItem.State.FAILED
        assertEquals("c", q.nextToPlay()?.request?.title)
        // ⏭ by hand still goes to it (it may have been sent again since).
        assertEquals("b", q.next()?.request?.title)
    }

    @Test
    fun removeMoveClear() {
        val q = CastQueue()
        q.playNow(film("a"))
        val (b, _) = q.add(film("b"))
        val (c, _) = q.add(film("c"))
        q.add(film("d"))
        q.move(c.id, 0)
        assertEquals(listOf("a", "c", "b", "d"), q.titles())
        q.move(c.id, 99)
        assertEquals(listOf("a", "b", "d", "c"), q.titles())
        q.remove(b.id)
        assertEquals(listOf("a", "d", "c"), q.titles())

        // Removing what's playing: the next one is next.
        val wasPlaying = q.remove(q.currentId)
        assertTrue(wasPlaying)
        assertEquals("d", q.next()?.request?.title)

        q.start(q.next()!!)
        q.clear()
        assertEquals(listOf("d"), q.titles())
        assertNull(q.next())
        assertNull(q.previous())
    }

    @Test
    fun keepsItsSizeByDroppingOldFilms() {
        val q = CastQueue(max = 3)
        q.playNow(film("a"))
        q.playNow(film("b"))
        q.playNow(film("c"))
        q.playNow(film("d"))
        assertEquals(listOf("b", "c", "d"), q.titles())
    }

    @Test
    fun neverTwiceInTheQueue() {
        val q = CastQueue()
        val a = q.playNow(film("a"))
        // The one playing, sent again: nothing added.
        assertEquals(Added.PLAYING, q.add(film("a")).second)
        // The same stream from another page (a new token): the same film.
        q.add(film("b"))
        val (b2, how) = q.add(CastRequest("https://cdn.example/b.m3u8?token=2", null, "b", "https://other.example/x", emptyMap(), null, emptyList(), null, null))
        assertEquals(Added.RENEWED, how)
        assertEquals(listOf("a", "b"), q.titles())
        // The same name on the same site (another link): the same film.
        val named = { url: String -> CastRequest(url, null, "Breaking Bad S01E02", "https://site.example/" + url.takeLast(8), emptyMap(), null, emptyList(), null, null) }
        q.add(named("https://cdn.example/x1.m3u8"))
        assertEquals(Added.RENEWED, q.add(named("https://cdn.example/x2.m3u8")).second)
        assertEquals(3, q.items.size)
        // "Play now" of the one playing: still one copy.
        q.playNow(film("a"))
        assertEquals(3, q.items.size)
        assertEquals(a.id, q.currentId)
        // One that played, added again: it moves to the end (one copy).
        q.start(b2)
        assertEquals(Added.AGAIN, q.add(film("a")).second)
        assertEquals(listOf("b", "Breaking Bad S01E02", "a"), q.titles())
    }

    @Test
    fun privateFilmsLeaveWithTheSession() {
        val q = CastQueue()
        q.playNow(film("a"))
        val p = CastRequest("https://cdn.example/p.m3u8", null, "p", "https://site.example/p", emptyMap(), null, emptyList(), null, null, incognito = true)
        q.add(p)
        q.add(film("b"))
        assertTrue(q.hasPrivate)
        q.start(q.find(2L)!!)
        assertTrue(q.endPrivate())
        assertEquals(listOf("a", "b"), q.titles())
        assertEquals("b", q.next()?.request?.title)
    }
}
