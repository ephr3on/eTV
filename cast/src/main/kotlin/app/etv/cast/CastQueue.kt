package app.etv.cast

/** A subtitle file kept on the TV for one film (sent from the phone, found online, or from the page). */
data class SavedSub(
    val id: String,
    /** The file, in the app's storage (always UTF-8 text). */
    val file: String,
    val label: String,
    val language: String?,
    /** "page", "added" (a file from the phone) or "search" (OpenSubtitles). */
    val source: String,
    /** "srt", "vtt" or "ass". */
    val type: String,
)

/** One film in the queue. */
class QueueItem(val id: Long, var request: CastRequest) {
    enum class State { WAITING, PLAYING, PLAYED, FAILED }

    var state = State.WAITING
    var error: String? = null
    val subtitles: MutableList<SavedSub> = ArrayList()
    /** Subtitles this much later (+) or earlier (−) than the file says. */
    var subtitleDelayMs = 0L
    /** The subtitles chosen for this film: a [SavedSub.id], [OFF], or null (the first one). */
    var subtitleChoice: String? = null
    /** The subtitles showing were put on by themselves (your languages), not chosen by you. */
    var subtitleAuto = false

    companion object {
        const val OFF = "off"
    }
}

/** What [CastQueue.add] did with a film. */
enum class Added {
    /** A new film at the end. */
    NEW,
    /** It was already waiting: its link was renewed (how an expired link gets fixed). */
    RENEWED,
    /** It's the one playing: nothing added. */
    PLAYING,
    /** It had played: it waits again, at the end (one copy, not two). */
    AGAIN,
}

/**
 * The films sent to the TV, in order: what's playing, what played before (for ⏮), and what's next.
 * A film is never in it twice: sending one that's already there (from the same page, the same
 * stream, or with the same name on the same site) renews that one instead.
 *
 * Plain logic, kept by [CastService] (which saves it, so it survives the TV being switched off).
 */
class CastQueue(private val max: Int = 60) {

    val items = ArrayList<QueueItem>()
    var currentId = -1L
        private set
    var nextId = 1L

    val current: QueueItem? get() = items.firstOrNull { it.id == currentId }

    /** Back as it was saved (after the TV was switched off). */
    fun restore(saved: List<QueueItem>, current: Long, next: Long) {
        items.clear()
        items.addAll(saved)
        currentId = current
        nextId = maxOf(next, (saved.maxOfOrNull { it.id } ?: 0L) + 1)
    }
    private val currentIndex: Int get() = items.indexOfFirst { it.id == currentId }

    fun find(id: Long): QueueItem? = items.firstOrNull { it.id == id }

    /** Waiting after what's playing. */
    val upNext: List<QueueItem> get() = items.drop(currentIndex + 1)

    /** The next film to play by itself after this one (one that failed is skipped). */
    fun nextToPlay(): QueueItem? = upNext.firstOrNull { it.state != QueueItem.State.FAILED }

    fun next(): QueueItem? = items.getOrNull(currentIndex + 1)

    fun previous(): QueueItem? = if (currentIndex > 0) items[currentIndex - 1] else null

    /** The film in the queue that [req] is (or null). */
    fun findSame(req: CastRequest): QueueItem? = items.firstOrNull { sameFilm(it.request, req) }

    /** Play [req] now: it goes in right after what's playing, and the rest still follows. */
    fun playNow(req: CastRequest): QueueItem {
        val known = findSame(req)
        if (known != null && known.id == currentId) {
            // Already the one in front: it plays again (with the new link), no second copy.
            known.request = req
            known.error = null
            start(known)
            return known
        }
        val item = if (known != null) {
            items.remove(known)
            known.also {
                it.request = req
                it.error = null
            }
        } else {
            QueueItem(nextId++, req)
        }
        val at = currentIndex + 1
        items.add(at.coerceIn(0, items.size), item)
        start(item)
        trim()
        return item
    }

