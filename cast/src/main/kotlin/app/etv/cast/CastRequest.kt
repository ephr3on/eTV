package app.etv.cast

import android.net.Uri
import androidx.media3.common.MimeTypes
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** A subtitle file sent with a video. */
data class CastSubtitle(
    val url: String,
    val label: String,
    val language: String?,
    /** A Media3 MIME type: WebVTT, SubRip or SSA/ASS. */
    val mime: String,
)

/**
 * What a phone sends to play something: POST /cast with a JSON body.
 *
 * ```
 * {
 *   "url": "https://cdn.example/movie/master.m3u8",     (required)
 *   "type": "hls" | "dash" | "mp4" | "webm" | "mkv",     (optional; guessed otherwise)
 *   "title": "The film's name",
 *   "page": "https://site.example/watch/the-film",       (the page it came from: for "carry on")
 *   "headers": { "Referer": "...", "Origin": "...", "User-Agent": "...", "Cookie": "..." },
 *   "subtitles": [ { "url": "...", "label": "English", "lang": "en", "type": "vtt" | "srt" | "ass" } ],
 *   "start": 0,                                          (seconds; omit to carry on where you were)
 *   "poster": "https://.../poster.jpg"
 * }
 * ```
 * The headers are the important part for most websites: the video's server only answers requests
 * that look like they come from its own player, so the TV repeats them on every request.
 */
data class CastRequest(
    val url: String,
    val mime: String?,
    val title: String,
    val page: String?,
    val headers: Map<String, String>,
    val userAgent: String?,
    val subtitles: List<CastSubtitle>,
    val startMs: Long?,
    val poster: String?,
) {
    /** "Carry on where you were" goes by the page the film came from (links change every visit). */
    val resumeKey: String
        get() = (page?.takeIf { it.isNotBlank() } ?: url).substringBefore('#').let { k ->
            // Without a page, the link minus its query (the query is usually a token that changes).
            if (page.isNullOrBlank()) k.substringBefore('?') else k
        }

    /** The website's name, for Now playing: "shahid4u.example" → "shahid4u.example". */
    val site: String
        get() = try {
            Uri.parse(page ?: headers["Referer"] ?: url).host.orEmpty().removePrefix("www.")
        } catch (_: Exception) {
            ""
        }

    companion object {
        /** Headers the player sets itself, or that would break things if copied. */
        private val SKIP = setOf(
            "host", "content-length", "connection", "range", "accept-encoding", "transfer-encoding",
            "upgrade", "keep-alive", "te", "trailer", "proxy-connection", "if-range",
            "if-none-match", "if-modified-since",
        )

        fun parse(body: String): CastRequest = parse(JSONObject(body))

        fun parse(o: JSONObject): CastRequest {
            val url = o.optString("url").trim()
            require(url.startsWith("http://") || url.startsWith("https://")) {
                if (url.startsWith("blob:")) {
                    "That's a blob: link, which only works inside the web page. Send the .m3u8 or .mp4 link instead."
                } else {
                    "\"url\" must be an http or https link"
                }
            }

            val headers = LinkedHashMap<String, String>()
            var userAgent: String? = null
            o.optJSONObject("headers")?.let { h ->
                for (k in h.keys()) {
                    val v = h.optString(k).trim()
                    if (v.isEmpty() || v.contains('\n') || v.contains('\r')) continue
                    val name = canonical(k.trim())
                    if (name.isEmpty() || name.lowercase(Locale.ROOT) in SKIP) continue
                    if (name.equals("User-Agent", ignoreCase = true)) userAgent = v else headers[name] = v
                }
            }
            // A few shortcuts, so a quick test from a terminal doesn't need the headers object.
            o.optString("referer").takeIf { it.isNotBlank() }?.let { headers.putIfAbsent("Referer", it.trim()) }
            o.optString("userAgent").takeIf { it.isNotBlank() }?.let { if (userAgent == null) userAgent = it.trim() }

            val subs = ArrayList<CastSubtitle>()
            (o.optJSONArray("subtitles") ?: JSONArray()).let { arr ->
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val su = s.optString("url").trim()
                    if (!su.startsWith("http://") && !su.startsWith("https://")) continue
                    val lang = s.optString("lang").trim().ifEmpty { null }
                    val label = s.optString("label").trim().ifEmpty {
                        lang?.let { Locale(it).getDisplayLanguage(Locale.ENGLISH).ifEmpty { it } } ?: "Subtitles ${i + 1}"
                    }
                    subs += CastSubtitle(su, label, lang, subtitleMime(s.optString("type"), su))
                }
            }

            val start = if (o.has("start") && !o.isNull("start")) {
                (o.optDouble("start", 0.0).coerceAtLeast(0.0) * 1000).toLong()
            } else {
                null
            }

            return CastRequest(
                url = url,
                mime = videoMime(o.optString("type"), url),
                title = o.optString("title").trim().take(200),
                page = o.optString("page").trim().takeIf { it.startsWith("http") },
                headers = headers,
                userAgent = userAgent,
                subtitles = subs,
                startMs = start,
                poster = o.optString("poster").trim().takeIf { it.startsWith("http") },
            )
        }

        /** "referer" → "Referer", "user-agent" → "User-Agent". */
        private fun canonical(name: String): String =
            name.split('-').joinToString("-") { part ->
                part.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
            }

        private fun path(url: String): String = try {
            Uri.parse(url).path.orEmpty().lowercase(Locale.ROOT)
        } catch (_: Exception) {
            ""
        }

        /** The sender's hint first; then the link's ending; null: find out from the server. */
        fun videoMime(type: String?, url: String): String? {
            when (type?.trim()?.lowercase(Locale.ROOT)) {
                "hls", "m3u8", "m3u", "application/x-mpegurl", "application/vnd.apple.mpegurl", "audio/mpegurl" ->
                    return MimeTypes.APPLICATION_M3U8
                "dash", "mpd", "application/dash+xml" -> return MimeTypes.APPLICATION_MPD
                "mp4", "video/mp4", "m4v" -> return MimeTypes.VIDEO_MP4
                "webm", "video/webm" -> return MimeTypes.VIDEO_WEBM
                "mkv", "video/x-matroska" -> return MimeTypes.VIDEO_MATROSKA
            }
            val p = path(url)
            return when {
                p.endsWith(".m3u8") || p.endsWith(".m3u") -> MimeTypes.APPLICATION_M3U8
                p.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
                p.endsWith(".mp4") || p.endsWith(".m4v") || p.endsWith(".mov") -> MimeTypes.VIDEO_MP4
                p.endsWith(".webm") -> MimeTypes.VIDEO_WEBM
                p.endsWith(".mkv") -> MimeTypes.VIDEO_MATROSKA
                else -> null
            }
        }

        fun subtitleMime(type: String?, url: String): String {
            val t = type?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val p = path(url)
            return when {
                t == "srt" || t == "application/x-subrip" || p.endsWith(".srt") -> MimeTypes.APPLICATION_SUBRIP
                t == "ass" || t == "ssa" || t == "text/x-ssa" || p.endsWith(".ass") || p.endsWith(".ssa") ->
                    MimeTypes.TEXT_SSA
                t == "ttml" || t == "application/ttml+xml" || p.endsWith(".ttml") || p.endsWith(".dfxp") ->
                    MimeTypes.APPLICATION_TTML
                else -> MimeTypes.TEXT_VTT
            }
        }
    }
}
