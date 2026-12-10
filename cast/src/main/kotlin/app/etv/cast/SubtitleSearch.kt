package app.etv.cast

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale

/** A film or series the online search matched (IMDb's id, through Stremio's Cinemeta). */
data class TitleMatch(val id: String, val name: String, val year: String, val type: String, val poster: String?)

/** Subtitles found online for it, ready to download. */
data class OnlineSub(
    val id: String,
    val url: String,
    /** Two letters ("ar", "en"), or the source's own code when it has no two-letter one. */
    val language: String,
    val languageName: String,
    /** 1, 2, 3... within its language (the most used first). */
    val number: Int,
) {
    val label: String get() = "$languageName $number"
}

/**
 * Finding subtitles online without an account: the film's IMDb id from its name (Stremio's
 * Cinemeta), then the subtitles OpenSubtitles has for it (Stremio's OpenSubtitles v3 service, which
 * needs no key and has no daily limit, and hands out UTF-8 files).
 *
 * The parsing here is plain Kotlin (tested on a computer); the two requests are in [search].
 */
object SubtitleSearch {
    const val CINEMETA = "https://v3-cinemeta.strem.io"
    const val SUBTITLES = "https://opensubtitles-v3.strem.io"

    /** What to look for: "Breaking Bad S01E02" → name "Breaking Bad", season 1, episode 2. */
    data class Query(val name: String, val year: String?, val season: Int?, val episode: Int?) {
        val isEpisode: Boolean get() = episode != null
        override fun toString() = name + (year?.let { " ($it)" } ?: "") +
            (if (episode != null) " · season ${season ?: 1}, episode $episode" else "")
    }

    private val ARABIC_ORDINALS = mapOf(
        "الأول" to 1, "الاول" to 1, "الثاني" to 2, "الثانى" to 2, "الثالث" to 3, "الرابع" to 4,
        "الخامس" to 5, "السادس" to 6, "السابع" to 7, "الثامن" to 8, "التاسع" to 9, "العاشر" to 10,
    )

    /** "ww7-fmovies.com" → "fmovies": the word a website calls itself, to leave it out of a title. */
    fun siteWord(site: String?): String {
        val labels = site.orEmpty().lowercase(Locale.ROOT).removePrefix("www.").split('.').filter { it.isNotEmpty() }
        if (labels.size < 2) return ""
        val word = labels.dropLast(1).flatMap { it.split('-') }.maxByOrNull { it.length }.orEmpty()
        return normal(word).takeIf { it.length >= 4 }.orEmpty()
    }