    /**
     * Adds [req] at the end. If the same film is already waiting (or failed), its link is updated
     * instead. Returns the item, and whether it was already there.
     */
    fun add(req: CastRequest): Pair<QueueItem, Added> {
        val known = findSame(req)
        if (known != null) {
            known.request = req
            known.error = null
            return when {
                known.id == currentId && known.state == QueueItem.State.PLAYING -> known to Added.PLAYING
                known.state == QueueItem.State.PLAYED -> {
                    // Watch it again: it moves to the end (rather than a second copy).
                    items.remove(known)
                    if (known.id == currentId) currentId = -1L
                    known.state = QueueItem.State.WAITING
                    items.add(known)
                    known to Added.AGAIN
                }
                else -> {
                    if (known.state == QueueItem.State.FAILED && known.id != currentId) known.state = QueueItem.State.WAITING
                    known to Added.RENEWED
                }
            }
        }
        val item = QueueItem(nextId++, req)
        items.add(item)
        trim()
        return item to Added.NEW
    }

    /** Ends the private session: its films leave the queue. Returns true if one was playing. */
    fun endPrivate(): Boolean {
        val wasCurrent = current?.request?.incognito == true
        if (wasCurrent) {
            val i = currentIndex
            // The film before it (not private) counts as "current" in the order.
            currentId = items.take(i).lastOrNull { !it.request.incognito }?.id ?: -1L
        }
        items.removeAll { it.request.incognito }
        return wasCurrent
    }

    val hasPrivate: Boolean get() = items.any { it.request.incognito }

    /** [item] is now the one playing. */
    fun start(item: QueueItem) {
        current?.let { if (it !== item && it.state == QueueItem.State.PLAYING) it.state = QueueItem.State.PLAYED }
        currentId = item.id
        item.state = QueueItem.State.PLAYING
        item.error = null
    }

    fun finished() {
        current?.let { it.state = QueueItem.State.PLAYED }
    }

    fun failed(message: String) {
        current?.let {
            it.state = QueueItem.State.FAILED
            it.error = message
        }
    }

    /** Nothing playing (the film was ended); the queue stays. */
    fun stopped() {
        current?.let { if (it.state == QueueItem.State.PLAYING) it.state = QueueItem.State.PLAYED }
    }

    /** Removes [id]. Returns true if it was the one playing. */
    fun remove(id: Long): Boolean {
        val wasCurrent = id == currentId
        if (wasCurrent) {
            // What follows takes its place (as "current" in the order, not yet playing).
            val i = currentIndex
            items.removeAt(i)
            currentId = items.getOrNull(i - 1)?.id ?: -1L
        } else {
            items.removeAll { it.id == id }
        }
        return wasCurrent
    }

    /** Moves [id] to position [to] among what's up next (0 = straight after what's playing). */
    fun move(id: Long, to: Int) {
        val item = find(id) ?: return
        if (item.id == currentId) return
        items.remove(item)
        val at = (currentIndex + 1 + to).coerceIn(currentIndex + 1, items.size)
        items.add(at, item)
    }

    /** Empties what's up next (and what played before); what's playing stays. */
    fun clear() {
        items.retainAll { it.id == currentId }
    }

    companion object {
        /** Names a site gives every video (not the film's): they don't make two videos the same. */
        private val GENERIC = Regex("^(video|player|watch|movie|film|stream|play|embed|untitled|home)?$", RegexOption.IGNORE_CASE)

        private fun name(t: String) = t.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

        /** The same film: the same page, the same stream (whatever its token), or the same name on the same site. */
        fun sameFilm(a: CastRequest, b: CastRequest): Boolean {
            if (a.resumeKey == b.resumeKey) return true
            val sa = a.url.substringBefore('#').substringBefore('?')
            if (sa == b.url.substringBefore('#').substringBefore('?') && sa.length > 12) return true
            val na = name(a.title)
            return na.length >= 6 && !GENERIC.matches(na) && na == name(b.title) && a.site == b.site
        }
    }

    private fun trim() {
        while (items.size > max) {
            val old = items.indexOfFirst { it.id != currentId && it.state != QueueItem.State.WAITING && items.indexOf(it) < currentIndex }
            if (old < 0) break
            items.removeAt(old)
        }
    }
}
