package app.etv.cast

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL

/** The little web server a phone talks to: requests in, answers (with CORS) out. */
class CastServerTest {

    private var server: CastServer? = null

    @After
    fun stop() {
        server?.stop()
    }

    private fun start(handle: (CastServer.Request) -> CastServer.Response): Int {
        val s = CastServer(handle)
        server = s
        val port = s.start(0)
        assertTrue(port > 0)
        return port
    }

    @Test
    fun postsReachTheHandler() {
        var heard: CastServer.Request? = null
        val port = start { r ->
            heard = r
            CastServer.Response(200, """{"ok":true}""")
        }
        val body = """{"url":"https://cdn.example/a.m3u8","title":"تجربة"}"""
        val c = URL("http://127.0.0.1:$port/cast/?x=1").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body.toByteArray()) }
        assertEquals(200, c.responseCode)
        assertEquals("""{"ok":true}""", c.inputStream.bufferedReader().readText())
        assertEquals("*", c.getHeaderField("Access-Control-Allow-Origin"))
        assertEquals("POST", heard?.method)
        assertEquals("/cast", heard?.path)
        assertEquals("x=1", heard?.query)
        assertEquals("application/json", heard?.headers?.get("content-type"))
        // Arabic titles arrive intact.
        assertEquals(body, heard?.body)
    }

    @Test
    fun aWebPageMayAskFirst() {
        val port = start { CastServer.Response(500, "{}") }
        val o = URL("http://127.0.0.1:$port/cast").openConnection() as HttpURLConnection
        o.requestMethod = "OPTIONS"
        assertEquals(204, o.responseCode)
        assertTrue(o.getHeaderField("Access-Control-Allow-Methods").contains("POST"))
        assertEquals("true", o.getHeaderField("Access-Control-Allow-Private-Network"))
    }

    @Test
    fun getsAndOtherAnswers() {
        val port = start { r -> if (r.path == "/status") CastServer.Response(200, """{"state":"idle"}""") else CastServer.Response(404, "{}") }
        val g = URL("http://127.0.0.1:$port/status").openConnection() as HttpURLConnection
        assertEquals(200, g.responseCode)
        assertEquals("""{"state":"idle"}""", g.inputStream.bufferedReader().readText())
        val n = URL("http://127.0.0.1:$port/nope").openConnection() as HttpURLConnection
        assertEquals(404, n.responseCode)
    }

    @Test
    fun aHalfRequestDoesNotStopIt() {
        val port = start { CastServer.Response(200, "{}") }
        // Someone connects and says nothing useful, then goes away.
        Socket("127.0.0.1", port).use { it.getOutputStream().write("GARBAGE".toByteArray()) }
        val g = URL("http://127.0.0.1:$port/").openConnection() as HttpURLConnection
        assertEquals(200, g.responseCode)
    }
}