    /** Reads a film's title (as a website writes it, in English or Arabic) into what to search for. */
    fun parse(title: String, site: String? = null): Query {
        // The website's name, before or after " - " or " | ".
        var parts = (" " + title.replace(' ', ' ') + " ").split(Regex("""\s+[|–—]\s+|\s+-\s+(?=[^-]*$)"""))
            .filter { it.isNotBlank() }
        val sw = siteWord(site)
        if (sw.isNotEmpty()) {
            parts = if (parts.size > 1) parts.filterNot { normal(it).contains(sw) } else parts.filterNot { normal(it) == sw }
        }
        var t = " " + (parts.firstOrNull() ?: "") + " "
        var season: Int? = null
        var episode: Int? = null

        Regex("""\b[Ss](\d{1,2})\s*[Ee](\d{1,4})\b""").find(t)?.let {
            season = it.groupValues[1].toInt()
            episode = it.groupValues[2].toInt()
            t = t.replace(it.value, " ")
        }
        if (episode == null) {
            Regex("""\b(\d{1,2})x(\d{1,3})\b""").find(t)?.let {
                season = it.groupValues[1].toInt()
                episode = it.groupValues[2].toInt()
                t = t.replace(it.value, " ")
            }
        }
        if (season == null) {
            Regex("""(?i)(?:season|staffel|saison|الموسم|موسم)\s*(\d{1,2})""").find(t)?.let {
                season = it.groupValues[1].toInt()
                t = t.replace(it.value, " ")
            }
        }
        if (season == null) {
            Regex("""(?:الموسم|موسم)\s+(\S+)""").find(t)?.let { m ->
                ARABIC_ORDINALS[m.groupValues[1]]?.let {
                    season = it
                    t = t.replace(m.value, " ")
                }
            }
        }
        if (episode == null) {
            Regex("""(?i)(?:episode|folge|épisode|ep\.?|الحلقة|حلقة)\s*(\d{1,4})""").find(t)?.let {
                episode = it.groupValues[1].toInt()
                t = t.replace(it.value, " ")
            }
        }
        var year: String? = null
        Regex("""\(?\b(19[3-9]\d|20[0-4]\d)\b\)?""").findAll(t).lastOrNull()?.let {
            year = it.groupValues[1]
            t = t.replace(it.value, " ")
        }
        // Words around the name on film websites ("watch", "online", "مترجم", ...).
        t = t.replace(
            Regex(
                """(?i)\b(watch|stream|online|free|full movie|full hd|hd|4k|1080p|720p|480p|webrip|web-dl|bluray|brrip|hdcam|cam|dubbed|subbed)\b""",
            ),
            " ",
        )
        t = t.replace(
            Regex("""(مشاهدة|شاهد|فيلم|افلام|مسلسل|انمي|أنمي|كرتون|مترجم|مترجمة|مدبلج|مدبلجة|اون لاين|أون لاين|كامل|كاملة|بجودة|اونلاين|حصريا|حصري)"""),
            " ",
        )
        // A name in both Arabic and English: the English one (that's what the subtitles know).
        val latin = Regex("""[A-Za-z][A-Za-z0-9'’:&!?.,\- ]*""").findAll(t).map { it.value.trim() }.filter { it.length >= 2 }.toList()
        val name = (if (latin.isNotEmpty()) latin.maxByOrNull { it.length }!! else t)
            .replace(Regex("""[\s.,:\-]+$"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (episode != null && season == null) season = 1
        // A film called by its year ("2012").
        if (name.isBlank() && year != null) return Query(year!!, null, season, episode)
        return Query(name, year, season, episode)
    }

    /**
     * A name from the page's address, for websites whose title says nothing ("Player", the site's
     * name): ".../movie/inception-2010-19xk3" → "inception 2010".
     */
    fun fromPage(page: String?): String {
        if (page.isNullOrBlank()) return ""
        val path = page.substringAfter("://", page).substringAfter('/', "").substringBefore('?').substringBefore('#')
        val seg = path.split('/').filter { it.isNotBlank() }.lastOrNull { p -> p.count { it.isLetter() } >= 3 } ?: return ""
        var s = try { URLDecoder.decode(seg, "UTF-8") } catch (_: Exception) { seg }
        s = s.replace(Regex("""(?i)\.(html?|php|aspx?)$"""), "")
        // A website's own id at the start ("9chko-godzilla") or the end ("-19xk3", "-a7b2c9d").
        s = s.replace(Regex("""^(?=[a-z0-9]*\d)(?=[a-z0-9]*[a-z])[a-z0-9]{4,8}[-_]"""), "")
        s = s.replace(Regex("""[-_](?=[a-z0-9]*\d)(?=[a-z0-9]*[a-z])[a-z0-9]{4,}$"""), "")
        return s.replace(Regex("""[-_+]+"""), " ").trim()
    }

    private fun hasLatin(s: String) = s.any { it in 'a'..'z' || it in 'A'..'Z' }

    /** What to search for a film playing: its title, or else the page's address. */
    fun queryFor(title: String, page: String?, site: String?): Query {
        val a = parse(title, site)
        if (hasLatin(a.name)) return a
        val b = parse(fromPage(page), site)
        if (hasLatin(b.name)) {
            val ep = if (b.episode != null) b else a
            return Query(b.name, a.year ?: b.year, ep.season, ep.episode)
        }
        return if (a.name.isNotBlank()) a else b
    }

    // ---------------- languages ----------------

    private val LANGUAGES = mapOf(
        "ara" to ("ar" to "Arabic"), "eng" to ("en" to "English"), "ger" to ("de" to "German"),
        "deu" to ("de" to "German"), "fre" to ("fr" to "French"), "fra" to ("fr" to "French"),
        "spa" to ("es" to "Spanish"), "spn" to ("es" to "Spanish"), "tur" to ("tr" to "Turkish"),
        "ita" to ("it" to "Italian"), "por" to ("pt" to "Portuguese"), "pob" to ("pt" to "Portuguese (Brazil)"),
        "rus" to ("ru" to "Russian"), "dut" to ("nl" to "Dutch"), "nld" to ("nl" to "Dutch"),
        "per" to ("fa" to "Persian"), "fas" to ("fa" to "Persian"), "urd" to ("ur" to "Urdu"),
        "hin" to ("hi" to "Hindi"), "ind" to ("id" to "Indonesian"), "may" to ("ms" to "Malay"),
        "msa" to ("ms" to "Malay"), "pol" to ("pl" to "Polish"), "rum" to ("ro" to "Romanian"),
        "ron" to ("ro" to "Romanian"), "gre" to ("el" to "Greek"), "ell" to ("el" to "Greek"),
        "heb" to ("he" to "Hebrew"), "swe" to ("sv" to "Swedish"), "chi" to ("zh" to "Chinese"),
        "zho" to ("zh" to "Chinese"), "jpn" to ("ja" to "Japanese"), "kor" to ("ko" to "Korean"),
        "dan" to ("da" to "Danish"), "fin" to ("fi" to "Finnish"), "nor" to ("no" to "Norwegian"),
        "cze" to ("cs" to "Czech"), "ces" to ("cs" to "Czech"), "hun" to ("hu" to "Hungarian"),
        "bul" to ("bg" to "Bulgarian"), "hrv" to ("hr" to "Croatian"), "srp" to ("sr" to "Serbian"),
        "ukr" to ("uk" to "Ukrainian"), "vie" to ("vi" to "Vietnamese"), "tha" to ("th" to "Thai"),
        "ben" to ("bn" to "Bengali"), "kur" to ("ku" to "Kurdish"), "alb" to ("sq" to "Albanian"),
    )

    /** "ara" (or "ar") → ("ar", "Arabic"). */
    fun language(code: String): Pair<String, String> {
        val c = code.trim().lowercase(Locale.ROOT)
        LANGUAGES[c]?.let { return it }
        LANGUAGES.values.firstOrNull { it.first == c }?.let { return it }
        val name = if (c.length == 2) Locale(c).getDisplayLanguage(Locale.ENGLISH) else ""
        return c to name.ifEmpty { code.uppercase(Locale.ROOT) }
    }

    /** A language as a website or a file names it ("ara", "ar-EG", "Arabic") → "ar"; null if unknown. */
    fun code(lang: String?): String? {
        val l = lang?.trim()?.lowercase(Locale.ROOT)?.substringBefore('-')?.substringBefore('_') ?: return null
        if (l.isEmpty()) return null
        if (l.length == 2) return l
        LANGUAGES[l]?.let { return it.first }
        LANGUAGES.values.firstOrNull { it.second.equals(l, ignoreCase = true) }?.let { return it.first }
        return Locale.getISOLanguages().firstOrNull { Locale(it).getDisplayLanguage(Locale.ENGLISH).equals(l, ignoreCase = true) }
    }

    /** The languages to offer for the settings: (two letters, name). */
    val choices: List<Pair<String, String>> = listOf(
        "ar", "en", "de", "fr", "es", "tr", "it", "pt", "ru", "nl", "fa", "ur", "hi", "id", "ms", "pl", "ro", "el",
        "he", "sv", "zh", "ja", "ko", "da", "fi", "no", "cs", "hu", "bg", "hr", "sr", "uk", "vi", "th", "bn", "ku", "sq",
    ).map { code -> code to language(code).second }

    // ---------------- reading the answers ----------------

    /** Cinemeta's search answer → the films or series it found. */
    fun parseTitles(json: String, type: String): List<TitleMatch> {
        val metas = JSONObject(json).optJSONArray("metas") ?: return emptyList()
        val out = ArrayList<TitleMatch>()
        for (i in 0 until metas.length()) {
            val m = metas.optJSONObject(i) ?: continue
            val id = m.optString("imdb_id").ifEmpty { m.optString("id") }
            if (!id.startsWith("tt")) continue
            out += TitleMatch(
                id = id,
                name = m.optString("name"),
                year = m.optString("releaseInfo").take(4).filter { it.isDigit() },
                type = m.optString("type").ifEmpty { type },
                poster = m.optString("poster").takeIf { it.startsWith("http") },
            )
        }
        return out
    }

    /** The same name, written alike or not ("Spider-Man" and "spider man"). */
    fun sameName(a: String, b: String) = normal(a) == normal(b)

    private fun normal(s: String) = Normalizer.normalize(s.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        .replace(Regex("""\p{M}"""), "").replace(Regex("""[^a-z0-9]"""), "")

    /** The likeliest of [found] for [q]: the same name (and year) first; a series for an episode. */
    fun bestMatch(q: Query, found: List<TitleMatch>): TitleMatch? {
        if (found.isEmpty()) return null
        val want = normal(q.name)
        fun score(t: TitleMatch): Int {
            var s = 0
            val n = normal(t.name)
            if (n == want) s += 100 else if (n.startsWith(want) || want.startsWith(n)) s += 40 else if (want in n || n in want) s += 20
            if (q.year != null && t.year == q.year) s += 30
            if (q.isEpisode == (t.type == "series")) s += 25
            return s
        }
        // The search's own order breaks ties (it puts the best known first).
        return found.withIndex().maxByOrNull { score(it.value) * 100 - it.index }?.value
    }

    /** OpenSubtitles v3's answer → the subtitles, in [preferred] languages first, numbered per language. */
    fun parseSubtitles(json: String, preferred: List<String>): List<OnlineSub> {
        val arr = JSONObject(json).optJSONArray("subtitles") ?: return emptyList()
        data class Raw(val id: String, val url: String, val code: String, val name: String, val index: Int)
        val raw = ArrayList<Raw>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val url = s.optString("url")
            if (!url.startsWith("http") || !seen.add(url)) continue
            val (code, name) = language(s.optString("lang").ifEmpty { s.optString("lang_code") })
            raw += Raw(s.optString("id").ifEmpty { url }, url, code, name, i)
        }
        val wanted = preferred.map { it.lowercase(Locale.ROOT) }
        // Yours first (in your order), then every other language: a language you add later is
        // there at once, without looking again.
        val list = raw.sortedWith(compareBy<Raw>({ wanted.indexOf(it.code).let { i -> if (i < 0) 99 else i } }, { it.index }))
        val counts = HashMap<String, Int>()
        val out = ArrayList<OnlineSub>()
        var others = 0
        for (r in list) {
            val n = (counts[r.code] ?: 0) + 1
            val mine = r.code in wanted
            if (n > (if (mine) MAX_PER_LANGUAGE else MAX_PER_OTHER)) continue
            if (!mine && others >= MAX_OTHERS) continue
            counts[r.code] = n
            if (!mine) others++
            out += OnlineSub(r.id, r.url, r.code, r.name, n)
        }
        return out
    }

    private const val MAX_PER_LANGUAGE = 8
    private const val MAX_PER_OTHER = 4
    private const val MAX_OTHERS = 60

    // ---------------- asking ----------------

    class Result(
        val query: Query,
        val candidates: List<TitleMatch>,
        val match: TitleMatch?,
        val subtitles: List<OnlineSub>,
    )

    private fun get(url: String): String {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("User-Agent", "eTV")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = c.responseCode
            if (code !in 200..299) throw java.io.IOException("the subtitle service answered $code")
            return c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            c.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** The films and series called [q] (series first for an episode). Network: not on the main thread. */
    fun findTitles(q: Query): List<TitleMatch> {
        if (q.name.isBlank()) return emptyList()
        val types = if (q.isEpisode) listOf("series", "movie") else listOf("movie", "series")
        val out = ArrayList<TitleMatch>()
        for (type in types) {
            try {
                out += parseTitles(get("$CINEMETA/catalog/$type/top/search=${enc(q.name)}.json"), type)
            } catch (e: Exception) {
                if (type == types.first()) throw e
            }
        }
        return out.distinctBy { it.id }
    }

    /** The subtitles for [match] (an episode's when [q] has one). Network: not on the main thread. */
    fun findSubtitles(match: TitleMatch, q: Query, preferred: List<String>): List<OnlineSub> {
        val path = if (match.type == "series" && q.episode != null) {
            "series/${match.id}:${q.season ?: 1}:${q.episode}"
        } else {
            "${if (match.type == "series") "series" else "movie"}/${match.id}"
        }
        return parseSubtitles(get("$SUBTITLES/subtitles/$path.json"), preferred)
    }

    /** The whole search: the name → the likeliest title → its subtitles. */
    fun search(q: Query, preferred: List<String>, chosen: TitleMatch? = null): Result {
        val candidates = if (chosen != null) listOf(chosen) else findTitles(q)
        val match = chosen ?: bestMatch(q, candidates)
        val subs = match?.let { findSubtitles(it, q, preferred) } ?: emptyList()
        return Result(q, candidates.take(8), match, subs)
    }
}
