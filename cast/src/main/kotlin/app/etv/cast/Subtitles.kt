package app.etv.cast

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

/** One line of subtitles, shown from [start] to [end] (milliseconds into the film). */
data class SubCue(val start: Long, val end: Long, val text: String)

/**
 * Subtitles eTV shows itself (rather than the player): the ones that come with a film from the
 * website, files sent from the phone, and ones found on OpenSubtitles. Being ours, their timing can
 * be moved instantly when they're early or late, and any format or text encoding works.
 */
class SubtitleTrack(
    val id: String,
    val label: String,
    val language: String?,
    /** "page" (came with the film), "added" (sent from the phone), ... */
    val source: String,
    cues: List<SubCue>,
) {
    val cues: List<SubCue> = cues.sortedBy { it.start }
    private val starts = LongArray(this.cues.size) { this.cues[it].start }
    /** The longest a line lasts: how far back a still-showing line can have started. */
    private val longest = this.cues.maxOfOrNull { it.end - it.start } ?: 0L

    /** What to show at [ms] ("" for nothing); lines that overlap are shown together. */
    fun textAt(ms: Long): String {
        if (cues.isEmpty()) return ""
        // The last line that has started by now...
        var lo = 0
        var hi = starts.size - 1
        var last = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (starts[mid] <= ms) {
                last = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (last < 0) return ""
        // ...and any earlier one still showing.
        val out = ArrayList<String>(2)
        var i = last
        while (i >= 0 && ms - cues[i].start <= longest) {
            val c = cues[i]
            if (ms < c.end) out.add(0, c.text)
            i--
        }
        return out.joinToString("\n")
    }
}

/** Reading subtitle files: SubRip (.srt), WebVTT (.vtt) and SubStation Alpha (.ass, .ssa). */
object SubtitleParser {

    /**
     * The file's text. Many Arabic subtitles are in Windows-1256 rather than UTF-8 (and other
     * languages have their own old encodings), which would otherwise show as gibberish.
     */
    fun decode(bytes: ByteArray, language: String? = null): String {
        // A byte-order mark says it outright.
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        // UTF-16 without a mark: every other byte is zero.
        if (bytes.size >= 4 && bytes[1] == 0.toByte() && bytes[3] == 0.toByte() && bytes[0] != 0.toByte()) {
            return String(bytes, Charsets.UTF_16LE)
        }
        strictUtf8(bytes)?.let { return it }

        val lang = language?.lowercase(Locale.ROOT)?.take(2)
        val byLanguage = when (lang) {
            "ar", "fa", "ur" -> "windows-1256"
            "ru", "uk", "bg", "sr", "mk", "be" -> "windows-1251"
            "tr", "az" -> "windows-1254"
            "el" -> "windows-1253"
            "he", "iw" -> "windows-1255"
            "pl", "cs", "sk", "hu", "ro", "hr", "sl" -> "windows-1250"
            else -> null
        }
        if (byLanguage != null) return String(bytes, Charset.forName(byLanguage))

        // No hint: the encoding in which the text reads most like one script.
        val arabic = String(bytes, Charset.forName("windows-1256"))
        if (share(arabic) { it in '؀'..'ۿ' } > 0.5) return arabic
        val cyrillic = String(bytes, Charset.forName("windows-1251"))
        if (share(cyrillic) { it in 'Ѐ'..'ӿ' } > 0.6) return cyrillic
        return String(bytes, Charset.forName("windows-1252"))
    }

    private fun strictUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: Exception) {
        null
    }

    /**
     * Of all the letters, the share that [isScript]. In real Arabic or Russian subtitles nearly
     * every letter is; in a Western file read the wrong way only the accented ones would be.
     */
    private fun share(text: String, isScript: (Char) -> Boolean): Double {
        var letters = 0
        var hits = 0
        for (c in text) {
            if (!c.isLetter()) continue
            letters++
            if (isScript(c)) hits++
        }
        return if (letters == 0) 0.0 else hits.toDouble() / letters
    }

    /** Reads [text] as [type] ("srt", "vtt", "ass"), or works out which it is. */
    fun parse(text: String, type: String? = null): List<SubCue> {
        val t = text.replace("\r\n", "\n").replace('\r', '\n').trimStart('﻿')
        val kind = type?.lowercase(Locale.ROOT)?.let {
            when {
                "vtt" in it -> "vtt"
                "ass" in it || "ssa" in it -> "ass"
                "srt" in it || "subrip" in it -> "srt"
                else -> null
            }
        } ?: sniff(t)
        val cues = when (kind) {
            "ass" -> parseAss(t)
            else -> parseTimed(t)
        }
        return cues.filter { it.end > it.start && it.text.isNotBlank() }.sortedBy { it.start }
    }

    private fun sniff(t: String): String {
        val head = t.trimStart().take(400)
        return when {
            head.startsWith("WEBVTT") -> "vtt"
            head.contains("[Script Info]", ignoreCase = true) || head.contains("[Events]", ignoreCase = true) -> "ass"
            else -> "srt"
        }
    }

    // SubRip and WebVTT: blocks with a "start --> end" line, then the text.
    private val TIMING = Regex(
        """(?:(\d{1,2}):)?(\d{1,2}):(\d{2})[,.](\d{1,3})\s*-->\s*(?:(\d{1,2}):)?(\d{1,2}):(\d{2})[,.](\d{1,3})""",
    )

    private fun parseTimed(t: String): List<SubCue> {
        val out = ArrayList<SubCue>()
        val lines = t.split('\n')
        var i = 0
        while (i < lines.size) {
            val m = TIMING.find(lines[i])
            if (m == null) {
                i++
                continue
            }
            val g = m.groupValues
            val start = ms(g[1], g[2], g[3], g[4])
            val end = ms(g[5], g[6], g[7], g[8])
            i++
            val text = StringBuilder()
            while (i < lines.size && lines[i].isNotBlank() && !TIMING.containsMatchIn(lines[i])) {
                if (text.isNotEmpty()) text.append('\n')
                text.append(lines[i])
                i++
            }
            // A number on its own just before the next timing line is the next block's index.
            val clean = clean(text.toString().replace(Regex("""\n\d+$"""), ""))
            if (clean.isNotEmpty()) out += SubCue(start, end, clean)
        }
        return out
    }

    private fun ms(h: String, m: String, s: String, frac: String): Long {
        val f = frac.padEnd(3, '0').take(3).toLong()
        return ((h.ifEmpty { "0" }.toLong() * 60 + m.toLong()) * 60 + s.toLong()) * 1000 + f
    }

    /** Markup the TV doesn't draw: <i>, <font>, <c.yellow>, <v Name>, {\an8}, inline times. */
    private fun clean(s: String): String =
        s.replace(Regex("""<\d{1,2}:\d{2}[:.][\d.]+>"""), "")
            .replace(Regex("""</?[a-zA-Z][^>]*>"""), "")
            .replace(Regex("""\{\\[^}]*\}"""), "")
            .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
            .lines().joinToString("\n") { it.trim() }
            .trim()

    // SubStation Alpha: "Dialogue:" lines in [Events], in the order its "Format:" line gives.
    private fun parseAss(t: String): List<SubCue> {
        val out = ArrayList<SubCue>()
        var fields = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
        var inEvents = false
        for (raw in t.split('\n')) {
            val line = raw.trim()
            if (line.startsWith("[")) {
                inEvents = line.equals("[Events]", ignoreCase = true)
                continue
            }
            if (!inEvents) continue
            if (line.startsWith("Format:", ignoreCase = true)) {
                fields = line.substringAfter(':').split(',').map { it.trim().lowercase(Locale.ROOT) }
                continue
            }
            if (!line.startsWith("Dialogue:", ignoreCase = true)) continue
            val parts = line.substringAfter(':').split(',', limit = fields.size)
            if (parts.size < fields.size) continue
            val start = assTime(parts[fields.indexOf("start").coerceAtLeast(0)].trim()) ?: continue
            val end = assTime(parts[fields.indexOf("end").coerceAtLeast(0)].trim()) ?: continue
            val text = parts[fields.indexOf("text").takeIf { it >= 0 } ?: (fields.size - 1)]
                .replace(Regex("""\{[^}]*\}"""), "")
                .replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
                .lines().joinToString("\n") { it.trim() }.trim()
            if (text.isNotEmpty()) out += SubCue(start, end, text)
        }
        return out
    }

    /** "0:01:02.50" → milliseconds. */
    private fun assTime(s: String): Long? {
        val m = Regex("""(\d+):(\d{1,2}):(\d{1,2})[.:](\d{1,3})""").matchEntire(s) ?: return null
        val (h, mi, se, cs) = m.destructured
        val frac = when (cs.length) {
            1 -> cs.toLong() * 100
            2 -> cs.toLong() * 10
            else -> cs.take(3).toLong()
        }
        return ((h.toLong() * 60 + mi.toLong()) * 60 + se.toLong()) * 1000 + frac
    }

    /** "srt", "vtt" or "ass", for a file's name or link. */
    fun typeOf(name: String?): String? {
        val n = name?.lowercase(Locale.ROOT)?.substringBefore('?') ?: return null
        return when {
            n.endsWith(".vtt") -> "vtt"
            n.endsWith(".ass") || n.endsWith(".ssa") -> "ass"
            n.endsWith(".srt") -> "srt"
            else -> null
        }
    }
}
