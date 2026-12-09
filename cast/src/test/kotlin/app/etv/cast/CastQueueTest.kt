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
        val (again, known) = q.add(film("b", "https://cdn.example/b-fresh.m3u8"))
        assertTrue(known)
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
}
