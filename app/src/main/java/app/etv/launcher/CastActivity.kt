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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import app.etv.cast.CastPlayer
import app.etv.cast.CastService
import app.etv.cast.OnlineSub
import app.etv.cast.QueueItem
import app.etv.cast.SubtitleSearch
import java.text.DateFormat
import java.util.Date

/**
 * A film sent from a phone (eTV Cast), on the TV: WanaSi's player, in eTV's colours. It comes up by
 * itself when something is sent, in its own task (so closing it returns to whatever was on), and
 * lives in the ":cast" process with the player. The phone isn't needed: everything is on the remote.
 *
 * Controls hidden (just the film):
 *
 * | Key | What it does |
 * |---|---|
 * | OK, Play / Pause | Pause / play, and shows the controls |
 * | Left / Right, ◀◀ / ▶▶ | Skips at once: 10 s, then 30 s, 1 min, 2 min the longer you go (only the bar shows) |
 * | Up / Down, Info | Shows the controls |
 * | 0 – 9 | 0: the beginning; 1 – 9: 10 % – 90 % of the way |
 * | P+ / P− | 5 minutes on / back |
 * | ⏭ / ⏮ | The next / previous film in the queue |
 * | Yellow (Subtitles), Green, Blue (Audio), Red | Subtitles, Quality, Sound, the Queue |
 * | Back | Leaves the film (where you got to is remembered) |
 *
 * Controls shown: the ring starts on the progress bar (◀ ▶ skip, OK plays / pauses or jumps now).
 * Up goes to the buttons over it (Subtitles, Sound, Quality, Speed, Sleep timer), then to ⏮ −10 ⏯
 * +10 ⏭, then to Back and the Queue at the top. Back hides the controls.
 */
class CastActivity : Activity() {

    companion object {
        private const val CONTROLS_MS = 5_000L
        private const val HINT_MS = 4_000L
        private const val SEEK_APPLY_MS = 650L
        private const val PAGE_MS = 5 * 60_000L
        private const val SKIP_BAR_MS = 1_600L
        private val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        private val SLEEP_MINUTES = listOf(15, 30, 45, 60, 90, 120)
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var pal: Palette
    private var accent = 0

    private lateinit var root: FrameLayout
    private lateinit var videoBox: AspectBox
    private lateinit var videoSurface: SurfaceView
    private lateinit var room: FrameLayout
    private lateinit var door: FrameLayout
    private lateinit var doorTop: TextView
    private lateinit var doorBig: TextView
    private lateinit var doorNote: TextView
    private lateinit var doorSpin: SpinnerView
    private lateinit var subtitle: SubtitleText
    private lateinit var centreSpin: SpinnerView
    private lateinit var hint: TextView

    // The controls (WanaSi's player).
    private lateinit var chrome: FrameLayout
    private lateinit var backBtn: RoundIcon
    private lateinit var titleView: TextView
    private lateinit var privateMark: ImageView
    private var prefsSeq = -1L
    private lateinit var subView: TextView
    private lateinit var queuePill: PillButton
    private lateinit var prevBtn: RoundIcon
    private lateinit var back10: RoundIcon
    private lateinit var playBtn: RoundIcon
    private lateinit var fwd10: RoundIcon
    private lateinit var nextBtn: RoundIcon
    private lateinit var subsPill: PillButton
    private lateinit var soundPill: PillButton
    private lateinit var qualityPill: PillButton
    private lateinit var speedPill: PillButton
    private lateinit var sleepPill: PillButton
    private lateinit var timeline: Timeline
    private lateinit var pickerRow: LinearLayout

    // Skipping with the controls hidden: just the bar.
    private lateinit var skipBar: FrameLayout
    private lateinit var skipLine: Timeline

    // Cards: what went wrong, what's next, the sleep timer's last minute.
    private lateinit var errorCard: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var errorRow: LinearLayout
    private lateinit var upNextCard: FrameLayout
    private lateinit var upNextLabel: TextView
    private lateinit var upNextTitle: TextView
    private lateinit var upNextSite: TextView
    private lateinit var upNextLine: CountdownLine
    private lateinit var upNextRow: LinearLayout
    private lateinit var sleepNote: TextView

    private var openedAt = 0L
    private var seenMedia = false
    private var seq = -1L
    private var loadingSince = 0L
    private var endedAt = 0L
    private var noticeSeq = -1L
    private var screenOn = false

    private var controls = false
    private var controlsUntil = 0L
    /** The control the remote's ring is on. */
    private var ringOn: View? = null

    /** Left / Right add up while pressed; the player jumps once, a moment after the last press. */
    private var pendingSeekMs: Long? = null
    private var presses = 0
    private var skipBarUntil = 0L

    /** The card buttons the ring moves between (an error, what's next). */
    private var cardButtons: List<CardButton> = emptyList()
    private var cardIndex = 0
    private var cardKind = ""
    private var upNextStartedAt = 0L

    /** The subtitles' Look panel is open: a sample line shows while there are no subtitles. */
    private var lookOpen = false

    /** The picker open over the film (subtitles, quality, ...), and what it showed. */
    private var sheet: Sheet? = null
    private var sheetKind = ""
    private var sheetSig = ""

    private val service: CastService? get() = Cast.service

    /** eTV's own subtitles follow the film closely (ten times a second). */
    private val subTick = object : Runnable {
        override fun run() {
            showOwnSubtitles()
            handler.postDelayed(this, 100L)
        }
    }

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
        presses = 0
        service?.player?.seekTo(target)
        skipBarUntil = SystemClock.elapsedRealtime() + SKIP_BAR_MS
    }

    // ---------------- set up ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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

        // The calm screen while it loads, for sound only, and at the end.
        room = FrameLayout(this).apply { setBackgroundColor(pal.bg) }
        room.addView(ArchBackgroundView(this).apply {
            outer = pal.frame1
            innerColor = pal.frame2
        }, FrameLayout.LayoutParams(-1, -1))
        buildDoor()
        root.addView(room, FrameLayout.LayoutParams(-1, -1))

