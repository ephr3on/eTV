package app.etv.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Finding subtitles online: reading a website's title, choosing the film, and the answers. */
class SubtitleSearchTest {

    private fun q(t: String) = SubtitleSearch.parse(t)

    @Test
    fun readsTitlesAsWebsitesWriteThem() {
        assertEquals(SubtitleSearch.Query("Inception", "2010", null, null), q("Inception (2010)"))
        assertEquals(SubtitleSearch.Query("The Dark Knight", "2008", null, null), q("Watch The Dark Knight 2008 Online Free HD - Site"))
        assertEquals(SubtitleSearch.Query("Breaking Bad", null, 2, 5), q("Breaking Bad S02E05"))
        assertEquals(SubtitleSearch.Query("Dark", null, 1, 3), q("Dark 1x03 | Netflix"))
        assertEquals(SubtitleSearch.Query("Spider-Man", "2002", null, null), q("Spider-Man (2002) - MySite"))
        // Arabic film websites.
        assertEquals(SubtitleSearch.Query("Inception", "2010", null, null), q("مشاهدة فيلم Inception 2010 مترجم اون لاين"))
        assertEquals(SubtitleSearch.Query("Breaking Bad", null, 2, 5), q("مسلسل Breaking Bad الموسم الثاني الحلقة 5 مترجمة"))
        assertEquals(SubtitleSearch.Query("Prison Break", null, 3, 12), q("مسلسل Prison Break الموسم 3 الحلقة 12"))
        // An episode without a season is season 1.
        assertEquals(SubtitleSearch.Query("Squid Game", null, 1, 4), q("Squid Game Episode 4"))
        // A film called by its year.
        assertEquals("2012", q("2012").name)
    }

    @Test
    fun leavesTheWebsitesNameOut() {
        assertEquals("fmovies", SubtitleSearch.siteWord("ww7-fmovies.com"))
        assertEquals("Inception", SubtitleSearch.parse("FMovies | Watch Inception 2010 Online", "ww7-fmovies.com").name)
        assertEquals("Inception", SubtitleSearch.parse("Inception 2010 - Shahid4u", "shahid4u.here").name)
        // A title that's only the website's name: the page's address says which film.
        assertEquals("", SubtitleSearch.parse("Shahid4u", "shahid4u.here").name)
        assertEquals("inception 2010", SubtitleSearch.fromPage("https://ww7-fmovies.com/movie/inception-2010-19xk3"))
        assertEquals("godzilla minus zero", SubtitleSearch.fromPage("https://streamimdb.ru/movie/9chko-godzilla-minus-zero"))
        assertEquals(
            SubtitleSearch.Query("Godzilla Minus Zero", "2026", null, null),
            SubtitleSearch.queryFor("Watch Godzilla Minus Zero (2026) Online Free | StreamIMDB", null, "streamimdb.ru"),
        )
        assertEquals(
            SubtitleSearch.Query("inception", "2010", null, null),
            SubtitleSearch.queryFor("FMovies", "https://ww7-fmovies.com/movie/inception-2010-19xk3", "ww7-fmovies.com"),
        )
        assertEquals(
            SubtitleSearch.Query("breaking bad", null, 2, 5),
            SubtitleSearch.queryFor("مشاهدة الحلقة 5", "https://shahid4u.here/episode/مسلسل-breaking-bad-الموسم-2-الحلقة-5-مترجمة", "shahid4u.here"),
        )
        // The title wins when it has a name.
        assertEquals("Dune", SubtitleSearch.queryFor("Dune (2021)", "https://x.com/watch/12345", "x.com").name)
    }

    @Test
    fun choosesTheLikeliestTitle() {
        val found = listOf(
            TitleMatch("tt1", "Inception: The Cobol Job", "2010", "movie", null),
            TitleMatch("tt2", "Inception", "2010", "movie", null),
            TitleMatch("tt3", "Inception", "2014", "series", null),
        )
        assertEquals("tt2", SubtitleSearch.bestMatch(q("Inception 2010"), found)?.id)
        // An episode: the series.
        assertEquals("tt3", SubtitleSearch.bestMatch(q("Inception S01E01"), found)?.id)
        assertNull(SubtitleSearch.bestMatch(q("x"), emptyList()))
    }

    @Test
    fun readsCinemeta() {
        val json = """{"metas":[{"id":"tt1375666","imdb_id":"tt1375666","type":"movie","name":"Inception","releaseInfo":"2010","poster":"https://p/1.jpg"},
            {"id":"kitsu:1","type":"movie","name":"Not IMDb"},{"id":"tt0903747","type":"series","name":"Breaking Bad","releaseInfo":"2008–2013"}]}"""
        val t = SubtitleSearch.parseTitles(json, "movie")
        assertEquals(2, t.size)
        assertEquals(TitleMatch("tt1375666", "Inception", "2010", "movie", "https://p/1.jpg"), t[0])
        assertEquals("2008", t[1].year)
        assertEquals("series", t[1].type)
    }

    @Test
    fun readsSubtitlesInTheChosenLanguagesFirst() {
        val json = """{"subtitles":[
            {"id":"1","url":"https://s/1","lang":"eng"},
            {"id":"2","url":"https://s/2","lang":"fre"},
            {"id":"3","url":"https://s/3","lang":"ara"},
            {"id":"4","url":"https://s/4","lang":"eng"},
            {"id":"5","url":"https://s/5","lang":"ara"},
            {"id":"6","url":"https://s/1","lang":"eng"}
        ]}"""
        val s = SubtitleSearch.parseSubtitles(json, listOf("ar", "en"))
        // Yours first, in your order; then the others (a language added later is there at once).
        assertEquals(listOf("Arabic 1", "Arabic 2", "English 1", "English 2", "French 1"), s.map { it.label })
        assertEquals(listOf("3", "5", "1", "4", "2"), s.map { it.id })
        // None in the chosen languages: whatever there is.
        val other = SubtitleSearch.parseSubtitles(json, listOf("de"))
        assertTrue(other.isNotEmpty())
        assertEquals("English", SubtitleSearch.language("eng").second)
        assertEquals("pt" to "Portuguese (Brazil)", SubtitleSearch.language("pob"))
        assertEquals("ar" to "Arabic", SubtitleSearch.language("ar"))
    }
}
