package app.etv.launcher

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import app.etv.cast.CastService
import java.io.File

/**
 * eTV Cast in eTV: films and videos sent from a phone (the Castify extension in Safari), which the
 * TV then plays by itself. Like AirPlay, an always-on receiver in a process of its own (":cast",
 * with [CastActivity]); this is the glue on eTV's side: starting it, the athan, and the settings.
 */
object Cast {

    private const val PREFS = "cast"
    private const val ENABLED = "enabled"
    const val SUBTITLE_SIZE = "subtitle_size"

    @Suppress("DEPRECATION")
    fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_MULTI_PROCESS)

    /** On unless switched off in Customise → Cast. */
    fun enabled(ctx: Context) = prefs(ctx).getBoolean(ENABLED, true)

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(ENABLED, on).commit()
        if (on) ensureRunning(ctx) else stop(ctx)
    }

    /** The receiver (only inside the cast process: the player screen). */
    val service: CastService? get() = CastService.instance

    /** The name phones see: the same as AirPlay's. */
    fun name(ctx: Context): String = if (AirPlay.supported) AirPlay.name(ctx) else "eTV"

    private fun send(ctx: Context, action: String, foreground: Boolean, extras: Intent.() -> Unit = {}) {
        val i = Intent(ctx, CastService::class.java).setAction(action).apply(extras)
        try {
            if (foreground && Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        } catch (_: Exception) {
            // Android refused a service from the background; eTV tries again when it's on screen.
        }
    }

    /** Starts listening if Cast is on (nothing happens if it already is). Safe to call often. */
    fun ensureRunning(ctx: Context) {
        if (!enabled(ctx)) return
        send(ctx, CastService.ACTION_START, foreground = true) {
            putExtra(CastService.EXTRA_NAME, name(ctx))
        }
    }

    fun stop(ctx: Context) {
        try {
            ctx.stopService(Intent(ctx, CastService::class.java))
        } catch (_: Exception) {
        }
        statusFile(ctx).delete()
    }

    // ---------------- the athan ----------------

    /** The athan begins: with [quiet] what's playing pauses and waits. */
    fun holdForAthan(ctx: Context, quiet: Boolean) {
        if (alive(ctx)) send(ctx, CastService.ACTION_HOLD, foreground = false) { putExtra(CastService.EXTRA_QUIET, quiet) }
    }

    /** The athan is over: with [resume] what was playing carries on. */
    fun releaseAfterAthan(ctx: Context, resume: Boolean) {
        if (alive(ctx)) send(ctx, CastService.ACTION_RELEASE, foreground = false) { putExtra(CastService.EXTRA_RESUME, resume) }
    }

    /** The cast process is running. */
    fun alive(ctx: Context): Boolean {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val name = ctx.packageName + ":cast"
        return try {
            am.runningAppProcesses?.any { it.processName == name } == true
        } catch (_: Exception) {
            false
        }
    }

    // ---------------- for Customise ----------------

    private fun statusFile(ctx: Context) = File(ctx.filesDir, CastService.STATUS_FILE)

    private fun statusLines(ctx: Context): List<String> = try {
        statusFile(ctx).takeIf { it.exists() }?.readLines().orEmpty()
    } catch (_: Exception) {
        emptyList()
    }

    /** The port it listens on (normally [CastService.PORT]). */
    fun port(ctx: Context): Int = statusLines(ctx).getOrNull(1)?.toIntOrNull() ?: CastService.PORT

    /** Where a phone (or a test from a computer) reaches it: http://192.168.1.20:7171 */
    fun address(ctx: Context): String? = AirPlay.address()?.let { "http://$it:${port(ctx)}" }

    /** One line about how it's doing. */
    fun status(ctx: Context): String {
        if (!enabled(ctx)) return "Off"
        val lines = statusLines(ctx)
        return when {
            lines.firstOrNull() == "ready" && alive(ctx) ->
                "Ready: Castify on your iPhone finds “${lines.getOrNull(2) ?: name(ctx)}”"
            lines.firstOrNull() == "error" -> "Couldn't start: ${lines.getOrNull(1) ?: "unknown problem"}"
            else -> "Starting…"
        }
    }

    /** Subtitle sizes in Customise, and the text size each one means on the TV. */
    val subtitleSizes = listOf("Small", "Normal", "Large", "Very large")
    private val subtitleSp = listOf(22f, 28f, 35f, 44f)

    fun subtitleSize(ctx: Context): Int = prefs(ctx).getInt(SUBTITLE_SIZE, 1).coerceIn(0, subtitleSizes.size - 1)

    fun subtitleSp(ctx: Context): Float = subtitleSp[subtitleSize(ctx)]

    // How subtitles look on the TV (the player's Subtitles → Look). The first of each is the
    // default: white, no box, a soft shadow with a fine dark edge, like Netflix's.

    const val SUBTITLE_COLOR = "subtitle_color"
    const val SUBTITLE_BOX = "subtitle_box"
    const val SUBTITLE_EDGE = "subtitle_edge"

    val subtitleColors = listOf("White" to 0xFFFFFFFF.toInt(), "Yellow" to 0xFFFFE14D.toInt(), "Sand" to 0xFFE8D3A8.toInt(), "Sky" to 0xFF9EDCFF.toInt())
    val subtitleBoxes = listOf("None", "Shaded", "Black")
    val subtitleEdges = listOf("Shadow and edge", "Shadow", "Edge", "None")

    class SubtitleLook(val sp: Float, val color: Int, val box: Int, val edge: Int)

    fun subtitleLook(ctx: Context): SubtitleLook {
        val p = prefs(ctx)
        return SubtitleLook(
            subtitleSp(ctx),
            subtitleColors[p.getInt(SUBTITLE_COLOR, 0).coerceIn(0, subtitleColors.size - 1)].second,
            p.getInt(SUBTITLE_BOX, 0).coerceIn(0, subtitleBoxes.size - 1),
            p.getInt(SUBTITLE_EDGE, 0).coerceIn(0, subtitleEdges.size - 1),
        )
    }

    /** Steps one of the look's settings ([key]: size, colour, box or edge) one way or the other. */
    fun stepSubtitleLook(ctx: Context, key: String, dir: Int) {
        val count = when (key) {
            SUBTITLE_SIZE -> subtitleSizes.size
            SUBTITLE_COLOR -> subtitleColors.size
            SUBTITLE_BOX -> subtitleBoxes.size
            else -> subtitleEdges.size
        }
        val p = prefs(ctx)
        val now = p.getInt(key, if (key == SUBTITLE_SIZE) 1 else 0)
        p.edit().putInt(key, (now + dir).mod(count)).apply()
    }
}
