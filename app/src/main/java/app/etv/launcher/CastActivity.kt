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
 * | OK, Play / Pause | Pause / play (after an error: try again; at "Up next": play it now) |
 * | Left / Right, ◀◀ / ▶▶ | 10 seconds back / on; hold for 30 s, then 1 minute steps |
 * | P+ / P−, Page up / down | 5 minutes on / back |
 * | ⏭ / ⏮ | The next / previous film in the queue (without a queue: half a minute) |
 * | 1 – 9 | 10 % – 90 % of the way through; 0 starts from the beginning |
 * | Up, Down, Info | Shows the bar |
 * | Yellow, Subtitles | The subtitles list: Off, the film's subtitles, their timing (◀ ▶), and those found online |
 * | Green | Quality: automatic, or one of the video's qualities |
 * | Red | The queue: Up / Down, OK plays, Back closes |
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

    // The subtitles list (Yellow).
    private lateinit var subsPanel: LinearLayout
    private lateinit var subsScroll: android.widget.ScrollView
    private lateinit var subsList: LinearLayout
    private lateinit var subsNote: TextView
    private var subsOpen = false
    private var subsRows: List<SubRow> = emptyList()
    private var subsKey = ""
    private var subsShownKey = ""
    private var noticeSeq = -1L

    /** One line of the subtitles list. [key] keeps your place when it changes. */
    private class SubRow(
        val key: String,
        val text: String,
        val detail: String = "",
        val pickable: Boolean = true,
        val header: Boolean = false,
        val action: (() -> Unit)? = null,
    )

    // The queue (Red).
    private lateinit var queuePanel: LinearLayout
    private lateinit var queueScroll: android.widget.ScrollView
    private lateinit var queueList: LinearLayout
    private var queueOpen = false
    private var queueIndex = 0
    private var queueIds: List<Long> = emptyList()

    /** eTV's own subtitles follow the film closely (ten times a second). */
    private val subTick = object : Runnable {
        override fun run() {
            showOwnSubtitles()
            handler.postDelayed(this, 100L)
        }
    }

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

        buildQueue()
        buildSubtitles()
        // Messages stay on top of the lists.
        hint.bringToFront()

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

    private fun buildSubtitles() {
        subsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(28f), dpi(36f), dpi(28f), dpi(24f))
            background = GradientDrawable(
                GradientDrawable.Orientation.RIGHT_LEFT,
                intArrayOf(Look.withAlpha(Color.BLACK, 235), Look.withAlpha(Color.BLACK, 200)),
            )
            visibility = View.GONE
        }
        subsPanel.addView(tv(20f, 500, true, Color.WHITE).apply { text = "Subtitles" })
        subsNote = tv(11.5f, 300, false, Look.withAlpha(Color.WHITE, 150)).apply {
            text = "Up / Down  ·  OK chooses  ·  Back closes"
        }
        subsPanel.addView(subsNote, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(6f) })
        subsList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        subsScroll = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(subsList, FrameLayout.LayoutParams(-1, -2))
        }
        subsPanel.addView(subsScroll, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dpi(16f) })
        root.addView(subsPanel, FrameLayout.LayoutParams(dpi(500f), -1, Gravity.END))
    }

    private fun openSubtitles() {
        val svc = service ?: return
        if (queueOpen) closeQueue()
        subsOpen = true
        subsKey = svc.subtitleChoiceId()
        // Not looked for yet: look now (it's what you'd want, opening this).
        val o = svc.online
        if (svc.player.hasMedia && (o == null || o.itemId != svc.currentItemId || o.state == CastService.IDLE)) svc.searchOnline()
        renderSubtitles(force = true)
        subsPanel.visibility = View.VISIBLE
        setOsd(false)
    }

    private fun closeSubtitles() {
        subsOpen = false
        subsPanel.visibility = View.GONE
    }

    private fun sourceName(source: String) = when (source) {
        "page" -> "from the website"
        "added" -> "from your phone"
        "online", "search", "opensubtitles" -> "found online"
        "stream" -> "in the video"
        else -> ""
    }

    private fun subtitleRows(svc: CastService): List<SubRow> {
        val rows = ArrayList<SubRow>()
        val chosen = svc.subtitleChoiceId()
        rows += SubRow("off", (if (chosen == app.etv.cast.QueueItem.OFF) "✓  " else "     ") + "Off") {
            svc.selectSubtitle(app.etv.cast.QueueItem.OFF)
            flashHint("Subtitles off")
        }
        for (o in svc.subtitleOptions()) {
            rows += SubRow("sub:" + o.id, (if (o.id == chosen) "✓  " else "     ") + o.label, sourceName(o.source)) {
                svc.selectSubtitle(o.id)
                flashHint("Subtitles: ${o.label}")
            }
        }
        // Timing: for eTV's own subtitles (the video's own come with theirs).
        if (chosen != app.etv.cast.QueueItem.OFF && !svc.streamSubtitlesShown()) {
            rows += SubRow(
                "timing", "     " + svc.timingText(svc.subtitleDelayMs).replace("Subtitle timing: ", "Timing: "),
                "◀ earlier  ·  ▶ later  ·  OK puts it back",
            ) {
                svc.moveSubtitles(0L)
                flashHint(svc.timingText(0L))
            }
        }

        val langs = svc.subtitleLanguages().joinToString(", ") { app.etv.cast.SubtitleSearch.language(it).second }
        rows += SubRow("h:online", "Found online", "$langs first  ·  Customise → Cast changes that", pickable = false, header = true)
        val o = svc.online?.takeIf { it.itemId == svc.currentItemId }
        val castify = "In Castify on your phone: Subtitles → Change, to type the film's name"
        when (o?.state) {
            null, CastService.IDLE -> rows += SubRow("search", "     Look for subtitles online") { svc.searchOnline() }
            CastService.SEARCHING -> rows += SubRow("info", "     " + o.message, pickable = false)
            CastService.DONE -> {
                o.match?.let { m ->
                    rows += SubRow("info", "     For: ${m.name}" + (if (m.year.isNotEmpty()) " (${m.year})" else ""), o.message, pickable = false)
                }
                for (r in o.results) {
                    val sid = o.used[r.id]
                    val showing = sid != null && sid == chosen
                    val state = when {
                        o.downloading == r.id -> "Downloading…"
                        showing -> "showing"
                        sid != null -> "downloaded  ·  OK shows it"
                        o.failed == r.id -> "couldn't download: try another"
                        else -> "OK downloads it"
                    }
                    rows += SubRow("r:" + r.id, (if (showing) "✓  " else "     ") + r.label, state) {
                        if (o.downloading != null) return@SubRow
                        svc.useOnlineLater(r.id) { label, error ->
                            if (error != null) flashHint(error) else if (label != null) flashHint("Subtitles: $label")
                        }
                    }
                }
                rows += SubRow("wrong", "     Not the right film?", castify, pickable = false)
            }
            else -> {
                rows += SubRow("info", "     " + o.message, pickable = false)
                if (o.state == CastService.ERROR) rows += SubRow("again", "     Try again") { svc.searchOnline() }
                if (o.state != CastService.ERROR) rows += SubRow("wrong", "     " + castify, pickable = false)
            }
        }
        rows += SubRow("h:phone", "From your phone", pickable = false, header = true)
        rows += SubRow("phone", "     Castify can send a subtitle file (SRT, VTT, ASS) to the TV", pickable = false)
        return rows
    }

    private fun renderSubtitles(force: Boolean = false) {
        val svc = service ?: return
        val rows = subtitleRows(svc)
        val sig = rows.joinToString("|") { it.key + it.text + it.detail }
        if (!force && sig == subsShownKey) return
        subsShownKey = sig
        subsRows = rows
        val pickable = rows.filter { it.pickable }
        // Your place: the same line as before, or what's chosen, or the first.
        if (pickable.none { it.key == subsKey }) {
            subsKey = pickable.firstOrNull { it.key == "sub:" + svc.subtitleChoiceId() }?.key
                ?: pickable.firstOrNull { it.key == "off" && svc.subtitleChoiceId() == app.etv.cast.QueueItem.OFF }?.key
                ?: pickable.firstOrNull()?.key ?: ""
        }
        subsList.removeAllViews()
        var focusedView: View? = null
        for (r in rows) {
            val focused = r.pickable && r.key == subsKey
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dpi(14f), dpi(if (r.header) 16f else 9f), dpi(14f), dpi(9f))
                background = GradientDrawable().apply {
                    cornerRadius = dp(10f)
                    setColor(if (focused) Look.withAlpha(accent, 90) else Color.TRANSPARENT)
                }
            }
            row.addView(tv(if (r.header) 13f else 14.5f, if (r.header) 600 else 500, false,
                if (r.header) Look.withAlpha(Color.WHITE, 200) else if (r.pickable) Color.WHITE else Look.withAlpha(Color.WHITE, 190)).apply {
                text = r.text
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            if (r.detail.isNotEmpty()) {
                row.addView(tv(11.5f, 300, false, Look.withAlpha(Color.WHITE, 150)).apply {
                    text = if (r.header) r.detail else "     " + r.detail
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(2f) })
            }
            subsList.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dpi(2f) })
            if (focused) focusedView = row
        }
        subsList.post {
            focusedView?.let { subsScroll.smoothScrollTo(0, (it.top - dpi(120f)).coerceAtLeast(0)) }
        }
    }

    private fun subtitlesKey(keyCode: Int, event: KeyEvent): Boolean {
        val svc = service ?: return true
        val pickable = subsRows.filter { it.pickable }
        val i = pickable.indexOfFirst { it.key == subsKey }
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> pickable.getOrNull((i - 1).coerceAtLeast(0))?.let { subsKey = it.key }
            KeyEvent.KEYCODE_DPAD_DOWN -> pickable.getOrNull((i + 1).coerceAtMost(pickable.size - 1))?.let { subsKey = it.key }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (subsKey == "timing") {
                    val d = svc.moveSubtitles(if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -250L else 250L)
                    flashHint(svc.timingText(d))
                } else if (event.repeatCount == 0) {
                    flashHint("◀ ▶ change the timing on the Timing line")
                }
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (event.repeatCount == 0) pickable.getOrNull(i)?.action?.invoke()
            }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_PROG_YELLOW, KeyEvent.KEYCODE_CAPTIONS, KeyEvent.KEYCODE_ESCAPE -> {
                if (event.repeatCount == 0) closeSubtitles()
                return true
            }
            // The film's own keys still work.
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> { svc.player.toggle(); return true }
            else -> return false
        }
        renderSubtitles(force = true)
        return true
    }

    private fun buildQueue() {
        queuePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(28f), dpi(36f), dpi(28f), dpi(24f))
            background = GradientDrawable(
                GradientDrawable.Orientation.RIGHT_LEFT,
                intArrayOf(Look.withAlpha(Color.BLACK, 235), Look.withAlpha(Color.BLACK, 200)),
            )
            visibility = View.GONE
        }
        queuePanel.addView(tv(20f, 500, true, Color.WHITE).apply { text = "Queue" })
        queuePanel.addView(tv(11.5f, 300, false, Look.withAlpha(Color.WHITE, 150)).apply {
            text = "Up / Down  ·  OK plays  ·  Back closes\nAdd films from Castify on your phone"
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(6f) })
        queueList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        queueScroll = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(queueList, FrameLayout.LayoutParams(-1, -2))
        }
        queuePanel.addView(queueScroll, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dpi(16f) })
        root.addView(queuePanel, FrameLayout.LayoutParams(dpi(460f), -1, Gravity.END))
    }

    private fun openQueue() {
        val svc = service ?: return
        if (subsOpen) closeSubtitles()
        val items = svc.queueItems()
        if (items.isEmpty()) {
            flashHint("The queue is empty: add films from Castify on your phone")
            return
        }
        queueOpen = true
        queueIds = items.map { it.id }
        queueIndex = queueIds.indexOf(svc.currentItemId).coerceAtLeast(0)
        renderQueue()
        queuePanel.visibility = View.VISIBLE
    }

    private fun closeQueue() {
        queueOpen = false
        queuePanel.visibility = View.GONE
    }

    private fun renderQueue() {
        val svc = service ?: return
        val items = svc.queueItems()
        queueIds = items.map { it.id }
        queueIndex = queueIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        queueList.removeAllViews()
        items.forEachIndexed { i, item ->
            val current = item.id == svc.currentItemId
            val mark = when {
                current -> "▶"
                item.state == app.etv.cast.QueueItem.State.PLAYED -> "✓"
                item.state == app.etv.cast.QueueItem.State.FAILED -> "!"
                else -> "${i + 1}"
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dpi(14f), dpi(10f), dpi(14f), dpi(10f))
                background = GradientDrawable().apply {
                    cornerRadius = dp(10f)
                    setColor(if (i == queueIndex) Look.withAlpha(accent, 90) else Color.TRANSPARENT)
                }
            }
            row.addView(tv(14.5f, if (current) 600 else 500, false, Color.WHITE).apply {
                text = "$mark   ${item.request.title.ifEmpty { item.request.site }}"
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            val detail = listOfNotNull(
                item.request.site.takeIf { it.isNotEmpty() },
                when {
                    current -> "playing"
                    item.state == app.etv.cast.QueueItem.State.FAILED -> "didn't play: send it again from your phone"
                    item.state == app.etv.cast.QueueItem.State.PLAYED -> "watched"
                    else -> null
                },
            ).joinToString("  ·  ")
            if (detail.isNotEmpty()) {
                row.addView(tv(11.5f, 300, false, Look.withAlpha(Color.WHITE, 160)).apply {
                    text = detail
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(3f) })
            }
            queueList.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dpi(4f) })
        }
        queueList.post {
            queueList.getChildAt(queueIndex)?.let { queueScroll.smoothScrollTo(0, (it.top - dpi(80f)).coerceAtLeast(0)) }
        }
    }

    private fun queueKey(keyCode: Int): Boolean {
        val svc = service ?: return true
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> { queueIndex = (queueIndex - 1).coerceAtLeast(0); renderQueue() }
            KeyEvent.KEYCODE_DPAD_DOWN -> { queueIndex = (queueIndex + 1).coerceAtMost(queueIds.size - 1); renderQueue() }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                val id = queueIds.getOrNull(queueIndex)
                val item = svc.queueItems().firstOrNull { it.id == id }
                closeQueue()
                if (item != null && (item.id != svc.currentItemId || !svc.player.hasMedia)) svc.playItem(item, show = true)
            }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_PROG_RED, KeyEvent.KEYCODE_ESCAPE -> closeQueue()
            else -> return false
        }
        return true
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
        handler.removeCallbacks(subTick)
        handler.post(subTick)
    }

    override fun onPause() {
        service?.screenVisible = false
        handler.removeCallbacks(tick)
        handler.removeCallbacks(subTick)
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

    /** The stream's own subtitles (the player's), when those are the ones chosen. */
    private fun showCues(text: CharSequence) {
        if (service?.streamSubtitlesShown() == true) showText(text)
    }

    /** eTV's own subtitles (from the page, the phone, found online), at this moment of the film. */
    private fun showOwnSubtitles() {
        val svc = service ?: return
        if (svc.streamSubtitlesShown()) return
        if (room.visibility == View.VISIBLE) {
            showText("")
            return
        }
        showText(svc.subtitleText(svc.player.positionMs))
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

        // What the phone did (and what was found online), said on the TV.
        if (noticeSeq < 0L) noticeSeq = svc.noticeSeq
        if (svc.noticeSeq != noticeSeq) {
            noticeSeq = svc.noticeSeq
            if (svc.noticeText.isNotEmpty() && !subsOpen) flashHint(svc.noticeText)
        }
        // The list follows what's found and downloaded (it only redraws when that changes).
        if (subsOpen) renderSubtitles()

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
        // Sound only (a radio stream, a song): the calm screen, with the bar over it.
        room.visibility = if (calm || s.audioOnly) View.VISIBLE else View.GONE
        if (calm) subtitle.visibility = View.GONE
        val upNextIn = if (svc.advanceAt > 0L) ((svc.advanceAt - now + 999L) / 1000L).coerceAtLeast(1L) else 0L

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
                set(doorNote, (s.error ?: "Something went wrong.") +
                    if (upNextIn > 0) "\n\nNext: ${svc.advanceTitle}, in $upNextIn s\nOK tries this one again  ·  Back closes"
                    else "\n\nOK tries again  ·  Back closes")
            }
            CastPlayer.State.ENDED -> if (upNextIn > 0) {
                // The queue goes on by itself.
                endedAt = 0L
                set(doorTop, "Up next")
                set(doorBig, svc.advanceTitle)
                set(doorNote, "Starts in $upNextIn s\n\nOK plays it now  ·  Back stops")
            } else {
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
            else -> if (s.audioOnly) {
                set(doorTop, s.site.ifEmpty { "eTV Cast" })
                set(doorBig, s.title.ifEmpty { "Sound" })
                set(doorNote, "♪  Sound only")
            }
        }

        // The bar.
        val shownPos = pendingSeekMs ?: s.positionMs
        set(osdTitle, s.title.ifEmpty { s.site.ifEmpty { "eTV Cast" } })
        val subLabel = svc.subtitleLabel()
        val delay = svc.subtitleDelayMs
        set(osdMeta, listOfNotNull(
            s.site.takeIf { it.isNotEmpty() && s.title.isNotEmpty() },
            when {
                s.videoHeight <= 0 -> null
                s.qualities.size > 1 && s.quality == 0 -> "Automatic (${quality(s.videoHeight)})"
                else -> quality(s.videoHeight)
            },
            subLabel.takeIf { it.isNotEmpty() }?.let {
                "Subtitles: $it" + if (delay != 0L) " (${"%+.2f".format(delay / 1000.0)} s)" else ""
            },
            s.audio.takeIf { it.isNotEmpty() && s.audioChoices > 1 }?.let { "Sound: $it" },
            svc.queueItems().let { q ->
                val i = q.indexOfFirst { it.id == svc.currentItemId }
                q.getOrNull(i + 1)?.let { "Next: ${it.request.title.ifEmpty { it.request.site }}" }
            },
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
            append("OK pause   ◀ ▶ 10 s   P+ P− 5 min   0 – 9 jump")
            if (s.qualities.size > 1) append("   Green quality")
            append("   Yellow subtitles")
            if (s.audioChoices > 1) append("   Blue sound")
            append("   Red queue")
            if (svc.hasNext) append("   ⏭ next")
            append("   Back ends")
        })
        val paused = s.state == CastPlayer.State.PAUSED || s.state == CastPlayer.State.BUFFERING
        setOsd(!queueOpen && !subsOpen && !calm && (paused || pendingSeekMs != null || now < osdUntil))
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
        // Beside a list, not over it.
        (hint.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            val g = Gravity.TOP or (if (subsOpen || queueOpen) Gravity.START else Gravity.END)
            if (lp.gravity != g) {
                lp.gravity = g
                lp.marginStart = dpi(36f)
                hint.layoutParams = lp
            }
        }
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
        if (queueOpen) return queueKey(keyCode) || super.onKeyDown(keyCode, event)
        if (subsOpen) return subtitlesKey(keyCode, event) || super.onKeyDown(keyCode, event)
        val p = svc.player
        val s = p.snapshot
        val error = s.state == CastPlayer.State.ERROR
        val upNext = svc.advanceAt > 0L
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                if (event.repeatCount == 0) {
                    when {
                        error -> svc.retry()
                        upNext && s.state == CastPlayer.State.ENDED -> svc.advanceNow()
                        else -> p.toggle()
                    }
                    showOsd()
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { p.play(); showOsd(); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { p.pause(); showOsd(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                seekStep(false, event.repeatCount)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                seekStep(true, event.repeatCount)
                return true
            }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                jumpTo((pendingSeekMs ?: s.positionMs) + PAGE_MS); return true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                jumpTo(((pendingSeekMs ?: s.positionMs) - PAGE_MS).coerceAtLeast(0)); return true
            }
            // The queue's next / previous film (without a queue: half a minute).
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (event.repeatCount == 0 && !svc.playNext(show = true)) jumpTo((pendingSeekMs ?: s.positionMs) + 30_000L)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (event.repeatCount == 0) {
                    when {
                        // Part-way in: back to the start of this film first.
                        svc.hasPrevious && s.positionMs > 10_000L -> jumpTo(0)
                        svc.playPrevious(show = true) -> Unit
                        else -> jumpTo(((pendingSeekMs ?: s.positionMs) - 30_000L).coerceAtLeast(0))
                    }
                }
                return true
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
                if (event.repeatCount == 0) openSubtitles()
                return true
            }
            KeyEvent.KEYCODE_PROG_GREEN -> {
                if (event.repeatCount == 0) flashHint(svc.cycleQuality())
                return true
            }
            KeyEvent.KEYCODE_PROG_RED -> {
                if (event.repeatCount == 0) openQueue()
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
        if (queueOpen) {
            closeQueue()
            return
        }
        if (subsOpen) {
            closeSubtitles()
            return
        }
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
