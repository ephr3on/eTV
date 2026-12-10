package app.etv.cast

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Locale

/**
 * The website's own player, full screen on the TV ([PagePlayer]). The page is opened in a web view
 * (the player's own frame, with the Referer the film site gave it); a small script in every frame of
 * it (assets/etv-page.js) finds the film, makes it fill the screen, presses play, and says how it
 * plays. The remote works as on eTV's own player: OK pauses, ◀ ▶ skip 10 seconds, ▲ ▼ say where you
 * are, 0 – 9 jump, ⏮ ⏭ the queue, Back leaves (where you got to is remembered).
 *
 * If the player's frame doesn't start by itself, the film site's page is opened instead, with the
 * player in it. Pop-up windows and pages jumping to other sites (ads) are stopped.
 */
class PageActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var root: FrameLayout
    private lateinit var hint: TextView
    private lateinit var spinner: ProgressBar
    private var web: WebView? = null
    private var bigView: View? = null
    private var bigCallback: WebChromeClient.CustomViewCallback? = null

    private var pages: PagePlayer? = null
    private var token = 0L
    private var req: CastRequest? = null
    private var startMs = 0L
    private var script = ""
    private var docStart = false

    /** The address open now: the player's frame, or (if that didn't start) the film site's page. */
    private var current = ""
    private var onSitePage = false
    private var openedAt = 0L
    private var taps = 0
    private var filmSeen = false
    /** Something has played (the film, or an ad before it): the player works, eTV doesn't give up. */
    private var played = false
    private var startDone = false
    private var closing = false
    private var destroyed = false
    /** It won't play: what the TV says for a moment (Back leaves at once). */
    private var failed: String? = null

    // How the film plays, from the page (the likeliest film's frame).
    private var playing = false
    private var positionMs = 0L
    private var durationMs = 0L
    private var bestWorth = 0.0
    private var bestAt = 0L
    private var hintUntil = 0L

    /** It can play a film (it isn't closing). */
    val usable: Boolean get() = !closing && !destroyed && !isFinishing

    /** It's on the screen now. */
    var shown = false
        private set

    // ---------------- set up ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        spinner = ProgressBar(this).apply { isIndeterminate = true }
        root.addView(spinner, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER))
        hint = TextView(this).apply {
            setTextColor(TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.15f)
            setPadding(dp(22), dp(12), dp(22), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(PANEL)
                setStroke(dp(1), LINE)
            }
            visibility = View.GONE
        }
        root.addView(hint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(56)
            leftMargin = dp(48)
            rightMargin = dp(48)
        })
        setContentView(root)

        // Only this screen uses a web view in its process; its own folder keeps it apart from any other.
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                WebView.setDataDirectorySuffix("page")
            } catch (_: Exception) {}
        }

        val p = CastService.instance?.pages
        if (p == null || p.request == null) {
            closing = true
            finish()
            return
        }
        pages = p
        p.screen = this
        load()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        val p = pages ?: return
        if (p.request != null && p.token != token && usable) load()
    }

    /** Opens the film [PagePlayer] has now. */
    fun load() {
        val p = pages ?: return
        val r = p.request ?: return close()
        token = p.token
        req = r
        startMs = p.startMs
        filmSeen = false
        played = false
        startDone = false
        onSitePage = false
        playing = false
        positionMs = startMs
        durationMs = 0L
        newWebView()
        open(r.url)
        spinner.visibility = View.VISIBLE
        say(listOf(r.title.ifEmpty { r.site }, "Opening the website's player…").filter { it.isNotBlank() }.joinToString("\n"), 0L)
        handler.removeCallbacks(watch)
        handler.postDelayed(watch, 1_000L)
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun newWebView() {
        web?.let {
            root.removeView(it)
            it.destroy()
        }
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        script = pageScript(this).replace("__ETV_NONCE__", nonce)
        val w = WebView(this)
        w.setBackgroundColor(Color.BLACK)
        // The remote's keys are this screen's, not the page's.
        w.isFocusable = false
        w.isFocusableInTouchMode = false
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = false
            // New windows ask first (and get no): ads that open one go nowhere.
            setSupportMultipleWindows(true)
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = false
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            // Chrome on Android, as websites know it: some players refuse "a web view".
            userAgentString = userAgentString.replace("; wv)", ")").replace(Regex("Version/\\d+(\\.\\d+)* "), "")
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        w.addJavascriptInterface(Bridge(nonce), "__etvBridge")
        docStart = false
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                WebViewCompat.addDocumentStartJavaScript(w, script, setOf("*"))
                docStart = true
            } catch (e: Exception) {
                Log.w(TAG, "no document-start scripts", e)
            }
        }
        w.webViewClient = Client()
        w.webChromeClient = Chrome()
        root.addView(w, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        web = w
        bestWorth = 0.0
        bestAt = 0L
    }

    private fun open(url: String) {
        val r = req ?: return
        current = url
        openedAt = SystemClock.elapsedRealtime()
        taps = 0
        bestWorth = 0.0
        // The player's frame with the Referer the film site gave it; the film site's page as it is.
        val headers = if (url == r.url) r.headers.filterKeys { it.equals("Referer", ignoreCase = true) } else emptyMap()
        web?.loadUrl(url, headers)
    }

    private fun sitePage(): String? = req?.page?.takeIf { it.startsWith("http") && it != req?.url }

    // ---------------- the page says ----------------

    private inner class Bridge(private val key: String) {
        @JavascriptInterface
        fun state(n: String?, json: String?) {
            if (n != key || json == null) return
            handler.post { onState(key, json) }
        }
    }

    private fun onState(key: String, json: String) {
        if (closing || destroyed || !script.contains(key)) return
        val o = try {
            JSONObject(json)
        } catch (_: Exception) {
            return
        }
        val now = SystemClock.elapsedRealtime()
        // Two frames with a video (an ad's, the film's): the likelier film is the one that counts.
        val worth = o.optDouble("w", 0.0)
        if (worth < bestWorth && now - bestAt < 2_500L) return
        bestWorth = worth
        bestAt = now
        val duration = o.optDouble("duration", 0.0)
        playing = o.optBoolean("playing")
        positionMs = (o.optDouble("position", 0.0) * 1000).toLong()
        durationMs = (duration * 1000).toLong()
        if (!filmSeen) filmSeen = true
        val film = duration >= MIN_FILM_S || o.optBoolean("live")

        // Where you were: once, as soon as the film (not an ad before it) knows its length.
        if (!startDone && film) {
            startDone = true
            if (startMs > 5_000L && (durationMs == 0L || startMs < durationMs - 30_000L)) {
                command("seek", startMs / 1000.0)
                positionMs = startMs
                say("From ${clock(startMs)}  ·  0 for the start", 3_500L)
            }
        }
        if (playing && !played) {
            played = true
            spinner.visibility = View.GONE
            if (hintUntil == 0L) hint.visibility = View.GONE
        }
        // The screen stays on while the film plays; paused, the TV may rest.
        if (playing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        pages?.report(token, playing, o.optBoolean("loading"), positionMs, durationMs)
        if (o.optBoolean("ended") && duration >= MIN_FILM_S) finished()
    }

    /** Every second: starting it, and giving up when it won't. */
    private val watch = object : Runnable {
        override fun run() {
            if (closing || destroyed) return
            val now = SystemClock.elapsedRealtime()
            val age = now - openedAt
            if (hintUntil in 1..now) {
                hintUntil = 0L
                hint.visibility = View.GONE
            }
            if (!played) {
                // The player's Play button, pressed the way you would: a real tap in the middle.
                if (!filmSeen && taps < 2 && age > 5_000L + taps * 7_000L) {
                    taps++
                    tapMiddle()
                }
                val site = sitePage()
                if (!onSitePage && age > FRAME_WAIT_MS && site != null && docStart && !filmSeen) {
                    // The player's frame won't start by itself: the film site's page, with the player in it.
                    onSitePage = true
                    open(site)
                    say("Opening the film's page…", 0L)
                } else if (age > (if (onSitePage) PAGE_WAIT_MS else FRAME_WAIT_MS + (if (filmSeen) FRAME_WAIT_MS else 0L)) &&
                    (onSitePage || site == null || !docStart || filmSeen)
                ) {
                    // Nothing played at all (a film that has started is never given up on: Back leaves it).
                    fail("The website's player didn't start on the TV.")
                    return
                }
            }
            handler.postDelayed(this, 1_000L)
        }
    }

    private fun tapMiddle() {
        val w = web ?: return
        if (w.width == 0 || w.height == 0) return
        val x = w.width / 2f
        val y = w.height / 2f
        val t = SystemClock.uptimeMillis()
        for ((action, at) in listOf(MotionEvent.ACTION_DOWN to t, MotionEvent.ACTION_UP to t + 80)) {
            val e = MotionEvent.obtain(t, at, action, x, y, 0)
            e.source = InputDevice.SOURCE_TOUCHSCREEN
            w.dispatchTouchEvent(e)
            e.recycle()
        }
    }

    // ---------------- the remote ----------------

    /** A command for the film, in whichever frame of the page it plays. */
    fun command(c: String, value: Double = 0.0) {
        val w = web ?: return
        w.evaluateJavascript("window.__etvCmd&&window.__etvCmd(${JSONObject.quote(c)},$value)", null)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        val first = down && e.repeatCount == 0
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> { if (first) toggle(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { if (first) { command("play"); say("▶", 1_200L) }; return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (first) { command("pause"); say("❚❚  Paused", 2_000L) }; return true }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { if (down) skip(-SKIP_S); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (down) skip(SKIP_S); return true }
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { if (first) skip(300); return true }
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { if (first) skip(-300); return true }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_INFO -> { if (first) where(); return true }
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (first && CastService.instance?.playNext(show = true) != true) say("Nothing after this in the queue", 2_500L)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (first && CastService.instance?.playPrevious(show = true) != true) say("Nothing before this in the queue", 2_500L)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> { if (first) leave(); return true }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                if (e.action == KeyEvent.ACTION_UP && !e.isCanceled) back()
                return true
            }
        }
        if (e.keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            if (first) jump(e.keyCode - KeyEvent.KEYCODE_0)
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    private fun toggle() {
        command("toggle")
        playing = !playing
        if (playing) say("▶", 1_200L) else say("❚❚  Paused  ·  ${where(false)}", 2_500L)
    }

    private fun skip(seconds: Int) {
        command("seekBy", seconds.toDouble())
        positionMs = (positionMs + seconds * 1000L).coerceAtLeast(0L).let { if (durationMs > 0) it.coerceAtMost(durationMs) else it }
        say((if (seconds < 0) "◀◀  " else "▶▶  ") + where(false), 1_800L)
    }

    /** 0: from the start; 1 – 9: 10 % – 90 % of the way through. */
    private fun jump(n: Int) {
        if (n != 0 && durationMs <= 0) return
        val to = if (n == 0) 0L else durationMs * n / 10
        command("seek", to / 1000.0)
        positionMs = to
        say(if (n == 0) "From the start" else where(false), 1_800L)
    }

    private fun where(show: Boolean = true): String {
        val text = if (durationMs > 0) "${clock(positionMs)} / ${clock(durationMs)}" else clock(positionMs)
        if (show) say(listOf(req?.title.orEmpty(), text).filter { it.isNotBlank() }.joinToString("\n"), 3_000L)
        return text
    }

    private fun back() {
        failed?.let {
            failed = null
            pages?.ended(token, false, it)
            finish()
            return
        }
        val cb = bigCallback
        if (bigView != null && cb != null) {
            cb.onCustomViewHidden()
            return
        }
        leave()
    }

    /** Back: you leave the film (eTV remembers where you got to). */
    private fun leave() {
        if (closing) return
        closing = true
        pages?.ended(token, false, null)
        finish()
    }

    /** The film finished: the queue carries on. */
    private fun finished() {
        if (closing) return
        closing = true
        pages?.ended(token, true, null)
        finish()
    }

    /** It won't play: says so on the TV for a moment, then eTV moves on. */
    private fun fail(message: String) {
        if (closing) return
        closing = true
        failed = message
        spinner.visibility = View.GONE
        say("$message\nTry another server on the website, or Screen Mirroring.", 0L)
        val t = token
        handler.postDelayed({
            if (failed == null) return@postDelayed
            failed = null
            pages?.ended(t, false, message)
            finish()
        }, 5_000L)
    }

    /** eTV stopped it (from a phone, or something else plays now). */
    fun close() {
        closing = true
        finish()
    }

    // ---------------- on screen, or not ----------------

    override fun onStart() {
        super.onStart()
        shown = true
    }

    override fun onStop() {
        shown = false
        // Home, or another app in front: the film waits (a phone, or coming back, plays it again).
        if (!isFinishing && !closing) command("pause")
        super.onStop()
    }

    override fun onDestroy() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        val p = pages
        if (p != null && p.screen === this) p.screen = null
        // Closed some other way (by Android), or while saying it won't play: eTV knows the film stopped.
        if (!closing) p?.ended(token, false, null)
        failed?.let { p?.ended(token, false, it) }
        failed = null
        web?.let {
            root.removeView(it)
            it.destroy()
        }
        web = null
        // A private film leaves nothing behind: the website's cookies and storage go.
        if (req?.incognito == true) {
            try {
                CookieManager.getInstance().removeAllCookies(null)
                WebStorage.getInstance().deleteAllData()
            } catch (_: Exception) {}
        }
        super.onDestroy()
    }

    // ---------------- the web view ----------------

    private inner class Client : WebViewClient() {
        @Deprecated("Deprecated in Java")
        override fun shouldOverrideUrlLoading(view: WebView, url: String?): Boolean = blocked(Uri.parse(url ?: ""), true, false)

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            blocked(request.url, request.isForMainFrame, Build.VERSION.SDK_INT >= 24 && request.isRedirect)

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (!docStart) view.evaluateJavascript(script, null)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (!docStart) view.evaluateJavascript(script, null)
        }

        // The web view's own process went (out of memory, a crash): only this film stops, not eTV.
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (view === web) {
                root.removeView(view)
                view.destroy()
                web = null
                fail("The website's player stopped working.")
            }
            return true
        }
    }

    /** Other apps' links never open; neither does the page jumping to another site (an ad). */
    private fun blocked(url: Uri, mainFrame: Boolean, redirect: Boolean): Boolean {
        val scheme = url.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return scheme != "about" && scheme != "blob" && scheme != "data"
        if (!mainFrame || redirect) return false
        return site(url.host) != site(Uri.parse(current).host)
    }

    private inner class Chrome : WebChromeClient() {
        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean = false

        override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
            result.cancel()
            return true
        }

        override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
            result.cancel()
            return true
        }

        override fun onJsPrompt(view: WebView, url: String?, message: String?, defaultValue: String?, result: JsPromptResult): Boolean {
            result.cancel()
            return true
        }

        override fun onJsBeforeUnload(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
            result.confirm()
            return true
        }

        override fun onPermissionRequest(request: PermissionRequest) = request.deny()

        // No grey "play" picture over a video that hasn't started.
        override fun getDefaultVideoPoster(): Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)

        // The player asked for full screen itself: its picture goes over everything.
        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            bigView?.let { root.removeView(it) }
            bigView = view
            bigCallback = callback
            root.addView(view, 1, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        override fun onHideCustomView() {
            bigView?.let { root.removeView(it) }
            bigView = null
            bigCallback = null
        }
    }

    // ---------------- little things ----------------

    /** A line on the TV for [ms] (0: until something else is said, or the film plays). */
    private fun say(text: String, ms: Long) {
        hint.text = text
        hint.visibility = View.VISIBLE
        hintUntil = if (ms > 0) SystemClock.elapsedRealtime() + ms else 0L
        if (ms > 0) handler.postDelayed({
            if (hintUntil in 1..SystemClock.elapsedRealtime()) {
                hintUntil = 0L
                hint.visibility = View.GONE
            }
        }, ms + 50)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "eTV-page"
        /** Shorter than this, a video is an ad before the film (not where you were, not "the end"). */
        private const val MIN_FILM_S = 60.0
        private const val SKIP_S = 10
        /** How long the player's frame gets to start before the film site's page is tried. */
        private const val FRAME_WAIT_MS = 25_000L
        /** And the film site's page, before eTV gives up. */
        private const val PAGE_WAIT_MS = 35_000L

        // eTV's colours: Sea blue and sand.
        private val PANEL = Color.argb(235, 14, 34, 56)
        private val LINE = Color.rgb(45, 77, 114)
        private val TEXT = Color.rgb(241, 236, 226)

        private var cached: String? = null

        /** assets/etv-page.js, read once. */
        fun pageScript(ctx: Context): String = cached ?: ctx.assets.open("etv-page.js").bufferedReader().use { it.readText() }.also { cached = it }

        /** "1:02:03" / "4:05" */
        fun clock(ms: Long): String {
            val s = (ms / 1000).coerceAtLeast(0)
            val h = s / 3600
            val m = (s % 3600) / 60
            val sec = s % 60
            return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, sec) else String.format(Locale.ROOT, "%d:%02d", m, sec)
        }

        /** "www.cdn.example.co.uk" → "example.co.uk" (near enough: the last two parts, three for co.uk). */
        fun site(host: String?): String {
            val parts = host.orEmpty().lowercase(Locale.ROOT).split('.').filter { it.isNotEmpty() }
            if (parts.size <= 2) return parts.joinToString(".")
            val n = if (parts[parts.size - 2].length <= 3 && parts.last().length == 2) 3 else 2
            return parts.takeLast(n).joinToString(".")
        }
    }
}
