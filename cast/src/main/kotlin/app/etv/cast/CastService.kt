package app.etv.cast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.MimeTypes
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * eTV Cast: always listening on the home network (like AirPlay), so a phone can hand the TV a film
 * at any time. The TV then plays it by itself: the phone isn't needed any more.
 *
 * - Found by name: Bonjour announces `_etvcast._tcp` (and it's always at port [PORT] too).
 * - `POST /cast` with a [CastRequest]: plays it (carrying on where you were, for a film you
 *   started before), and brings up eTV's player screen.
 * - `GET /status`, `POST /control` (play, pause, toggle, seek, seekBy, stop, subtitles, audio),
 *   `POST /stop`: for the phone's remote, when it's awake.
 * - The remote's media keys and Now playing on the home screen work through the media session.
 * - The athan pauses it (ACTION_HOLD) and it carries on afterwards (ACTION_RELEASE), like AirPlay.
 *
 * Runs in a process of its own (":cast", with eTV's player screen), apart from the home screen.
 */
class CastService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    lateinit var player: CastPlayer
        private set
    private lateinit var resume: ResumeStore
    private val server = CastServer(::handle)
    private var session: MediaSessionCompat? = null
    private var nsd: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var name = "eTV"
    private var foreground = false
    private var lastSaveAt = 0L
    private var poster: Bitmap? = null
    private var posterSeq = -1L

    /** eTV's player screen is on the TV now (it says so itself). */
    @Volatile var screenVisible = false

    // The athan: like AirPlay, quiet while it plays, and carrying on afterwards.
    @Volatile var athan = false
        private set
    @Volatile var held = false
        private set
    private var heldPlaying = false
    private var showAfterAthan = false

    // ---------------- set up ----------------

    override fun onCreate() {
        super.onCreate()
        instance = this
        player = CastPlayer(this)
        resume = ResumeStore(this)
        createChannel()
        name = prefs().getString(KEY_NAME, null) ?: "eTV"

        session = MediaSessionCompat(this, SESSION_TAG).apply {
            setSessionActivity(screenIntent())
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = player.play()
                override fun onPause() = player.pause()
                override fun onStop() = stopCast()
                override fun onSeekTo(pos: Long) = player.seekTo(pos)
                override fun onFastForward() = player.seekBy(SEEK_MS)
                override fun onRewind() = player.seekBy(-SEEK_MS)
                // Now playing's previous / next: half a minute back / on.
                override fun onSkipToNext() = player.seekBy(SKIP_MS)
                override fun onSkipToPrevious() = player.seekBy(-SKIP_MS)
            })
        }
        player.onChange = ::onPlayerChange
        handler.postDelayed(saver, SAVE_EVERY_MS)

        val port = server.start(PORT)
        if (port > 0) {
            register()
            watchNetwork()
            writeStatus("ready\n$port\n$name")
        } else {
            writeStatus("error\nThe TV couldn't open a port for casting")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promote()
        when (intent?.action) {
            ACTION_HOLD -> holdForAthan(true, quiet = intent.getBooleanExtra(EXTRA_QUIET, true))
            ACTION_RELEASE -> holdForAthan(false, resume = intent.getBooleanExtra(EXTRA_RESUME, true))
            else -> intent?.getStringExtra(EXTRA_NAME)?.trim()?.takeIf { it.isNotEmpty() && it != name }?.let {
                // Renamed (Customise → AirPlay): announce the new name.
                name = it
                prefs().edit().putString(KEY_NAME, it).apply()
                unregister()
                register()
                if (server.port > 0) writeStatus("ready\n${server.port}\n$name")
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        savePosition()
        player.stop()
        session?.release()
        session = null
        unregister()
        unwatchNetwork()
        server.stop()
        File(filesDir, STATUS_FILE).delete()
        if (instance === this) instance = null
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---------------- playing ----------------

    /** A phone sent something to play (main thread). */
    fun startCast(req: CastRequest) {
        savePosition()
        val saved = if (req.startMs == null) resume.get(req.resumeKey) else null
        // Carrying on: a few seconds early, to find your place again.
        val start = req.startMs ?: saved?.let { (it - 3_000L).coerceAtLeast(0) } ?: 0L
        player.load(req, start, resumedFrom = if (saved != null) start else 0L, playWhenReady = !held)
        if (held) heldPlaying = true
        poster = null
        session?.isActive = true
        updateSession()
        loadPoster(req)
        if (athan) showAfterAthan = true else launchScreen()
    }

    /** Ends what's playing, remembering where it got to. */
    fun stopCast() {
        savePosition()
        player.stop()
        session?.isActive = false
        updateSession()
        updateNotification()
    }

    private fun savePosition() {
        val req = player.request ?: return
        val s = player.snapshot
        if (s.live) return
        if (s.state == CastPlayer.State.ENDED) {
            resume.clear(req.resumeKey)
            return
        }
        val pos = player.positionMs
        // Only once it really played: a link that never started shouldn't wipe a good place.
        if (s.state != CastPlayer.State.LOADING && pos > 0) resume.put(req.resumeKey, pos, player.durationMs)
    }

    private fun onPlayerChange() {
        val s = player.snapshot
        val now = SystemClock.elapsedRealtime()
        if (s.state == CastPlayer.State.PLAYING && now - lastSaveAt > SAVE_EVERY_MS) {
            lastSaveAt = now
            savePosition()
        }
        if (s.state == CastPlayer.State.PAUSED || s.state == CastPlayer.State.ERROR) savePosition()
        if (s.state == CastPlayer.State.ENDED) {
            player.request?.let { resume.clear(it.resumeKey) }
            // Finished with nobody watching the screen: tidy up after a moment.
            val seq = s.seq
            handler.postDelayed({
                if (player.snapshot.seq == seq && player.snapshot.state == CastPlayer.State.ENDED && !screenVisible) stopCast()
            }, 10_000L)
        }
        updateSession()
    }

    private val saver = object : Runnable {
        override fun run() {
            if (player.snapshot.state == CastPlayer.State.PLAYING) savePosition()
            handler.postDelayed(this, SAVE_EVERY_MS)
        }
    }

    // ---------------- the athan ----------------

    private fun holdForAthan(on: Boolean, quiet: Boolean = true, resume: Boolean = true) {
        if (on) {
            athan = true
            showAfterAthan = screenVisible && player.hasMedia
            if (quiet && !held) {
                held = true
                heldPlaying = player.playing
                if (heldPlaying) player.pause()
            }
            return
        }
        athan = false
        if (held) {
            held = false
            if (resume && heldPlaying) player.play()
            heldPlaying = false
        }
        if (showAfterAthan && player.hasMedia) launchScreen()
        showAfterAthan = false
    }

    // ---------------- the screen ----------------

    /** Brings up eTV's player screen (unless the athan is on: then afterwards). */
    fun launchScreen() {
        handler.post {
            if (athan) {
                showAfterAthan = true
                return@post
            }
            try {
                startActivity(
                    Intent(ACTION_SHOW).setPackage(packageName).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION,
                    ),
                )
            } catch (e: Exception) {
                Log.w(TAG, "can't open the player screen", e)
            }
        }
    }

    private fun screenIntent(): PendingIntent? {
        val i = Intent(ACTION_SHOW).setPackage(packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (packageManager.resolveActivity(i, 0) == null) return null
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        return PendingIntent.getActivity(this, 0, i, flags)
    }

    // ---------------- the media session ----------------

    private var lastMetaKey = ""

    private fun updateSession() {
        val ms = session ?: return
        val s = player.snapshot
        val req = player.request
        val state = when (s.state) {
            CastPlayer.State.PLAYING -> PlaybackStateCompat.STATE_PLAYING
            CastPlayer.State.PAUSED -> PlaybackStateCompat.STATE_PAUSED
            CastPlayer.State.LOADING, CastPlayer.State.BUFFERING -> PlaybackStateCompat.STATE_BUFFERING
            CastPlayer.State.ERROR -> PlaybackStateCompat.STATE_ERROR
            CastPlayer.State.ENDED, CastPlayer.State.IDLE -> PlaybackStateCompat.STATE_STOPPED
        }
        ms.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setState(state, s.positionMs, if (s.state == CastPlayer.State.PLAYING) 1f else 0f, SystemClock.elapsedRealtime())
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_STOP or
                        PlaybackStateCompat.ACTION_SEEK_TO or PlaybackStateCompat.ACTION_FAST_FORWARD or
                        PlaybackStateCompat.ACTION_REWIND or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS,
                )
                .apply { s.error?.let { setErrorMessage(PlaybackStateCompat.ERROR_CODE_APP_ERROR, it) } }
                .build(),
        )
        val key = "${s.seq}|${s.title}|${s.durationMs}|${poster != null}"
        if (req != null && key != lastMetaKey) {
            lastMetaKey = key
            val site = req.site.ifEmpty { "Cast" }
            ms.setMetadata(
                MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, req.title.ifEmpty { site })
                    // Never just "eTV": on older Android that's how Now playing knows the athan's session.
                    .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, site)
                    .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, s.durationMs)
                    .putString(META_KIND, "cast")
                    .apply { poster?.let { putBitmap(MediaMetadataCompat.METADATA_KEY_ART, it) } }
                    .build(),
            )
        }
        updateNotification()
    }

    /** The poster, for Now playing (small; fetched with the website's headers). */
    private fun loadPoster(req: CastRequest) {
        val url = req.poster ?: return
        val seq = player.snapshot.seq
        Thread({
            val bmp = try {
                val c = open(req, url, 8_000)
                val bytes = if (c.responseCode in 200..299) c.inputStream.use { readUpTo(it, 3 * 1024 * 1024) } else null
                c.disconnect()
                bytes?.let { decodeSmall(it, 512) }
            } catch (_: Exception) {
                null
            }
            if (bmp != null) handler.post {
                if (player.snapshot.seq == seq && posterSeq != seq) {
                    posterSeq = seq
                    poster = bmp
                    updateSession()
                }
            }
        }, "eTV-cast-poster").apply { isDaemon = true }.start()
    }

    private fun decodeSmall(bytes: ByteArray, max: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var sample = 1
        while (o.outWidth / (sample * 2) >= max || o.outHeight / (sample * 2) >= max) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    // ---------------- the web API ----------------

    private fun handle(r: CastServer.Request): CastServer.Response {
        return when (r.path) {
            "/", "/info" -> ok(
                JSONObject().put("ok", true).put("app", "eTV").put("name", name).put("api", 1)
                    .put("version", versionName()),
            )
            "/cast" -> {
                if (r.method != "POST") return CastServer.Response(405, CastServer.error("POST a JSON body to /cast"))
                val req = sniff(CastRequest.parse(r.body))
                onMain { startCast(req) }
                ok(status())
            }
            "/status" -> ok(status())
            "/control" -> {
                if (r.method != "POST") return CastServer.Response(405, CastServer.error("POST {\"action\": ...}"))
                val o = JSONObject(r.body.ifBlank { "{}" })
                val said = onMain { control(o) }
                ok(status().apply { if (!said.isNullOrEmpty()) put("message", said) })
            }
            "/stop" -> {
                onMain { stopCast() }
                ok(status())
            }
            else -> CastServer.Response(404, CastServer.error("Not here. Try POST /cast"))
        }
    }

    /** One control from the phone (main thread). Returns what to tell it, if anything. */
    private fun control(o: JSONObject): String? {
        val value = o.optDouble("value", 0.0)
        return when (o.optString("action").lowercase(Locale.ROOT)) {
            "play" -> { player.play(); null }
            "pause" -> { player.pause(); null }
            "toggle", "playpause" -> { player.toggle(); null }
            "seek" -> { player.seekTo((value * 1000).toLong()); null }
            "seekby", "skip" -> { player.seekBy((value * 1000).toLong()); null }
            "stop" -> { stopCast(); null }
            "subtitles" -> player.cycleSubtitles()
            "audio" -> player.cycleAudio()
            "show" -> { if (player.hasMedia) launchScreen(); null }
            else -> throw IllegalArgumentException("Unknown action. Use play, pause, toggle, seek, seekBy, stop, subtitles, audio")
        }
    }

    private fun status(): JSONObject {
        val s = player.snapshot
        return JSONObject()
            .put("ok", true)
            .put("state", s.state.name.lowercase(Locale.ROOT))
            .put("title", s.title)
            .put("site", s.site)
            .put("position", s.positionMs / 1000.0)
            .put("duration", s.durationMs / 1000.0)
            .put("live", s.live)
            .put("subtitle", s.subtitle)
            .apply {
                if (s.error != null) put("error", s.error)
                if (s.expired) put("expired", true)
                if (s.videoHeight > 0) put("quality", "${s.videoHeight}p")
            }
    }

    private fun ok(o: JSONObject) = CastServer.Response(200, o.toString())

    private fun <T> onMain(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var result: T? = null
        var error: Throwable? = null
        val done = CountDownLatch(1)
        handler.post {
            try {
                result = block()
            } catch (e: Throwable) {
                error = e
            } finally {
                done.countDown()
            }
        }
        done.await(3, TimeUnit.SECONDS)
        error?.let { throw it }
        return result
    }

    private fun versionName(): String = try {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (_: Exception) {
        ""
    }

    /**
     * Links without a telling ending (".../playlist?token=..."): one small look at what the server
     * sends, with the website's headers, so the player knows a stream from a file.
     */
    private fun sniff(req: CastRequest): CastRequest {
        if (req.mime != null) return req
        return try {
            val c = open(req, req.url, 8_000)
            c.setRequestProperty("Range", "bytes=0-2047")
            val code = c.responseCode
            val type = c.contentType.orEmpty().lowercase(Locale.ROOT)
            val head = if (code in 200..299) c.inputStream.use { readUpTo(it, 2048) } else null
            c.disconnect()
            val text = head?.let { String(it, Charsets.UTF_8) }?.trimStart('﻿', ' ', '\r', '\n', '\t').orEmpty()
            val mime = when {
                "mpegurl" in type || text.startsWith("#EXTM3U") -> MimeTypes.APPLICATION_M3U8
                "dash+xml" in type || text.contains("<MPD") -> MimeTypes.APPLICATION_MPD
                "video/mp4" in type -> MimeTypes.VIDEO_MP4
                "video/webm" in type -> MimeTypes.VIDEO_WEBM
                else -> null
            }
            if (mime != null) req.copy(mime = mime) else req
        } catch (e: Exception) {
            Log.i(TAG, "couldn't look at ${req.url}: $e")
            req
        }
    }

    private fun open(req: CastRequest, url: String, timeoutMs: Int): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", req.userAgent ?: CastPlayer.DEFAULT_UA)
            req.headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }

    private fun readUpTo(input: InputStream, max: Int): ByteArray {
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (buf.size() < max) {
            val n = input.read(chunk, 0, minOf(chunk.size, max - buf.size()))
            if (n < 0) break
            buf.write(chunk, 0, n)
        }
        return buf.toByteArray()
    }

    // ---------------- being found ----------------

    private fun register() {
        val listening = server.port
        if (listening <= 0) return
        try {
            val m = nsd ?: (getSystemService(Context.NSD_SERVICE) as NsdManager).also { nsd = it }
            val info = NsdServiceInfo().apply {
                serviceName = name
                serviceType = SERVICE_TYPE
                port = listening
                setAttribute("api", "1")
                setAttribute("path", "/cast")
            }
            val l = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(i: NsdServiceInfo) { Log.i(TAG, "announced as ${i.serviceName}") }
                override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) { Log.w(TAG, "announce failed: $code") }
                override fun onServiceUnregistered(i: NsdServiceInfo) = Unit
                override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) = Unit
            }
            nsdListener = l
            m.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            Log.w(TAG, "announce", e)
        }
    }

    private fun unregister() {
        val l = nsdListener ?: return
        nsdListener = null
        try { nsd?.unregisterService(l) } catch (_: Exception) {}
    }

    /** When the Wi-Fi comes back (or changes), announce again. */
    private fun watchNetwork() {
        if (Build.VERSION.SDK_INT < 24) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var first = true
            override fun onAvailable(network: Network) {
                if (first) {
                    first = false
                    return
                }
                handler.postDelayed({
                    unregister()
                    register()
                }, 1_500L)
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            netCallback = cb
        } catch (_: Exception) {
        }
    }

    private fun unwatchNetwork() {
        val cb = netCallback ?: return
        netCallback = null
        try {
            (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    /** "ready / port / name" or "error / why", for eTV's settings (another process). */
    private fun writeStatus(text: String) {
        try {
            File(filesDir, STATUS_FILE).writeText(text)
        } catch (_: Exception) {
        }
    }

    // ---------------- staying alive ----------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val ch = NotificationChannel(CHANNEL_ID, "Cast", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
    }

    private fun notification(): Notification {
        val s = player.snapshot
        val text = when (s.state) {
            CastPlayer.State.IDLE -> "Ready for videos from your phone"
            else -> s.title.ifEmpty { s.site }
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("eTV Cast")
            .setContentText(text)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .apply { screenIntent()?.let { setContentIntent(it) } }
            .build()
    }

    private var lastNotified = ""

    private fun updateNotification() {
        if (!foreground) return
        val s = player.snapshot
        val key = "${s.state == CastPlayer.State.IDLE}|${s.title}"
        if (key == lastNotified) return
        lastNotified = key
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification())
        } catch (_: Exception) {
        }
    }

    /** Every start request confirms the foreground (Android expects it after each request). */
    private fun promote() {
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification(),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
            )
            foreground = true
        } catch (e: Exception) {
            // Android refused from the background; eTV asks again when it's on screen.
            Log.w(TAG, "foreground", e)
        }
    }

    companion object {
        @Volatile var instance: CastService? = null
            private set

        private const val TAG = "eTV-cast"

        /** Always here unless something else took it (Bonjour says where, either way). */
        const val PORT = 7171
        const val SERVICE_TYPE = "_etvcast._tcp"

        /** Starts listening (and, with [EXTRA_NAME], the name to announce). */
        const val ACTION_START = "app.etv.cast.START"
        const val EXTRA_NAME = "name"
        /** The athan: pause and wait. With [EXTRA_QUIET] false the athan only covers the screen. */
        const val ACTION_HOLD = "app.etv.cast.HOLD"
        const val EXTRA_QUIET = "quiet"
        /** The athan is over: with [EXTRA_RESUME] what was playing carries on. */
        const val ACTION_RELEASE = "app.etv.cast.RELEASE"
        const val EXTRA_RESUME = "resume"
        /** eTV's player screen answers this. */
        const val ACTION_SHOW = "app.etv.cast.SHOW"

        /** The media session's tag (Now playing tells it apart from the athan's by this). */
        const val SESSION_TAG = "eTV Cast"
        /** In the session's metadata: "cast" (how Now playing knows it on Android before 11). */
        const val META_KIND = "etv.kind"

        const val STATUS_FILE = "cast-status"
        const val PREFS = "cast-service"
        private const val KEY_NAME = "name"

        private const val CHANNEL_ID = "etv_cast"
        private const val NOTIFICATION_ID = 7171
        private const val SEEK_MS = 10_000L
        private const val SKIP_MS = 30_000L
        private const val SAVE_EVERY_MS = 10_000L
    }
}
