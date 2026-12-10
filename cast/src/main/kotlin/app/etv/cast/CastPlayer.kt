package app.etv.cast

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.util.Locale

/**
 * Plays what a phone sent, the way a film from a busy website plays smoothly:
 *
 * - every request (the playlist, each piece of the film, its key, the subtitles) carries the
 *   headers the website's own player used, so the video's server answers the TV like it answers
 *   the website;
 * - it keeps a minute or so ahead (and a little behind, so going back 10 seconds is instant),
 *   starts after a second and a half, and waits longer than usual for slow servers;
 * - when the network hiccups it tries again by itself, from the same moment;
 * - a link that stops working (expired) says so plainly, so it can be sent again.
 *
 * Everything here runs on the main thread; other threads read [snapshot].
 */
class CastPlayer(private val context: Context) {

    enum class State { IDLE, LOADING, PLAYING, PAUSED, BUFFERING, ENDED, ERROR }

    data class Snapshot(
        val state: State = State.IDLE,
        val title: String = "",
        val site: String = "",
        val positionMs: Long = 0,
        val durationMs: Long = 0,
        val bufferedMs: Long = 0,
        /** Meant to be playing (it may be waiting for the network). */
        val playWhenReady: Boolean = false,
        val live: Boolean = false,
        val error: String? = null,
        /** The link stopped working (the server said no): sending it again carries on. */
        val expired: Boolean = false,
        val reconnecting: Boolean = false,
        val aspect: Float = 16f / 9f,
        val videoHeight: Int = 0,
        /** Where it carried on from (0: from the start, or where it was asked to). */
        val resumedFromMs: Long = 0,
        /** Goes up with every new video, so a screen can tell a new one from the old. */
        val seq: Long = 0,
        val audio: String = "",
        val audioChoices: Int = 0,
        /** The qualities the video comes in (heights, highest first), and the one chosen (0: automatic). */
        val qualities: List<Int> = emptyList(),
        val quality: Int = 0,
        /** Sound only (a radio stream, a song): nothing to show but a calm screen. */
        val audioOnly: Boolean = false,
        val bitrate: Int = 0,
    )

    private val handler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var surface: Surface? = null
    private var retries = 0
    private var lastRetryAt = 0L
    private var triedAs: String? = null
    private var everReady = false
    private var failure: String? = null
    private var expired = false
    private var aspect = 16f / 9f
    private var videoHeight = 0
    private var resumedFromMs = 0L
    private var seq = 0L

    var request: CastRequest? = null
        private set

    /** The link playing now: the request's own, or one of its [CastRequest.qualities]. */
    private var playingUrl: String? = null

    /** The most this film may be (a quality the TV's decoder refused is skipped); 0: no limit. */
    private var capHeight = 0

    /**
     * The next film in the queue, already loading behind this one so it starts the moment this
     * one ends (its queue id, or -1).
     */
    var nextId = -1L
        private set
    private var nextRequest: CastRequest? = null
    private var nextUrl: String? = null

    /** The film behind this one took over ([auto]: this one ended; else ⏭): its queue id (main thread). */
    var onAdvanced: ((id: Long, auto: Boolean) -> Unit)? = null

    /** The film loading behind this one couldn't load: its queue id, to start it the usual way. */
    var onNextFailed: ((id: Long) -> Unit)? = null

    @Volatile var snapshot = Snapshot()
        private set

    /**
     * The quality chosen with the remote or the phone (a height like 720; 0: automatic). It carries
     * over to the next film: the nearest quality it has, at or below this one.
     */
    var preferredHeight = 0
        private set
    private var qualityApplied = false

    /** Something changed that the media session or a screen should know about (main thread). */
    var onChange: (() -> Unit)? = null

    /** The subtitle text to show now ("" for none), as it changes (main thread). */
    var onCues: ((CharSequence) -> Unit)? = null

    val hasMedia: Boolean get() = request != null

