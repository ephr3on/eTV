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
import android.provider.Settings
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.MimeTypes
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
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
                // Now playing's previous / next: the queue's films (or half a minute, without one).
                override fun onSkipToNext() {
                    if (!playNext(show = screenVisible)) player.seekBy(SKIP_MS)
                }
                override fun onSkipToPrevious() {
                    if (player.positionMs > 10_000L || !playPrevious(show = screenVisible)) player.seekBy(-SKIP_MS)
                }
            })
        }
        others = mapOf(Ways.CHROMECAST to LocalCast(handler), Ways.AIRPLAY to AirPlayLink(this, handler))
        others.values.forEach { it.available() }
        player.onChange = ::onPlayerChange
        player.onAdvanced = ::onAdvanced
        player.onNextFailed = { id ->
            // This film played to its end; the next one couldn't load behind it: it starts the usual way.
            player.request?.let { resume.clear(it.resumeKey) }
            queue.finished()
            player.stop()
            queue.find(id)?.let { playItem(it, show = screenVisible) }
        }
        player.rememberQuality(castPrefs().getInt(KEY_QUALITY, 0))
        readQueue()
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
        handler.removeCallbacks(queueSaver)
        writeQueue()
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

    // ---------------- playing, and the queue ----------------

    private val queue = CastQueue()

    // ---------------- the ways ----------------

    /** The other players on this TV that eTV hands a film to: its Chromecast built-in, its AirPlay. */
    private var others: Map<String, OtherPlayer> = emptyMap()

    /** The one playing the film in front of the queue, when it isn't eTV's own player. */
    @Volatile var other: OtherPlayer? = null
        private set

    /** Goes up whenever the queue, the settings or the private session change: phones then read again. */
    @Volatile var rev = 0L
        private set

    /** Goes up when the settings change (the screen applies the subtitles' look again). */
    @Volatile var prefsSeq = 0L
        private set

    private fun bump() { rev++ }

    fun waysJson(): JSONObject = JSONObject().put(Ways.ETV, true)
        .put(Ways.CHROMECAST, others[Ways.CHROMECAST]?.available() == true)
        .put(Ways.AIRPLAY, others[Ways.AIRPLAY]?.available() == true)

    /** The way a film plays when the phone doesn't say (Castify's default; eTV unless changed). */
    fun defaultWay(): String = Ways.normalize(castPrefs().getString(KEY_WAY, Ways.ETV))

    /** Something is in front of the queue (eTV's player, or another way's). */
    private fun playingAnything() = other != null || player.hasMedia

    private fun otherListener(id: Long) = object : OtherPlayer.Listener {
        override fun changed() {
            if (queue.currentId == id) updateSession()
        }

        override fun ended(finished: Boolean, error: String?) {
            if (queue.currentId != id || other == null) return
            if (finished) queue.current?.request?.let { resume.clear(it.resumeKey) } else savePosition()
            other = null
            when {
                finished -> {
                    queue.finished()
                    val next = queue.nextToPlay()
                    if (sleep == Sleep.END_OF_FILM) {
                        sleep = Sleep.OFF
                    } else if (next != null && autoplay()) {
                        scheduleAdvance(next, 0L, show = true)
                    }
                }
                error != null -> {
                    queue.failed(error)
                    notice(error)
                    val next = queue.nextToPlay()
                    if (next != null && autoplay()) scheduleAdvance(next, SKIP_FAILED_MS, show = true)
                }
                else -> queue.stopped()
            }
            if (!player.hasMedia) session?.isActive = false
            updateSession()
            updateNotification()
            saveQueue()
        }
    }

    // ---------------- the private session ----------------

    /**
     * Films sent from a private tab (Safari's, or Castify's) are the private session: never saved
     * (not the queue, not where you got to), shown by name only to private tabs, and gone when it
     * ends: when a phone ends it, or after half an hour with nothing private playing.
     */
    private val privateTimer = Runnable {
        if (queue.current?.request?.incognito == true && playingAnything()) touchPrivate() else endPrivate()
    }

    private fun touchPrivate() {
        handler.removeCallbacks(privateTimer)
        handler.postDelayed(privateTimer, PRIVATE_IDLE_MS)
    }

    /** Ends the private session (main thread). Returns true if there was one. */
    fun endPrivate(): Boolean {
        handler.removeCallbacks(privateTimer)
        if (!queue.hasPrivate) return false
        val wasPlaying = queue.endPrivate()
        if (wasPlaying) {
            cancelAdvance()
            other?.stop(quietly = false)
            other = null
            player.stop()
            tracks = emptyList()
            tracksFor = -1L
            online = null
            onlineChanged()
            session?.isActive = false
            updateSession()
            updateNotification()
        }
        saveQueue()
        return true
    }
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "eTV-cast-io").apply { isDaemon = true } }

    /** eTV's own subtitles for the film playing (from the page, the phone, found online). */
    @Volatile private var tracks: List<SubtitleTrack> = emptyList()
    private var tracksFor = -1L

    /** When the next film starts by itself (elapsedRealtime), or 0; and which film. */
    @Volatile var advanceAt = 0L
        private set
    @Volatile var advanceTitle = ""
        private set
    private var handledEndSeq = -1L
    private var embeddedTriedSeq = -1L
    private var handledErrorSeq = -1L

    private var advanceShow = false

    private val advance = Runnable {
        advanceAt = 0L
        queue.nextToPlay()?.let { playItem(it, show = screenVisible || advanceShow) }
    }

    private fun cancelAdvance() {
        handler.removeCallbacks(advance)
        advanceAt = 0L
    }

    private fun scheduleAdvance(next: QueueItem, delayMs: Long, show: Boolean = false) {
        cancelAdvance()
        advanceShow = show
        advanceTitle = next.request.title.ifEmpty { next.request.site }
        advanceAt = SystemClock.elapsedRealtime() + delayMs
        handler.postDelayed(advance, delayMs)
    }

    /** The up-next countdown: not now (the film stays finished on the screen). */
    fun cancelUpNext() {
        cancelAdvance()
        player.refresh()
    }

    /** The up-next countdown: go now. */
    fun advanceNow() {
        if (advanceAt > 0L) {
            handler.removeCallbacks(advance)
            advance.run()
        }
    }

    private fun castPrefs() =
        @Suppress("DEPRECATION") getSharedPreferences(CAST_PREFS, Context.MODE_MULTI_PROCESS)

    private fun autoplay() = castPrefs().getBoolean(KEY_AUTOPLAY, true)

    /** A phone sent something to play now: it goes in right after what's playing (main thread). */
    fun startCast(req: CastRequest) {
        if (req.incognito) touchPrivate()
        val same = queue.current?.takeIf {
            it.state == QueueItem.State.PLAYING && CastQueue.sameFilm(it.request, req) && it.request.via == req.via
        }
        if (same != null && playingAnything() && (other != null || player.snapshot.state != CastPlayer.State.ERROR)) {
            // Already playing, the same way: it carries on (with the fresh link for later), no second
            // copy; paused, it plays again.
            same.request = req
            val o = other
            if (o != null) {
                o.resume()
            } else {
                player.play()
                launchScreen()
            }
            saveQueue()
            return
        }
        val item = queue.playNow(req)
        fetchPageSubtitles(item)
        playItem(item, show = true, startMs = req.startMs)
    }

    /** A phone added something to the queue (main thread). */
    fun enqueue(req: CastRequest): Pair<QueueItem, Added> {
        if (req.incognito) touchPrivate()
        val (item, how) = queue.add(req)
        if (how == Added.NEW) fetchPageSubtitles(item)
        when {
            // Nothing playing: the queue starts again, in its order (this film if it's the only one).
            !playingAnything() -> playItem(queue.nextToPlay() ?: item, show = true)
            // The film playing had failed (its link expired): the new link plays now.
            how == Added.RENEWED && item.id == queue.currentId && other == null &&
                player.snapshot.state == CastPlayer.State.ERROR -> playItem(item, show = true)
        }
        saveQueue()
        return item to how
    }

    /** Plays [item] from the queue: from where it got to before, with its subtitles. */
    fun playItem(item: QueueItem, show: Boolean, startMs: Long? = null) {
        cancelAdvance()
        savePosition()
        queue.start(item)
        val req = item.request
        val saved = if (startMs == null) resume.get(req.resumeKey) else null
        // Carrying on: a few seconds early, to find your place again.
        val start = startMs ?: saved?.let { (it - 3_000L).coerceAtLeast(0) } ?: 0L
        val way = others[req.via]?.takeIf { it.available() }
        if (req.via != Ways.ETV && way == null) notice("${Ways.label(req.via)} isn't on for this TV: playing with eTV")
        if (way != null) {
            // Another player on the TV plays it: eTV's own stops, and follows that one instead.
            other?.takeIf { it !== way }?.stop(quietly = true)
            player.stop()
            tracks = emptyList()
            tracksFor = -1L
            other = way
            way.play(req, start, otherListener(item.id))
            if (online?.itemId != item.id) {
                online = null
                searchToken++
                onlineChanged()
            }
            // That player has its own Now playing and remote: eTV's session steps back.
            session?.isActive = false
            updateNotification()
            saveQueue()
            return
        }
        other?.stop(quietly = true)
        other = null
        player.rememberQuality(castPrefs().getInt(KEY_QUALITY, 0))
        player.load(req, start, resumedFrom = if (saved != null) start else 0L, playWhenReady = !held)
        if (held) heldPlaying = true
        loadTracks(item)
        if (online?.itemId != item.id) {
            online = null
            searchToken++
            onlineChanged()
        }
        poster = null
        session?.isActive = true
        updateSession()
        loadPoster(req)
        saveQueue()
        if (show) {
            if (athan) showAfterAthan = true else launchScreen()
        }
    }

    /** ⏭: the next film in the queue (false if there's none). */
    fun playNext(show: Boolean): Boolean {
        val n = queue.next() ?: return false
        // Already loading behind this one: it takes over at once.
        if (other == null && player.nextId == n.id) {
            cancelAdvance()
            savePosition()
            if (player.skipToNext()) return true
        }
        playItem(n, show)
        return true
    }

    // ---------------- one film straight after the other ----------------

    private val nextSyncer = Runnable { syncNext() }

    private fun syncNextSoon() {
        handler.removeCallbacks(nextSyncer)
        handler.post(nextSyncer)
    }

    /**
     * The film after this one loads behind it, so it starts the moment this one ends: nothing in
     * between, no loading. Only when it will really follow (autoplay on, no sleep timer for this
     * film), eTV plays both, and it starts from the beginning (a film you're part way through
     * starts where you were, the usual way).
     */
    private fun syncNext() {
        val cur = queue.current
        val next = queue.nextToPlay()
        val req = player.request
        val ok = cur != null && next != null && req != null && other == null &&
            cur.state == QueueItem.State.PLAYING && cur.request === req &&
            autoplay() && sleep != Sleep.END_OF_FILM && !player.snapshot.live &&
            player.snapshot.state != CastPlayer.State.ERROR &&
            (next.request.via == Ways.ETV || others[next.request.via]?.available() != true) &&
            (next.request.incognito || resume.get(next.request.resumeKey) == null)
        if (ok) player.setNext(next!!.request, next.id) else player.setNext(null, -1L)
    }

    /** The film behind took over (main thread): [auto] when the one before played to its end, else ⏭. */
    private fun onAdvanced(id: Long, auto: Boolean) {
        cancelAdvance()
        val before = queue.current
        if (auto) {
            before?.request?.let { resume.clear(it.resumeKey) }
            queue.finished()
        }
        val item = queue.find(id)
        if (item == null) {
            // Taken out of the queue just now: what's next instead.
            player.stop()
            queue.nextToPlay()?.let { playItem(it, show = screenVisible) } ?: stopCast()
            return
        }
        queue.start(item)
        if (item.request.incognito) touchPrivate()
        loadTracks(item)
        if (online?.itemId != item.id) {
            online = null
            searchToken++
            onlineChanged()
        }
        poster = null
        session?.isActive = true
        updateSession()
        loadPoster(item.request)
        updateNotification()
        saveQueue()
    }

    /** ⏮: the film before (false if there's none). */
    fun playPrevious(show: Boolean): Boolean {
        val p = queue.previous() ?: return false
        playItem(p, show)
        return true
    }

    val hasNext: Boolean get() = queue.next() != null
    val hasPrevious: Boolean get() = queue.previous() != null

    /** The queue, for the screen's list (main thread). */
    fun queueItems(): List<QueueItem> = queue.items.toList()
    val currentItemId: Long get() = queue.currentId

    /** Try the film again after an error (OK on the error screen). */
    fun retry() {
        cancelAdvance()
        handledErrorSeq = -1L
        queue.current?.let { if (it.state == QueueItem.State.FAILED) queue.start(it) }
        player.seekTo(player.positionMs)
    }

    /** Ends what's playing, remembering where it got to. The queue stays. */
    fun stopCast() {
        cancelAdvance()
        savePosition()
        other?.stop(quietly = false)
        other = null
        queue.stopped()
        player.stop()
        tracks = emptyList()
        tracksFor = -1L
        session?.isActive = false
        updateSession()
        updateNotification()
        saveQueue()
    }

    private fun savePosition() {
        other?.let { o ->
            val r = queue.current?.request ?: return
            val st = o.state
            if (!r.incognito && st.positionMs > 0 && !st.loading) resume.put(r.resumeKey, st.positionMs, st.durationMs)
            return
        }
        val req = player.request ?: return
        // A private film leaves no trace (not even where you got to).
        if (req.incognito) return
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
        if (s.state == CastPlayer.State.PAUSED) savePosition()
        if (s.state == CastPlayer.State.PLAYING) maybeSearchSoon()
        // The stream's own subtitles, once the stream says which it has.
        val choice = queue.current?.subtitleChoice
        if (choice != null && choice.startsWith("emb:")) {
            val n = choice.removePrefix("emb:").toIntOrNull() ?: -1
            // Once per film (if the stream won't show them, don't keep asking).
            if (n >= 0 && embeddedTriedSeq != s.seq && player.embeddedSelected() != n && player.embeddedSubtitles().size > n) {
                embeddedTriedSeq = s.seq
                player.selectEmbedded(n)
            }
        }
        if (s.state == CastPlayer.State.ENDED && s.seq != handledEndSeq) {
            handledEndSeq = s.seq
            player.request?.let { resume.clear(it.resumeKey) }
            queue.finished()
            saveQueue()
            val next = queue.nextToPlay()
            if (sleep == Sleep.END_OF_FILM) {
                // The sleep timer said: this film, then nothing.
                sleep = Sleep.OFF
                notice("Sleep timer: that was the last one")
            } else if (next != null && autoplay()) {
                // Straight on (usually it was already loading behind this one, and this doesn't run).
                scheduleAdvance(next, 0L)
            } else {
                // Finished with nobody watching the screen: tidy up after a moment.
                val seq = s.seq
                handler.postDelayed({
                    if (player.snapshot.seq == seq && player.snapshot.state == CastPlayer.State.ENDED && !screenVisible) stopCast()
                }, 10_000L)
            }
        }
        if (s.state == CastPlayer.State.ERROR && s.seq != handledErrorSeq) {
            handledErrorSeq = s.seq
            savePosition()
            queue.failed(s.error ?: "")
            saveQueue()
            // A dead link doesn't stop the evening: on to the next film.
            val next = queue.nextToPlay()
            if (next != null && autoplay()) scheduleAdvance(next, SKIP_FAILED_MS)
        }
        updateSession()
    }

    private val saver = object : Runnable {
        override fun run() {
            if (player.snapshot.state == CastPlayer.State.PLAYING) savePosition()
            // Autoplay switched off (or on) in the settings meanwhile.
            syncNext()
            handler.postDelayed(this, SAVE_EVERY_MS)
        }
    }

    // ---------------- the sleep timer ----------------

    /** Off, at the end of this film, or at a time ([sleepAtMs], elapsedRealtime). */
    enum class Sleep { OFF, END_OF_FILM, AT }

    @Volatile var sleep = Sleep.OFF
        private set
    @Volatile var sleepAtMs = 0L
        private set

    private val sleeper = Runnable { fallAsleep() }

    /** In [minutes] (0: off). */
    fun setSleep(minutes: Int) {
        handler.removeCallbacks(sleeper)
        if (minutes <= 0) {
            sleep = Sleep.OFF
            sleepAtMs = 0L
            return
        }
        sleep = Sleep.AT
        sleepAtMs = SystemClock.elapsedRealtime() + minutes * 60_000L
        handler.postAtTime(sleeper, SystemClock.uptimeMillis() + minutes * 60_000L)
    }

    fun sleepAtEndOfFilm() {
        handler.removeCallbacks(sleeper)
        sleep = Sleep.END_OF_FILM
        sleepAtMs = 0L
        syncNext()
    }

    /** What's left on the sleep timer (ms), or null when it isn't counting down. */
    fun sleepLeftMs(): Long? = if (sleep == Sleep.AT) (sleepAtMs - SystemClock.elapsedRealtime()).coerceAtLeast(0) else null

    /** "15 more minutes", from the warning in the last minute. */
    fun extendSleep(minutes: Int = 15) {
        val left = sleepLeftMs() ?: return
        setSleep(((left + minutes * 60_000L) / 60_000L).toInt().coerceAtLeast(1))
    }

    /** The timer is up: pause (where it got to is kept), and let the TV go to sleep. */
    private fun fallAsleep() {
        handler.removeCallbacks(sleeper)
        sleep = Sleep.OFF
        sleepAtMs = 0L
        if (player.playing) player.pause()
        savePosition()
        notice("Sleep timer: paused. OK plays on")
    }

    // ---------------- quality ----------------

    /** Plays at [height] (0: automatic), for this film and the next ones. */
    fun setQuality(height: Int) {
        player.setQuality(height)
        castPrefs().edit().putInt(KEY_QUALITY, height.coerceAtLeast(0)).apply()
    }

    /** Green on the remote: automatic → the highest → ... → the lowest → automatic. */
    fun cycleQuality(): String {
        val q = player.snapshot.qualities
        if (q.size < 2) return if (q.isEmpty()) "This video comes in one quality" else "This video only comes in ${q[0]}p"
        val now = player.preferredHeight
        val i = q.indexOf(now)
        val next = when {
            now == 0 -> q.first()
            i < 0 || i + 1 >= q.size -> 0
            else -> q[i + 1]
        }
        setQuality(next)
        return if (next == 0) "Quality: automatic" else "Quality: ${next}p"
    }

    // ---------------- subtitles ----------------

    data class SubOption(val id: String, val label: String, val language: String?, val source: String)

    private fun loadTracks(item: QueueItem) {
        tracks = emptyList()
        tracksFor = item.id
        val subs = item.subtitles.toList()
        applySubtitleChoice(item)
        if (subs.isEmpty()) return
        io.execute {
            val loaded = subs.mapNotNull { s ->
                try {
                    SubtitleTrack(s.id, s.label, s.language, s.source, SubtitleParser.parse(File(s.file).readText(), s.type.ifEmpty { null }))
                } catch (_: Exception) {
                    null
                }
            }
            handler.post {
                if (tracksFor == item.id) {
                    tracks = loaded
                    player.refresh()
                }
            }
        }
    }

    private fun applySubtitleChoice(item: QueueItem) {
        val c = item.subtitleChoice
        player.selectEmbedded(if (c != null && c.startsWith("emb:")) c.removePrefix("emb:").toIntOrNull() ?: -1 else -1)
    }

    /** What's chosen now: a subtitle's id, "emb:N" (the stream's own), or "off". */
    fun subtitleChoiceId(): String {
        val item = queue.current ?: return QueueItem.OFF
        val c = item.subtitleChoice
        return when {
            c == null -> if (tracksFor == item.id) autoTrack()?.id ?: QueueItem.OFF else QueueItem.OFF
            else -> c
        }
    }

    /**
     * The subtitles shown by themselves (nothing chosen yet): the first of your languages the film
     * has; a file the website gave without saying its language, if it gave only those; or none.
     */
    private fun autoTrack(): SubtitleTrack? {
        if (!autoSubtitles() || tracks.isEmpty()) return null
        for (l in chosenLanguages()) tracks.firstOrNull { SubtitleSearch.code(it.language) == l }?.let { return it }
        return tracks.takeIf { all -> all.all { it.language.isNullOrBlank() } }?.firstOrNull()
    }

    private fun currentTrack(): SubtitleTrack? {
        val item = queue.current ?: return null
        if (tracksFor != item.id) return null
        val c = subtitleChoiceId()
        if (c == QueueItem.OFF || c.startsWith("emb:")) return null
        return tracks.firstOrNull { it.id == c }
    }

    /** eTV's own subtitles at this moment of the film ("" for none). For the screen. */
    fun subtitleText(positionMs: Long): String {
        val t = currentTrack() ?: return ""
        return t.textAt(positionMs - subtitleDelayMs)
    }

    /** The stream's own subtitles are the ones shown (the player draws those). */
    fun streamSubtitlesShown(): Boolean = subtitleChoiceId().startsWith("emb:")

    fun subtitleOptions(): List<SubOption> {
        val ext = if (tracksFor == queue.current?.id) tracks.map { SubOption(it.id, it.label, it.language, it.source) } else emptyList()
        val emb = player.embeddedSubtitles().mapIndexed { i, l -> SubOption("emb:$i", l, null, "stream") }
        return ext + emb
    }

    fun subtitleLabel(): String = subtitleOptions().firstOrNull { it.id == subtitleChoiceId() }?.label ?: ""

    fun selectSubtitle(id: String, auto: Boolean = false) {
        val item = queue.current ?: return
        item.subtitleChoice = id
        item.subtitleAuto = auto
        applySubtitleChoice(item)
        player.refresh()
        saveQueue()
    }

    /** Yellow: the next subtitles, and after the last, none. Returns what to say. */
    fun cycleSubtitles(): String {
        val opts = subtitleOptions()
        if (opts.isEmpty()) return "No subtitles yet"
        val i = opts.indexOfFirst { it.id == subtitleChoiceId() }
        val next = opts.getOrNull(i + 1)
        selectSubtitle(next?.id ?: QueueItem.OFF)
        return next?.let { "Subtitles: ${it.label}" } ?: "Subtitles off"
    }

    /** How much later (+) or earlier (−) the subtitles show than their file says. */
    val subtitleDelayMs: Long get() = queue.current?.subtitleDelayMs ?: 0L

    /** Moves the subtitles later (+) or earlier (−). Returns the new delay. */
    fun moveSubtitles(deltaMs: Long): Long {
        val item = queue.current ?: return 0L
        item.subtitleDelayMs = if (deltaMs == 0L) 0L else (item.subtitleDelayMs + deltaMs).coerceIn(-600_000L, 600_000L)
        saveQueue()
        return item.subtitleDelayMs
    }

    /** "Subtitles 0.5 s later", for the screen and the phone. */
    fun timingText(delayMs: Long): String = when {
        delayMs == 0L -> "Subtitle timing: as in the file"
        delayMs > 0 -> "Subtitles ${"%.2f".format(Locale.ROOT, delayMs / 1000.0).trimEnd('0').trimEnd('.')} s later"
        else -> "Subtitles ${"%.2f".format(Locale.ROOT, -delayMs / 1000.0).trimEnd('0').trimEnd('.')} s earlier"
    }

    private fun subsDir() = File(filesDir, "cast-subs").apply { mkdirs() }
    private var subCounter = 0

    /** Keeps subtitle [bytes] as a file (UTF-8), if they really are subtitles. Any thread. */
    private fun saveSub(bytes: ByteArray, label: String, lang: String?, type: String?, source: String): SavedSub? {
        val text = SubtitleParser.decode(bytes, lang)
        if (SubtitleParser.parse(text, type).isEmpty()) return null
        val id = "s" + System.currentTimeMillis().toString(36) + (synchronized(this) { ++subCounter })
        val f = File(subsDir(), "$id.txt")
        f.writeText(text, Charsets.UTF_8)
        return SavedSub(id, f.absolutePath, label, lang, source, type ?: "")
    }

    private fun typeFromMime(mime: String): String? = when (mime) {
        MimeTypes.TEXT_VTT -> "vtt"
        MimeTypes.APPLICATION_SUBRIP -> "srt"
        MimeTypes.TEXT_SSA -> "ass"
        else -> null
    }

    /** The website's subtitles: kept on the TV now (their links may not last until the film plays). */
    private fun fetchPageSubtitles(item: QueueItem) {
        val req = item.request
        if (req.subtitles.isEmpty() || item.subtitles.any { it.source == "page" }) return
        io.execute {
            val saved = req.subtitles.take(12).mapNotNull { s ->
                try {
                    saveSub(download(s.url, req), s.label, s.language, typeFromMime(s.mime) ?: SubtitleParser.typeOf(s.url), "page")
                } catch (e: Exception) {
                    Log.i(TAG, "subtitles ${s.url}: $e")
                    null
                }
            }
            if (saved.isEmpty()) return@execute
            handler.post {
                item.subtitles.addAll(0, saved)
                if (queue.currentId == item.id) loadTracks(item)
                saveQueue()
            }
        }
    }

    /** Subtitles from the phone: a file it sends, or a link (OpenSubtitles). Worker thread. */
    private fun addSubtitles(o: JSONObject): SavedSub {
        val item = onMain { queue.current?.takeIf { player.hasMedia } }
            ?: throw IllegalArgumentException("Nothing is playing on the TV yet: send the film first.")
        val name = o.optString("name")
        val url = o.optString("url")
        val label = o.optString("label").ifBlank { name.substringBeforeLast('.').ifBlank { "Subtitles" } }
        val lang = o.optString("lang").ifBlank { null }
        val type = o.optString("type").ifBlank { null } ?: SubtitleParser.typeOf(name) ?: SubtitleParser.typeOf(url)
        val bytes = when {
            o.optString("base64").isNotEmpty() -> android.util.Base64.decode(o.getString("base64"), android.util.Base64.DEFAULT)
            o.has("content") -> o.getString("content").toByteArray(Charsets.UTF_8)
            url.startsWith("http") -> download(url, if (o.optBoolean("withHeaders")) item.request else null)
            else -> throw IllegalArgumentException("Send the subtitles as \"url\", \"content\" or \"base64\".")
        }
        val saved = saveSub(bytes, label, lang, type, o.optString("source").ifBlank { "added" })
            ?: throw IllegalArgumentException("The TV couldn't find any subtitles in that file (it reads SRT, VTT and ASS).")
        onMain {
            item.subtitles += saved
            item.subtitleChoice = saved.id
            item.subtitleDelayMs = 0L
            if (queue.currentId == item.id) loadTracks(item)
            saveQueue()
        }
        return saved
    }

    private fun download(url: String, req: CastRequest?): ByteArray {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", req?.userAgent ?: CastPlayer.DEFAULT_UA)
            req?.headers?.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            val code = c.responseCode
            if (code !in 200..299) throw IllegalArgumentException("The subtitles' server answered $code")
            return c.inputStream.use { readUpTo(it, 10 * 1024 * 1024) }
        } finally {
            c.disconnect()
        }
    }

    // ---------------- finding subtitles online ----------------

    /** What the online search knows for one film (main thread). */
    class Online(val itemId: Long) {
        var state = IDLE
        var query: SubtitleSearch.Query? = null
        /** The name came from you (the phone), not from the website's title. */
        var typed = false
        var candidates: List<TitleMatch> = emptyList()
        var match: TitleMatch? = null
        var results: List<OnlineSub> = emptyList()
        var message = ""
        /** The one being downloaded now (an [OnlineSub] id). */
        var downloading: String? = null
        var failed: String? = null
        /** Found online → its subtitles on the TV. */
        val used = HashMap<String, String>()
        /** Its name matched the film exactly (for telling you about it unasked). */
        var sure = false
        /** A language you just added: shown as soon as it's found. */
        var pendingLanguage: String? = null
    }

    @Volatile var online: Online? = null
        private set
    /** Goes up whenever [online] changes (for the screen's list). */
    @Volatile var onlineSeq = 0L
        private set

    private val searcher = Executors.newSingleThreadExecutor { r -> Thread(r, "eTV-cast-search").apply { isDaemon = true } }
    private var searchToken = 0L
    private var autoSearchFor = -1L

    private fun onlineChanged() {
        onlineSeq++
        bump()
    }

    /** The languages to look for, in order (Customise → Cast). */
    fun subtitleLanguages(): List<String> = chosenLanguages().ifEmpty { listOf("en") }

    private fun languageNames(langs: List<String>) = langs.joinToString(" or ") { SubtitleSearch.language(it).second }

    /** What the film playing would be searched as. */
    private fun guessQuery(item: QueueItem) =
        SubtitleSearch.queryFor(item.request.title, item.request.page, item.request.site)

    private fun describe(m: TitleMatch, q: SubtitleSearch.Query?): String {
        val name = m.name + (if (m.year.isNotEmpty()) " (${m.year})" else "")
        return if (m.type == "series" && q?.episode != null) "$name, season ${q.season ?: 1} episode ${q.episode}" else name
    }

    /**
     * Looks for subtitles for the film playing: as [typed] (a name you gave), or [chosen] (one of
     * the films it found), or else from the website's title. Main thread; the answer comes later.
     */
    fun searchOnline(typed: SubtitleSearch.Query? = null, chosen: TitleMatch? = null): Online? {
        val item = queue.current?.takeIf { player.hasMedia } ?: return null
        val o = online?.takeIf { it.itemId == item.id } ?: Online(item.id).also { online = it }
        if (typed != null) o.typed = true
        val q = typed ?: o.query?.takeIf { o.typed } ?: guessQuery(item)
        o.query = q
        o.failed = null
        val token = ++searchToken
        if (q.name.isBlank()) {
            o.state = NEED_NAME
            o.message = "Which film is this? Type its name in Castify."
            onlineChanged()
            return o
        }
        o.state = SEARCHING
        o.results = emptyList()
        if (chosen == null) {
            o.match = null
            o.candidates = emptyList()
            o.message = "Looking for “$q”…"
        } else {
            o.match = chosen
            o.message = "Looking for ${describe(chosen, q)}…"
        }
        onlineChanged()
        val langs = subtitleLanguages()
        searcher.execute {
            val answer = try {
                Result.success(SubtitleSearch.search(q, langs, chosen))
            } catch (e: Exception) {
                Log.i(TAG, "subtitle search: $e")
                Result.failure<SubtitleSearch.Result>(e)
            }
            handler.post {
                if (token != searchToken || online !== o) return@post
                answer.onSuccess { r -> searchDone(o, q, r, langs, chosen) }
                answer.onFailure { e ->
                    o.state = ERROR
                    val said = e.message.orEmpty()
                    o.message = if (said.startsWith("the subtitle service answered")) {
                        "The subtitle service is busy. Try again in a minute."
                    } else {
                        "Can't reach the subtitle service. Check the TV's internet."
                    }
                }
                onlineChanged()
            }
        }
        return o
    }

    private fun searchDone(o: Online, q: SubtitleSearch.Query, r: SubtitleSearch.Result, langs: List<String>, chosen: TitleMatch?) {
        if (chosen == null || o.candidates.isEmpty()) o.candidates = r.candidates
        o.match = r.match
        o.results = r.subtitles
        val m = r.match
        o.sure = m != null && (chosen != null || o.typed || SubtitleSearch.sameName(m.name, q.name))
        when {
            m == null -> {
                o.state = NOT_FOUND
                o.message = "Nothing found for “${q.name}”. Type its name in Castify."
            }
            r.subtitles.isEmpty() -> {
                o.state = NOT_FOUND
                o.message = "No subtitles yet for ${describe(m, q)}."
            }
            r.subtitles.none { it.language in langs } -> {
                o.state = DONE
                o.message = "None in ${languageNames(langs)}: other languages."
            }
            else -> {
                o.state = DONE
                o.message = "${r.subtitles.size} found"
            }
        }
        // A language you just added, looked for again: it shows now.
        o.pendingLanguage?.let { lang ->
            o.pendingLanguage = null
            if (item0()?.id == o.itemId) {
                val sub = r.subtitles.firstOrNull { it.language == lang }
                if (sub != null) {
                    useOnlineLater(sub.id, auto = true) { label, _ -> if (label != null) notice("${sub.languageName} subtitles") }
                } else {
                    notice("No ${SubtitleSearch.language(lang).second} subtitles for this film yet")
                }
                return
            }
        }
        // Found by itself, for a film with nothing showing: in your language, it shows by itself
        // ("Show by themselves" in the subtitle settings); otherwise the TV says so once.
        val item = queue.current
        if (o.state == DONE && o.sure && !o.typed && chosen == null && item != null && item.id == o.itemId &&
            subtitleChoiceId() == QueueItem.OFF
        ) {
            val best = chosenLanguages().firstNotNullOfOrNull { l -> r.subtitles.firstOrNull { it.language == l } }
            if (best != null && autoSubtitles() && item.subtitleChoice == null) {
                useOnlineLater(best.id, auto = true) { label, _ -> if (label != null) notice("${best.languageName} subtitles · Yellow to change") }
            } else if (best != null) {
                notice("${best.languageName} subtitles found · Yellow")
            }
        }
    }

    /** A while after a film starts, its subtitles are looked for (nothing is put on by itself). */
    private fun maybeSearchSoon() {
        val item = queue.current ?: return
        if (autoSearchFor == item.id) return
        autoSearchFor = item.id
        val id = item.id
        handler.postDelayed({
            val s = player.snapshot
            if (queue.currentId == id && player.hasMedia && !s.live && !s.audioOnly &&
                (online?.itemId != id || online?.state == IDLE)
            ) {
                searchOnline()
            }
        }, AUTO_SEARCH_MS)
    }

    /**
     * Downloads one of the subtitles found online and shows it (again, if it was downloaded
     * before). Worker thread (it waits for the download); returns its name.
     */
    fun useOnline(id: String, auto: Boolean = false): String {
        class Job(val o: Online, val item: QueueItem, val sub: OnlineSub)
        var shown: String? = null
        val job = onMain {
            val o = online ?: throw IllegalArgumentException("Look for subtitles first.")
            val item = queue.current?.takeIf { it.id == o.itemId && player.hasMedia }
                ?: throw IllegalArgumentException("That film isn't playing any more.")
            val sub = o.results.firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("That one isn't in the list any more: look again.")
            val had = o.used[id]?.takeIf { sid -> item.subtitles.any { it.id == sid } }
            if (had != null) {
                selectSubtitle(had, auto)
                shown = sub.label
                onlineChanged()
                null
            } else {
                if (o.downloading != null && o.downloading != id) throw IllegalArgumentException("Another one is downloading: a moment.")
                o.downloading = id
                o.failed = null
                onlineChanged()
                Job(o, item, sub)
            }
        }
        shown?.let { return it }
        job ?: throw IllegalStateException("The TV is busy: try again.")
        try {
            val bytes = try {
                download(job.sub.url, null)
            } catch (e: Exception) {
                throw IllegalArgumentException("The TV couldn't download ${job.sub.label}. Try another one.")
            }
            val saved = saveSub(bytes, job.sub.label, job.sub.language, null, "online")
                ?: throw IllegalArgumentException("${job.sub.label} had no subtitles in it. Try another one.")
            onMain {
                job.o.downloading = null
                job.o.used[id] = saved.id
                job.item.subtitles += saved
                job.item.subtitleChoice = saved.id
                job.item.subtitleAuto = auto
                job.item.subtitleDelayMs = 0L
                if (queue.currentId == job.item.id) loadTracks(job.item)
                saveQueue()
                onlineChanged()
            }
            return job.sub.label
        } catch (e: Exception) {
            onMain {
                if (job.o.downloading == id) job.o.downloading = null
                job.o.failed = id
                onlineChanged()
            }
            throw e
        }
    }

    /** For the TV's list: [useOnline] without waiting. [done] gets null, or what went wrong (main thread). */
    fun useOnlineLater(id: String, auto: Boolean = false, done: (String?, String?) -> Unit) {
        searcher.execute {
            val r = try {
                Result.success(useOnline(id, auto))
            } catch (e: Exception) {
                Result.failure(e)
            }
            handler.post { done(r.getOrNull(), r.exceptionOrNull()?.message) }
        }
    }

    private fun matchJson(m: TitleMatch) = JSONObject()
        .put("id", m.id).put("name", m.name).put("year", m.year).put("type", m.type).put("poster", m.poster ?: "")

    private fun queryJson(q: SubtitleSearch.Query) = JSONObject()
        .put("name", q.name).put("year", q.year ?: "").put("season", q.season ?: 0).put("episode", q.episode ?: 0)
        .put("text", q.toString())

    /** The online search, for the phone (main thread). */
    private fun onlineJson(): JSONObject {
        val item = queue.current?.takeIf { player.hasMedia }
        val j = JSONObject().put("ok", true).put("playing", item != null)
            .put("languages", JSONArray(subtitleLanguages().map { SubtitleSearch.language(it).second }))
        if (item == null) return j.put("state", IDLE).put("message", "Nothing is playing on the TV.")
        val o = online?.takeIf { it.itemId == item.id }
        if (o == null) return j.put("state", IDLE).put("query", queryJson(guessQuery(item)))
        val choice = subtitleChoiceId()
        return j.put("state", o.state).put("message", o.message)
            .put("query", queryJson(o.query ?: guessQuery(item)))
            .put("typed", o.typed)
            .apply { o.match?.let { put("match", matchJson(it)) } }
            .put("candidates", JSONArray().apply { o.candidates.forEach { put(matchJson(it)) } })
            .put("downloading", o.downloading ?: "")
            .put("results", JSONArray().apply {
                o.results.forEach { r ->
                    val sid = o.used[r.id]
                    put(JSONObject().put("id", r.id).put("label", r.label).put("language", r.language)
                        .put("languageName", r.languageName).put("number", r.number)
                        .put("downloaded", sid != null).put("showing", sid != null && sid == choice)
                        .put("failed", o.failed == r.id))
                }
            })
    }

    // ---------------- notices ----------------

    /** Something the phone did, for the TV to say (the player screen shows it, if it's up). */
    @Volatile var noticeText = ""
        private set
    @Volatile var noticeSeq = 0L
        private set

    fun notice(text: String) {
        noticeText = text
        noticeSeq++
    }

    // ---------------- keeping the queue ----------------

    private val queueSaver = Runnable { writeQueue() }

    private fun saveQueue() {
        syncNextSoon()
        bump()
        handler.removeCallbacks(queueSaver)
        handler.postDelayed(queueSaver, 400L)
    }

    private fun subJson(s: SavedSub) = JSONObject()
        .put("id", s.id).put("file", s.file).put("label", s.label).put("lang", s.language ?: "")
        .put("source", s.source).put("type", s.type)

    private fun writeQueue() {
        val arr = JSONArray()
        for (it in queue.items) {
            // Private films are never written down.
            if (it.request.incognito) continue
            arr.put(JSONObject()
                .put("id", it.id)
                .put("request", it.request.toJson())
                .put("state", it.state.name)
                .put("error", it.error ?: "")
                .put("delay", it.subtitleDelayMs)
                .put("choice", it.subtitleChoice ?: "")
                .put("subs", JSONArray().apply { it.subtitles.forEach { s -> put(subJson(s)) } }))
        }
        val o = JSONObject().put("current", queue.currentId).put("next", queue.nextId).put("items", arr)
        getSharedPreferences(QUEUE_PREFS, Context.MODE_PRIVATE).edit().putString("queue", o.toString()).apply()
        // Subtitle files no film in the queue uses any more.
        val keep = queue.items.flatMap { it.subtitles.map { s -> s.file } }.toSet()
        io.execute {
            subsDir().listFiles()?.forEach { f ->
                if (f.absolutePath !in keep && System.currentTimeMillis() - f.lastModified() > 60_000L) f.delete()
            }
        }
    }

    private fun readQueue() {
        val text = getSharedPreferences(QUEUE_PREFS, Context.MODE_PRIVATE).getString("queue", null) ?: return
        try {
            val o = JSONObject(text)
            val arr = o.getJSONArray("items")
            val items = ArrayList<QueueItem>()
            for (i in 0 until arr.length()) {
                val j = arr.getJSONObject(i)
                val item = QueueItem(j.getLong("id"), CastRequest.parse(j.getJSONObject("request")))
                // Nothing plays after a restart: what was playing waits to be played again.
                item.state = QueueItem.State.valueOf(j.optString("state", "WAITING")).let {
                    if (it == QueueItem.State.PLAYING) QueueItem.State.WAITING else it
                }
                item.error = j.optString("error").ifEmpty { null }
                item.subtitleDelayMs = j.optLong("delay")
                item.subtitleChoice = j.optString("choice").ifEmpty { null }
                val subs = j.optJSONArray("subs") ?: JSONArray()
                for (k in 0 until subs.length()) {
                    val s = subs.getJSONObject(k)
                    if (!File(s.getString("file")).exists()) continue
                    item.subtitles += SavedSub(
                        s.getString("id"), s.getString("file"), s.optString("label"),
                        s.optString("lang").ifEmpty { null }, s.optString("source"), s.optString("type"),
                    )
                }
                items += item
            }
            queue.restore(items, o.optLong("current", -1L), o.optLong("next", 1L))
        } catch (e: Exception) {
            Log.w(TAG, "queue", e)
        }
    }

    /** The queue, for the phone. */
    private fun queueJson(full: Boolean = true): JSONObject {
        val arr = JSONArray()
        for (it in queue.items) {
            val hide = it.request.incognito && !full
            arr.put(JSONObject()
                .put("id", it.id)
                .put("title", if (hide) PRIVATE_TITLE else it.request.title.ifEmpty { it.request.site })
                .put("site", if (hide) "" else it.request.site)
                .put("page", if (hide) "" else it.request.page ?: "")
                .put("state", it.state.name.lowercase(Locale.ROOT))
                .put("current", it.id == queue.currentId)
                .put("via", it.request.via)
                .put("private", it.request.incognito)
                .apply { it.error?.let { e -> put("error", e) } })
        }
        return JSONObject().put("ok", true).put("current", queue.currentId).put("rev", rev).put("items", arr)
    }

    // ---------------- settings (the phones and the TV share them) ----------------

    fun autoSubtitles(): Boolean = castPrefs().getBoolean(KEY_SUB_AUTO, true)

    /** The languages chosen, in order (may be none). */
    private fun chosenLanguages(): List<String> {
        val p = castPrefs()
        return listOf(p.getString(KEY_SUB_LANG_1, "ar"), p.getString(KEY_SUB_LANG_2, "en"), p.getString(KEY_SUB_LANG_3, "none"))
            .mapNotNull { it?.trim()?.lowercase(Locale.ROOT)?.takeIf { l -> l.isNotEmpty() && l != "none" } }
            .distinct()
    }

    fun prefsJson(): JSONObject {
        val p = castPrefs()
        return JSONObject().put("ok", true).put("rev", rev)
            .put("languages", JSONArray(chosenLanguages()))
            .put("auto", autoSubtitles())
            .put("look", JSONObject()
                .put("size", p.getInt(KEY_SUB_SIZE, 1)).put("color", p.getInt(KEY_SUB_COLOR, 0))
                .put("box", p.getInt(KEY_SUB_BOX, 0)).put("edge", p.getInt(KEY_SUB_EDGE, 0)))
            .put("way", defaultWay())
            .put("ways", waysJson())
            .put("choices", JSONObject()
                .put("languages", JSONArray().apply { SubtitleSearch.choices.forEach { (c, n) -> put(JSONArray().put(c).put(n)) } })
                .put("sizes", JSONArray(SUB_SIZES)).put("colors", JSONArray(SUB_COLORS))
                .put("boxes", JSONArray(SUB_BOXES)).put("edges", JSONArray(SUB_EDGES)))
    }

    /** Your subtitle languages, in order (for the TV's own settings). */
    fun languages(): List<String> = chosenLanguages()

    fun setLanguages(list: List<String>) = setPrefs(JSONObject().put("languages", JSONArray(list)))

    fun setAutoSubtitles(on: Boolean) = setPrefs(JSONObject().put("auto", on))

    /** The film in front of the queue came from a private tab. */
    val currentPrivate: Boolean get() = queue.current?.request?.incognito == true

    /** The TV's screen changed the subtitles' look: phones read it again. */
    fun lookChanged() {
        prefsSeq++
        bump()
    }

    /** {"languages": ["ar","en"], "auto": true, "look": {"size": 2}, "way": "etv"}: any of them. */
    fun setPrefs(o: JSONObject) {
        val before = chosenLanguages()
        val e = castPrefs().edit()
        o.optJSONArray("languages")?.let { arr ->
            val list = (0 until arr.length()).map { arr.optString(it).trim().lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() && it != "none" }.distinct().take(3)
            listOf(KEY_SUB_LANG_1, KEY_SUB_LANG_2, KEY_SUB_LANG_3).forEachIndexed { i, k -> e.putString(k, list.getOrNull(i) ?: "none") }
        }
        if (o.has("auto")) e.putBoolean(KEY_SUB_AUTO, o.optBoolean("auto", true))
        o.optJSONObject("look")?.let { l ->
            listOf(Triple("size", KEY_SUB_SIZE, SUB_SIZES.size), Triple("color", KEY_SUB_COLOR, SUB_COLORS.size),
                Triple("box", KEY_SUB_BOX, SUB_BOXES.size), Triple("edge", KEY_SUB_EDGE, SUB_EDGES.size)).forEach { (k, key, n) ->
                if (l.has(k)) e.putInt(key, l.optInt(k).coerceIn(0, n - 1))
            }
        }
        if (o.has("way")) e.putString(KEY_WAY, Ways.normalize(o.optString("way")))
        e.commit()
        prefsSeq++
        bump()
        if (o.has("languages")) {
            val added = chosenLanguages().filter { it !in before }
            if (added.isNotEmpty()) showLanguage(added.last())
        }
        // The subtitles shown by themselves follow your languages.
        if (o.has("languages") || o.has("auto")) queue.current?.let { if (it.subtitleChoice == null) player.refresh() }
    }

    private fun item0(): QueueItem? = queue.current?.takeIf { player.hasMedia && other == null }

    /**
     * A language you just added: its subtitles show now (the film's own, or the best found online;
     * looked for again if the list didn't have it). Main thread.
     */
    fun showLanguage(lang: String) {
        val item = item0() ?: return
        // The film's own (from the website, or sent from the phone).
        if (tracksFor == item.id) {
            tracks.firstOrNull { SubtitleSearch.code(it.language) == lang }?.let { t ->
                selectSubtitle(t.id, auto = true)
                notice("${SubtitleSearch.language(lang).second} subtitles")
                return
            }
        }
        val o = online?.takeIf { it.itemId == item.id }
        val found = o?.results?.firstOrNull { it.language == lang }
        when {
            found != null -> useOnlineLater(found.id, auto = true) { label, _ ->
                if (label != null) notice("${found.languageName} subtitles")
            }
            o != null && o.state == SEARCHING -> o.pendingLanguage = lang
            o != null && o.match != null -> {
                // Looked for before your new language was one of yours: look again, for the same film.
                val again = searchOnline(o.query?.takeIf { o.typed }, o.match)
                again?.pendingLanguage = lang
            }
            else -> searchOnline()?.pendingLanguage = lang
        }
    }

    /** The TV, as Castify finds it: its address, and the ways it plays. */
    private fun helloJson(): JSONObject = JSONObject().put("ok", true).put("app", "eTV").put("name", name).put("api", 2)
        .put("version", versionName())
        .put("id", deviceId())
        .put("ip", Ways.ownAddress() ?: "")
        .put("port", server.port)
        .put("ways", waysJson())
        .put("way", defaultWay())
        // Every address it has, and what its Chromecast and AirPlay call themselves: so phones show
        // this TV once, however they found it.
        .put("ips", JSONArray(Ways.allAddresses()))
        .put("names", JSONObject().put("airplay", airplayName() ?: name).put("chromecast", chromecastName()))
        .put("ids", JSONObject().put("airplay", airplayStatus().getOrNull(3).orEmpty())
            .put("chromecast", (others[Ways.CHROMECAST] as? LocalCast)?.castId.orEmpty()))

    /** The AirPlay receiver's status file: "ready", its name, port, device id (another process). */
    private fun airplayStatus(): List<String> = try {
        File(filesDir, AIRPLAY_STATUS_FILE).takeIf { it.exists() }?.readLines().orEmpty()
    } catch (_: Exception) {
        emptyList()
    }

    private fun airplayName(): String? = airplayStatus().takeIf { it.firstOrNull() == "ready" }?.getOrNull(1)?.takeIf { it.isNotBlank() }

    private fun deviceId(): String = try {
        Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
    } catch (_: Exception) {
        ""
    }

    /** The name the TV's Chromecast built-in goes by (the TV's own name). */
    private fun chromecastName(): String = (others[Ways.CHROMECAST] as? LocalCast)?.friendlyName ?: try {
        Settings.Global.getString(contentResolver, "device_name")?.takeIf { it.isNotBlank() } ?: Build.MODEL
    } catch (_: Exception) {
        Build.MODEL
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
        // A private tab asks with ?private=1: it sees its films' names; everyone else, "Private video".
        val full = r.query.split('&').any { it == "private=1" }
        return when (r.path) {
            "/", "/info" -> ok(helloJson())
            "/cast" -> {
                if (r.method != "POST") return CastServer.Response(405, CastServer.error("POST a JSON body to /cast"))
                val req = sniff(CastRequest.parse(r.body))
                onMain { startCast(req) }
                ok(status(full || req.incognito))
            }
            "/status" -> ok(status(full))
            "/prefs" -> {
                if (r.method == "POST") onMain { setPrefs(JSONObject(r.body.ifBlank { "{}" })) }
                ok(onMain { prefsJson() }!!)
            }
            // The private session ends (a phone closed its last private tab, or ended it).
            "/private/end" -> {
                val had = onMain { endPrivate() } == true
                ok(status(false).put("ended", had))
            }
            "/control" -> {
                if (r.method != "POST") return CastServer.Response(405, CastServer.error("POST {\"action\": ...}"))
                val o = JSONObject(r.body.ifBlank { "{}" })
                val said = onMain { control(o) }
                ok(status(full).apply { if (!said.isNullOrEmpty()) put("message", said) })
            }
            "/stop" -> {
                onMain { stopCast() }
                ok(status())
            }
            // The queue: GET it; POST a film to add it at the end (it plays at once if nothing does).
            "/queue" -> {
                if (r.method == "POST") {
                    val req = sniff(CastRequest.parse(r.body))
                    val added = onMain { enqueue(req) }
                    ok(onMain { queueJson(full || req.incognito) }!!.put("added", added?.first?.id ?: -1)
                        .put("known", added?.second != Added.NEW)
                        .put("how", (added?.second ?: Added.NEW).name.lowercase(Locale.ROOT)))
                } else {
                    ok(onMain { queueJson(full) }!!)
                }
            }
            "/queue/play", "/queue/remove", "/queue/move", "/queue/clear", "/queue/next", "/queue/previous" -> {
                val o = JSONObject(r.body.ifBlank { "{}" })
                val id = o.optLong("id", -1L)
                onMain {
                    when (r.path) {
                        "/queue/play" -> queue.find(id)?.let { playItem(it, show = true) }
                            ?: throw IllegalArgumentException("That film isn't in the queue any more.")
                        "/queue/remove" -> {
                            if (queue.remove(id)) {
                                // It was playing: on to the next one, if there is one.
                                if (!playNext(show = true)) stopCast()
                            }
                            saveQueue()
                        }
                        "/queue/move" -> {
                            queue.move(id, o.optInt("to", 0))
                            saveQueue()
                        }
                        "/queue/clear" -> {
                            queue.clear()
                            saveQueue()
                        }
                        "/queue/next" -> playNext(show = true)
                        "/queue/previous" -> playPrevious(show = true)
                    }
                }
                ok(onMain { queueJson(full) }!!)
            }
            // Subtitles for the film playing: a file from the phone, or a link.
            "/subtitles" -> {
                if (r.method != "POST") return CastServer.Response(405, CastServer.error("POST the subtitles"))
                val saved = addSubtitles(JSONObject(r.body))
                notice("Subtitles from your phone: ${saved.label}")
                ok(status().put("added", saved.id).put("message", "Showing ${saved.label} on the TV"))
            }
            // Finding subtitles online (no account needed): what it found so far. It starts looking
            // if it hasn't yet.
            "/subtitles/online" -> ok(onMain {
                val item = queue.current?.takeIf { player.hasMedia }
                if (item != null && (online?.itemId != item.id || online?.state == IDLE)) searchOnline()
                onlineJson()
            }!!)
            // {"name": "Breaking Bad", "season": 2, "episode": 5, "year": "2008"}: look for that instead
            // (no name: from the website's title again).
            "/subtitles/online/search" -> {
                val o = JSONObject(r.body.ifBlank { "{}" })
                val name = o.optString("name").trim()
                val q = if (name.isEmpty()) null else SubtitleSearch.parse(name).let { p ->
                    val episode = o.optInt("episode", 0).takeIf { it > 0 } ?: p.episode
                    val season = o.optInt("season", 0).takeIf { it > 0 } ?: p.season ?: episode?.let { 1 }
                    SubtitleSearch.Query(p.name.ifBlank { name }, o.optString("year").trim().ifEmpty { null } ?: p.year, season, episode)
                }
                ok(onMain {
                    if (q == null) online?.let { it.typed = false }
                    searchOnline(q) ?: throw IllegalArgumentException("Nothing is playing on the TV yet: send the film first.")
                    onlineJson()
                }!!)
            }
            // {"id": "tt0903747"}: it's this one of the films found.
            "/subtitles/online/match" -> {
                val id = JSONObject(r.body.ifBlank { "{}" }).optString("id")
                ok(onMain {
                    val o = online ?: throw IllegalArgumentException("Look for subtitles first.")
                    val m = o.candidates.firstOrNull { it.id == id } ?: throw IllegalArgumentException("That film isn't in the list any more.")
                    searchOnline(o.query, m)
                    onlineJson()
                }!!)
            }
            // {"id": ...}: download one that was found, and show it.
            "/subtitles/online/use" -> {
                val id = JSONObject(r.body.ifBlank { "{}" }).optString("id")
                val label = useOnline(id)
                notice("Subtitles: $label")
                ok(onMain { onlineJson() }!!.put("message", "Showing $label on the TV"))
            }
            else -> CastServer.Response(404, CastServer.error("Not here. Try POST /cast"))
        }
    }

    /** One control from the phone (main thread). Returns what to tell it, if anything. */
    private fun control(o: JSONObject): String? {
        val value = o.optDouble("value", 0.0)
        val action = o.optString("action").lowercase(Locale.ROOT)
        // Another way plays it: the remote's buttons go to that player.
        other?.let { w ->
            when (action) {
                "play" -> { w.resume(); return null }
                "pause" -> { w.pause(); return null }
                "toggle", "playpause" -> { w.toggle(); return null }
                "seek" -> { w.seekTo((value * 1000).toLong()); return null }
                "seekby", "skip" -> { w.seekBy((value * 1000).toLong()); return null }
                "show" -> return null
                "quality", "subtitles", "subtitle", "subtitledelay", "audio" ->
                    return "${Ways.label(w.way)} chooses that itself: play it the eTV way to choose."
            }
        }
        return when (action) {
            "play" -> { player.play(); null }
            "pause" -> { player.pause(); null }
            "toggle", "playpause" -> { player.toggle(); null }
            "seek" -> { player.seekTo((value * 1000).toLong()); null }
            "seekby", "skip" -> { player.seekBy((value * 1000).toLong()); null }
            "stop" -> { stopCast(); null }
            "next" -> if (playNext(show = true)) null else "Nothing after this in the queue"
            "previous" -> if (playPrevious(show = true)) null else "Nothing before this in the queue"
            // value: a height (720), or 0 for automatic.
            "quality" -> {
                setQuality(value.toInt())
                (if (value.toInt() == 0) "Quality: automatic" else "Quality: ${value.toInt()}p").also(::notice)
            }
            "subtitles" -> cycleSubtitles().also(::notice)
            // "id": one of status's subtitles, or "off".
            "subtitle" -> {
                selectSubtitle(o.optString("id").ifBlank { QueueItem.OFF })
                (subtitleLabel().takeIf { subtitleChoiceId() != QueueItem.OFF }?.let { "Subtitles: $it" } ?: "Subtitles off").also(::notice)
            }
            // value: seconds later (+) or earlier (−), added to what it was; 0 puts it back.
            "subtitledelay" -> {
                val d = moveSubtitles((value * 1000).toLong())
                timingText(d).also(::notice)
            }
            "audio" -> player.cycleAudio()
            "show" -> { if (player.hasMedia) launchScreen(); null }
            else -> throw IllegalArgumentException(
                "Unknown action. Use play, pause, toggle, seek, seekBy, stop, next, previous, quality, subtitles, subtitle, subtitleDelay, audio",
            )
        }
    }

    /** What's playing, for the phone (any thread: reads the main thread's state, like the screen). */
    private fun status(full: Boolean = true): JSONObject = onMain { statusNow(full) }!!

    /** What another way's player is doing, as the phone sees eTV's own. */
    private fun otherStatus(w: OtherPlayer, item: QueueItem?, hide: Boolean): JSONObject {
        val st = w.state
        val req = item?.request
        return JSONObject()
            .put("ok", true)
            .put("state", when {
                st.loading -> "loading"
                st.playing -> "playing"
                else -> "paused"
            })
            .put("title", if (hide) PRIVATE_TITLE else req?.let { it.title.ifEmpty { it.site } } ?: "")
            .put("site", if (hide) "" else req?.site ?: "")
            .put("position", st.positionMs / 1000.0)
            .put("duration", st.durationMs / 1000.0)
            .put("live", false)
            .put("quality", 0)
            .put("qualities", JSONArray())
            .put("height", 0)
            .put("audioOnly", false)
            .put("subtitle", QueueItem.OFF)
            .put("subtitleLabel", "")
            .put("subtitleDelay", 0.0)
            .put("subtitles", JSONArray())
            .put("online", JSONObject().put("state", IDLE).put("count", 0))
    }

    private fun statusNow(full: Boolean = true): JSONObject {
        val item = queue.current
        val hide = item?.request?.incognito == true && !full
        val j = other?.let { otherStatus(it, item, hide) } ?: etvStatus(hide)
        return j.put("via", if (other != null) other!!.way else Ways.ETV)
            .put("rev", rev)
            .put("item", if (playingAnything()) queue.currentId else -1L)
            .put("private", item?.request?.incognito == true && playingAnything())
            .put("privateSession", queue.hasPrivate)
            .put("queue", JSONObject()
                .put("count", queue.items.size)
                .put("upNext", queue.upNext.size)
                .put("next", queue.next()?.let { n -> if (n.request.incognito && !full) PRIVATE_TITLE else n.request.title } ?: ""))
            .apply {
                if (advanceAt > 0L) put("advance", JSONObject().put("title", advanceTitle).put("in", ((advanceAt - SystemClock.elapsedRealtime()) / 1000.0).coerceAtLeast(0.0)))
            }
    }

    private fun etvStatus(hide: Boolean): JSONObject {
        val s = player.snapshot
        return JSONObject()
            .put("ok", true)
            .put("state", s.state.name.lowercase(Locale.ROOT))
            .put("title", if (hide) PRIVATE_TITLE else s.title)
            .put("site", if (hide) "" else s.site)
            .put("position", s.positionMs / 1000.0)
            .put("duration", s.durationMs / 1000.0)
            .put("live", s.live)
            .put("quality", s.quality)
            .put("qualities", JSONArray(s.qualities))
            .put("height", s.videoHeight)
            .put("audioOnly", s.audioOnly)
            .put("subtitle", subtitleChoiceId())
            .put("subtitleLabel", subtitleLabel())
            .put("subtitleDelay", subtitleDelayMs / 1000.0)
            .put("subtitles", JSONArray().apply {
                if (!hide) subtitleOptions().forEach { put(JSONObject().put("id", it.id).put("label", it.label).put("lang", it.language ?: "").put("source", it.source)) }
            })
            .put("online", JSONObject().apply {
                val o = online?.takeIf { it.itemId == queue.currentId && player.hasMedia }
                put("state", o?.state ?: IDLE)
                put("count", o?.results?.size ?: 0)
                o?.match?.let { put("match", it.name) }
            })
            .apply {
                if (s.error != null) put("error", s.error)
                if (s.expired) put("expired", true)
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
                setAttribute("api", "2")
                setAttribute("path", "/cast")
                // Castify finds the TV by this (an IPv4 address works everywhere), and knows it's one TV
                // with its Chromecast built-in and its AirPlay.
                Ways.ownAddress()?.let { setAttribute("ip", it) }
                deviceId().takeIf { it.isNotEmpty() }?.let { setAttribute("id", it) }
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
        /** The AirPlay receiver's (com.flymop.airplaytv.service.AirPlayService.STATUS_FILE). */
        private const val AIRPLAY_STATUS_FILE = "airplay-status"
        const val PREFS = "cast-service"
        private const val QUEUE_PREFS = "cast-queue"
        /** eTV's Cast settings (shared with Customise): the quality and "play the next film". */
        const val CAST_PREFS = "cast"
        const val KEY_QUALITY = "quality"
        const val KEY_AUTOPLAY = "autoplay"
        const val KEY_SUB_LANG_1 = "sub_lang_1"
        const val KEY_SUB_LANG_2 = "sub_lang_2"
        const val KEY_SUB_LANG_3 = "sub_lang_3"
        /** Subtitles in your languages show by themselves (the page's, or the best found online). */
        const val KEY_SUB_AUTO = "sub_auto"
        /** The way a film plays when the phone doesn't say ([Ways]). */
        const val KEY_WAY = "way"
        // The subtitles' look (eTV's screen draws them; the same keys as Customise → Cast).
        const val KEY_SUB_SIZE = "subtitle_size"
        const val KEY_SUB_COLOR = "subtitle_color"
        const val KEY_SUB_BOX = "subtitle_box"
        const val KEY_SUB_EDGE = "subtitle_edge"
        val SUB_SIZES = listOf("Small", "Normal", "Large", "Very large")
        val SUB_COLORS = listOf("White", "Yellow", "Sand", "Sky")
        val SUB_BOXES = listOf("None", "Shaded", "Black")
        val SUB_EDGES = listOf("Shadow and edge", "Shadow", "Edge", "None")
        const val PRIVATE_TITLE = "Private video"
        /** The private session ends after this long with nothing private playing. */
        const val PRIVATE_IDLE_MS = 30 * 60_000L

        // The online search's states.
        const val IDLE = "idle"
        const val SEARCHING = "searching"
        const val DONE = "done"
        const val NOT_FOUND = "notfound"
        const val NEED_NAME = "needname"
        const val ERROR = "error"
        private const val AUTO_SEARCH_MS = 4_000L
        /** "Up next" shows this long before the next film starts (when the screen is on). */
        const val UP_NEXT_MS = 6_000L
        /** A film that won't play: this long before the next one. */
        const val SKIP_FAILED_MS = 10_000L
        private const val KEY_NAME = "name"

        private const val CHANNEL_ID = "etv_cast"
        private const val NOTIFICATION_ID = 7171
        private const val SEEK_MS = 10_000L
        private const val SKIP_MS = 30_000L
        private const val SAVE_EVERY_MS = 10_000L
    }
}
