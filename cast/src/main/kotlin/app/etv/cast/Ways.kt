package app.etv.cast

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * The ways a film can play on this TV. A phone always sends to eTV (one queue, one remote, one
 * "what's playing"), and says which way each film should play:
 *
 * - **eTV** ([ETV]): eTV's own player, with the website's headers. Plays the most sites.
 * - **Chromecast** ([CHROMECAST]): the TV's Chromecast built-in (Google's player). eTV hands it the
 *   link the way a phone would ([LocalCast]), and follows it, so the queue carries on afterwards.
 * - **AirPlay** ([AIRPLAY]): eTV's AirPlay receiver plays it, as if an iPhone had AirPlayed the link
 *   ([AirPlayLink]); it tells eTV when it ends, and the queue carries on.
 */
object Ways {
    const val ETV = "etv"
    const val CHROMECAST = "chromecast"
    const val AIRPLAY = "airplay"

    val all = listOf(ETV, CHROMECAST, AIRPLAY)

    fun normalize(way: String?): String = when (way?.trim()?.lowercase()) {
        CHROMECAST, "cast", "googlecast" -> CHROMECAST
        AIRPLAY, "apple" -> AIRPLAY
        else -> ETV
    }

    fun label(way: String): String = when (way) {
        CHROMECAST -> "Chromecast"
        AIRPLAY -> "AirPlay"
        else -> "eTV"
    }

    /** The TV's address on the home network (IPv4). */
    /**
     * Every address the TV has on its networks (Wi-Fi and cable, IPv4 and IPv6, without the "%wlan0"
     * scope; IPv6 as Java writes it: "fe80:0:0:0:1a2b:..."): what its Chromecast and its AirPlay may
     * be found under, so Castify knows they're this same TV.
     */
    fun allAddresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filter { !it.isLoopbackAddress }
            .mapNotNull { it.hostAddress?.substringBefore('%')?.lowercase() }
            .distinct()
    } catch (_: Exception) {
        emptyList()
    }

    fun ownAddress(): String? = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .sortedBy { if (it.name.startsWith("eth") || it.name.startsWith("wlan")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    } catch (_: Exception) {
        null
    }
}

/** How another player on the TV is doing (see [OtherPlayer]). */
data class OtherState(
    val active: Boolean = false,
    val loading: Boolean = true,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
)

/** A player on this TV other than eTV's own, that eTV hands a film to (Chromecast, AirPlay). */
interface OtherPlayer {
    val way: String

    /** This TV has it, and it's on (cheap; checked again now and then). */
    fun available(): Boolean

    /** Plays [req] from [startMs]; [listener] hears how it goes, on the main thread. */
    fun play(req: CastRequest, startMs: Long, listener: Listener)

    fun resume()
    fun pause()
    fun toggle()
    fun seekTo(ms: Long)
    fun seekBy(ms: Long)

    /** Stops it, and its screen closes. [quietly]: eTV is about to play something else (no "ended"). */
    fun stop(quietly: Boolean = true)

    val state: OtherState

    interface Listener {
        fun changed()

        /** It ended by itself ([finished]), failed ([error]), or was stopped on the TV (neither). */
        fun ended(finished: Boolean, error: String?)
    }
}

/**
 * The TV's own Chromecast built-in, as eTV's Chromecast way: eTV talks to it like a phone does (Cast
 * V2: TLS to port 8009, small protobuf packets with JSON inside), has Google's Default Media Receiver
 * play the link, and stays connected while it plays to follow it and to know when it ends.
 */
class LocalCast(private val main: Handler) : OtherPlayer {
    override val way = Ways.CHROMECAST