    private val tick = object : Runnable {
        override fun run() {
            publish()
            if (player != null) handler.postDelayed(this, TICK_MS)
        }
    }

    // ---------------- loading ----------------

    /** Plays [req] from [startMs]; [resumedFrom] > 0 says it carried on from there. */
    fun load(req: CastRequest, startMs: Long, resumedFrom: Long, playWhenReady: Boolean) {
        release()
        request = req
        retries = 0
        triedAs = req.mime
        everReady = false
        failure = null
        expired = false
        aspect = 16f / 9f
        videoHeight = 0
        resumedFromMs = resumedFrom
        qualityApplied = false
        capHeight = 0
        embeddedOff = true
        speed = 1f
        seq++
        build(req, req.mime, startMs, playWhenReady)
    }

    /** Which of the film's links to play: the quality chosen (the best when automatic), or its own. */
    private fun pick(req: CastRequest, cap: Int = 0): Pair<String, String?> {
        val qs = req.qualities
        if (qs.isEmpty()) return req.url to req.mime
        val limit = listOf(preferredHeight, cap).filter { it > 0 }.minOrNull() ?: Int.MAX_VALUE
        val q = qs.firstOrNull { it.height <= limit } ?: qs.last()
        return q.url to (q.mime ?: if (q.url == req.url) req.mime else null)
    }

    /**
     * One film as the player loads it, with its own website's headers on every request (each film in
     * the queue keeps its own, also while the next one loads behind this one).
     */
    private fun sourceFor(req: CastRequest, url: String, mime: String?): MediaSource {
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(req.userAgent ?: DEFAULT_UA)
            .setDefaultRequestProperties(req.headers)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
            .setAllowCrossProtocolRedirects(true)
        // Streams some websites disguise for their own player only (a token on every request,
        // pictures in front of the video): eTV plays them too.
        val fixed = StreamFixes.Factory(DefaultDataSource.Factory(context, http), StreamFixes.TokenCarry.from(url))
        val item = MediaItem.Builder()
            .setUri(url)
            .apply { if (mime != null) setMimeType(mime) }
            // The website's subtitle files are eTV's own (CastService), not the player's: their
            // timing can be moved, and any format or text encoding works.
            .setMediaMetadata(MediaMetadata.Builder().setTitle(req.title).build())
            .build()
        return DefaultMediaSourceFactory(fixed)
            .setLoadErrorHandlingPolicy(PatientRetries())
            .createMediaSource(item)
    }

    private fun build(req: CastRequest, mime: String?, startMs: Long, playWhenReady: Boolean) {
        val (url, qualityMime) = pick(req, capHeight)
        playingUrl = url
        val sources = DefaultMediaSourceFactory(context).setLoadErrorHandlingPolicy(PatientRetries())

        val load = DefaultLoadControl.Builder()
            // Keep 30–90 s ahead; start after 1.5 s, and after a stall wait for 3 s so it doesn't
            // stop again straight away.
            .setBufferDurationsMs(30_000, 90_000, 1_500, 3_000)
            // ...but never more than 80 MB in memory (a 4K film reaches that well before 90 s).
            .setTargetBufferBytes(80 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            // Going back 10 seconds plays straight from memory.
            .setBackBuffer(15_000, true)
            .build()

        val renderers = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)

        val p = ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(sources)
            .setLoadControl(load)
            // A film: other apps go quiet while it plays (and it pauses if another app plays).
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true,
            )
            // Keeps the CPU and Wi-Fi awake while it plays, even with the screen elsewhere.
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
        p.addListener(listener)
        surface?.let { p.setVideoSurface(it) }

