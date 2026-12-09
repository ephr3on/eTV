package app.etv.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/*
 * The player's controls, drawn like WanaSi's player: white icons and labels straight on the video,
 * a plain white ring round the one the remote is on, and the highlight colour for progress and
 * what's switched on. They don't take Android's focus: the screen moves the ring itself, so the
 * remote always does the same thing from the same place.
 */

/** Something the remote's ring can be on. */
interface Ringable {
    var ring: Boolean
}

private val Ring = Color.WHITE

private fun View.dpf(v: Float) = v * resources.displayMetrics.density

/** A white icon with a soft dark edge, so it reads over a bright picture. */
private fun drawShadowed(c: Canvas, d: Drawable, l: Int, t: Int, r: Int, b: Int, density: Float, color: Int = Color.WHITE) {
    d.setBounds(l, t, r, b)
    d.colorFilter = PorterDuffColorFilter(0x2E000000, PorterDuff.Mode.SRC_IN)
    val rad = 1.5f * density
    for (i in 0 until 8) {
        val a = i * Math.PI / 4
        c.save()
        c.translate((rad * cos(a)).toFloat(), (rad * sin(a)).toFloat() + density)
        d.draw(c)
        c.restore()
    }
    d.colorFilter = PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN)
    d.draw(c)
}

/** A round button: ⏮, −10, ⏯, +10, ⏭, Back. [loading] turns its icon into a spinner. */
class RoundIcon(context: Context, icon: Int, private val padDp: Float) : View(context), Ringable {
    private var drawable: Drawable? = context.getDrawable(icon)?.mutate()
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpf(3f)
        color = Ring
    }
    private val spin = Spinner(this)

    override var ring = false
        set(v) { if (field != v) { field = v; invalidate() } }

    var loading = false
        set(v) { if (field != v) { field = v; invalidate() } }

    /** The spinner's colour (the highlight colour). */
    var accent: Int
        get() = spin.color
        set(v) { spin.color = v }

    fun setIcon(res: Int) {
        drawable = context.getDrawable(res)?.mutate()
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (ring) c.drawCircle(w / 2, h / 2, min(w, h) / 2 - ringPaint.strokeWidth / 2, ringPaint)
        val pad = dpf(padDp).toInt()
        if (loading) {
            spin.draw(c, RectF(pad.toFloat(), pad.toFloat(), w - pad, h - pad))
            postInvalidateOnAnimation()
        } else {
            drawable?.let { drawShadowed(c, it, pad, pad, width - pad, height - pad, resources.displayMetrics.density) }
        }
    }
}

/**
 * A picker button in the row over the progress bar (icon and label straight on the video), or
 * [outlined] for the one at the top. [active]: what it stands for is on (the sleep timer, say).
 */
class PillButton(context: Context, icon: Int?, private val outlined: Boolean = false) : View(context), Ringable {
    private var drawable: Drawable? = icon?.let { context.getDrawable(it)?.mutate() }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Fonts.body(context, 500)
        textSize = dpf(15f)
        color = Color.WHITE
        setShadowLayer(dpf(2f), 0f, dpf(1f), 0x66000000)
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val box = RectF()

    /** The full name, shown when the ring is on it ("Quality · 1080p"). */
    var label = ""
        set(v) { if (field != v) { field = v; requestLayout(); invalidate() } }

    /** What it says otherwise: a short value ("1080p"), or nothing (just the icon). Null: [label]. */
    var short: String? = null
        set(v) { if (field != v) { field = v; requestLayout(); invalidate() } }

    private val shown: String get() = if (ring) label else short ?: label

    override var ring = false
        set(v) { if (field != v) { field = v; requestLayout(); invalidate() } }

    var active = false
        set(v) { if (field != v) { field = v; invalidate() } }

    var activeColor = Color.WHITE

