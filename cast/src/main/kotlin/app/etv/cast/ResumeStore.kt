package app.etv.cast

import android.content.Context
import java.security.MessageDigest

/**
 * "Carry on where you were": how far each film got, by the page it came from (the video's own
 * link usually changes on every visit). Kept for the last [MAX] films; a finished one is forgotten.
 */
class ResumeStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences("cast-resume", Context.MODE_PRIVATE)

    /** Where to carry on from, if it's worth it (not in the first half minute, not at the very end). */
    fun get(key: String): Long? {
        val v = prefs.getString(hash(key), null) ?: return null
        val parts = v.split('|')
        val pos = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val dur = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        if (pos < 30_000L) return null
        if (dur > 0 && pos > dur - END_MS) return null
        return pos
    }

    fun put(key: String, positionMs: Long, durationMs: Long) {
        if (positionMs <= 0) return
        if (durationMs > 0 && positionMs > durationMs - END_MS) {
            clear(key)
            return
        }
        prefs.edit().putString(hash(key), "$positionMs|$durationMs|${System.currentTimeMillis()}").apply()
        prune()
    }

    fun clear(key: String) {
        prefs.edit().remove(hash(key)).apply()
    }

    private fun prune() {
        val all = prefs.all
        if (all.size <= MAX) return
        val oldest = all.entries
            .sortedBy { (it.value as? String)?.split('|')?.getOrNull(2)?.toLongOrNull() ?: 0L }
            .take(all.size - MAX)
        prefs.edit().apply { oldest.forEach { remove(it.key) } }.apply()
    }

    private fun hash(key: String): String =
        MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        private const val MAX = 60
        /** Within the last minute and a half (the credits) counts as finished. */
        private const val END_MS = 90_000L
    }
}