        // A retry as another stream type wins over what the link said.
        p.setMediaSource(sourceFor(req, url, if (mime != req.mime) mime else qualityMime), startMs.coerceAtLeast(0))
        // Subtitles inside the stream only show when chosen (or marked as the ones to show).
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, embeddedOff)
            .build()
        p.playWhenReady = playWhenReady
        p.prepare()
        player = p
        handler.removeCallbacks(tick)
        handler.post(tick)
        changed()
    }

    // ---------------- controls ----------------

    fun play() {
        val p = player ?: return
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        if (p.playbackState == Player.STATE_ENDED) p.seekTo(0)
        p.play()
        changed()
    }

    fun pause() {
        player?.pause()
        changed()
    }

    fun toggle() {
        val p = player ?: return
        if (p.playWhenReady && p.playbackState != Player.STATE_ENDED) pause() else play()
    }

    /** Meant to be playing (it may be waiting for the network, or paused by another app's sound). */
    val playing: Boolean get() = player?.let { it.playWhenReady && it.playbackState != Player.STATE_ENDED } == true

    fun seekTo(ms: Long) {
        val p = player ?: return
        val dur = p.duration
        val target = if (dur != C.TIME_UNSET && dur > 0) ms.coerceIn(0, (dur - 1_000).coerceAtLeast(0)) else ms.coerceAtLeast(0)
        p.seekTo(target)
        // After a failure, seeking is how you try again from somewhere else.
        if (p.playbackState == Player.STATE_IDLE) {
            failure = null
            p.prepare()
        }
        changed()
    }

    fun seekBy(deltaMs: Long) {
        val p = player ?: return
        seekTo(p.currentPosition + deltaMs)
    }

    val positionMs: Long get() = player?.currentPosition ?: snapshot.positionMs
    val durationMs: Long get() = player?.duration?.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L

    /** Ends it: the player goes away (where it got to is the caller's to remember). */
    fun stop() {
        release()
        request = null
        failure = null
        expired = false
        publish()
        changed()
    }

    private fun release() {
        handler.removeCallbacks(tick)
        handler.removeCallbacksAndMessages(RETRY)
        player?.let {
            it.removeListener(listener)
            it.release()
        }
        player = null
        nextRequest = null
        nextId = -1L
        nextUrl = null
        onCues?.invoke("")
    }

    // ---------------- the next film, ready behind this one ----------------

    /**
     * The film that follows in the queue ([id] there), or none: it loads behind this one (with its
     * own website's headers) and starts the moment this one ends, without a pause in between.
     */
    fun setNext(req: CastRequest?, id: Long) {
        val p = player ?: return
        if (req == null) {
            if (nextId != -1L) dropNext(p)
            return
        }
        if (id == nextId && req === nextRequest) return
        dropNext(p)
        val (url, mime) = pick(req)
        p.addMediaSource(sourceFor(req, url, mime))
        nextRequest = req
        nextId = id
        nextUrl = url
    }

    private fun dropNext(p: ExoPlayer) {
        val cur = p.currentMediaItemIndex
        if (p.mediaItemCount > cur + 1) p.removeMediaItems(cur + 1, p.mediaItemCount)
        nextRequest = null
        nextId = -1L
        nextUrl = null
    }

    /** ⏭ to the film already loading behind this one (false if there's none). */
    fun skipToNext(): Boolean {
        val p = player ?: return false
        if (nextId == -1L || !p.hasNextMediaItem()) return false
        p.seekToNextMediaItem()
        return true
    }

    fun setSurface(s: Surface) {
        surface = s
        player?.setVideoSurface(s)
    }

    fun clearSurface(s: Surface) {
        if (surface === s) surface = null
        player?.clearVideoSurface(s)
    }

    // ---------------- subtitles and sound ----------------

    private class Choice(val group: Tracks.Group, val label: String)

    private fun choices(type: Int): List<Choice> {
        val p = player ?: return emptyList()
        val out = ArrayList<Choice>()
        val seen = HashSet<String>()
        for (g in p.currentTracks.groups) {
            if (g.type != type || !g.isSupported) continue
            val f = g.getTrackFormat(0)
            val label = label(f, out.size + 1, type)
            // Several qualities of the same sound or subtitles count as one choice.
            if (!seen.add(label + "|" + (f.language ?: ""))) continue
            out += Choice(g, label)
        }
        return out
    }

    private fun label(f: Format, n: Int, type: Int): String {
        f.label?.takeIf { it.isNotBlank() }?.let { return it }
        val lang = f.language?.takeIf { it.isNotBlank() && it != C.LANGUAGE_UNDETERMINED && it != "und" }
        if (lang != null) {
            val name = Locale.forLanguageTag(lang).getDisplayLanguage(Locale.ENGLISH)
            if (name.isNotBlank()) return name
        }
        return if (type == C.TRACK_TYPE_TEXT) "Subtitles $n" else "Sound $n"
    }

    private fun hasVideo(p: ExoPlayer): Boolean =
        p.currentTracks.groups.any { it.type == C.TRACK_TYPE_VIDEO && it.isSupported }

    private fun selectedLabel(type: Int): String {
        val p = player ?: return ""
        if (p.trackSelectionParameters.disabledTrackTypes.contains(type)) return ""
        return choices(type).firstOrNull { it.group.isSelected }?.label ?: ""
    }

    // Subtitles inside the stream (HLS and DASH can carry them). eTV's own subtitles (from the
    // website, the phone, OpenSubtitles) are CastService's; between them, one shows at a time.

    private var embeddedOff = true

    /** The stream's own subtitles: their names, in order. */
    fun embeddedSubtitles(): List<String> = choices(C.TRACK_TYPE_TEXT).map { it.label }

    /** The stream's subtitles shown now (an index into [embeddedSubtitles]), or -1. */
    fun embeddedSelected(): Int {
        val p = player ?: return -1
        if (p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) return -1
        return choices(C.TRACK_TYPE_TEXT).indexOfFirst { it.group.isSelected }
    }

    /** Shows the stream's subtitles number [index], or none (-1). */
    fun selectEmbedded(index: Int) {
        val p = player ?: return
        val list = choices(C.TRACK_TYPE_TEXT)
        val params = p.trackSelectionParameters.buildUpon()
        if (index !in list.indices) {
            embeddedOff = true
            params.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        } else {
            embeddedOff = false
            val g = list[index].group
            params.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, (0 until g.length).toList()))
        }
        p.trackSelectionParameters = params.build()
        changed()
    }

    // ---------------- quality ----------------

    /** The heights the video comes in, highest first (several only for HLS, DASH and Smooth). */
    fun qualities(): List<Int> {
        // A film whose qualities are links of their own: those.
        request?.qualities?.takeIf { it.isNotEmpty() }?.let { return it.map { q -> q.height } }
        val p = player ?: return emptyList()
        val heights = sortedSetOf<Int>(compareByDescending { it })
        for (g in p.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until g.length) {
                val h = g.getTrackFormat(i).height
                // Every quality the stream offers, also those the TV's decoder says are beyond it
                // (most play fine: a decoder's stated limits are cautious, which hid 1080p and 4K).
                if (g.isTrackSupported(i, true) && h > 0) heights += h
            }
        }
        return heights.toList()
    }

    /** Plays at [height] from now on (0: automatic, as the connection allows). */
    fun setQuality(height: Int) {
        preferredHeight = height.coerceAtLeast(0)
        val req = request
        if (req != null && req.qualities.isNotEmpty()) {
            capHeight = 0
            switchLink(req)
        } else {
            applyQuality()
        }
        changed()
    }

    /** Another of the film's links (its qualities): from the same moment, the next film kept. */
    private fun switchLink(req: CastRequest) {
        val p = player ?: return
        val (url, _) = pick(req, capHeight)
        if (url == playingUrl) return
        rebuild(req, req.mime, p.currentPosition, p.playWhenReady)
    }

    /** The preference as remembered from before (eTV's settings), without changing what plays. */
    fun rememberQuality(height: Int) {
        preferredHeight = height.coerceAtLeast(0)
    }

    private fun applyQuality() {
        val p = player ?: return
        val b = p.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
        val have = qualities()
        if (preferredHeight > 0 && have.isNotEmpty()) {
            // The nearest at or below the choice (or the lowest there is).
            val target = have.firstOrNull { it <= preferredHeight } ?: have.last()
            for (g in p.currentTracks.groups) {
                if (g.type != C.TRACK_TYPE_VIDEO) continue
                val idx = (0 until g.length).filter { g.isTrackSupported(it, true) && g.getTrackFormat(it).height == target }
                if (idx.isNotEmpty()) {
                    b.setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, idx))
                    break
                }
            }
        }
        p.trackSelectionParameters = b.build()
        qualityApplied = have.isNotEmpty()
    }

    /** The video's sound tracks (languages, commentary): their names, in order. */
    fun audioTracks(): List<String> = choices(C.TRACK_TYPE_AUDIO).map { it.label }

    /** The sound track playing (an index into [audioTracks]), or -1. */
    fun audioSelected(): Int = choices(C.TRACK_TYPE_AUDIO).indexOfFirst { it.group.isSelected }

    /** Plays sound track number [index]. */
    fun selectAudio(index: Int) {
        val p = player ?: return
        val pick = choices(C.TRACK_TYPE_AUDIO).getOrNull(index) ?: return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(pick.group.mediaTrackGroup, (0 until pick.group.length).toList()))
            .build()
        changed()
    }

    /** How fast it plays (1: normal). Each new film starts at normal speed. */
    var speed = 1f
        private set

    fun setSpeed(value: Float) {
        speed = value.coerceIn(0.25f, 3f)
        player?.setPlaybackSpeed(speed)
        changed()
    }

    /** The next sound track (languages, commentary), when the video has more than one. */
    fun cycleAudio(): String {
        val p = player ?: return ""
        val list = choices(C.TRACK_TYPE_AUDIO)
        if (list.size < 2) return "Only one sound track"
        val now = list.indexOfFirst { it.group.isSelected }
        val pick = list[(now + 1).mod(list.size)]
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(pick.group.mediaTrackGroup, (0 until pick.group.length).toList()))
            .build()
        changed()
        return "Sound: ${pick.label}"
    }

    // ---------------- what happens ----------------

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_READY) {
                everReady = true
                // Playing again: a later hiccup gets its full set of retries.
                if (SystemClock.elapsedRealtime() - lastRetryAt > 60_000L) retries = 0
            }
            changed()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) = changed()

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = changed()

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                videoHeight = videoSize.height
                changed()
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (!qualityApplied && preferredHeight > 0 && request?.qualities.isNullOrEmpty() && qualities().isNotEmpty()) applyQuality()
            changed()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && reason != Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) return
            val p = player ?: return
            val next = nextRequest ?: return
            val id = nextId
            // The film behind took over, with nothing in between: it's the one playing now.
            request = next
            playingUrl = nextUrl
            nextRequest = null
            nextId = -1L
            nextUrl = null
            retries = 0
            triedAs = next.mime
            failure = null
            expired = false
            resumedFromMs = 0L
            qualityApplied = false
            capHeight = 0
            videoHeight = 0
            seq++
            if (speed != 1f) {
                speed = 1f
                p.setPlaybackSpeed(1f)
            }
            // The film before leaves the list: the one playing is always the first.
            if (p.currentMediaItemIndex > 0) p.removeMediaItems(0, p.currentMediaItemIndex)
            embeddedOff = true
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
            onAdvanced?.invoke(id, reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
            changed()
        }

        override fun onCues(cueGroup: CueGroup) {
            val text = cueGroup.cues.mapNotNull { it.text?.takeIf { t -> t.isNotBlank() } }
            onCues?.invoke(
                when (text.size) {
                    0 -> ""
                    1 -> text[0]
                    else -> android.text.SpannableStringBuilder().apply {
                        text.forEachIndexed { i, t -> if (i > 0) append('\n'); append(t) }
                    }
                },
            )
        }

        override fun onPlayerError(error: PlaybackException) {
            val p = player ?: return
            val req = request ?: return
            Log.w(TAG, "player error ${error.errorCodeName}", error)
            // The film loading behind this one broke (this one has played to its end by then): it
            // leaves, and is loaded again by itself, with its own retries and messages.
            val period = (error as? ExoPlaybackException)?.mediaPeriodId
            if (nextId != -1L && period != null &&
                p.currentTimeline.getIndexOfPeriod(period.periodUid).let { it >= 0 && it != p.currentPeriodIndex }
            ) {
                val id = nextId
                dropNext(p)
                onNextFailed?.invoke(id)
                return
            }
            val status = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
            when {
                // A live stream that fell behind: back to the live edge.
                error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> {
                    p.seekToDefaultPosition()
                    p.prepare()
                }
                // The link isn't valid any more (or never was for the TV).
                status != null && status in EXPIRED -> fail(
                    "The link has expired. Send it again from your phone: it carries on from here.",
                    expired = true,
                )
                // We guessed it was a plain file and it wasn't: try it as a stream instead.
                req.mime == null && triedAs == null && isParsing(error.errorCode) -> {
                    triedAs = MimeTypes.APPLICATION_M3U8
                    retryAs(MimeTypes.APPLICATION_M3U8)
                }
                req.mime == null && triedAs == MimeTypes.APPLICATION_M3U8 && isParsing(error.errorCode) -> {
                    triedAs = MimeTypes.APPLICATION_MPD
                    retryAs(MimeTypes.APPLICATION_MPD)
                }
                // The TV's decoder refused this quality (a file of its own): the next one down.
                req.qualities.isNotEmpty() && isDecoding(error.errorCode) &&
                    req.qualities.indexOfFirst { it.url == playingUrl }.let { it >= 0 && it < req.qualities.size - 1 } -> {
                    val i = req.qualities.indexOfFirst { it.url == playingUrl }
                    capHeight = req.qualities[i + 1].height
                    rebuild(req, req.mime, p.currentPosition, true)
                }
                // The network, a slow server, a server error: try again from the same moment.
                isNetwork(error.errorCode, status) && retries < MAX_RETRIES -> {
                    retries++
                    lastRetryAt = SystemClock.elapsedRealtime()
                    val delay = (retries * 2_000L).coerceAtMost(10_000L)
                    handler.postAtTime({ if (player === p) p.prepare() }, RETRY, SystemClock.uptimeMillis() + delay)
                }
                else -> fail(describe(error, status))
            }
            changed()
        }
    }

    private fun retryAs(mime: String) {
        val req = request ?: return
        val p = player ?: return
        rebuild(req, mime, p.currentPosition, p.playWhenReady)
    }

    /** The same film loaded again from [pos] (another link or type), the next one kept behind it. */
    private fun rebuild(req: CastRequest, mime: String?, pos: Long, play: Boolean) {
        val next = nextRequest
        val nid = nextId
        release()
        build(req, mime, pos, play)
        if (next != null) setNext(next, nid)
    }

    private fun fail(message: String, expired: Boolean = false) {
        failure = message
        this.expired = expired
    }

    private fun isParsing(code: Int) =
        code == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
            code == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            code == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED

    private fun isDecoding(code: Int) =
        code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            code == PlaybackException.ERROR_CODE_DECODING_FAILED ||
            code == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
            code == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED

    private fun isNetwork(code: Int, status: Int?) = when (code) {
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_TIMEOUT -> true
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> status == null || status >= 500 || status == 429 || status == 408
        else -> false
    }

    private fun describe(e: PlaybackException, status: Int?): String = when (e.errorCode) {
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
            "The video's server refused${status?.let { " ($it)" } ?: ""}. Try another server on the website."
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
            "The video's server can't be reached. Check the TV's internet."
        PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED ->
            "This link isn't allowed on the TV (plain http)."
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ->
            "That link isn't a video (maybe an ad). Try another server."
        PlaybackException.ERROR_CODE_DRM_UNSPECIFIED,
        PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED,
        PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR,
        PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED,
        PlaybackException.ERROR_CODE_DRM_DISALLOWED_OPERATION,
        PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR,
        PlaybackException.ERROR_CODE_DRM_DEVICE_REVOKED,
        PlaybackException.ERROR_CODE_DRM_LICENSE_EXPIRED ->
            "This video is copy-protected: only its own app can play it."
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ->
            "The TV can't play this format. Try another server."
        else -> "Couldn't play this video (${e.errorCodeName.removePrefix("ERROR_CODE_").lowercase(Locale.ROOT).replace('_', ' ')})."
    }

    /** More patience than usual for slow movie servers; a refused link fails at once. */
    private class PatientRetries : DefaultLoadErrorHandlingPolicy(6) {
        override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val status = (info.exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode
            if (status != null && status in EXPIRED) return C.TIME_UNSET
            if (status != null && status in 400..499 && status != 408 && status != 429) return C.TIME_UNSET
            val base = super.getRetryDelayMsFor(info)
            return if (base == C.TIME_UNSET) base else (info.errorCount * 1_500L).coerceAtMost(8_000L)
        }
    }

    // ---------------- telling others ----------------

    /** Tells the screen and the media session again (something around the player changed). */
    fun refresh() = changed()

    private fun changed() {
        publish()
        onChange?.invoke()
    }

    private fun publish() {
        val p = player
        val req = request
        if (p == null || req == null) {
            snapshot = Snapshot(
                state = if (failure != null && req != null) State.ERROR else State.IDLE,
                title = req?.title.orEmpty(),
                site = req?.site.orEmpty(),
                error = failure,
                expired = expired,
                seq = seq,
            )
            return
        }
        val dur = p.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
        val pending = handler.hasMessages(0, RETRY) || p.playbackState == Player.STATE_IDLE && failure == null && retries > 0
        val state = when {
            failure != null -> State.ERROR
            p.playbackState == Player.STATE_ENDED -> State.ENDED
            !everReady -> State.LOADING
            p.playbackState == Player.STATE_BUFFERING || pending -> if (p.playWhenReady) State.BUFFERING else State.PAUSED
            p.isPlaying -> State.PLAYING
            else -> State.PAUSED
        }
        snapshot = Snapshot(
            state = state,
            title = req.title,
            site = req.site,
            positionMs = p.currentPosition.coerceAtLeast(0),
            durationMs = dur,
            bufferedMs = p.bufferedPosition.coerceAtLeast(0),
            playWhenReady = p.playWhenReady,
            live = p.isCurrentMediaItemLive,
            error = failure,
            expired = expired,
            reconnecting = pending || (retries > 0 && p.playbackState == Player.STATE_BUFFERING),
            aspect = aspect,
            videoHeight = videoHeight,
            resumedFromMs = resumedFromMs,
            seq = seq,
            audio = selectedLabel(C.TRACK_TYPE_AUDIO),
            audioChoices = choices(C.TRACK_TYPE_AUDIO).size,
            qualities = qualities(),
            quality = preferredHeight,
            audioOnly = everReady && !hasVideo(p),
            bitrate = p.videoFormat?.bitrate?.takeIf { it > 0 } ?: 0,
        )
    }

    companion object {
        private const val TAG = "eTV-cast"
        private const val TICK_MS = 500L
        private const val MAX_RETRIES = 5
        private val RETRY = Any()

        /** The server refuses: the link expired, or it's only for the website's own visitors. */
        private val EXPIRED = setOf(401, 403, 410)

        /** When the phone doesn't say: Safari on an iPhone, which these servers expect anyway. */
        const val DEFAULT_UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_5 like Mac OS X) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/18.5 Mobile/15E148 Safari/604.1"
    }
}