    /** The remote's colour key that opens it too (a small dot after the label); 0 for none. */
    var keyColor = 0
        set(v) { if (field != v) { field = v; requestLayout(); invalidate() } }

    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconSize get() = dpf(if (outlined) 18f else 20f)
    private val padH get() = dpf(if (outlined) 16f else 14f)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val iconW = if (drawable != null) iconSize + dpf(8f) else 0f
        val dotW = if (keyColor != 0) dpf(7f + 9f) else 0f
        val t = shown
        val w = if (t.isEmpty() && drawable != null) dpf(if (outlined) 40f else 44f)
        else padH * 2 + iconW + text.measureText(t) + dotW
        setMeasuredDimension(w.toInt() + 1, dpf(if (outlined) 40f else 44f).toInt())
    }

    override fun onDraw(c: Canvas) {
        val sw = dpf(if (ring) 3f else 1f)
        box.set(sw / 2, sw / 2, width - sw / 2, height - sw / 2)
        val r = box.height() / 2
        if (ring) {
            line.strokeWidth = sw
            line.color = Ring
            c.drawRoundRect(box, r, r, line)
        } else if (outlined) {
            line.strokeWidth = sw
            line.color = Look.withAlpha(Color.WHITE, 0x66)
            c.drawRoundRect(box, r, r, line)
        }
        val color = if (active) activeColor else Color.WHITE
        val t = shown
        // Just the icon: in the middle of a round button.
        var x = if (t.isEmpty()) (width - iconSize) / 2f else padH
        drawable?.let {
            val s = iconSize.toInt()
            val top = ((height - s) / 2f).toInt()
            drawShadowed(c, it, x.toInt(), top, x.toInt() + s, top + s, resources.displayMetrics.density, color)
            x += iconSize + dpf(8f)
        }
        if (t.isEmpty()) return
        text.color = color
        val fm = text.fontMetrics
        c.drawText(t, x, height / 2f - (fm.ascent + fm.descent) / 2, text)
        if (keyColor != 0) {
            dot.color = keyColor
            c.drawCircle(x + text.measureText(t) + dpf(9f + 3.5f), height / 2f, dpf(3.5f), dot)
        }
    }
}

/**
 * The progress bar with the times over it — the player's home for the remote. ◀ ▶ skip (the
 * screen decides how far); while a skip waits, the part to jump over shows lighter and a bubble
 * over the knob says where it lands and how far that is.
 */
class Timeline(context: Context) : View(context), Ringable {
    var positionMs = 0L
    var durationMs = 0L
    var bufferedMs = 0L
    /** Where a skip will land, or null. */
    var targetMs: Long? = null
    var live = false
    var accent = Color.WHITE

    override var ring = false
        set(v) { if (field != v) { field = v; invalidate() } }