        subtitle = SubtitleText(this).apply {
            typeface = Fonts.body(this@CastActivity, 500)
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.08f)
            look(Cast.subtitleLook(this@CastActivity))
            visibility = View.GONE
        }
        root.addView(subtitle, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dpi(48f)
            leftMargin = dpi(80f)
            rightMargin = dpi(80f)
        })

        centreSpin = SpinnerView(this).apply {
            accent = this@CastActivity.accent
            visibility = View.GONE
        }
        root.addView(centreSpin, FrameLayout.LayoutParams(dpi(60f), dpi(60f), Gravity.CENTER))

        buildSkipBar()
        buildChrome()
        // Subtitles over the controls' dim (they stay bright), under the cards.
        subtitle.bringToFront()
        buildUpNext()
        buildError()

        sleepNote = TextView(this).apply {
            typeface = Fonts.body(this@CastActivity, 500)
            sp(14f)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dpi(20f), dpi(10f), dpi(20f), dpi(10f))
            background = GradientDrawable().apply {
                cornerRadius = dp(22f)
                setColor(Look.withAlpha(pal.bg, 0xF0))
                setStroke(dpi(1f), Look.withAlpha(accent, 0x99))
            }
            visibility = View.GONE
        }
        root.addView(sleepNote, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dpi(28f) })

        hint = TextView(this).apply {
            typeface = Fonts.body(this@CastActivity, 400)
            sp(14f)
            setTextColor(Color.WHITE)
            setPadding(dpi(18f), dpi(9f), dpi(18f), dpi(9f))
            background = GradientDrawable().apply {
                cornerRadius = dp(20f)
                setColor(Look.withAlpha(Color.BLACK, 0xC7))
                setStroke(dpi(1f), Look.withAlpha(Color.WHITE, 0x2E))
            }
            alpha = 0f
        }
        root.addView(hint, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
            topMargin = dpi(80f)
            marginEnd = dpi(32f)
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
        door = FrameLayout(this)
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
        doorSpin = SpinnerView(this).apply { accent = this@CastActivity.accent }
        col.addView(doorTop, LinearLayout.LayoutParams(-2, -2))
        col.addView(doorBig, LinearLayout.LayoutParams(dpi(290f), -2).apply { topMargin = dpi(20f) })
        col.addView(doorNote, LinearLayout.LayoutParams(dpi(290f), -2).apply { topMargin = dpi(20f) })
        col.addView(doorSpin, LinearLayout.LayoutParams(dpi(34f), dpi(34f)).apply { topMargin = dpi(22f) })
        door.addView(col, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply { topMargin = dpi(30f) })
        room.addView(door, FrameLayout.LayoutParams(-1, -1))
    }

    private fun scrim(top: Boolean) = View(this).apply {
        background = GradientDrawable(
            if (top) GradientDrawable.Orientation.TOP_BOTTOM else GradientDrawable.Orientation.BOTTOM_TOP,
            intArrayOf(Look.withAlpha(Color.BLACK, 0xE6), Look.withAlpha(Color.BLACK, 0x66), Color.TRANSPARENT),
        )
    }

    private fun buildChrome() {
        chrome = FrameLayout(this).apply {
            alpha = 0f
            visibility = View.GONE
        }
        // A light dim over the whole picture, deeper at the top and bottom where the controls sit.
        chrome.addView(View(this).apply { setBackgroundColor(Look.withAlpha(Color.BLACK, 0x40)) }, FrameLayout.LayoutParams(-1, -1))
        chrome.addView(scrim(true), FrameLayout.LayoutParams(-1, dpi(140f), Gravity.TOP))
        chrome.addView(scrim(false), FrameLayout.LayoutParams(-1, dpi(210f), Gravity.BOTTOM))

        // Top: Back, the title, and the queue at the end.
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpi(16f), dpi(16f), dpi(16f), dpi(8f))
        }
        backBtn = RoundIcon(this, R.drawable.player_back, 10f)
        top.addView(backBtn, LinearLayout.LayoutParams(dpi(44f), dpi(44f)))
        // Private (sent from a private tab): a quiet mark before the title.
        privateMark = ImageView(this).apply {
            setImageResource(R.drawable.player_private)
            alpha = 0.8f
            visibility = View.GONE
            contentDescription = "Private"
        }
        top.addView(privateMark, LinearLayout.LayoutParams(dpi(22f), dpi(22f)).apply { marginStart = dpi(14f) })
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleView = tv(20f, 600, true, Color.WHITE).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(dp(3f), 0f, dp(1f), 0x88000000.toInt())
        }
        subView = tv(14f, 400, false, Look.withAlpha(Color.WHITE, 0xAA)).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titles.addView(titleView, LinearLayout.LayoutParams(-1, -2))
        titles.addView(subView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(5f) })
        subView.visibility = View.GONE
        top.addView(titles, LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginStart = dpi(10f)
            marginEnd = dpi(10f)
        })
        queuePill = PillButton(this, R.drawable.player_queue, outlined = true)
        top.addView(queuePill, LinearLayout.LayoutParams(-2, -2))
        chrome.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // Centre: always five places, so Play stays in the middle.
        val centre = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        prevBtn = RoundIcon(this, R.drawable.player_previous, 11f)
        back10 = RoundIcon(this, R.drawable.player_replay_10, 16f)
        playBtn = RoundIcon(this, R.drawable.player_pause, 24f).apply { accent = this@CastActivity.accent }
        fwd10 = RoundIcon(this, R.drawable.player_forward_10, 16f)
        nextBtn = RoundIcon(this, R.drawable.player_next, 11f)
        centre.addView(prevBtn, LinearLayout.LayoutParams(dpi(48f), dpi(48f)).apply { marginEnd = dpi(4f) })
        centre.addView(back10, LinearLayout.LayoutParams(dpi(58f), dpi(58f)))
        centre.addView(playBtn, LinearLayout.LayoutParams(dpi(88f), dpi(88f)).apply {
            marginStart = dpi(18f)
            marginEnd = dpi(18f)
        })
        centre.addView(fwd10, LinearLayout.LayoutParams(dpi(58f), dpi(58f)))
        centre.addView(nextBtn, LinearLayout.LayoutParams(dpi(48f), dpi(48f)).apply { marginStart = dpi(4f) })
        chrome.addView(centre, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        // Bottom: the pickers, then the times and the progress bar.
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(16f), dpi(8f), dpi(16f), dpi(14f))
        }
        val pickers = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        pickerRow = pickers
        subsPill = PillButton(this, R.drawable.player_subtitles)
        soundPill = PillButton(this, R.drawable.player_audio)
        qualityPill = PillButton(this, R.drawable.player_quality)
        speedPill = PillButton(this, R.drawable.player_speed)
        sleepPill = PillButton(this, R.drawable.player_sleep).apply { activeColor = accent }
        for (p in listOf(subsPill, soundPill, qualityPill)) pickers.addView(p, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dpi(10f) })
        pickers.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        pickers.addView(sleepPill, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dpi(10f) })
        pickers.addView(speedPill, LinearLayout.LayoutParams(-2, -2))
        bottom.addView(pickers, LinearLayout.LayoutParams(-1, -2))
        timeline = Timeline(this).apply { accent = this@CastActivity.accent }
        bottom.addView(timeline, LinearLayout.LayoutParams(-1, dpi(96f)).apply { topMargin = -dpi(44f) })
        chrome.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        root.addView(chrome, FrameLayout.LayoutParams(-1, -1))
    }

    private fun buildSkipBar() {
        skipBar = FrameLayout(this).apply {
            visibility = View.GONE
            alpha = 0f
        }
        skipBar.addView(View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Look.withAlpha(Color.BLACK, 0xE6), Look.withAlpha(Color.BLACK, 0x73), Color.TRANSPARENT),
            )
        }, FrameLayout.LayoutParams(-1, dpi(160f), Gravity.BOTTOM))
        skipLine = Timeline(this).apply {
            accent = this@CastActivity.accent
            display = true
        }
        skipBar.addView(skipLine, FrameLayout.LayoutParams(-1, dpi(96f), Gravity.BOTTOM).apply {
            leftMargin = dpi(16f)
            rightMargin = dpi(16f)
            bottomMargin = dpi(14f)
        })
        root.addView(skipBar, FrameLayout.LayoutParams(-1, -1))
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = dp(16f)
            setColor(Look.withAlpha(pal.bg, 0xF5))
            setStroke(dpi(1f), pal.tileStroke)
        }
        setPadding(dpi(28f), dpi(24f), dpi(28f), dpi(22f))
    }

    private fun buildError() {
        errorCard = card().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
        }
        errorCard.addView(View(this).apply {
            background = getDrawable(R.drawable.player_error)?.mutate()?.apply { setTint(accent) }
        }, LinearLayout.LayoutParams(dpi(40f), dpi(40f)))
        errorCard.addView(tv(19f, 600, true, pal.text).apply {
            text = "Couldn't play this"
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpi(12f) })
        errorText = tv(13.5f, 300, false, pal.muted).apply {
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.25f)
        }
        errorCard.addView(errorText, LinearLayout.LayoutParams(dpi(460f), -2).apply { topMargin = dpi(8f) })
        errorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        errorCard.addView(errorRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpi(18f) })
        root.addView(errorCard, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
    }

    private fun buildUpNext() {
        upNextCard = FrameLayout(this).apply { visibility = View.GONE }
        upNextCard.addView(View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Look.withAlpha(Color.BLACK, 0xD9), Color.TRANSPARENT),
            )
        }, FrameLayout.LayoutParams(-1, -1))
        val c = card()
        upNextLabel = tv(13f, 600, false, accent)
        upNextTitle = tv(19f, 600, true, pal.text).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        upNextSite = tv(13f, 300, false, pal.muted).apply { maxLines = 1 }
        upNextLine = CountdownLine(this).apply { accent = this@CastActivity.accent }
        upNextRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        c.addView(upNextLabel, LinearLayout.LayoutParams(-2, -2))
        c.addView(upNextTitle, LinearLayout.LayoutParams(dpi(320f), -2).apply { topMargin = dpi(8f) })
        c.addView(upNextSite, LinearLayout.LayoutParams(dpi(320f), -2).apply { topMargin = dpi(4f) })
        c.addView(upNextLine, LinearLayout.LayoutParams(dpi(320f), dpi(4f)).apply { topMargin = dpi(14f) })
        c.addView(upNextRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dpi(14f) })
        upNextCard.addView(c, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dpi(48f)
            bottomMargin = dpi(48f)
        })
        root.addView(upNextCard, FrameLayout.LayoutParams(-1, -1))
    }

    private fun button(icon: Int?, label: String, primary: Boolean) =
        CardButton(this, icon, primary, accent, pal.onAccent).apply { this.label = label }

    // ---------------- lifecycle ----------------

    override fun onResume() {
        super.onResume()
        service?.screenVisible = true
        service?.player?.onCues = ::showCues
        // Their size may have changed in Customise.
        subtitle.look(Cast.subtitleLook(this))
        service?.let { noticeSeq = it.noticeSeq }
        handler.removeCallbacks(tick)
        handler.post(tick)
        handler.removeCallbacks(subTick)
        handler.post(subTick)
    }

    override fun onPause() {
        service?.screenVisible = false
        handler.removeCallbacks(tick)
        handler.removeCallbacks(subTick)
        // A skip still waiting lands where it was going.
        if (pendingSeekMs != null) {
            handler.removeCallbacks(applySeek)
            applySeek.run()
        }
        super.onPause()
    }

    override fun onDestroy() {
        service?.player?.let { if (it.onCues == ::showCues) it.onCues = null }
        sheet?.dismiss()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /** The stream's own subtitles (the player's), when those are the ones chosen. */
    private fun showCues(text: CharSequence) {
        if (service?.streamSubtitlesShown() == true) showText(text)
    }

    /** eTV's own subtitles (from the page, the phone, found online), at this moment of the film. */
    private fun showOwnSubtitles() {
        val svc = service ?: return
        // Beside the Look panel (not under it), with a sample when nothing's being said.
        val dx = if (lookOpen) -dp(Sheet.PANEL_DP / 2f) else 0f
        if (subtitle.translationX != dx) subtitle.translationX = dx
        if (svc.streamSubtitlesShown() && !lookOpen) return
        if (room.visibility == View.VISIBLE && !lookOpen) {
            showText("")
            return
        }
        val now = if (svc.streamSubtitlesShown()) subtitle.text.takeIf { subtitle.visibility == View.VISIBLE } ?: "" else svc.subtitleText(svc.player.positionMs)
        showText(if (lookOpen && now.isEmpty()) "This is how subtitles look." else now)
    }

    private fun showText(text: CharSequence) {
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

        // Another way plays the film now (the TV's Chromecast, or AirPlay): its own screen shows it.
        if (svc.other != null) {
            finish()
            return
        }
        // The subtitles' look changed on a phone: drawn the new way.
        if (svc.prefsSeq != prefsSeq) {
            prefsSeq = svc.prefsSeq
            subtitle.look(Cast.subtitleLook(this))
        }

        // What the phone did (and what was found online), said on the TV.
        if (svc.noticeSeq != noticeSeq) {
            noticeSeq = svc.noticeSeq
            if (svc.noticeText.isNotEmpty()) flashHint(svc.noticeText)
        }

        if (s.seq != seq) {
            // A new video.
            seq = s.seq
            pendingSeekMs = null
            presses = 0
            loadingSince = now
            endedAt = 0L
            if (s.resumedFromMs > 0) flashHint("From ${Timeline.clock(s.resumedFromMs)}  ·  0 for the start")
        }

        // The screen stays on while the film plays; paused (or asleep), the TV may rest.
        val awake = s.state == CastPlayer.State.PLAYING || s.state == CastPlayer.State.BUFFERING || s.state == CastPlayer.State.LOADING
        if (awake != screenOn) {
            screenOn = awake
            if (awake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        videoBox.aspect = s.aspect
        val upNextIn = if (svc.advanceAt > 0L) ((svc.advanceAt - now + 999L) / 1000L).coerceAtLeast(1L) else 0L
        val error = s.state == CastPlayer.State.ERROR
        val ended = s.state == CastPlayer.State.ENDED
        val loading = s.state == CastPlayer.State.LOADING

        // The calm screen: loading, sound only, finished (without anything next), and behind an error.
        val calm = loading || error || (ended && upNextIn == 0L) || s.audioOnly
        room.visibility = if (calm) View.VISIBLE else View.GONE
        door.visibility = if (error) View.GONE else View.VISIBLE
        doorSpin.visibility = if (loading) View.VISIBLE else View.GONE
        if (calm) subtitle.visibility = View.GONE
        when {
            loading -> {
                set(doorTop, s.site.ifEmpty { "eTV Cast" })
                set(doorBig, s.title.ifEmpty { "Loading…" })
                set(doorNote, when {
                    s.reconnecting -> "The video's server isn't answering yet. Still trying…"
                    now - loadingSince > 12_000L -> "The video's server is slow. Still loading…"
                    else -> "Getting the video ready…"
                })
            }
            ended && upNextIn == 0L -> {
                if (endedAt == 0L) endedAt = now
                set(doorTop, s.site.ifEmpty { "eTV Cast" })
                set(doorBig, "Finished")
                set(doorNote, s.title)
                // A few seconds to see it ended, then back to where you were.
                if (now - endedAt > 4_000L) {
                    svc.stopCast()
                    finish()
                    return
                }
            }
            s.audioOnly -> {
                set(doorTop, s.site.ifEmpty { "eTV Cast" })
                set(doorBig, s.title.ifEmpty { "Sound" })
                set(doorNote, "♪  Sound only")
            }
        }

        // Cards: what went wrong, or what's next.
        when {
            error -> showError(s, svc, upNextIn)
            ended && upNextIn > 0 -> showUpNext(svc, upNextIn)
            else -> hideCards()
        }

        // The sleep timer's last minute.
        val left = svc.sleepLeftMs()
        val sleepSay = when {
            left != null && left <= 60_000L -> "Pausing in ${Timeline.clock(left)}  ·  OK: 15 more minutes"
            svc.sleep == CastService.Sleep.END_OF_FILM && s.durationMs > 0 && s.durationMs - s.positionMs in 0..60_000L && !ended ->
                "Stopping after this film  ·  OK: keep watching"
            else -> ""
        }
        set(sleepNote, sleepSay)
        sleepNote.visibility = if (sleepSay.isEmpty() || cardKind.isNotEmpty()) View.GONE else View.VISIBLE

        // Loading in the middle of the film: a spinner (inside Play when the controls are up).
        val buffering = s.state == CastPlayer.State.BUFFERING
        centreSpin.visibility = if (buffering && !controls && !calm) View.VISIBLE else View.GONE
        playBtn.loading = buffering
        playBtn.setIcon(if (s.playWhenReady && !ended) R.drawable.player_pause else R.drawable.player_play)

        // The controls: what they say.
        set(titleView, s.title.ifEmpty { s.site.ifEmpty { "eTV Cast" } })
        privateMark.visibility = if (svc.currentPrivate) View.VISIBLE else View.GONE
        set(subView, listOfNotNull(
            s.site.takeIf { it.isNotEmpty() && s.title.isNotEmpty() },
            when {
                s.state == CastPlayer.State.PAUSED -> if (svc.held) "Paused for the athan" else "Paused"
                s.reconnecting -> "Reconnecting…"
                else -> null
            },
            svc.queueItems().let { q ->
                val i = q.indexOfFirst { it.id == svc.currentItemId }
                q.getOrNull(i + 1)?.let { "Next: ${it.request.title.ifEmpty { it.request.site }}" }
            },
        ).joinToString("  ·  "))
        val queueSize = svc.queueItems().size
        queuePill.label = "Queue · $queueSize"
        queuePill.short = "$queueSize"
        queuePill.visibility = if (queueSize > 1) View.VISIBLE else View.GONE
        prevBtn.visibility = if (svc.hasPrevious) View.VISIBLE else View.INVISIBLE
        nextBtn.visibility = if (svc.hasNext) View.VISIBLE else View.INVISIBLE
        val subLabel = svc.subtitleLabel()
        subsPill.label = if (subLabel.isEmpty()) "Subtitles" else "Subtitles · $subLabel"
        subsPill.short = subLabel
        val o = svc.online?.takeIf { it.itemId == svc.currentItemId }
        subsPill.active = subLabel.isEmpty() && o?.state == CastService.DONE && o.results.isNotEmpty()
        subsPill.activeColor = accent
        soundPill.label = if (s.audio.isNotEmpty()) "Sound · ${s.audio}" else "Sound"
        soundPill.short = ""
        soundPill.visibility = if (s.audioChoices > 1) View.VISIBLE else View.GONE
        qualityPill.label = when {
            s.videoHeight <= 0 -> "Quality"
            s.qualities.size > 1 && s.quality == 0 -> "Quality · Auto (${quality(s.videoHeight)})"
            else -> "Quality · ${quality(s.videoHeight)}"
        }
        qualityPill.short = if (s.videoHeight > 0) quality(s.videoHeight) else ""
        qualityPill.visibility = if (s.audioOnly) View.GONE else View.VISIBLE
        speedPill.label = "Speed · " + speedLabel(svc.player.speed)
        speedPill.short = if (svc.player.speed == 1f) "" else speedLabel(svc.player.speed)
        speedPill.visibility = if (s.live) View.GONE else View.VISIBLE
        sleepPill.short = when (svc.sleep) {
            CastService.Sleep.OFF -> ""
            CastService.Sleep.END_OF_FILM -> "End of film"
            CastService.Sleep.AT -> Timeline.clock(left ?: 0L)
        }
        sleepPill.label = if (svc.sleep == CastService.Sleep.OFF) "Sleep timer" else "Sleep · " + sleepPill.short
        sleepPill.active = svc.sleep != CastService.Sleep.OFF
        val target = pendingSeekMs
        // While a skip waits, the bubble over the bar has the room the buttons over it had.
        pickerRow.visibility = if (target != null) View.INVISIBLE else View.VISIBLE
        timeline.set(s.positionMs, s.durationMs, s.bufferedMs, target, s.live)
        skipLine.set(s.positionMs, s.durationMs, s.bufferedMs, target, s.live)
        // A control that went away takes the ring back to the bar.
        ringOn?.let { if (it.visibility != View.VISIBLE) placeRing(timeline) }

        // The controls come and go; paused, they stay.
        val paused = s.state == CastPlayer.State.PAUSED
        if (controls && !paused && target == null && now > controlsUntil && sheet == null) setControls(false)
        if (controls && (calm && !s.audioOnly || cardKind.isNotEmpty())) setControls(false)
        // Skipping with the controls hidden: the bar, until a moment after the jump.
        val skipping = !controls && cardKind.isEmpty() && !calm && (target != null || now < skipBarUntil)
        fade(skipBar, skipping)

        // Subtitles move up out of the controls' way.
        val up = when {
            controls -> -dp(76f)
            skipping -> -dp(80f)
            else -> 0f
        }
        if (subtitle.translationY != up) subtitle.animate().translationY(up).setDuration(250L).start()

        // An open picker follows what changes (subtitles found, a download finished).
        refreshSheet(svc)
    }

    private fun quality(h: Int) = when {
        h >= 2000 -> "4K"
        h >= 1000 -> "1080p"
        h >= 700 -> "720p"
        else -> "${h}p"
    }

    private fun speedLabel(speed: Float) = (if (speed == speed.toInt().toFloat()) speed.toInt().toString() else speed.toString()) + "×"

    private fun set(v: TextView, text: String) {
        if (v.text?.toString() != text) v.text = text
    }

    private fun fade(v: View, on: Boolean) {
        val leaving = v.tag == "leaving"
        if (on) {
            if (v.visibility == View.VISIBLE && !leaving) return
            v.tag = null
            v.visibility = View.VISIBLE
            v.animate().cancel()
            v.animate().alpha(1f).setDuration(150L).start()
        } else {
            if (v.visibility != View.VISIBLE || leaving) return
            v.tag = "leaving"
            v.animate().cancel()
            v.animate().alpha(0f).setDuration(250L).withEndAction {
                if (v.tag == "leaving") {
                    v.tag = null
                    v.visibility = View.GONE
                }
            }.start()
        }
    }

    private fun flashHint(text: String) {
        hint.text = text
        hint.animate().cancel()
        hint.alpha = 1f
        handler.removeCallbacks(hideHint)
        handler.postDelayed(hideHint, HINT_MS)
    }

    // ---------------- the controls ----------------

    private fun setControls(on: Boolean) {
        if (on) {
            controlsUntil = SystemClock.elapsedRealtime() + CONTROLS_MS
            if (!controls) {
                controls = true
                skipBarUntil = 0L
                // They always open on the progress bar.
                placeRing(timeline)
                fade(chrome, true)
            }
        } else if (controls) {
            controls = false
            fade(chrome, false)
        }
    }

    private fun poke() {
        controlsUntil = SystemClock.elapsedRealtime() + CONTROLS_MS
    }

    private fun placeRing(v: View) {
        (ringOn as? Ringable)?.ring = false
        ringOn = v
        (v as? Ringable)?.ring = true
    }

    /** The rows the ring moves between, top to bottom (only what's shown). */
    private fun rows(): List<List<View>> {
        fun shown(vararg v: View) = v.filter { it.visibility == View.VISIBLE }
        return listOf(
            shown(backBtn, queuePill),
            shown(prevBtn, back10, playBtn, fwd10, nextBtn),
            if (pickerRow.visibility == View.VISIBLE) shown(subsPill, soundPill, qualityPill, sleepPill, speedPill) else emptyList(),
            listOf(timeline),
        )
    }

    /** Where the ring lands in each row when it arrives from another: Back, Play, the first picker, the bar. */
    private fun home(row: List<View>): View? = when {
        row.contains(playBtn) -> playBtn
        row.contains(backBtn) -> backBtn
        else -> row.firstOrNull()
    }

    private fun moveRing(dy: Int, dx: Int) {
        // Leaving the bar with a skip still waiting: make it now (the buttons over the bar come back).
        if (dy != 0 && pendingSeekMs != null) {
            handler.removeCallbacks(applySeek)
            applySeek.run()
            pickerRow.visibility = View.VISIBLE
        }
        val rows = rows().filter { it.isNotEmpty() }
        val cur = ringOn ?: timeline
        val r = rows.indexOfFirst { it.contains(cur) }.coerceAtLeast(0)
        if (dy != 0) {
            val to = rows.getOrNull(r + dy) ?: return
            home(to)?.let { placeRing(it) }
        } else {
            val row = rows[r]
            val i = row.indexOf(cur)
            row.getOrNull((i + dx).coerceIn(0, row.size - 1))?.let { placeRing(it) }
        }
    }

    private fun activate(v: View) {
        val svc = service ?: return
        when (v) {
            backBtn -> end()
            queuePill -> openQueue()
            prevBtn -> svc.playPrevious(show = true)
            nextBtn -> svc.playNext(show = true)
            back10 -> { svc.player.seekBy(-10_000L); poke() }
            fwd10 -> { svc.player.seekBy(10_000L); poke() }
            playBtn -> { svc.player.toggle(); poke() }
            subsPill -> openSubtitles()
            soundPill -> openSound()
            qualityPill -> openQuality()
            speedPill -> openSpeed()
            sleepPill -> openSleep()
            timeline -> select()
        }
    }

    /** OK on the bar: jump now if a skip is waiting, otherwise play / pause. */
    private fun select() {
        val svc = service ?: return
        if (pendingSeekMs != null) {
            handler.removeCallbacks(applySeek)
            applySeek.run()
        } else {
            svc.player.toggle()
        }
        poke()
    }

    /** How far each press skips: further the longer you go. */
    private fun step(presses: Int) = when {
        presses > 30 -> 120_000L
        presses > 14 -> 60_000L
        presses > 5 -> 30_000L
        else -> 10_000L
    }

    private fun nudge(direction: Int) {
        val p = service?.player ?: return
        val s = p.snapshot
        if (s.durationMs <= 0 && !s.live) return
        presses++
        val base = pendingSeekMs ?: s.positionMs
        var target = (base + direction * step(presses)).coerceAtLeast(0)
        if (s.durationMs > 0) target = target.coerceAtMost((s.durationMs - 1_000L).coerceAtLeast(0))
        pendingSeekMs = target
        handler.removeCallbacks(applySeek)
        handler.postDelayed(applySeek, SEEK_APPLY_MS)
        if (controls) poke()
        update()
    }

    /** 0: the beginning; 1 – 9: that tenth of the way (the bar shows where, a moment first). */
    private fun jumpToTenth(n: Int) {
        val s = service?.player?.snapshot ?: return
        if (s.live || s.durationMs <= 0) return
        presses = 0
        pendingSeekMs = s.durationMs * n / 10
        handler.removeCallbacks(applySeek)
        handler.postDelayed(applySeek, SEEK_APPLY_MS)
        if (controls) poke()
        if (n == 0) flashHint("From the beginning")
        update()
    }

    private fun cancelSkip() {
        handler.removeCallbacks(applySeek)
        pendingSeekMs = null
        presses = 0
    }

    // ---------------- cards ----------------

    private fun hideCards() {
        if (cardKind.isEmpty()) return
        cardKind = ""
        cardButtons = emptyList()
        errorCard.visibility = View.GONE
        fade(upNextCard, false)
    }

    private fun showError(s: CastPlayer.Snapshot, svc: CastService, upNextIn: Long) {
        set(errorText, s.error ?: "Something went wrong.")
        errorRow.findViewWithTag<CardButton>("next")?.label = if (upNextIn > 0) "Next film · $upNextIn" else "Next film"
        val kind = "error:" + (upNextIn > 0) + ":" + svc.hasNext
        if (cardKind == kind) return
        cardKind = kind
        fade(upNextCard, false)
        errorRow.removeAllViews()
        val list = ArrayList<CardButton>()
        list += button(R.drawable.player_refresh, "Try again", true).apply { tag = "retry" }
        if (svc.hasNext) list += button(R.drawable.player_next, if (upNextIn > 0) "Next film · $upNextIn" else "Next film", false).apply { tag = "next" }
        list += button(R.drawable.player_close, "Close", false).apply { tag = "close" }
        for (b in list) errorRow.addView(b, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dpi(5f); marginEnd = dpi(5f) })
        setCardButtons(list)
        errorCard.visibility = View.VISIBLE
    }

    private fun showUpNext(svc: CastService, upNextIn: Long) {
        val total = (CastService.UP_NEXT_MS / 1000L).coerceAtLeast(1)
        set(upNextLabel, "Next in $upNextIn s")
        set(upNextTitle, svc.advanceTitle)
        upNextSite.visibility = View.GONE
        if (cardKind != "upnext") {
            cardKind = "upnext"
            upNextStartedAt = SystemClock.elapsedRealtime()
            errorCard.visibility = View.GONE
            upNextRow.removeAllViews()
            val play = button(R.drawable.player_play, "Play now", true).apply { tag = "playnow" }
            val cancel = button(null, "Cancel", false).apply { tag = "cancel" }
            upNextRow.addView(play, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dpi(8f) })
            upNextRow.addView(cancel, LinearLayout.LayoutParams(-2, -2))
            setCardButtons(listOf(play, cancel))
            fade(upNextCard, true)
        }
        upNextLine.fraction = ((SystemClock.elapsedRealtime() - upNextStartedAt) / (total * 1000f)).coerceIn(0f, 1f)
    }

    private fun setCardButtons(list: List<CardButton>) {
        cardButtons.forEach { it.ring = false }
        cardButtons = list
        cardIndex = 0
        list.firstOrNull()?.ring = true
        setControls(false)
    }

    private fun cardKey(keyCode: Int, event: KeyEvent): Boolean {
        val svc = service ?: return true
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                cardButtons.getOrNull(cardIndex)?.ring = false
                cardIndex = (cardIndex + if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1).coerceIn(0, cardButtons.size - 1)
                cardButtons.getOrNull(cardIndex)?.ring = true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (event.repeatCount == 0) {
                    when (cardButtons.getOrNull(cardIndex)?.tag) {
                        "retry" -> { svc.retry(); hideCards() }
                        "next" -> svc.playNext(show = true)
                        "close" -> end()
                        "playnow" -> svc.advanceNow()
                        "cancel" -> { svc.cancelUpNext(); hideCards() }
                    }
                }
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> Unit
            else -> return false
        }
        return true
    }

    // ---------------- the pickers (eTV's side panels) ----------------

    private fun openSheet(kind: String, title: String, note: String = "", hint: String = "OK chooses  ·  Back closes", fill: Sheet.() -> Unit) {
        sheet?.dismiss()
        val opener = ringOn
        val s = Sheet(this, pal, accent, title, note, hint, fill)
        s.onClose = {
            if (sheet === s) {
                sheet = null
                sheetKind = ""
            }
            // Back on the button that opened it, with the controls up for a moment.
            if (controls) {
                opener?.let { if (it.visibility == View.VISIBLE) placeRing(it) }
                poke()
            }
        }
        sheet = s
        sheetKind = kind
        sheetSig = sheetSignature(kind)
        s.show()
    }

    /** What an open picker shows, in short: when it changes, the picker is built again. */
    private fun sheetSignature(kind: String): String {
        val svc = service ?: return ""
        return when (kind) {
            "subtitles" -> {
                val o = svc.online?.takeIf { it.itemId == svc.currentItemId }
                listOf(svc.subtitleChoiceId(), svc.subtitleDelayMs, svc.subtitleOptions().size, svc.onlineSeq, o?.state, svc.prefsSeq).joinToString("|")
            }
            "languages" -> svc.prefsSeq.toString()
            "queue" -> svc.queueItems().joinToString("|") { "${it.id}:${it.state}" } + "|" + svc.currentItemId
            "sound" -> "${svc.player.snapshot.audio}|${svc.player.snapshot.audioChoices}"
            "quality" -> "${svc.player.snapshot.quality}|${svc.player.snapshot.qualities}"
            else -> ""
        }
    }

    private fun refreshSheet(svc: CastService) {
        val s = sheet ?: return
        if (!s.isShowing) return
        val sig = sheetSignature(sheetKind)
        if (sig != sheetSig) {
            sheetSig = sig
            s.refresh()
        }
        if (sheetKind == "sleep") s.setValue("sleep:left", svc.sleepLeftMs()?.let { Timeline.clock(it) } ?: "")
    }

    private fun sourceName(source: String) = when (source) {
        "page" -> "website"
        "added" -> "phone"
        "online", "search", "opensubtitles" -> "online"
        "stream" -> "video"
        else -> ""
    }

    private fun languageName(code: String) = SubtitleSearch.language(code).second

    /**
     * Subtitles: Off, the film's own, then what was found online in your languages (the rest under
     * "Other languages"), and the settings: your languages, showing them by themselves, timing, look.
     */
    private fun openSubtitles() {
        val svc = service ?: return
        // Not looked for online yet: look now (it's what you'd want, opening this).
        val o0 = svc.online
        if (svc.player.hasMedia && (o0 == null || o0.itemId != svc.currentItemId || o0.state == CastService.IDLE)) svc.searchOnline()
        openSheet("subtitles", "Subtitles", hint = "◀ ▶ on Timing  ·  Back closes") {
            val chosen = svc.subtitleChoiceId()
            item("off", "Off", checked = chosen == QueueItem.OFF) {
                svc.selectSubtitle(QueueItem.OFF)
                refresh()
            }
            for (opt in svc.subtitleOptions()) {
                val lang = SubtitleSearch.code(opt.language)?.let(::languageName)
                item("sub:" + opt.id, lang?.takeIf { opt.source == "online" } ?: opt.label, value = sourceName(opt.source), checked = opt.id == chosen) {
                    svc.selectSubtitle(opt.id)
                    refresh()
                }
            }
            if (chosen != QueueItem.OFF && !svc.streamSubtitlesShown()) {
                val d = svc.subtitleDelayMs
                item(
                    "timing", "Timing", value = if (d == 0L) "‹  0 s  ›" else "‹  %+.2f s  ›".format(d / 1000.0),
                    onStep = { dir ->
                        svc.moveSubtitles(dir * 250L)
                        refresh()
                    },
                ) {
                    svc.moveSubtitles(0L)
                    refresh()
                }
            }

            val o = svc.online?.takeIf { it.itemId == svc.currentItemId }
            val mine = svc.languages()
            group(o?.match?.let { m -> "Online · " + m.name + (if (m.year.isNotEmpty()) " (${m.year})" else "") } ?: "Online")
            when (o?.state) {
                null, CastService.IDLE -> item("search", "Look online") { svc.searchOnline() }
                CastService.SEARCHING -> text("Looking…")
                CastService.DONE -> {
                    val (yours, rest) = o.results.partition { it.language in mine }
                    for (r in yours.take(8)) onlineRow(svc, o, r, chosen)
                    if (yours.isEmpty()) text("None in " + mine.joinToString(" or ") { languageName(it) }.ifEmpty { "your languages" })
                    if (rest.isNotEmpty()) item("more", "Other languages", value = rest.size.toString(), opens = true) { openOtherLanguages() }
                }
                else -> {
                    text(o.message)
                    if (o.state == CastService.ERROR) item("again", "Try again") { svc.searchOnline() }
                }
            }

            group("Settings")
            item("langs", "Languages", value = mine.joinToString(", ") { languageName(it) }.ifEmpty { "None" }, opens = true) { openLanguages() }
            item("auto", "Show by themselves", toggle = svc.autoSubtitles()) {
                svc.setAutoSubtitles(!svc.autoSubtitles())
                refresh()
            }
            item("look", "Look", opens = true) { openLook() }
        }
    }

    private fun Sheet.onlineRow(svc: CastService, o: CastService.Online, r: OnlineSub, chosen: String) {
        val sid = o.used[r.id]
        item(
            "r:" + r.id, r.languageName, detail = r.label.takeIf { it != r.languageName }.orEmpty().take(60),
            value = when {
                o.downloading == r.id -> "…"
                o.failed == r.id -> "!"
                else -> ""
            },
            checked = sid != null && sid == chosen,
        ) {
            if (o.downloading == null) svc.useOnlineLater(r.id) { label, err ->
                if (err != null) flashHint(err) else if (label != null) flashHint(r.languageName)
            }
            refresh()
        }
    }

    /** What was found online in other languages (opened from Subtitles; Back returns there). */
    private fun openOtherLanguages() {
        val svc = service ?: return
        openSheet("subtitles", "Other languages") {
            val o = svc.online?.takeIf { it.itemId == svc.currentItemId }
            val mine = svc.languages()
            val chosen = svc.subtitleChoiceId()
            o?.results?.filter { it.language !in mine }?.forEach { onlineRow(svc, o, it, chosen) }
        }
        backToSubtitles("more")
    }

    /** Your subtitle languages: up to three, in order (the first the film has is shown). */
    private fun openLanguages() {
        val svc = service ?: return
        openSheet("languages", "Languages", note = "Up to three, in order: the first the film has is shown.") {
            val mine = svc.languages()
            for ((code, name) in SubtitleSearch.choices) {
                val at = mine.indexOf(code)
                item("lang:$code", name, value = if (at >= 0) "${at + 1}" else "", checked = at >= 0) {
                    val now = svc.languages().toMutableList()
                    if (code in now) now.remove(code) else {
                        if (now.size >= 3) now.removeAt(now.size - 1)
                        now.add(code)
                    }
                    svc.setLanguages(now)
                    refresh()
                }
            }
        }
        backToSubtitles("langs")
    }

    /** Back from a page opened from Subtitles: to Subtitles, on the line that opened it. */
    private fun backToSubtitles(key: String) {
        sheet?.let { s ->
            s.onClose = {
                if (sheet === s) {
                    sheet = null
                    sheetKind = ""
                }
                if (!isFinishing) {
                    openSubtitles()
                    sheet?.focusKey = key
                    sheet?.refresh()
                }
            }
        }
    }

    /** How subtitles look: size, colour, box and edge, each changed with ◀ ▶ (a sample shows beside). */
    private fun openLook() {
        val ctx = this
        lookOpen = true
        openSheet("look", "Look", hint = "◀ ▶ change  ·  Back closes") {
            val p = Cast.prefs(ctx)
            fun row(key: String, label: String, value: String) {
                item(key, label, value = "‹  $value  ›", onStep = { dir ->
                    Cast.stepSubtitleLook(ctx, key, dir)
                    subtitle.look(Cast.subtitleLook(ctx))
                    service?.lookChanged()
                    refresh()
                }) {
                    Cast.stepSubtitleLook(ctx, key, 1)
                    subtitle.look(Cast.subtitleLook(ctx))
                    service?.lookChanged()
                    refresh()
                }
            }
            row(Cast.SUBTITLE_SIZE, "Size", Cast.subtitleSizes[Cast.subtitleSize(ctx)])
            row(Cast.SUBTITLE_COLOR, "Colour", Cast.subtitleColors[p.getInt(Cast.SUBTITLE_COLOR, 0).coerceIn(0, Cast.subtitleColors.size - 1)].first)
            row(Cast.SUBTITLE_BOX, "Box", Cast.subtitleBoxes[p.getInt(Cast.SUBTITLE_BOX, 0).coerceIn(0, Cast.subtitleBoxes.size - 1)])
            row(Cast.SUBTITLE_EDGE, "Edge", Cast.subtitleEdges[p.getInt(Cast.SUBTITLE_EDGE, 0).coerceIn(0, Cast.subtitleEdges.size - 1)])
            item("reset", "Like Netflix") {
                p.edit().putInt(Cast.SUBTITLE_COLOR, 0).putInt(Cast.SUBTITLE_BOX, 0).putInt(Cast.SUBTITLE_EDGE, 0).putInt(Cast.SUBTITLE_SIZE, 1).apply()
                subtitle.look(Cast.subtitleLook(ctx))
                service?.lookChanged()
                refresh()
            }
        }
        // Back from the Look: to Subtitles, on the Look line.
        sheet?.let { s ->
            s.onClose = {
                lookOpen = false
                if (sheet === s) {
                    sheet = null
                    sheetKind = ""
                }
                if (!isFinishing) {
                    openSubtitles()
                    sheet?.focusKey = "look"
                    sheet?.refresh()
                }
            }
        }
    }

    private fun openQuality() {
        val svc = service ?: return
        openSheet("quality", "Quality") {
            val s = svc.player.snapshot
            val qs = s.qualities
            if (qs.size < 2) {
                note = if (s.videoHeight > 0) "Only ${quality(s.videoHeight)}" else "Only one quality"
                return@openSheet
            }
            item("q:0", "Auto", value = if (s.quality == 0 && s.videoHeight > 0) quality(s.videoHeight) else "", checked = s.quality == 0) {
                svc.setQuality(0)
                flashHint("Quality: Auto")
                dismiss()
            }
            for (h in qs) {
                item("q:$h", quality(h), checked = s.quality == h) {
                    svc.setQuality(h)
                    flashHint("Quality: ${quality(h)}")
                    dismiss()
                }
            }
        }
    }

    private fun openSound() {
        val svc = service ?: return
        openSheet("sound", "Sound") {
            val tracks = svc.player.audioTracks()
            if (tracks.size < 2) {
                note = "One sound track"
                return@openSheet
            }
            val now = svc.player.audioSelected()
            tracks.forEachIndexed { i, label ->
                item("a:$i", label, checked = i == now) {
                    svc.player.selectAudio(i)
                    flashHint(label)
                    dismiss()
                }
            }
        }
    }

    private fun openSpeed() {
        val svc = service ?: return
        openSheet("speed", "Speed") {
            val now = svc.player.speed
            for (rate in SPEEDS) {
                item("speed:$rate", speedLabel(rate), checked = rate == now) {
                    svc.player.setSpeed(rate)
                    flashHint("Speed ${speedLabel(rate)}")
                    dismiss()
                }
            }
        }
    }

    private fun openSleep() {
        val svc = service ?: return
        openSheet("sleep", "Sleep timer") {
            val left = svc.sleepLeftMs()
            if (left != null) item("sleep:left", "Left", value = Timeline.clock(left), checked = true) {}
            item("sleep:off", "Off", checked = svc.sleep == CastService.Sleep.OFF) {
                svc.setSleep(0)
                flashHint("Sleep timer off")
                dismiss()
            }
            item("sleep:end", "End of this film", checked = svc.sleep == CastService.Sleep.END_OF_FILM) {
                svc.sleepAtEndOfFilm()
                flashHint("Stopping after this film")
                dismiss()
            }
            val fmt = DateFormat.getTimeInstance(DateFormat.SHORT)
            for (min in SLEEP_MINUTES) {
                val at = fmt.format(Date(System.currentTimeMillis() + min * 60_000L))
                val name = if (min < 60) "$min min" else if (min == 60) "1 hour" else if (min == 90) "1½ hours" else "2 hours"
                item("sleep:$min", name, value = at) {
                    svc.setSleep(min)
                    flashHint("Pausing at $at")
                    dismiss()
                }
            }
        }
    }

    private fun openQueue() {
        val svc = service ?: return
        openSheet("queue", "Queue") {
            val items = svc.queueItems()
            if (items.isEmpty()) note = "Empty: ＋ Queue in Castify adds films"
            items.forEachIndexed { i, it ->
                val current = it.id == svc.currentItemId
                item("film:${it.id}", it.request.title.ifEmpty { it.request.site },
                    value = when {
                        it.state == QueueItem.State.FAILED -> "!"
                        it.state == QueueItem.State.PLAYED -> "✓"
                        current -> ""
                        else -> "${i + 1}"
                    },
                    checked = current) {
                    if (!current || !svc.player.hasMedia) svc.playItem(it, show = true)
                    dismiss()
                }
            }
            val autoplay = Cast.prefs(this@CastActivity).getBoolean(CastService.KEY_AUTOPLAY, true)
            group(" ")
            item("autoplay", "Play on by itself", toggle = autoplay) {
                Cast.prefs(this@CastActivity).edit().putBoolean(CastService.KEY_AUTOPLAY, !autoplay).apply()
                refresh()
            }
        }
    }

    // ---------------- the remote ----------------

    /** Ends it (where it got to is remembered) and closes. */
    private fun end() {
        service?.stopCast()
        finish()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val svc = service ?: return super.onKeyDown(keyCode, event)
        val p = svc.player
        val s = p.snapshot
        val first = event.repeatCount == 0

        // The sleep timer's last minute: OK keeps watching.
        if (sleepNote.visibility == View.VISIBLE && first &&
            (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
        ) {
            if (svc.sleep == CastService.Sleep.AT) {
                svc.extendSleep(15)
                flashHint("OK, 15 more minutes")
            } else {
                svc.setSleep(0)
                flashHint("Sleep timer off")
            }
            return true
        }

        // An error, or what's next: its buttons.
        if (cardKind.isNotEmpty() && cardKey(keyCode, event)) return true

        // Keys that do the same everywhere.
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                if (first) {
                    p.toggle()
                    setControls(true)
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { p.play(); setControls(true); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { p.pause(); setControls(true); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { nudge(+1); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { nudge(-1); return true }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                cancelSkip()
                p.seekTo(s.positionMs + PAGE_MS)
                flashHint("5 minutes on")
                return true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                cancelSkip()
                p.seekTo((s.positionMs - PAGE_MS).coerceAtLeast(0))
                flashHint("5 minutes back")
                return true
            }
            // The queue's next / previous film (without a queue: half a minute).
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (first && !svc.playNext(show = true)) p.seekBy(30_000L)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (first) {
                    when {
                        // Part-way in: back to the start of this film first.
                        svc.hasPrevious && s.positionMs > 10_000L -> p.seekTo(0)
                        svc.playPrevious(show = true) -> Unit
                        else -> p.seekBy(-30_000L)
                    }
                }
                return true
            }
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                if (first) jumpToTenth(keyCode - KeyEvent.KEYCODE_0)
                return true
            }
            KeyEvent.KEYCODE_PROG_YELLOW, KeyEvent.KEYCODE_CAPTIONS -> { if (first) openSubtitles(); return true }
            KeyEvent.KEYCODE_PROG_GREEN -> { if (first) openQuality(); return true }
            KeyEvent.KEYCODE_PROG_RED -> { if (first) openQueue(); return true }
            KeyEvent.KEYCODE_PROG_BLUE, KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> { if (first) openSound(); return true }
            KeyEvent.KEYCODE_MEDIA_STOP -> { end(); return true }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                if (first) back()
                return true
            }
        }

        // Nothing to control yet (loading, finished): OK and the arrows wait.
        val calm = s.state == CastPlayer.State.LOADING || s.state == CastPlayer.State.ENDED
        if (calm) return super.onKeyDown(keyCode, event)

        if (!controls) {
            // Just the film: ◀ ▶ skip at once, OK pauses and shows the controls, ▲ ▼ show them.
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { nudge(-1); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { nudge(+1); return true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (first) {
                        if (pendingSeekMs != null) select() else {
                            p.toggle()
                            setControls(true)
                        }
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_MENU -> {
                    setControls(true)
                    return true
                }
            }
            return super.onKeyDown(keyCode, event)
        }

        // The controls are up: the ring moves; on the bar, ◀ ▶ skip.
        poke()
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> moveRing(-1, 0)
            KeyEvent.KEYCODE_DPAD_DOWN -> moveRing(+1, 0)
            KeyEvent.KEYCODE_DPAD_LEFT -> if (ringOn === timeline) nudge(-1) else moveRing(0, -1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (ringOn === timeline) nudge(+1) else moveRing(0, +1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (first) activate(ringOn ?: timeline)
            }
            KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_MENU -> setControls(false)
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    /** Back takes away one thing at a time: a skip not yet made, the controls, and then the film. */
    private fun back() {
        when {
            cardKind == "upnext" -> {
                service?.cancelUpNext()
                hideCards()
            }
            controls -> {
                cancelSkip()
                setControls(false)
            }
            pendingSeekMs != null -> {
                cancelSkip()
                skipBarUntil = 0L
            }
            skipBar.visibility == View.VISIBLE -> skipBarUntil = 0L
            else -> end()
        }
        update()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = back()

    // ---------------- for the screenshots ----------------

    /**
     * How the screen looks over a film, without a player (CastShots draws it): "controls",
     * "skip", "error", "upnext" or "loading". Never used on the TV.
     */
    internal fun preview(kind: String) {
        handler.removeCallbacksAndMessages(null)
        // A stand-in for the picture: dusk over the sea.
        videoBox.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xFF2B3A55.toInt(), 0xFF8A5A6B.toInt(), 0xFFD9A066.toInt(), 0xFF1E3B4F.toInt()),
        )
        room.visibility = View.GONE
        set(titleView, "The Odyssey (2026)")
        queuePill.label = "Queue · 3"
        queuePill.short = "3"
        subsPill.label = "Subtitles · Arabic 1"
        subsPill.short = "Arabic 1"
        soundPill.label = "Sound · English"
        soundPill.short = ""
        qualityPill.label = "Quality · Auto (1080p)"
        qualityPill.short = "1080p"
        speedPill.label = "Speed · 1×"
        speedPill.short = ""
        sleepPill.label = "Sleep timer"
        sleepPill.short = ""
        playBtn.setIcon(R.drawable.player_pause)
        val dur = 2 * 3600_000L + 41 * 60_000L
        when (kind) {
            // The Subtitles panel and its Languages, as they look with a film playing.
            "subs-panel" -> {
                subtitle.text = "— Where are you going?\n— Home. Wherever that is now."
                subtitle.visibility = View.VISIBLE
                openSheet("preview", "Subtitles", hint = "◀ ▶ on Timing  ·  Back closes") {
                    item("off", "Off", checked = false) {}
                    item("sub:1", "Arabic", value = "website", checked = true) {}
                    item("sub:2", "English", value = "website", checked = false) {}
                    item("timing", "Timing", value = "‹  0 s  ›", onStep = {}) {}
                    group("Online · The Odyssey (2026)")
                    item("r:1", "Arabic", detail = "The.Odyssey.2026.1080p.WEB-DL", checked = false) {}
                    item("r:2", "English", detail = "The.Odyssey.2026.WEBRip.x264", checked = false) {}
                    item("more", "Other languages", value = "14", opens = true) {}
                    group("Settings")
                    item("langs", "Languages", value = "Arabic, English", opens = true) {}
                    item("auto", "Show by themselves", toggle = true) {}
                    item("look", "Look", opens = true) {}
                }
            }
            "langs-panel" -> openSheet("preview", "Languages", note = "Up to three, in order: the first the film has is shown.") {
                for ((code, name) in SubtitleSearch.choices.take(9)) {
                    val at = listOf("ar", "en").indexOf(code)
                    item("lang:$code", name, value = if (at >= 0) "${at + 1}" else "", checked = at >= 0) {}
                }
            }
            "controls" -> {
                chrome.visibility = View.VISIBLE
                chrome.alpha = 1f
                controls = true
                timeline.set(48 * 60_000L, dur, 55 * 60_000L, null, false)
                placeRing(timeline)
                subtitle.text = "— Where are you going?\n— Home. Wherever that is now."
                subtitle.visibility = View.VISIBLE
                subtitle.translationY = -dp(76f)
            }
            "film" -> {
                subtitle.text = "— Where are you going?\n— Home. Wherever that is now."
                subtitle.visibility = View.VISIBLE
            }
            "controls-up" -> {
                chrome.visibility = View.VISIBLE
                chrome.alpha = 1f
                controls = true
                timeline.set(48 * 60_000L, dur, 55 * 60_000L, null, false)
                placeRing(playBtn)
            }
            "pickers" -> {
                chrome.visibility = View.VISIBLE
                chrome.alpha = 1f
                controls = true
                sleepPill.label = "Sleep · 24:51"
                sleepPill.short = "24:51"
                sleepPill.active = true
                timeline.set(48 * 60_000L, dur, 55 * 60_000L, null, false)
                placeRing(subsPill)
            }
            "skip" -> {
                skipBar.visibility = View.VISIBLE
                skipBar.alpha = 1f
                skipLine.set(48 * 60_000L, dur, 55 * 60_000L, 52 * 60_000L + 30_000L, false)
                subtitle.text = "I'll wait for you by the harbour."
                subtitle.visibility = View.VISIBLE
                subtitle.translationY = -dp(80f)
            }
            "seek" -> {
                chrome.visibility = View.VISIBLE
                chrome.alpha = 1f
                controls = true
                timeline.set(48 * 60_000L, dur, 55 * 60_000L, 63 * 60_000L, false)
                pickerRow.visibility = View.INVISIBLE
                placeRing(timeline)
            }
            "error" -> {
                room.visibility = View.VISIBLE
                door.visibility = View.GONE
                errorText.text = "The video's link has expired. Send it again from Castify: it carries on from 48:12."
                errorRow.removeAllViews()
                val list = listOf(
                    button(R.drawable.player_refresh, "Try again", true),
                    button(R.drawable.player_next, "Next film · 8", false),
                    button(R.drawable.player_close, "Close", false),
                )
                for (b in list) errorRow.addView(b, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dpi(5f); marginEnd = dpi(5f) })
                list[0].ring = true
                errorCard.visibility = View.VISIBLE
            }
            "upnext" -> {
                upNextLabel.text = "Next in 4 s"
                upNextTitle.text = "Dune: Part Three"
                upNextSite.visibility = View.GONE
                upNextLine.fraction = 0.35f
                upNextRow.removeAllViews()
                val play = button(R.drawable.player_play, "Play now", true).apply { ring = true }
                upNextRow.addView(play, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dpi(8f) })
                upNextRow.addView(button(null, "Cancel", false), LinearLayout.LayoutParams(-2, -2))
                upNextCard.visibility = View.VISIBLE
                upNextCard.alpha = 1f
            }
            "loading" -> {
                room.visibility = View.VISIBLE
                door.visibility = View.VISIBLE
                doorTop.text = "streamimdb.ru"
                doorBig.text = "The Odyssey (2026)"
                doorNote.text = "Getting the video ready…"
            }
            "sleep" -> {
                sleepNote.text = "The sleep timer pauses the film in 0:42  ·  OK: 15 more minutes"
                sleepNote.visibility = View.VISIBLE
            }
        }
        if (kind != "controls" && kind != "skip") hint.alpha = 0f
        if (kind == "controls") {
            hint.text = "Subtitles: Arabic 1"
            hint.alpha = 1f
        }
    }
}
