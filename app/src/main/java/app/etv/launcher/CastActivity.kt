package app.etv.launcher

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.etv.cast.CastPlayer
import app.etv.cast.CastService

/**
 * A film sent from a phone (eTV Cast), on the TV. It comes up by itself when something is sent, in
 * its own task (so closing it returns to whatever was on), and lives in the ":cast" process with the
 * player. The phone isn't needed: everything is on the remote.
 *
 * | Key | What it does |
 * |---|---|
 * | OK, Play / Pause | Pause / play (after an error: try again) |
 * | Left / Right, ◀◀ / ▶▶ | 10 seconds back / on; hold for 30 s, then 1 minute steps |
 * | P+ / P−, Page up / down | 5 minutes on / back |
 * | ⏭ / ⏮ | Half a minute on / back |
 * | 1 – 9 | 10 % – 90 % of the way through; 0 starts from the beginning |
 * | Up, Down, Info | Shows the bar |
 * | Yellow, Subtitles | The next subtitles (and off) |
 * | Blue, Audio | The next sound track, when there are several |
 * | Back | Hides the bar, then ends it (where you got to is remembered) |
 * | Stop | Ends it |
 * | Home | Leaves it playing (it's in Now playing on the home screen) |
 */
class CastActivity : Activity() {

    companion object {
        private const val OSD_MS = 4_500L
        private const val HINT_MS = 4_000L
        private const val SEEK_APPLY_MS = 650L
        private const val PAGE_MS = 5 * 60_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var pal: Palette
    private var accent = 0

    private lateinit var root: FrameLayout
    private lateinit var videoBox: AspectBox
    private lateinit var videoSurface: SurfaceView
    private lateinit var room: FrameLayout
    private lateinit var doorTop: TextView
    private lateinit var doorBig: TextView
    private lateinit var doorNote: TextView
    private lateinit var subtitle: TextView
    private lateinit var osd: LinearLayout
    private lateinit var osdTitle: TextView
    private lateinit var osdMeta: TextView
    private lateinit var osdBar: LineProgress
    private lateinit var osdTimes: TextView
    private lateinit var osdKeys: TextView
    private lateinit var hint: TextView

    private var openedAt = 0L
    private var seenMedia = false
    private var seq = -1L
    private var osdUntil = 0L
    private var osdShown = false
    private var loadingSince = 0L
    private var endedAt = 0L

    /** Left / Right add up while held; the player jumps once, when you let go. */
    private var pendingSeekMs: Long? = null

    private val service: CastService? get() = Cast.service

    private val tick = object : Runnable {
        override fun run() {
            update()
            handler.postDelayed(this, 250L)
        }
    }

    private val hideHint = Runnable { hint.animate().alpha(0f).setDuration(400L).start() }

    private val applySeek = Runnable {
        val target = pendingSeekMs ?: return@Runnable
        pendingSeekMs = null
        service?.player?.seekTo(target)
    }

    // ---------------- set up ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // This screen lives in the cast process: read eTV's look afresh (it may have changed).
        @Suppress("DEPRECATION")
        getSharedPreferences("etv", Context.MODE_MULTI_PROCESS)
        val prefs = Prefs(this)
        pal = Look.palette(prefs)
        accent = Look.accent(prefs)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        videoSurface = SurfaceView(this)
        videoBox = AspectBox(this).apply { addView(videoSurface, FrameLayout.LayoutParams(-1, -1)) }
        root.addView(videoBox, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        videoSurface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { service?.player?.setSurface(h.surface) }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) { service?.player?.setSurface(h.surface) }
            override fun surfaceDestroyed(h: SurfaceHolder) { service?.player?.clearSurface(h.surface) }
        })

        // The calm screen while it loads, after an error, and at the end.
        room = FrameLayout(this).apply { setBackgroundColor(pal.bg) }
        room.addView(ArchBackgroundView(this).apply {
            outer = pal.frame1
            innerColor = pal.frame2
        }, FrameLayout.LayoutParams(-1, -1))
        buildDoor()
        root.addView(room, FrameLayout.LayoutParams(-1, -1))

        subtitle = TextView(this).apply {
            typeface = Fonts.body(this@CastActivity, 500)
            sp(Cast.subtitleSp(this@CastActivity))
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.08f)
            setShadowLayer(dp(3f), 0f, dp(1f), Color.BLACK)
            setPadding(dpi(16f), dpi(4f), dpi(16f), dpi(6f))
            background = GradientDrawable().apply {
                cornerRadius = dp(8f)
                setColor(Look.withAlpha(Color.BLACK, 140))
            }
            visibility = View.GONE
        }
        root.addView(subtitle, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dpi(48f)
            leftMargin = dpi(80f)
            rightMargin = dpi(80f)
        })

        buildOsd()

        hint = TextView(this).apply {
            typeface = Fonts.body(this@CastActivity, 400)
            sp(13f)
            setTextColor(Color.WHITE)
            setPadding(dpi(16f), dpi(8f), dpi(16f), dpi(8f))
            background = GradientDrawable().apply {
                cornerRadius = dp(18f)
                setColor(Look.withAlpha(Color.BLACK, 150))
            }
            alpha = 0f
        }
        root.addView(hint, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
            topMargin = dpi(28f)
            marginEnd = dpi(36f)
        })

        setContentView(root)
        openedAt = SystemClock.elapsedRealtime()
    }

    private fun tv(sizeSp: Float, weight: Int, display: Boolean, color: Int) = TextView(this).apply {
        typeface = if (display) Fonts.display(this@CastActivity, weight) else Fonts.body(this@CastActivity, weight)
        sp(sizeSp)
        setTextColor(color)
        includeFontPadding = false
    }

    private fun buildDoor() {
        val door = FrameLayout(this)
        door.addView(DoorwayView(this).apply {
            stroke = accent
            fill = Look.withAlpha(accent, 22)
        }, FrameLayout.LayoutParams(dpi(360f), dpi(420f), Gravity.CENTER))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        doorTop = tv(15f, 500, true, accent).apply { gravity = Gravity.CENTER }
        doorBig = tv(26f, 500, true, pal.text).apply {
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        doorNote = tv(13.5f, 300, false, pal.muted).apply { gravity = Gravity.CENTER }
        col.addView(doorTop, LinearLayout.LayoutParams(-2, -2))
        col.addView(doorBig, LinearLayout.LayoutParams(dpi(290f), -2).apply { topMargin = dpi(20f) })
        col.addView(doorNote, LinearLayout.LayoutParams(dpi(290f), -2).apply { topMargin = dpi(20f) })
        door.addView(col, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply { topMargin = dpi(30f) })
        room.addView(door, FrameLayout.LayoutParams(-1, -1))
    }

    private fun buildOsd() {
        osd = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(56f), dpi(70f), dpi(56f), dpi(30f))
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Look.withAlpha(Color.BLACK, 215), Color.TRANSPARENT),
            )
            alpha = 0f
        }
        osdTitle = tv(22f, 500, true, Color.WHITE).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        osd.addView(osdTitle, LinearLayout.LayoutParams(-1, -2))
        osdMeta = tv(12.5f, 400, false, Look.withAlpha(Color.WHITE, 170)).apply { maxLines = 1 }
        osd.addView(osdMeta, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(6f) })
        osdBar = LineProgress(this).apply {
            track = Look.withAlpha(Color.WHITE, 70)
            fillColor = accent
        }
        osd.addView(osdBar, LinearLayout.LayoutParams(-1, dpi(6f)).apply { topMargin = dpi(16f) })
        osdTimes = tv(13f, 400, false, Look.withAlpha(Color.WHITE, 210))
        osd.addView(osdTimes, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(10f) })
        osdKeys = tv(11.5f, 300, false, Look.withAlpha(Color.WHITE, 140)).apply { maxLines = 1 }
        osd.addView(osdKeys, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(12f) })
        root.addView(osd, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
    }

    // ---------------- lifecycle ----------------

    override fun onResume() {
        super.onResume()
        service?.screenVisible = true
        service?.player?.onCues = ::showCues
        // Subtitle size may have changed in Customise.
        subtitle.sp(Cast.subtitleSp(this))
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    override fun onPause() {
        service?.screenVisible = false
        handler.removeCallbacks(tick)
        // A held Left / Right still lands where it was going.
        if (pendingSeekMs != null) {
            handler.removeCallbacks(applySeek)
            applySeek.run()
        }
        super.onPause()
    }

    override fun onDestroy() {
        service?.player?.let { if (it.onCues == ::showCues) it.onCues = null }
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun showCues(text: CharSequence) {
        if (text.isEmpty()) {
            subtitle.visibility = View.GONE
        } else {
            subtitle.text = text
            subtitle.visibility = View.VISIBLE
        }
    }

    // ---------------- what to show ----------------

    private fun update() {
        val svc = service
        val now = SystemClock.elapsedRealtime()
        val s = svc?.player?.snapshot
        if (svc == null || s == null || s.state == CastPlayer.State.IDLE) {
            // Nothing (any more): close. A moment's patience when it has only just opened.
            if (seenMedia || now - openedAt > 4_000L) finish()
            return
        }
        seenMedia = true

        if (s.seq != seq) {
            // A new video.
            seq = s.seq
            pendingSeekMs = null
            loadingSince = now
            endedAt = 0L
            showOsd()
            if (s.resumedFromMs > 0) flashHint("Carrying on from ${clock(s.resumedFromMs)}  ·  0 starts from the beginning")
        }

        videoBox.aspect = s.aspect
        val calm = s.state == CastPlayer.State.LOADING || s.state == CastPlayer.State.ERROR || s.state == CastPlayer.State.ENDED
        room.visibility = if (calm) View.VISIBLE else View.GONE
        if (calm) subtitle.visibility = View.GONE

        when (s.state) {
            CastPlayer.State.LOADING -> {
                set(doorTop, s.site.ifEmpty { "eTV Cast" })
                set(doorBig, s.title.ifEmpty { "Loading…" })
                set(doorNote, when {
                    s.reconnecting -> "The video's server isn't answering yet. Still trying…"
                    now - loadingSince > 12_000L -> "The video's server is slow. Still loading…"
                    else -> "Getting the video ready…"
                })
            }
            CastPlayer.State.ERROR -> {
                set(doorTop, "Couldn't play this")
                set(doorBig, s.title.ifEmpty { s.site })
                set(doorNote, (s.error ?: "Something went wrong.") + "\n\nOK tries again  ·  Back closes")
            }
            CastPlayer.State.ENDED -> {
                if (endedAt == 0L) endedAt = now
                set(doorTop, s.site.ifEmpty { "eTV Cast" })
                set(doorBig, "Finished")
                set(doorNote, s.title)
                // A few seconds to see it ended, then back to where you were.
                if (now - endedAt > 4_000L) {
                    svc.stopCast()
                    finish()
                }
            }
            else -> Unit
        }

        // The bar.
        val shownPos = pendingSeekMs ?: s.positionMs
        set(osdTitle, s.title.ifEmpty { s.site.ifEmpty { "eTV Cast" } })
        set(osdMeta, listOfNotNull(
            s.site.takeIf { it.isNotEmpty() && s.title.isNotEmpty() },
            if (s.videoHeight > 0) quality(s.videoHeight) else null,
            s.subtitle.takeIf { it.isNotEmpty() }?.let { "Subtitles: $it" },
            s.audio.takeIf { it.isNotEmpty() && s.audioChoices > 1 }?.let { "Sound: $it" },
        ).joinToString("  ·  "))
        osdBar.progress = when {
            s.live -> -1f
            s.durationMs > 0 -> shownPos.toFloat() / s.durationMs
            else -> -1f
        }
        set(osdTimes, buildString {
            append(when {
                pendingSeekMs != null -> if (pendingSeekMs!! >= s.positionMs) "▶▶" else "◀◀"
                s.state == CastPlayer.State.BUFFERING && s.reconnecting -> "Reconnecting…"
                s.state == CastPlayer.State.BUFFERING || s.state == CastPlayer.State.LOADING -> "Loading…"
                s.state == CastPlayer.State.PAUSED -> if (svc.held) "Paused for the athan" else "Paused"
                s.live -> "Live"
                else -> "Playing"
            })
            append("      ")
            append(clock(shownPos))
            if (s.durationMs > 0 && !s.live) append("  /  ").append(clock(s.durationMs))
        })
        set(osdKeys, buildString {
            append("OK pause   ◀ ▶ 10 s (hold: faster)   P+ P− 5 min   0 – 9 jump")
            if (s.hasSubtitles) append("   Yellow subtitles")
            if (s.audioChoices > 1) append("   Blue sound")
            append("   Back ends")
        })
        val paused = s.state == CastPlayer.State.PAUSED || s.state == CastPlayer.State.BUFFERING
        setOsd(!calm && (paused || pendingSeekMs != null || now < osdUntil))
    }

    private fun quality(h: Int) = when {
        h >= 2000 -> "4K"
        h >= 1000 -> "1080p"
        h >= 700 -> "720p"
        else -> "${h}p"
    }

    private fun set(v: TextView, text: String) {
        if (v.text?.toString() != text) v.text = text
    }

    private fun clock(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val sec = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    private fun flashHint(text: String) {
        hint.text = text
        hint.animate().cancel()
        hint.alpha = 1f
        handler.removeCallbacks(hideHint)
        handler.postDelayed(hideHint, HINT_MS)
    }

    private fun setOsd(on: Boolean) {
        if (on == osdShown) return
        osdShown = on
        osd.animate().cancel()
        osd.animate().alpha(if (on) 1f else 0f).setDuration(250L).start()
        // Subtitles move up out of the bar's way.
        subtitle.animate().translationY(if (on) -dp(120f) else 0f).setDuration(250L).start()
    }

    private fun showOsd() {
        osdUntil = SystemClock.elapsedRealtime() + OSD_MS
        setOsd(true)
    }

    // ---------------- the remote ----------------

    /** Ends it (where it got to is remembered) and closes. */
    private fun end() {
        service?.stopCast()
        finish()
    }

    /** Left / Right: steps grow while the key is held, and the jump happens once you let go. */
    private fun seekStep(forward: Boolean, repeat: Int) {
        val p = service?.player ?: return
        val s = p.snapshot
        val step = when {
            repeat >= 12 -> 60_000L
            repeat >= 4 -> 30_000L
            else -> 10_000L
        }
        val base = pendingSeekMs ?: s.positionMs
        var target = base + if (forward) step else -step
        target = target.coerceAtLeast(0)
        if (s.durationMs > 0) target = target.coerceAtMost((s.durationMs - 1_000L).coerceAtLeast(0))
        pendingSeekMs = target
        showOsd()
        handler.removeCallbacks(applySeek)
        handler.postDelayed(applySeek, SEEK_APPLY_MS)
    }

    private fun jumpTo(ms: Long) {
        handler.removeCallbacks(applySeek)
        pendingSeekMs = null
        service?.player?.seekTo(ms)
        showOsd()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val svc = service ?: return super.onKeyDown(keyCode, event)
        val p = svc.player
        val s = p.snapshot
        val error = s.state == CastPlayer.State.ERROR
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                if (event.repeatCount == 0) {
                    if (error) p.seekTo(p.positionMs) else p.toggle()
                    showOsd()
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { p.play(); showOsd(); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { p.pause(); showOsd(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                seekStep(false, event.repeatCount); return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                seekStep(true, event.repeatCount); return true
            }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                jumpTo((pendingSeekMs ?: s.positionMs) + PAGE_MS); return true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                jumpTo(((pendingSeekMs ?: s.positionMs) - PAGE_MS).coerceAtLeast(0)); return true
            }
            // Like Now playing's previous / next: half a minute.
            KeyEvent.KEYCODE_MEDIA_NEXT -> { jumpTo((pendingSeekMs ?: s.positionMs) + 30_000L); return true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                jumpTo(((pendingSeekMs ?: s.positionMs) - 30_000L).coerceAtLeast(0)); return true
            }
            KeyEvent.KEYCODE_0 -> {
                if (!s.live) {
                    jumpTo(0)
                    flashHint("From the beginning")
                }
                return true
            }
            in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 -> {
                if (s.durationMs > 0 && !s.live) {
                    val tenth = keyCode - KeyEvent.KEYCODE_0
                    jumpTo(s.durationMs * tenth / 10)
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_INFO -> {
                showOsd(); return true
            }
            KeyEvent.KEYCODE_PROG_YELLOW, KeyEvent.KEYCODE_CAPTIONS -> {
                if (event.repeatCount == 0) flashHint(p.cycleSubtitles())
                return true
            }
            KeyEvent.KEYCODE_PROG_BLUE, KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> {
                if (event.repeatCount == 0) flashHint(p.cycleAudio())
                return true
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> { end(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val s = service?.player?.snapshot
        // The bar first, then the film.
        if (osdShown && s?.state == CastPlayer.State.PLAYING && pendingSeekMs == null) {
            osdUntil = 0L
            setOsd(false)
        } else {
            end()
        }
    }
}