    /** Only drawn (the skip-only bar): the big knob, never the ring. */
    var display = false

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val timeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Fonts.body(context, 400)
        textSize = dpf(15f)
        setShadowLayer(dpf(2f), 0f, dpf(1f), 0x66000000)
    }
    private val bubbleBig = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Fonts.body(context, 600)
        textSize = dpf(15f)
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
    }
    private val bubbleSmall = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Fonts.body(context, 500)
        textSize = dpf(12f)
        color = 0xFF9A9AA4.toInt()
        textAlign = Paint.Align.CENTER
    }
    private val r = RectF()

    fun set(pos: Long, dur: Long, buf: Long, target: Long?, isLive: Boolean) {
        if (pos == positionMs && dur == durationMs && buf == bufferedMs && target == targetMs && isLive == live) return
        positionMs = pos
        durationMs = dur
        bufferedMs = buf
        targetMs = target
        live = isLive
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val padX = dpf(8f)
        val barY = height - dpf(15f)
        val line = dpf(4f)
        val left = padX
        val right = width - padX
        val span = right - left
        fun frac(ms: Long) = if (durationMs > 0) (ms.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

        // The times: where it is (or where the skip lands) at the start, the length at the end.
        val fm = timeText.fontMetrics
        val timeY = barY - dpf(22f) - fm.descent
        timeText.textAlign = Paint.Align.LEFT
        timeText.color = Color.WHITE
        val shown = targetMs ?: positionMs
        c.drawText(if (live && durationMs <= 0) "Live" else clock(shown), left + dpf(8f), timeY, timeText)
        if (durationMs > 0) {
            timeText.textAlign = Paint.Align.RIGHT
            timeText.color = Look.withAlpha(Color.WHITE, 0xAA)
            c.drawText(clock(durationMs), right - dpf(8f), timeY, timeText)
        }

        // The bar: the whole, what's loaded, what's been watched, and a skip still to make.
        fun bar(to: Float, color: Int) {
            if (to <= 0f) return
            p.color = color
            r.set(left, barY - line / 2, left + span * to, barY + line / 2)
            c.drawRoundRect(r, line / 2, line / 2, p)
        }
        bar(1f, Look.withAlpha(Color.WHITE, 0x40))
        if (durationMs > 0) {
            bar(frac(bufferedMs), Look.withAlpha(Color.WHITE, 0x73))
            val now = frac(positionMs)
            val at = frac(shown)
            if (targetMs != null) bar(at, Look.withAlpha(accent, 0x8C))
            bar(if (targetMs != null) min(now, at) else at, accent)

            // The knob, bigger when the remote is on the bar.
            val big = ring || display
            val knob = dpf(if (big) 22f else 16f)
            val x = left + span * at
            p.color = accent
            c.drawCircle(x, barY, knob / 2, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = dpf(if (big) 4f else 2.5f)
            p.color = Color.WHITE
            c.drawCircle(x, barY, knob / 2 - p.strokeWidth / 2, p)
            p.style = Paint.Style.FILL

            // Where the skip lands, over the knob.
            targetMs?.let { t ->
                val delta = t - positionMs
                val bw = dpf(112f)
                val bh = dpf(48f)
                val bx = (x - bw / 2).coerceIn(0f, width - bw)
                val by = barY - knob / 2 - dpf(14f) - bh
                r.set(bx, by, bx + bw, by + bh)
                p.color = Look.withAlpha(Color.BLACK, 0xC7)
                c.drawRoundRect(r, dpf(10f), dpf(10f), p)
                p.style = Paint.Style.STROKE
                p.strokeWidth = dpf(1f)
                p.color = Look.withAlpha(Color.WHITE, 0x2E)
                c.drawRoundRect(r, dpf(10f), dpf(10f), p)
                p.style = Paint.Style.FILL
                c.drawText(clock(t), r.centerX(), by + dpf(21f), bubbleBig)
                c.drawText((if (delta >= 0) "+" else "−") + clock(abs(delta)), r.centerX(), by + dpf(38f), bubbleSmall)
            }
        } else if (live) {
            bar(1f, accent)
        }
    }

    companion object {
        fun clock(ms: Long): String {
            val total = (ms / 1000).coerceAtLeast(0)
            val h = total / 3600
            val m = (total % 3600) / 60
            val s = total % 60
            return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
        }
    }
}

/** A turning arc (loading), in the highlight colour. */
class Spinner(private val host: View) {
    var color = Color.WHITE
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    fun draw(c: Canvas, box: RectF) {
        val w = max(3f, box.width() / 12f)
        p.strokeWidth = w
        val inset = RectF(box.left + w, box.top + w, box.right - w, box.bottom - w)
        p.color = Look.withAlpha(Color.WHITE, 0x26)
        c.drawOval(inset, p)
        p.color = color
        val t = (SystemClock.uptimeMillis() % 1100L) / 1100f
        c.drawArc(inset, t * 360f - 90f, 100f + 60f * sin(t * Math.PI * 2).toFloat(), false, p)
    }
}

/** The spinner on its own (in the middle of the picture while it loads). */
class SpinnerView(context: Context) : View(context) {
    private val spin = Spinner(this)
    private val box = RectF()
    var accent: Int
        get() = spin.color
        set(v) { spin.color = v }

    override fun onDraw(c: Canvas) {
        box.set(0f, 0f, width.toFloat(), height.toFloat())
        spin.draw(c, box)
        if (visibility == VISIBLE) postInvalidateOnAnimation()
    }
}

/**
 * A button on a card (an error, what's next): filled with the highlight colour when it's the
 * main one, quiet otherwise; the white ring when the remote is on it.
 */
class CardButton(context: Context, icon: Int?, var primary: Boolean, private val accent: Int, private val onAccent: Int) : View(context), Ringable {
    private val drawable: Drawable? = icon?.let { context.getDrawable(it)?.mutate() }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Fonts.body(context, 500)
        textSize = dpf(15f)
    }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()

    var label = ""
        set(v) { if (field != v) { field = v; requestLayout(); invalidate() } }

    override var ring = false
        set(v) { if (field != v) { field = v; invalidate() } }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val iconW = if (drawable != null) dpf(20f + 8f) else 0f
        setMeasuredDimension((dpf(20f) * 2 + iconW + text.measureText(label)).toInt() + 1, dpf(44f).toInt())
    }

    override fun onDraw(c: Canvas) {
        val inset = dpf(3f)
        box.set(inset, inset, width - inset, height - inset)
        val rr = box.height() / 2
        p.style = Paint.Style.FILL
        p.color = if (primary) accent else Look.withAlpha(Color.WHITE, 0x1F)
        c.drawRoundRect(box, rr, rr, p)
        if (ring) {
            p.style = Paint.Style.STROKE
            p.strokeWidth = dpf(3f)
            p.color = Ring
            box.set(dpf(1.5f), dpf(1.5f), width - dpf(1.5f), height - dpf(1.5f))
            c.drawRoundRect(box, box.height() / 2, box.height() / 2, p)
        }
        val fg = if (primary) onAccent else Color.WHITE
        var x = dpf(20f)
        drawable?.let {
            val s = dpf(20f).toInt()
            val top = (height - s) / 2
            it.setBounds(x.toInt(), top, x.toInt() + s, top + s)
            it.colorFilter = PorterDuffColorFilter(fg, PorterDuff.Mode.SRC_IN)
            it.draw(c)
            x += dpf(28f)
        }
        text.color = fg
        val fm = text.fontMetrics
        c.drawText(label, x, height / 2f - (fm.ascent + fm.descent) / 2, text)
    }
}

