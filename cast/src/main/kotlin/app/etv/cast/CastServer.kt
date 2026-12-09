package app.etv.cast

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * A very small web server on the home network: just enough HTTP for a phone to hand the TV a link
 * (no libraries, like the rest of eTV). One short request per connection, JSON in and out, and the
 * CORS headers a web page or a Safari extension needs to talk to it.
 */
class CastServer(private val handle: (Request) -> Response) {

    class Request(val method: String, val path: String, val query: String, val headers: Map<String, String>, val body: String)

    class Response(val status: Int, val body: String, val type: String = "application/json; charset=utf-8")

    private var server: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "eTV-cast-http-${counter.incrementAndGet()}").apply { isDaemon = true }
    }
    private val counter = AtomicInteger()

    @Volatile var port = 0
        private set

    /** Listens on [preferred] (or any free port if that's taken). Returns the port, or 0. */
    fun start(preferred: Int): Int {
        if (server != null) return port
        val s = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(preferred), 16)
            }
        } catch (e: Exception) {
            Log.w(TAG, "port $preferred busy, using another", e)
            try {
                ServerSocket(0, 16)
            } catch (e2: Exception) {
                Log.e(TAG, "can't listen", e2)
                return 0
            }
        }
        server = s
        port = s.localPort
        Thread({ acceptLoop(s) }, "eTV-cast-accept").apply { isDaemon = true }.start()
        return port
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        server = null
        port = 0
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val c = try {
                s.accept()
            } catch (_: SocketException) {
                break
            } catch (e: Exception) {
                Log.w(TAG, "accept", e)
                continue
            }
            try {
                pool.execute { serve(c) }
            } catch (_: Exception) {
                try { c.close() } catch (_: Exception) {}
            }
        }
    }

    private fun serve(c: Socket) {
        c.use { sock ->
            try {
                sock.soTimeout = 10_000
                sock.tcpNoDelay = true
                val input = BufferedInputStream(sock.getInputStream())
                val out = sock.getOutputStream()
                val req = try {
                    read(input) ?: return
                } catch (e: TooLarge) {
                    // Answer anyway: a phone that hears nothing can't tell you what went wrong.
                    write(out, Response(413, error("That's too big for the TV (${e.size / 1024} KB; it takes up to ${MAX_BODY / 1024 / 1024} MB).")))
                    return
                }
                val res = if (req.method == "OPTIONS") {
                    Response(204, "")
                } else {
                    try {
                        handle(req)
                    } catch (e: IllegalArgumentException) {
                        Response(400, error(e.message ?: "Bad request"))
                    } catch (e: org.json.JSONException) {
                        Response(400, error("The body isn't valid JSON"))
                    } catch (e: Exception) {
                        Log.w(TAG, "handler", e)
                        Response(500, error(e.message ?: e.javaClass.simpleName))
                    }
                }
                write(out, res)
            } catch (_: Exception) {
                // The phone went away mid-request: nothing to answer.
            }
        }
    }

    private fun read(input: InputStream): Request? {
        val head = readHead(input) ?: return null
        val lines = head.split("\r\n")
        val first = lines.firstOrNull()?.split(' ') ?: return null
        if (first.size < 2) return null
        val method = first[0].uppercase(Locale.ROOT)
        val target = first[1]
        val headers = HashMap<String, String>()
        for (l in lines.drop(1)) {
            val i = l.indexOf(':')
            if (i > 0) headers[l.substring(0, i).trim().lowercase(Locale.ROOT)] = l.substring(i + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len > MAX_BODY) throw TooLarge(len)
        val body = ByteArray(len)
        var got = 0
        while (got < len) {
            val n = input.read(body, got, len - got)
            if (n < 0) break
            got += n
        }
        return Request(
            method = method,
            path = target.substringBefore('?').trimEnd('/').ifEmpty { "/" },
            query = target.substringAfter('?', ""),
            headers = headers,
            body = String(body, 0, got, Charsets.UTF_8),
        )
    }

    /** Reads up to the blank line after the headers. */
    private fun readHead(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
            if (buf.size() > MAX_HEAD) return null
        }
        return String(buf.toByteArray(), Charsets.ISO_8859_1).trimEnd()
    }

    private fun write(out: OutputStream, res: Response) {
        val body = res.body.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 ").append(res.status).append(' ').append(reason(res.status)).append("\r\n")
            if (body.isNotEmpty()) append("Content-Type: ").append(res.type).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            // A web page or an extension may talk to the TV straight from Safari.
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type\r\n")
            append("Access-Control-Allow-Private-Network: true\r\n")
            append("Access-Control-Max-Age: 600\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun reason(code: Int) = when (code) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        503 -> "Service Unavailable"
        else -> "Error"
    }

    private class TooLarge(val size: Int) : Exception()

    companion object {
        private const val TAG = "eTV-cast"
        private const val MAX_HEAD = 16 * 1024
        // Subtitle files come as base64 (a big ASS file can be a few MB).
        private const val MAX_BODY = 8 * 1024 * 1024

        fun error(message: String): String = org.json.JSONObject().put("ok", false).put("error", message).toString()
    }
}
