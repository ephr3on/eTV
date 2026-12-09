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

    companion object {
        const val OFF = "off"
    }
}

/**
 * The films sent to the TV, in order: what's playing, what played before (for ⏮), and what's next.
 * Sending a film that's already waiting (from the same page) updates it rather than adding it twice,
 * which is also how a link that expired while it waited gets fixed: send it again.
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

    private fun sameFilm(a: CastRequest, b: CastRequest) = a.resumeKey == b.resumeKey

    /** Play [req] now: it goes in right after what's playing, and the rest still follows. */
    fun playNow(req: CastRequest): QueueItem {
        val waiting = items.firstOrNull { it.id != currentId && sameFilm(it.request, req) && it.state != QueueItem.State.PLAYING }
        val item = if (waiting != null) {
            items.remove(waiting)
            waiting.also {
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
    fun add(req: CastRequest): Pair<QueueItem, Boolean> {
        val known = items.firstOrNull {
            sameFilm(it.request, req) && (it.state == QueueItem.State.WAITING || it.state == QueueItem.State.FAILED)
        }
        if (known != null) {
            known.request = req
            if (known.state == QueueItem.State.FAILED && known.id != currentId) known.state = QueueItem.State.WAITING
            known.error = null
            return known to true
        }
        val item = QueueItem(nextId++, req)
        items.add(item)
        trim()
        return item to false
    }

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

    private fun trim() {
        while (items.size > max) {
            val old = items.indexOfFirst { it.id != currentId && it.state != QueueItem.State.WAITING && items.indexOf(it) < currentIndex }
            if (old < 0) break
            items.removeAt(old)
        }
    }
}