/** A thin line filling up (the up-next countdown). */
class CountdownLine(context: Context) : View(context) {
    var fraction = 0f
        set(v) { if (field != v) { field = v; invalidate() } }
    var accent = Color.WHITE
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    override fun onDraw(c: Canvas) {
        val h = height.toFloat()
        p.color = Look.withAlpha(Color.WHITE, 0x38)
        r.set(0f, 0f, width.toFloat(), h)
        c.drawRoundRect(r, h / 2, h / 2, p)
        p.color = accent
        r.set(0f, 0f, width * fraction.coerceIn(0f, 1f), h)
        c.drawRoundRect(r, h / 2, h / 2, p)
    }
}

/**
 * The subtitles on the film. By default like Netflix's: white, no box, a soft shadow with a fine
 * dark edge round the letters, so they read on any picture without hiding it. [look] changes it.
 */
class SubtitleText(context: Context) : android.widget.TextView(context) {
    private var edge = 0
    private var fill = Color.WHITE
    private var box = 0

    fun look(l: Cast.SubtitleLook) {
        sp(l.sp)
        fill = l.color
        edge = l.edge
        box = l.box
        setTextColor(fill)
        // The soft shadow under the letters (Shadow and edge, Shadow).
        if (edge == 0 || edge == 1) setShadowLayer(dpf(if (edge == 0) 4f else 5f), 0f, dpf(1.5f), if (edge == 0) 0xCC000000.toInt() else 0xE6000000.toInt())
        else setShadowLayer(0f, 0f, 0f, 0)
        background = when (box) {
            1 -> android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dpf(6f)
                setColor(Look.withAlpha(Color.BLACK, 0x99))
            }
            2 -> android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dpf(4f)
                setColor(Color.BLACK)
            }
            else -> null
        }
        setPadding(dpf(if (box == 0) 8f else 14f).toInt(), dpf(3f).toInt(), dpf(if (box == 0) 8f else 14f).toInt(), dpf(5f).toInt())
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        // The fine dark edge (Shadow and edge, Edge): the letters' outline drawn first, under them.
        val l = layout
        if ((edge == 0 || edge == 2) && l != null) {
            val p = paint
            canvas.save()
            canvas.translate(totalPaddingLeft.toFloat(), totalPaddingTop.toFloat())
            p.style = Paint.Style.STROKE
            p.strokeJoin = Paint.Join.ROUND
            p.strokeWidth = dpf(if (edge == 0) 2.2f else 3.5f)
            p.color = Color.BLACK
            l.draw(canvas)
            p.style = Paint.Style.FILL
            p.strokeWidth = 0f
            canvas.restore()
        }
        super.onDraw(canvas)
    }
}
