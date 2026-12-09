package app.etv.cast

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.net.URI
import java.util.Locale

/**
 * Two tricks some film websites play on their streams, so that only their own player can play
 * them. eTV undoes both, for every film it plays:
 *
 * - **A token on every request.** The website's player adds the playlist's `?token=...` to each
 *   piece of the film it asks for; plain players (and eTV before) don't, and the server refuses
 *   them. [TokenCarry] adds it the same way.
 * - **Pieces dressed up as pictures.** Each piece of the film is a picture (".jpg", ".png") with
 *   the video after it. [videoStart] finds where the video starts, and the TV skips the picture.
 *
 * Plain Kotlin (tested on a computer), and [Source], which puts them in the player's way.
 */
object StreamFixes {

    // ---------------- tokens ----------------

    /** Query parameters that are a website's access token (the player adds them to every request). */
    val TOKEN_NAMES = setOf("token", "cast_token")

    /** Adds [params] to every address on [host] that doesn't have them yet (as the website's player does). */
    class TokenCarry(val host: String, val params: List<Pair<String, String>>) {
        fun apply(url: String): String {
            if (params.isEmpty() || !host.equals(hostOf(url), ignoreCase = true)) return url
            val hash = url.indexOf('#')
            val base = if (hash >= 0) url.substring(0, hash) else url
            val fragment = if (hash >= 0) url.substring(hash) else ""
            val have = queryOf(base).map { it.first.lowercase(Locale.ROOT) }.toSet()
            val missing = params.filter { it.first.lowercase(Locale.ROOT) !in have }
            if (missing.isEmpty()) return url
            val sep = when {
                !base.contains('?') -> "?"
                base.endsWith("?") || base.endsWith("&") -> ""
                else -> "&"
            }
            return base + sep + missing.joinToString("&") { "${it.first}=${it.second}" } + fragment
        }

        companion object {
            /** The tokens in [url] (as written there), for the requests after it; null if it has none. */
            fun from(url: String, names: Collection<String> = emptyList()): TokenCarry? {
                val wanted = (TOKEN_NAMES + names.map { it.lowercase(Locale.ROOT) }).toSet()
                val host = hostOf(url) ?: return null
                val params = queryOf(url.substringBefore('#'))
                    .filter { it.first.lowercase(Locale.ROOT) in wanted && it.second.isNotEmpty() }
                    .distinctBy { it.first.lowercase(Locale.ROOT) }
                return if (params.isEmpty()) null else TokenCarry(host, params)
            }
        }
    }

    fun hostOf(url: String): String? = try {
        URI(url.substringBefore('#').replace(" ", "%20")).host
    } catch (_: Exception) {
        null
    }

    /** The query's name=value pairs, exactly as written (not decoded: they go back as they came). */
    private fun queryOf(url: String): List<Pair<String, String>> {
        val q = url.substringAfter('?', "")
        if (q.isEmpty()) return emptyList()
        return q.split('&').filter { it.isNotEmpty() }.map { it.substringBefore('=') to it.substringAfter('=', "") }
    }

    // ---------------- pictures in front of the video ----------------

    /** How far to look for the video after a picture. */
    const val MAX_PICTURE = 4 * 1024 * 1024
    private const val TS = 188

    private fun at(b: ByteArray, i: Int, vararg v: Int): Boolean {
        if (i + v.size > b.size) return false
        for (k in v.indices) if ((b[i + k].toInt() and 0xFF) != v[k]) return false
        return true
    }

    /** It starts like a picture: PNG, JPEG, GIF, WebP or BMP. */
    fun startsWithPicture(b: ByteArray, n: Int): Boolean = n >= 12 && (
        at(b, 0, 0x89, 0x50, 0x4E, 0x47) ||
            at(b, 0, 0xFF, 0xD8, 0xFF) ||
            at(b, 0, 0x47, 0x49, 0x46, 0x38) ||
            (at(b, 0, 0x52, 0x49, 0x46, 0x46) && at(b, 8, 0x57, 0x45, 0x42, 0x50)) ||
            (at(b, 0, 0x42, 0x4D) && !isTs(b, n, 0))
        )

    /** Four MPEG-TS packets in a row from [i]. */
    private fun isTs(b: ByteArray, n: Int, i: Int): Boolean {
        if (i + 3 * TS >= n) return false
        for (k in 0..3) if (b[i + k * TS].toInt() and 0xFF != 0x47) return false
        return true
    }

