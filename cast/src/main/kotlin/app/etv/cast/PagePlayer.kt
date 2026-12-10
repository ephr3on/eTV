package app.etv.cast

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.SystemClock
import android.util.Log

/**
 * The website's own player, on the TV: for players that scramble their video (XtremeStream), there's
 * no link any player could open, so the phone sends their page instead ("type": "page") and eTV
 * opens it full screen in a web view ([PageActivity]), where the website's player plays the film
 * itself, as in a browser. Nothing is copied or unscrambled.
 *
 * To the rest of eTV it's one more way a film plays (like the TV's Chromecast or AirPlay): the
 * queue, "what's playing", the phones' remote, carrying on and the athan work the same.
 *
 * Everything here runs on the main thread of the ":cast" process (the screen's too).
 */
class PagePlayer(
    private val ctx: Context,
    private val main: Handler,
    /** The screen may come up now (not during the athan: then afterwards, [show]). */
    private val mayShow: () -> Boolean,
) : OtherPlayer {
    override val way = Ways.PAGE

    /** Always there (a web view is part of Android). */
    override fun available() = true

    /** Which film the screen is playing: it changes with every film, so old news is ignored. */
    var token = 0L
        private set
    var request: CastRequest? = null
        private set
    /** Where the film starts (ms): where you were, on the phone or before. */
    var startMs = 0L
        private set
    /** The screen, while it's up. */
    var screen: PageActivity? = null
    /** It couldn't come up yet (the athan): [show] brings it up afterwards. */
    var pendingShow = false
        private set

    private var listener: OtherPlayer.Listener? = null
    @Volatile private var st = OtherState()
    @Volatile private var positionAt = SystemClock.elapsedRealtime()

    override val state: OtherState
        get() = st.let {
            if (!it.playing) return@let it
            val p = it.positionMs + (SystemClock.elapsedRealtime() - positionAt)
            it.copy(positionMs = if (it.durationMs > 0) p.coerceAtMost(it.durationMs) else p)
        }

    override fun play(req: CastRequest, startMs: Long, listener: OtherPlayer.Listener) {
        token = maxOf(SystemClock.elapsedRealtime(), token + 1)
        request = req
        this.startMs = startMs
        this.listener = listener
        st = OtherState(active = true, loading = true, positionMs = startMs)
        positionAt = SystemClock.elapsedRealtime()
        val s = screen
        if (s != null && s.usable) {
            s.load()
            if (!s.shown) show()
        } else {
            show()
        }
    }

    /** Brings up the screen (it opens the page itself). */
    fun show() {
        if (request == null) return
        if (!mayShow()) {
            pendingShow = true
            return
        }
        pendingShow = false
        try {
            ctx.startActivity(
                Intent(ctx, PageActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NO_ANIMATION,
                ),
            )
        } catch (e: Exception) {
            Log.w(TAG, "can't open the page screen", e)
            val t = token
            main.post { ended(t, false, "eTV couldn't open the website's player") }
        }
    }

    override fun resume() {
        val s = screen
        if (s == null || !s.usable) {
            // The screen went (or never came): it opens the page again, from where it got to.
            startMs = state.positionMs
            show()
            return
        }
        if (!s.shown) show()
        s.command("play")
    }

    override fun pause() {
        screen?.command("pause")
    }

    override fun toggle() {
        val s = screen
        if (s == null || !s.usable || !s.shown) resume() else s.command("toggle")
    }

    override fun seekTo(ms: Long) {
        screen?.command("seek", ms / 1000.0)
    }

    override fun seekBy(ms: Long) {
        screen?.command("seekBy", ms / 1000.0)
    }

    override fun stop(quietly: Boolean) {
        if (token == 0L) return
        val s = screen
        reset()
        s?.close()
    }

    private fun reset() {
        token = 0L
        request = null
        listener = null
        st = OtherState()
        pendingShow = false
    }

    // ---------------- from the screen ----------------

    /** How the film plays now. */
    fun report(t: Long, playing: Boolean, loading: Boolean, positionMs: Long, durationMs: Long) {
        if (t == 0L || t != token) return
        st = OtherState(active = true, loading = loading, playing = playing, positionMs = positionMs, durationMs = durationMs)
        positionAt = SystemClock.elapsedRealtime()
        listener?.changed()
    }

    /** It finished ([finished]), couldn't play ([error]), or was stopped on the TV (neither). */
    fun ended(t: Long, finished: Boolean, error: String?) {
        if (t == 0L || t != token) return
        // eTV notes where it got to first (from [state]); then it's gone.
        listener?.ended(finished, error)
        if (token == t) reset()
    }

    companion object {
        private const val TAG = "eTV-page"
    }
}