    @Volatile private var host: String? = null
    @Volatile private var checkedAt = 0L
    @Volatile private var checking = false
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "eTV-chromecast-timer").apply { isDaemon = true } }
    @Volatile private var session: Session? = null

    /** The name phones show for the TV's Chromecast ("Living room TV"), and its id (Bonjour "id"). */
    @Volatile var friendlyName: String? = null
        private set
    @Volatile var castId: String? = null
        private set

    override fun available(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!checking && (checkedAt == 0L || now - checkedAt > (if (host == null) 30_000L else 300_000L))) {
            checking = true
            checkedAt = now
            Thread({
                host = probe()
                host?.let { about(it) }
                checking = false
            }, "eTV-chromecast-probe").apply { isDaemon = true }.start()
        }
        return host != null
    }

    /** What the Chromecast calls itself (its setup page on port 8008), best effort. */
    private fun about(h: String) {
        try {
            val c = java.net.URL("http://$h:8008/setup/eureka_info?params=name,device_info").openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 1_500
            c.readTimeout = 2_000
            val text = c.inputStream.bufferedReader().use { it.readText() }
            c.disconnect()
            val j = JSONObject(text)
            j.optString("name").takeIf { it.isNotBlank() }?.let { friendlyName = it }
            j.optString("ssdp_udn").takeIf { it.isNotBlank() }?.let { castId = it.replace("-", "").lowercase() }
        } catch (_: Exception) {
        }
    }

    /** The address the TV's Chromecast built-in answers on (its own LAN address, or the loopback). */
    private fun probe(): String? {
        for (h in listOfNotNull(Ways.ownAddress(), "127.0.0.1")) {
            try {
                Socket().use { it.connect(InetSocketAddress(h, PORT), 600) }
                return h
            } catch (_: Exception) {
            }
        }
        return null
    }

    override val state: OtherState get() = session?.state() ?: OtherState()

    override fun play(req: CastRequest, startMs: Long, listener: OtherPlayer.Listener) {
        session?.close(stopApp = false)
        val s = Session(req, startMs, listener)
        session = s
        s.start()
    }

    override fun resume() = media("PLAY")
    override fun pause() = media("PAUSE")
    override fun toggle() = session?.let { media(if (it.playing) "PAUSE" else "PLAY") } ?: Unit
    override fun seekTo(ms: Long) = media("SEEK", (ms.coerceAtLeast(0)) / 1000.0)
    override fun seekBy(ms: Long) = session?.let { seekTo(it.positionNow() + ms) } ?: Unit

    override fun stop(quietly: Boolean) {
        val s = session ?: return
        session = null
        s.close(stopApp = true)
    }

    private fun media(type: String, seconds: Double? = null) {
        val s = session ?: return
        timer.execute { s.media(type, seconds) }
    }

    private inner class Session(
        private val req: CastRequest,
        private val startMs: Long,
        private val listener: OtherPlayer.Listener,
    ) : Thread("eTV-chromecast") {
        @Volatile private var closed = false
        @Volatile private var out: OutputStream? = null
        @Volatile private var socket: SSLSocket? = null
        @Volatile private var transport: String? = null
        @Volatile private var appSession: String? = null
        @Volatile private var mediaSession = 0
        @Volatile private var loadId = 0
        @Volatile private var nextId = 1
        @Volatile private var sawMedia = false
        @Volatile var playing = false
        @Volatile private var loading = true
        @Volatile private var position = startMs
        @Volatile private var positionAt = SystemClock.elapsedRealtime()
        @Volatile private var duration = 0L
        private var ticks: ScheduledFuture<*>? = null
        private val lock = Any()

        init {
            isDaemon = true
        }

        fun positionNow(): Long =
            if (playing) position + (SystemClock.elapsedRealtime() - positionAt) else position

        fun state() = OtherState(active = !closed, loading = loading, playing = playing, positionMs = positionNow(), durationMs = duration)

        override fun run() {
            try {
                val h = host ?: probe()?.also { host = it } ?: throw IllegalStateException("no Chromecast")
                val s = open(h)
                socket = s
                out = s.outputStream
                send(NS_CONNECTION, RECEIVER, JSONObject().put("type", "CONNECT"))
                send(NS_RECEIVER, RECEIVER, JSONObject().put("type", "LAUNCH").put("appId", DEFAULT_RECEIVER).put("requestId", take()))
                ticks = timer.scheduleWithFixedDelay({
                    if (closed) return@scheduleWithFixedDelay
                    send(NS_HEARTBEAT, RECEIVER, JSONObject().put("type", "PING"))
                    transport?.let { t -> if (mediaSession != 0) send(NS_MEDIA, t, JSONObject().put("type", "GET_STATUS").put("requestId", take())) }
                }, 5, 5, TimeUnit.SECONDS)
                val input = DataInputStream(s.inputStream.buffered())
                while (!closed) {
                    val n = input.readInt()
                    if (n <= 0 || n > 1_000_000) throw IllegalStateException("bad packet")
                    val buf = ByteArray(n)
                    input.readFully(buf)
                    handle(CastV2.decode(buf))
                }
            } catch (e: Exception) {
                if (!closed) {
                    Log.w(TAG, "Chromecast session ended", e)
                    end(false, if (sawMedia) null else "The TV's Chromecast didn't answer.")
                }
            } finally {
                ticks?.cancel(false)
                try { socket?.close() } catch (_: Exception) {}
            }
        }

        private fun take(): Int = synchronized(lock) { ++nextId }

        private fun handle(f: Map<Int, String>) {
            val ns = f[4] ?: return
            val source = f[2] ?: ""
            val json = try { JSONObject(f[6] ?: return) } catch (_: Exception) { return }
            val type = json.optString("type")
            when {
                ns == NS_HEARTBEAT && type == "PING" -> send(NS_HEARTBEAT, source, JSONObject().put("type", "PONG"))
                ns == NS_RECEIVER && type == "RECEIVER_STATUS" -> {
                    val app = app(json)
                    if (transport == null && app != null) {
                        val t = app.optString("transportId")
                        if (t.isEmpty()) return
                        transport = t
                        appSession = app.optString("sessionId")
                        send(NS_CONNECTION, t, JSONObject().put("type", "CONNECT"))
                        loadId = take()
                        send(NS_MEDIA, t, JSONObject()
                            .put("type", "LOAD").put("requestId", loadId).put("autoplay", true)
                            .put("currentTime", startMs / 1000.0)
                            .put("media", media()))
                    } else if (transport != null && app == null) {
                        // Another app took the Chromecast, or it was closed on the TV.
                        end(false, null)
                    }
                }
                ns == NS_RECEIVER && type == "LAUNCH_ERROR" -> end(false, "The TV's Chromecast couldn't start its player.")
                ns == NS_CONNECTION && type == "CLOSE" && source == transport -> end(false, null)
                ns == NS_MEDIA && type == "MEDIA_STATUS" -> mediaStatus(json)
                ns == NS_MEDIA && type in setOf("LOAD_FAILED", "LOAD_CANCELLED", "INVALID_REQUEST") ->
                    end(false, "The Chromecast couldn't play this link: it gets the link without the website's headers. Try the eTV way.")
            }
        }

        private fun mediaStatus(json: JSONObject) {
            val list = json.optJSONArray("status") ?: JSONArray()
            val s = list.optJSONObject(0)
            if (s == null) {
                if (sawMedia) end(false, null)
                return
            }
            mediaSession = s.optInt("mediaSessionId", mediaSession)
            val state = s.optString("playerState")
            s.optJSONObject("media")?.optDouble("duration", 0.0)?.takeIf { it > 0 && !it.isInfinite() }?.let { duration = (it * 1000).toLong() }
            if (s.has("currentTime")) {
                position = (s.optDouble("currentTime", 0.0) * 1000).toLong()
                positionAt = SystemClock.elapsedRealtime()
            }
            if (state == "IDLE") {
                when (s.optString("idleReason")) {
                    "FINISHED" -> end(true, null)
                    "ERROR" -> end(false, "The Chromecast couldn't play this link. Try the eTV way.")
                    "CANCELLED", "INTERRUPTED" -> if (sawMedia) end(false, null)
                }
                return
            }
            sawMedia = true
            playing = state == "PLAYING"
            loading = state == "BUFFERING" || state == "LOADING"
            main.post { if (!closed) listener.changed() }
        }

        private fun media(): JSONObject {
            val mime = req.mime
            val type = when {
                mime == null -> "video/mp4"
                mime.contains("mpegurl", ignoreCase = true) -> "application/x-mpegURL"
                else -> mime
            }
            return JSONObject()
                .put("contentId", req.url).put("contentUrl", req.url)
                .put("streamType", "BUFFERED")
                .put("contentType", type)
                .put("metadata", JSONObject().put("metadataType", 0).put("title", req.title.ifEmpty { req.site })
                    .apply { req.poster?.let { put("images", JSONArray().put(JSONObject().put("url", it))) } })
        }

        fun media(type: String, seconds: Double?) {
            val t = transport ?: return
            if (mediaSession == 0) return
            val o = JSONObject().put("type", type).put("mediaSessionId", mediaSession).put("requestId", take())
            seconds?.let { o.put("currentTime", it) }
            if (type == "PAUSE") playing = false
            if (type == "SEEK") {
                position = ((seconds ?: 0.0) * 1000).toLong()
                positionAt = SystemClock.elapsedRealtime()
            }
            send(NS_MEDIA, t, o)
        }

        fun close(stopApp: Boolean) {
            if (closed) return
            closed = true
            timer.execute {
                if (stopApp) {
                    transport?.let { t -> if (mediaSession != 0) send(NS_MEDIA, t, JSONObject().put("type", "STOP").put("mediaSessionId", mediaSession).put("requestId", take())) }
                    appSession?.let { send(NS_RECEIVER, RECEIVER, JSONObject().put("type", "STOP").put("sessionId", it).put("requestId", take())) }
                }
                ticks?.cancel(false)
                try { socket?.close() } catch (_: Exception) {}
            }
        }

        private fun end(finished: Boolean, error: String?) {
            if (closed) return
            closed = true
            playing = false
            ticks?.cancel(false)
            try { socket?.close() } catch (_: Exception) {}
            if (session === this) session = null
            main.post { listener.ended(finished, error) }
        }

        private fun send(namespace: String, to: String, json: JSONObject) {
            val o = out ?: return
            try {
                synchronized(lock) {
                    o.write(CastV2.frame(SENDER, to, namespace, json.toString()))
                    o.flush()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun app(json: JSONObject): JSONObject? {
        val apps = json.optJSONObject("status")?.optJSONArray("applications") ?: return null
        for (i in 0 until apps.length()) {
            val a = apps.optJSONObject(i) ?: continue
            if (a.optString("appId") == DEFAULT_RECEIVER) return a
        }
        return null
    }

    private fun open(h: String): SSLSocket {
        // The Chromecast's certificate is its own (no authority signs it), and this is the TV itself.
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        val ctx = SSLContext.getInstance("TLS").apply { init(null, trustAll, SecureRandom()) }
        val plain = Socket()
        plain.connect(InetSocketAddress(h, PORT), 4_000)
        val s = ctx.socketFactory.createSocket(plain, h, PORT, true) as SSLSocket
        s.startHandshake()
        return s
    }

    companion object {
        private const val TAG = "eTV-chromecast"
        const val PORT = 8009
        const val DEFAULT_RECEIVER = "CC1AD845"
        private const val SENDER = "sender-etv"
        private const val RECEIVER = "receiver-0"
        const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
        const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
        const val NS_MEDIA = "urn:x-cast:com.google.cast.media"
    }
}

/** Cast V2's packets: a 4-byte length, then a CastMessage (protobuf) with the JSON inside. */
object CastV2 {
    fun frame(source: String, destination: String, namespace: String, payload: String): ByteArray {
        val m = ByteArrayOutputStream()
        m.write(0x08); m.write(0x00) // protocol_version: CASTV2_1_0
        field(m, 2, source)
        field(m, 3, destination)
        field(m, 4, namespace)
        m.write(0x28); m.write(0x00) // payload_type: STRING
        field(m, 6, payload)
        val body = m.toByteArray()
        val n = body.size
        return byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()) + body
    }

    private fun field(m: ByteArrayOutputStream, number: Int, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        varint(m, (number shl 3) or 2)
        varint(m, bytes.size)
        m.write(bytes)
    }

    private fun varint(m: ByteArrayOutputStream, value: Int) {
        var v = value
        while (v and 0x7F.inv() != 0) {
            m.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        m.write(v)
    }

    /** The string fields of a CastMessage (2 source, 3 destination, 4 namespace, 6 payload). */
    fun decode(b: ByteArray): Map<Int, String> {
        val out = HashMap<Int, String>()
        var i = 0
        fun varint(): Long? {
            var result = 0L
            var shift = 0
            while (i < b.size) {
                val x = b[i++].toInt() and 0xFF
                result = result or ((x and 0x7F).toLong() shl shift)
                if (x and 0x80 == 0) return result
                shift += 7
                if (shift > 63) return null
            }
            return null
        }
        while (i < b.size) {
            val key = varint() ?: break
            val number = (key ushr 3).toInt()
            when ((key and 7).toInt()) {
                0 -> varint()
                2 -> {
                    val len = varint()?.toInt() ?: return out
                    if (len < 0 || i + len > b.size) return out
                    out[number] = String(b, i, len, Charsets.UTF_8)
                    i += len
                }
                5 -> i += 4
                1 -> i += 8
                else -> return out
            }
        }
        return out
    }
}

/**
 * eTV's AirPlay receiver (another process of this app), as eTV's AirPlay way: eTV hands it the link
 * as an iPhone would, and it reports how it plays and when it ends (a broadcast inside the app).
 */
class AirPlayLink(private val ctx: Context, private val main: Handler) : OtherPlayer {
    override val way = Ways.AIRPLAY

    @Volatile private var token = 0L
    private var listener: OtherPlayer.Listener? = null
    @Volatile private var st = OtherState()
    @Volatile private var positionAt = SystemClock.elapsedRealtime()
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            i ?: return
            if (i.getLongExtra(EXTRA_TOKEN, -1L) != token || token == 0L) return
            if (i.getBooleanExtra(EXTRA_ENDED, false)) {
                val l = listener
                token = 0L
                listener = null
                st = OtherState()
                l?.ended(i.getBooleanExtra(EXTRA_FINISHED, false), i.getStringExtra(EXTRA_ERROR))
                return
            }
            st = OtherState(
                active = true,
                loading = i.getBooleanExtra(EXTRA_BUFFERING, false),
                playing = i.getBooleanExtra(EXTRA_PLAYING, false),
                positionMs = i.getLongExtra(EXTRA_POSITION, 0L),
                durationMs = i.getLongExtra(EXTRA_DURATION, 0L),
            )
            positionAt = SystemClock.elapsedRealtime()
            listener?.changed()
        }
    }

    private fun register() {
        if (registered) return
        registered = true
        val filter = IntentFilter(ACTION_STATE)
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(receiver, filter, null, main, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            ctx.registerReceiver(receiver, filter, null, main)
        }
    }

    /** The AirPlay receiver's process runs (it's on in Customise → AirPlay). */
    override fun available(): Boolean {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return false
        val name = ctx.packageName + ":airplay"
        return try {
            am.runningAppProcesses?.any { it.processName == name } == true
        } catch (_: Exception) {
            false
        }
    }

    override val state: OtherState
        get() = st.let { if (it.playing) it.copy(positionMs = it.positionMs + (SystemClock.elapsedRealtime() - positionAt)) else it }

    override fun play(req: CastRequest, startMs: Long, listener: OtherPlayer.Listener) {
        register()
        token = SystemClock.elapsedRealtime().coerceAtLeast(1L)
        this.listener = listener
        st = OtherState(active = true, loading = true, positionMs = startMs)
        send("play") {
            putExtra(EXTRA_LOCATION, req.url)
            putExtra(EXTRA_START, startMs / 1000f)
            putExtra(EXTRA_TITLE, req.title.ifEmpty { req.site })
        }
    }

    override fun resume() = send("resume")
    override fun pause() = send("pause")
    override fun toggle() = send("toggle")
    override fun seekTo(ms: Long) = send("seek") { putExtra(EXTRA_VALUE, ms) }
    override fun seekBy(ms: Long) = send("seekBy") { putExtra(EXTRA_VALUE, ms) }

    override fun stop(quietly: Boolean) {
        if (token == 0L) return
        send("stop")
        token = 0L
        listener = null
        st = OtherState()
    }

    private fun send(op: String, extras: Intent.() -> Unit = {}) {
        val i = Intent(ACTION_LINK)
            .setClassName(ctx.packageName, SERVICE)
            .putExtra(EXTRA_OP, op)
            .putExtra(EXTRA_TOKEN, token)
            .apply(extras)
        try {
            ctx.startService(i)
        } catch (e: Exception) {
            Log.w("eTV-airplay-link", "couldn't reach the AirPlay receiver", e)
            if (op == "play") main.post { listener?.ended(false, "AirPlay is off on this TV (Customise → AirPlay).") }
        }
    }

    companion object {
        const val SERVICE = "com.flymop.airplaytv.service.AirPlayService"
        const val ACTION_LINK = "com.flymop.airplaytv.LINK"
        const val ACTION_STATE = "com.flymop.airplaytv.LINK_STATE"
        const val EXTRA_OP = "op"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_LOCATION = "location"
        const val EXTRA_START = "start"
        const val EXTRA_TITLE = "title"
        const val EXTRA_VALUE = "value"
        const val EXTRA_ENDED = "ended"
        const val EXTRA_FINISHED = "finished"
        const val EXTRA_ERROR = "error"
        const val EXTRA_PLAYING = "playing"
        const val EXTRA_BUFFERING = "buffering"
        const val EXTRA_POSITION = "position"
        const val EXTRA_DURATION = "duration"
    }
}