    /** An MP4 box ("ftyp", "styp", "moof", "moov") starts at [i], with a sensible size. */
    private fun isBox(b: ByteArray, n: Int, i: Int): Boolean {
        if (i + 8 > n) return false
        val type = String(b, i + 4, 4, Charsets.ISO_8859_1)
        if (type != "ftyp" && type != "styp" && type != "moof" && type != "moov") return false
        val size = ((b[i].toLong() and 0xFF) shl 24) or ((b[i + 1].toLong() and 0xFF) shl 16) or
            ((b[i + 2].toLong() and 0xFF) shl 8) or (b[i + 3].toLong() and 0xFF)
        return size in 8..(64L * 1024 * 1024)
    }

    /**
     * Where the video starts in b[0 until n], when it starts with a picture: 0 if it doesn't (play
     * it as it is), -1 if it does but the video wasn't found (yet).
     */
    fun videoStart(b: ByteArray, n: Int): Int {
        if (!startsWithPicture(b, n)) return 0
        // (GIF starts with 0x47, as TS does: the search starts after its first bytes.)
        for (i in 2 until n) {
            if (b[i].toInt() and 0xFF == 0x47 && isTs(b, n, i)) return i
            if (isBox(b, n, i)) return i
        }
        return -1
    }

    /** What the video found by [videoStart] is: "video/mp2t" or "video/mp4". */
    fun videoType(b: ByteArray, n: Int, start: Int): String = if (isTs(b, n, start)) "video/mp2t" else "video/mp4"

    // ---------------- in the player's way ----------------

    /** Wraps the player's own downloads. */
    class Factory(private val upstream: DataSource.Factory, private val carry: TokenCarry?) : DataSource.Factory {
        override fun createDataSource(): DataSource = Source(upstream.createDataSource(), carry)
    }

    class Source(private val upstream: DataSource, private val carry: TokenCarry?) : DataSource {
        private var head: ByteArray? = null
        private var headPos = 0
        private var headEnd = 0
        private var stripped: String? = null
        private var uri: Uri? = null

        override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

        override fun open(dataSpec: DataSpec): Long {
            head = null
            headPos = 0
            headEnd = 0
            stripped = null
            var spec = dataSpec
            val asked = dataSpec.uri.toString()
            carry?.apply(asked)?.takeIf { it != asked }?.let { spec = dataSpec.buildUpon().setUri(Uri.parse(it)).build() }
            uri = spec.uri
            val length = upstream.open(spec)
            if (spec.position != 0L || !mayBeDressedUp(spec.uri.toString())) return length

            // A look at the start: a picture? Then on to where the video starts.
            var buf = ByteArray(16 * 1024)
            var n = readInto(buf, 0, 16)
            if (!startsWithPicture(buf, n)) {
                keep(buf, 0, n)
                return length
            }
            var start = -1
            while (n < MAX_PICTURE) {
                if (n == buf.size) buf = buf.copyOf(minOf(buf.size * 2, MAX_PICTURE))
                val got = readInto(buf, n, buf.size - n)
                if (got <= 0) break
                n += got
                start = videoStart(buf, n)
                if (start > 0) break
            }
            if (start <= 0) start = videoStart(buf, n)
            if (start <= 0) {
                // A real picture after all (or a video eTV doesn't know): as it came.
                keep(buf, 0, n)
                return length
            }
            stripped = videoType(buf, n, start)
            keep(buf, start, n)
            return if (length == C.LENGTH_UNSET.toLong()) length else (length - start).coerceAtLeast(0)
        }

        private fun mayBeDressedUp(url: String): Boolean {
            val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
            return !(path.endsWith(".m3u8") || path.endsWith(".m3u") || path.endsWith(".mpd") ||
                path.endsWith(".vtt") || path.endsWith(".srt") || path.endsWith(".key"))
        }

        private fun keep(b: ByteArray, from: Int, to: Int) {
            head = b
            headPos = from
            headEnd = to
        }

        /** Reads up to [want] bytes (fewer at the end). */
        private fun readInto(b: ByteArray, off: Int, want: Int): Int {
            var n = 0
            while (n < want) {
                val r = upstream.read(b, off + n, want - n)
                if (r == C.RESULT_END_OF_INPUT) break
                n += r
            }
            return n
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val h = head
            if (h != null && headPos < headEnd) {
                val n = minOf(length, headEnd - headPos)
                System.arraycopy(h, headPos, buffer, offset, n)
                headPos += n
                if (headPos >= headEnd) head = null
                return n
            }
            return upstream.read(buffer, offset, length)
        }

        override fun getUri(): Uri? = uri ?: upstream.uri

        override fun getResponseHeaders(): Map<String, List<String>> {
            val h = upstream.responseHeaders
            val type = stripped ?: return h
            // It's video now, not a picture (the player chooses how to read it from this too).
            return h.filterKeys { k -> (k as String?)?.equals("Content-Type", ignoreCase = true) != true } + ("Content-Type" to listOf(type))
        }

        override fun close() {
            head = null
            upstream.close()
        }
    }
}
