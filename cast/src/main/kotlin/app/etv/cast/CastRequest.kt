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
 *   "type": "hls" | "dash" | "smooth" | "mp4" | "webm" | "mkv" | "ts" | "flv" | "mp3" | "aac" | ...
 *                                                        (optional; guessed otherwise)
 *   "title": "The film's name",
 *   "page": "https://site.example/watch/the-film",       (the page it came from: for "carry on")
 *   "headers": { "Referer": "...", "Origin": "...", "User-Agent": "...", "Cookie": "..." },
 *   "subtitles": [ { "url": "...", "label": "English", "lang": "en", "type": "vtt" | "srt" | "ass" } ],
 *   "start": 0,                                          (seconds; omit to carry on where you were)
 *   "poster": "https://.../poster.jpg",
 *   "via": "etv" | "chromecast" | "airplay",            (which player on the TV: see [Ways])
 *   "private": true                                      (sent from a private tab: see [CastService])
 * }
 * ```
 * The headers are the important part for most websites: the video's server only answers requests
 * that look like they come from its own player, so the TV repeats them on every request.
 *
 * `"type": "page"`: not a video but a web page whose own player plays the film (a player that
 * scrambles its video, like XtremeStream: there's no link to play). `url` is the page to open (the
 * player's frame), `page` the film site's page (opened instead if the player won't start by itself),
 * `headers` only the Referer. eTV opens it in a web view ([PagePlayer]) and the player plays it there.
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
    /** Which player on the TV plays it ([Ways]). */
    val via: String = Ways.ETV,
    /** From a private tab: never saved, gone when the private session ends. */
    val incognito: Boolean = false,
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

    /** The film as JSON (the queue keeps it this way, so it survives the TV being switched off). */
    fun toJson(): JSONObject = JSONObject().apply {
        put("url", url)
        mime?.let { put("mime", it) }
        put("title", title)
        page?.let { put("page", it) }
        put("headers", JSONObject().apply {
            headers.forEach { (k, v) -> put(k, v) }
            userAgent?.let { put("User-Agent", it) }
        })
        put("subtitles", JSONArray().apply {
            subtitles.forEach { s ->
                put(JSONObject().put("url", s.url).put("label", s.label).put("lang", s.language ?: "").put("mime", s.mime))
            }
        })
        poster?.let { put("poster", it) }
        put("via", via)
        if (incognito) put("private", true)
    }

    /** Audio only (a radio stream, a song): the TV shows a calm screen instead of black. */
    val audioOnly: Boolean get() = mime?.startsWith("audio/") == true

    /** A web page whose own player plays the film ([PagePlayer]), not a video eTV's player can open. */
    val isPage: Boolean get() = mime == PAGE_MIME

    companion object {
        /** What a web page is ("type": "page"): its own player plays the film ([PagePlayer]). */
        const val PAGE_MIME = "text/html"

        /** Headers the player sets itself, or that would break things if copied. */
        private val SKIP = setOf(
            "host", "content-length", "connection", "range", "accept-encoding", "transfer-encoding",
            "upgrade", "keep-alive", "te", "trailer", "proxy-connection", "if-range",
            "if-none-match", "if-modified-since",
        )

        fun parse(body: String): CastRequest = parse(JSONObject(body))

        fun parse(o: JSONObject): CastRequest {
            val url = o.optString("url").trim()
            require(url.startsWith("http://") || url.startsWith("https://") || url.startsWith("rtsp://")) {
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
                    subs += CastSubtitle(su, label, lang, s.optString("mime").ifBlank { subtitleMime(s.optString("type"), su) })
                }
            }

            val start = if (o.has("start") && !o.isNull("start")) {
                (o.optDouble("start", 0.0).coerceAtLeast(0.0) * 1000).toLong()
            } else {
                null
            }

            return CastRequest(
                url = url,
                // "mime" is how the TV saves a film in its queue; "type" is what a phone sends.
                mime = o.optString("mime").takeIf { it.isNotBlank() } ?: videoMime(o.optString("type"), url),
                title = o.optString("title").trim().take(200),
                page = o.optString("page").trim().takeIf { it.startsWith("http") },
                headers = headers,
                userAgent = userAgent,
                subtitles = subs,
                startMs = start,
                poster = o.optString("poster").trim().takeIf { it.startsWith("http") },
                via = Ways.normalize(o.optString("via")),
                incognito = o.optBoolean("private", false),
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
                "page", "web", "html", PAGE_MIME -> return PAGE_MIME
                "hls", "m3u8", "m3u", "application/x-mpegurl", "application/vnd.apple.mpegurl", "audio/mpegurl" ->
                    return MimeTypes.APPLICATION_M3U8
                "dash", "mpd", "application/dash+xml" -> return MimeTypes.APPLICATION_MPD
                "mp4", "video/mp4", "m4v" -> return MimeTypes.VIDEO_MP4
                "webm", "video/webm" -> return MimeTypes.VIDEO_WEBM
                "mkv", "video/x-matroska" -> return MimeTypes.VIDEO_MATROSKA
                "smooth", "ss", "ism", "mss", "application/vnd.ms-sstr+xml" -> return MimeTypes.APPLICATION_SS
                "rtsp" -> return MimeTypes.APPLICATION_RTSP
                "ts", "mpegts", "video/mp2t" -> return MimeTypes.VIDEO_MP2T
                "flv", "video/x-flv" -> return MimeTypes.VIDEO_FLV
                "mp3", "audio/mpeg" -> return MimeTypes.AUDIO_MPEG
                "aac", "audio/aac" -> return MimeTypes.AUDIO_AAC
                "m4a", "audio/mp4" -> return MimeTypes.AUDIO_MP4
                "ogg", "oga", "opus", "audio/ogg" -> return MimeTypes.AUDIO_OGG
                "flac", "audio/flac" -> return MimeTypes.AUDIO_FLAC
                "wav", "audio/wav" -> return MimeTypes.AUDIO_WAV
            }
            if (url.startsWith("rtsp://")) return MimeTypes.APPLICATION_RTSP
            val p = path(url)
            return when {
                p.endsWith(".m3u8") || p.endsWith(".m3u") -> MimeTypes.APPLICATION_M3U8
                p.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
                p.contains(".ism/manifest") || p.contains(".isml/manifest") || p.endsWith(".ism") -> MimeTypes.APPLICATION_SS
                p.endsWith(".mp4") || p.endsWith(".m4v") || p.endsWith(".mov") -> MimeTypes.VIDEO_MP4
                p.endsWith(".webm") -> MimeTypes.VIDEO_WEBM
                p.endsWith(".mkv") -> MimeTypes.VIDEO_MATROSKA
                p.endsWith(".ts") || p.endsWith(".m2ts") -> MimeTypes.VIDEO_MP2T
                p.endsWith(".flv") -> MimeTypes.VIDEO_FLV
                p.endsWith(".mp3") -> MimeTypes.AUDIO_MPEG
                p.endsWith(".aac") -> MimeTypes.AUDIO_AAC
                p.endsWith(".m4a") -> MimeTypes.AUDIO_MP4
                p.endsWith(".ogg") || p.endsWith(".oga") || p.endsWith(".opus") -> MimeTypes.AUDIO_OGG
                p.endsWith(".flac") -> MimeTypes.AUDIO_FLAC
                p.endsWith(".wav") -> MimeTypes.AUDIO_WAV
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
