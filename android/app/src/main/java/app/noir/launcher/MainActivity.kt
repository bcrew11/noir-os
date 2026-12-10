package app.noir.launcher

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.util.Base64
import android.view.KeyEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * NOIR as an Android TV / Google TV launcher.
 *
 * By default the NOIR dashboard is bundled inside the APK and runs self-contained: no NOIR server
 * or computer is needed. Apps installed from Google Play are opened natively through the
 * window.NoirAndroid bridge, which always checks the package manager first so NOIR never claims to
 * open an app that isn't installed. (Optionally, hold BACK to point NOIR at a NOIR server instead.)
 */
class MainActivity : Activity() {
    private lateinit var web: WebView
    private val prefs by lazy { getSharedPreferences("noir", MODE_PRIVATE) }
    private val bannerCache = HashMap<String, String?>()

    private val bundledUrl = "https://appassets.androidplatform.net/assets/web/index.html"
    private fun serverUrl(): String? = prefs.getString("server", null)?.takeIf { it.isNotBlank() }

    private lateinit var root: android.widget.FrameLayout

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        val assets = WebViewAssetLoader.Builder().addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this)).build()
        return WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0912"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            // Rasterize content slightly ahead of time so moving between rows doesn't wait on paint.
            settings.offscreenPreRaster = true
            // Keep NOIR's renderer at high priority while it's on screen.
            if (android.os.Build.VERSION.SDK_INT >= 26) setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true)
            isFocusable = true
            isFocusableInTouchMode = true
            addJavascriptInterface(Bridge(), "NoirAndroid")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? =
                    NowPlayingReader.intercept(req.url) ?: assets.shouldInterceptRequest(req.url)
                override fun onReceivedError(view: WebView, req: WebResourceRequest, err: WebResourceError) {
                    val url = serverUrl()
                    if (req.isForMainFrame && url != null) view.loadData(offlinePage(url), "text/html", "utf-8")
                }
                // Android may kill the page's renderer process to free memory (e.g. while YouTube or
                // Netflix is open). Unhandled, that takes the whole launcher down; instead, rebuild it.
                override fun onPageFinished(view: WebView, url: String) { if (view === web) pageLoaded = true }
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    Diag.log("renderer-gone", if (detail.didCrash()) "crashed" else "killed by the system (memory)")
                    if (view !== web) return true
                    pageLoaded = false
                    root.removeView(view)
                    view.destroy()
                    web = createWebView()
                    root.addView(web, 0, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
                    web.loadUrl((serverUrl() ?: bundledUrl).let { it + (if ('?' in it) "&" else "?") + "noboot=1" })
                    web.requestFocus()
                    return true
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Diag.init(this)
        Diag.log("start", "version ${BuildConfig.VERSION_NAME}")
        web = createWebView()
        root = android.widget.FrameLayout(this)
        root.addView(web, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        // The start-up intro (native video) plays over the page while it loads; the page then skips its own.
        introShown = intro.show(root)
        NoirBus.attach(this)
        startPhoneServer()
        Updater.check()
        acceptGoveeKey(intent)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        load()
    }

    private val intro by lazy { IntroPlayer(this, prefs) }
    private var introShown = false

    // With the native intro, the page skips its own and starts under a dark cover that fades out
    // when the intro finishes (window.__noirIntroDone), so the hand-off is a clean fade.
    private fun load() = web.loadUrl((serverUrl() ?: bundledUrl).let { if (introShown) it + (if ('?' in it) "&" else "?") + "noboot=1&nativeintro=1" else it })

    /** The intro finished (or was skipped): tell the page to fade Home in. */
    fun introDone() {
        introFinished = true
        web.evaluateJavascript("window.__noirIntroDone && window.__noirIntroDone()", null)
    }
    @Volatile private var introFinished = false

    private var backMenuShown = false

    private fun showNoirMenu() {
        Diag.log("menu", "Back held")
        val items = arrayOf("Restart NOIR", "Reload the screen", "Show diagnostics", "NOIR server (advanced)")
        AlertDialog.Builder(this)
            .setTitle("NOIR")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> { Diag.log("restart", "from the Back menu"); RestartActivity.restart(this) }
                    1 -> { Diag.log("reload", "from the Back menu"); pageLoaded = false; load() }
                    2 -> showDiagnostics()
                    3 -> askServer()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** The launcher's own log, readable even when the page can't draw. */
    private fun showDiagnostics() {
        val fmt = java.text.SimpleDateFormat("MMM d HH:mm:ss", java.util.Locale.US)
        val list = try { JSONArray(Diag.events()) } catch (_: Exception) { JSONArray() }
        val text = (maxOf(0, list.length() - 40) until list.length()).reversed().joinToString("\n") { i ->
            val o = list.getJSONObject(i)
            "${fmt.format(java.util.Date(o.optLong("t")))}  ${o.optString("e")}  ${o.optString("d")}".trim()
        }.ifEmpty { "No events yet." }
        AlertDialog.Builder(this).setTitle("NOIR diagnostics (newest first)").setMessage(text).setPositiveButton("Close", null).show()
    }

    private fun askServer() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(serverUrl() ?: "")
            hint = "Leave empty to run NOIR on this device"
        }
        AlertDialog.Builder(this)
            .setTitle("NOIR server (optional)")
            .setMessage("NOIR runs on this device by default. Only enter a NOIR server address if you run one, e.g. http://192.168.1.20:8787/")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                var url = input.text.toString().trim()
                if (url.isNotEmpty() && !url.endsWith("/")) url += "/"
                prefs.edit().putString("server", url).apply()
                load()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroy() {
        phoneServer?.stop()
        phoneServer = null
        intro.release()
        sounds.release()
        NoirBus.detach(this)
        super.onDestroy()
    }

    /* ----------------------------- phone app hosting ----------------------------- */

    private val sounds by lazy { UiSounds(this) }
    private var phoneServer: PhoneServer? = null
    private var phonePort = 0

    /** Hosts the NOIR phone app on the LAN (self-contained mode only). API calls are answered by the page. */
    private fun startPhoneServer() {
        if (serverUrl() != null) return
        for (port in listOf(8787, 8788, 8789)) {
            try {
                val srv = PhoneServer(port, { name -> try { assets.open("phone/$name") } catch (e: Exception) { null } }, object : PhoneServer.Relay {
                    override fun request(id: String, method: String, path: String, authorization: String?, body: String?, remote: String) {
                        val args = listOf(id, method, path, authorization ?: "", body ?: "", remote).joinToString(",") { JSONObject.quote(it) }
                        runJs("window.__noirPhoneRequest ? window.__noirPhoneRequest($args) : NoirAndroid.phoneRespond(${JSONObject.quote(id)}, 503, '{\"message\":\"NOIR is starting\"}')")
                    }
                    override fun socket(event: String, clientId: String, data: String?) {
                        runJs("window.__noirPhoneSocket && window.__noirPhoneSocket(${JSONObject.quote(event)}, ${JSONObject.quote(clientId)}, ${JSONObject.quote(data ?: "")})")
                    }
                })
                srv.artFor = { id -> NowPlayingReader.artBytes(id) }
                srv.startServing()
                phoneServer = srv
                phonePort = port
                return
            } catch (e: Exception) { /* port busy: try the next */ }
        }
    }

    /** The stick's LAN IPv4 address (Wi-Fi or Ethernet). */
    private fun lanAddress(): String? {
        val active = try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            cm.getLinkProperties(cm.activeNetwork)?.linkAddresses?.map { it.address }
                ?.firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }?.hostAddress
        } catch (_: Exception) { null }
        if (active != null) return active
        // Fallback that needs no permission: any up, non-loopback interface with a private IPv4.
        return try {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }?.hostAddress
        } catch (_: Exception) { null }
    }

    fun runJs(js: String) = runOnUiThread { if (::web.isInitialized) web.evaluateJavascript(js, null) }

    override fun onResume() {
        super.onResume()
        Updater.check() // at most every 6 hours
    }

    // While another app (YouTube, Netflix…) is in front, NOIR gets out of its way: the page pauses
    // what it safely can, stops pre-rendering, and puts its interface to sleep (window.__noirBackground).
    // JavaScript keeps running, so the phone remote, lights and Saved still work.
    override fun onStart() {
        super.onStart()
        if (!::web.isInitialized) return
        Diag.log("wake")
        web.onResume()
        web.settings.offscreenPreRaster = true
        web.evaluateJavascript("window.__noirBackground && window.__noirBackground(false)", null)
        scheduleWatchdog()
    }

    /**
     * Black-screen guard: a moment after NOIR comes back on screen, ask the page whether it's alive
     * and showing its interface. If it doesn't answer properly, reload it — a black screen is never
     * left in place waiting for the device to restart.
     */
    @Volatile private var pageLoaded = false
    private val watchdog = Runnable { checkPage(attempt = 1) }
    private fun scheduleWatchdog() {
        web.removeCallbacks(watchdog)
        web.postDelayed(watchdog, 3000)
    }
    private fun checkPage(attempt: Int) {
        if (!pageLoaded || isFinishing) return
        web.evaluateJavascript("(function(){try{return window.__noirAlive?window.__noirAlive():'no-hook'}catch(e){return 'error'}})()") { result ->
            val r = result?.trim('"') ?: "null"
            if (r == "ok") return@evaluateJavascript
            if (attempt < 2) { web.postDelayed({ checkPage(attempt + 1) }, 2500); return@evaluateJavascript }
            Diag.log("watchdog-reload", "page answered: $r")
            pageLoaded = false
            web.loadUrl((serverUrl() ?: bundledUrl).let { it + (if ('?' in it) "&" else "?") + "noboot=1" })
        }
    }

    override fun onStop() {
        Diag.log("sleep")
        if (::web.isInitialized) {
            web.removeCallbacks(watchdog)
            web.evaluateJavascript("window.__noirBackground && window.__noirBackground(true)", null)
            web.settings.offscreenPreRaster = false
            web.onPause()
        }
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // The system is short on memory (a streaming app needs it): drop what can be rebuilt.
        if (level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_LOW || level == TRIM_MEMORY_RUNNING_CRITICAL) {
            NowPlayingReader.trim()
            Diag.log("memory-low", "level $level")
        }
    }

    /**
     * Lets the Govee key be set from a computer instead of typing it with the remote:
     *   adb shell am start -n app.noir.launcher/.MainActivity --es govee_key <KEY>
     */
    private fun acceptGoveeKey(intent: Intent?) {
        val k = intent?.getStringExtra("govee_key") ?: return
        Govee.setKey(this, k)
        intent.removeExtra("govee_key")
        web.post { web.evaluateJavascript("window.dispatchEvent(new Event('noir-smart-home'))", null) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.hasExtra("govee_key")) { acceptGoveeKey(intent); return }
        // HOME pressed while NOIR is the launcher: go to NOIR's own Home screen.
        web.evaluateJavascript("window.dispatchEvent(new KeyboardEvent('keydown',{key:'Home'}))", null)
    }

    private var okLongSent = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Any button skips the intro (and isn't passed on to the page).
        if (intro.isShowing) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) intro.skip()
            return true
        }
        // OK / Enter: decided here, not by the WebView, which turns a held button into a stream of
        // separate presses. A tap sends one "ok" on release; holding ≥ 550 ms sends one long press.
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount == 0) okLongSent = false
                    else if (!okLongSent && event.eventTime - event.downTime >= 550) {
                        okLongSent = true
                        web.evaluateJavascript("window.__noirOk && window.__noirOk(true)", null)
                    }
                }
                KeyEvent.ACTION_UP -> if (!okLongSent && !event.isCanceled) web.evaluateJavascript("window.__noirOk && window.__noirOk(false)", null)
            }
            return true
        }
        // Long-press BACK opens the (optional) server dialog; BACK never exits the launcher.
        // BACK never exits the launcher. Holding it ~1.5 s opens NOIR's own (native) menu, which works
        // even if the page is black or frozen: Restart NOIR, Reload screen, Diagnostics, server.
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount == 0) backMenuShown = false
                    else if (!backMenuShown && event.eventTime - event.downTime >= 1500) { backMenuShown = true; showNoirMenu() }
                }
                KeyEvent.ACTION_UP -> if (!backMenuShown && !event.isCanceled) {
                    web.evaluateJavascript("window.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape'}))", null)
                }
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    inner class Bridge {
        /** "android-tv" = self-contained (bundled) mode; "android-tv-server" = using a NOIR server. */
        @JavascriptInterface
        fun platform(): String = if (serverUrl() == null) "android-tv" else "android-tv-server"

        /** First installed, launchable package among the candidates, else an installed app with the same name. */
        @JavascriptInterface
        fun findApp(candidatesJson: String, label: String): String? {
            val candidates = JSONArray(candidatesJson)
            for (i in 0 until candidates.length()) {
                val pkg = candidates.getString(i)
                if (launchIntent(pkg) != null) return pkg
            }
            return installed().firstOrNull { it.second.equals(label, ignoreCase = true) }?.first
        }

        @JavascriptInterface
        fun launch(pkg: String): String {
            val intent = launchIntent(pkg) ?: return JSONObject(mapOf("ok" to false, "message" to "Not installed on this device")).toString()
            runOnUiThread { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            return JSONObject(mapOf("ok" to true, "message" to "Opened")).toString()
        }

        @JavascriptInterface
        fun installedApps(): String = JSONArray(installed().map { JSONArray(listOf(it.first, it.second)) }).toString()

        /** The app's own TV banner (or icon) as a PNG data URL — the same artwork the system launcher shows. */
        @JavascriptInterface
        fun appBanner(pkg: String): String? = bannerCache.getOrPut(pkg) {
            try {
                val info = packageManager.getApplicationInfo(pkg, 0)
                val d = packageManager.getApplicationBanner(info) ?: return@getOrPut null
                toDataUrl(d, 320, 180)
            } catch (e: Exception) { null }
        }

        @JavascriptInterface
        fun openStore(pkg: String): Boolean {
            val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return try { runOnUiThread { startActivity(market) }; true } catch (e: Exception) { false }
        }

        /** Sends a media key to whichever app currently owns media playback. */
        @JavascriptInterface
        fun mediaKey(key: String) {
            val code = when (key) {
                "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            }
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val t = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
            am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
        }

        /**
         * Resume a media app that was closed: a Play media-button broadcast sent straight to that app
         * (it starts its own playback service in the background, without opening the app). Returns
         * false if the app has no media-button receiver.
         */
        @JavascriptInterface
        fun wakeMediaApp(pkg: String): Boolean {
            val probe = Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg)
            if (packageManager.queryBroadcastReceivers(probe, 0).isEmpty()) return false
            val t = SystemClock.uptimeMillis()
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                sendBroadcast(Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg)
                    .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(t, t, action, KeyEvent.KEYCODE_MEDIA_PLAY, 0)))
            }
            return true
        }

        /** What's playing, from the active media session. Needs notification access (see MediaListener). */
        @JavascriptInterface
        fun nowPlaying(): String = NowPlayingReader.read(this@MainActivity)

        @JavascriptInterface
        fun openNotificationAccess(): Boolean = try {
            runOnUiThread { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            true
        } catch (e: Exception) { false }

        /** True when NOIR is the selected system screensaver. */
        /** URL phones should open, e.g. http://192.168.4.130:8787/phone/ (null if not hosting). */
        @JavascriptInterface
        fun phoneUrl(): String? = if (phoneServer == null) null else lanAddress()?.let { "http://$it:$phonePort/phone/" }

        /** The start-up sound (pre-rendered, bundled with the page), played natively so autoplay rules don't apply. */
        /** For a page that loads after the intro already ended. */
        @JavascriptInterface
        fun introFinished(): Boolean = introFinished || !introShown

        /** While music plays, keep the device (and so the TV) from going to sleep, like a video app does. */
        @JavascriptInterface
        fun keepAwake(on: Boolean) = runOnUiThread {
            if (on) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        /** Diagnostics: the launcher's log (JSON), and a way for the page to add to it. */
        @JavascriptInterface
        fun diagEvents(): String = Diag.events()

        @JavascriptInterface
        fun diagLog(event: String, detail: String) = Diag.log(event.take(40), detail.take(400))

        /** Settings → System → Restart NOIR: a full restart (fresh process), intro included. */
        @JavascriptInterface
        fun restart() = runOnUiThread { RestartActivity.restart(this@MainActivity) }

        /** The page mirrors the settings the native intro needs (read at the next launch, before the page loads). */
        @JavascriptInterface
        fun setIntroPrefs(motion: String, sound: Boolean, volume: Float) {
            prefs.edit().putString("intro.motion", motion).putBoolean("intro.sound", sound).putFloat("intro.volume", volume).apply()
        }

        @JavascriptInterface
        fun playBootSound(volume: Float) {
            runOnUiThread {
                try {
                    val fd = assets.openFd("web/boot-sound.m4a")
                    android.media.MediaPlayer().apply {
                        setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_GAME).setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                        setDataSource(fd.fileDescriptor, fd.startOffset, fd.length)
                        fd.close()
                        val v = volume.coerceIn(0f, 1f)
                        setVolume(v, v)
                        setOnCompletionListener { it.release() }
                        setOnErrorListener { mp, _, _ -> mp.release(); true }
                        setOnPreparedListener { it.start() }
                        prepareAsync() // off the UI thread: the animation's first frames aren't held up
                    }
                } catch (_: Exception) { /* no sound file or no audio: stay silent */ }
            }
        }

        @JavascriptInterface
        fun soundLoad(key: String, wavBase64: String) { try { sounds.load(key, wavBase64) } catch (_: Exception) { } }

        @JavascriptInterface
        fun soundPlay(key: String, volume: Float): Boolean = try { sounds.play(key, volume) } catch (_: Exception) { false }

        @JavascriptInterface
        fun phoneRespond(id: String, status: Int, body: String) { phoneServer?.complete(id, status, body) }

        @JavascriptInterface
        fun phoneSend(clientId: String, text: String) { phoneServer?.send(clientId, text) }

        @JavascriptInterface
        fun phoneClose(clientId: String) { phoneServer?.close(clientId) }

        @JavascriptInterface
        fun isScreensaver(): Boolean {
            val flat = Settings.Secure.getString(contentResolver, "screensaver_components") ?: return false
            return flat.split(',').any { ComponentName.unflattenFromString(it)?.className == NoirDream::class.java.name }
        }

        @JavascriptInterface
        fun openScreensaverSettings(): Boolean = try {
            runOnUiThread { startActivity(Intent(Settings.ACTION_DREAM_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }; true
        } catch (e: Exception) { false }

        @JavascriptInterface
        fun keyServiceEnabled(): Boolean = NoirKeyService.isEnabled(this@MainActivity)

        @JavascriptInterface
        fun openAccessibilitySettings(): Boolean = try {
            runOnUiThread { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }; true
        } catch (e: Exception) { false }

        /** Async: the next non-navigation button press arrives via window.__noirNative(callbackId, keyCode, name). */
        @JavascriptInterface
        fun learnKey(callbackId: String) {
            NoirKeyService.learn = { code, name ->
                web.evaluateJavascript("window.__noirNative && window.__noirNative(${JSONObject.quote(callbackId)}, $code, ${JSONObject.quote(name)})", null)
            }
        }

        @JavascriptInterface
        fun cancelLearnKey() { NoirKeyService.learn = null }

        @JavascriptInterface
        fun keyMappings(): String = NoirKeyService.mappings(this@MainActivity).toString()

        @JavascriptInterface
        fun setKeyMapping(keyCode: Int, actionJson: String?): Boolean {
            if (keyCode in NoirKeyService.PROTECTED) return false
            NoirKeyService.setMapping(this@MainActivity, keyCode, actionJson)
            return true
        }

        @JavascriptInterface
        fun goveeHasKey(): Boolean = Govee.hasKey(this@MainActivity)

        @JavascriptInterface
        fun goveeSetKey(key: String) = Govee.setKey(this@MainActivity, key)

        /** Async: result arrives via window.__noirNative(callbackId, status, body). */
        @JavascriptInterface
        fun goveeRequest(callbackId: String, method: String, path: String, body: String?) {
            Govee.request(this@MainActivity, method, path, body) { status, text ->
                val js = "window.__noirNative && window.__noirNative(${JSONObject.quote(callbackId)}, $status, ${JSONObject.quote(text)})"
                runOnUiThread { web.evaluateJavascript(js, null) }
            }
        }

        /** Title + thumbnail for a saved link (page metadata), fetched natively to avoid CORS. */
        @JavascriptInterface
        fun fetchMeta(callbackId: String, url: String) {
            Thread {
                val meta = try { LinkMeta.fetch(url) } catch (e: Exception) { JSONObject().put("error", e.message ?: "failed") }
                val js = "window.__noirNative && window.__noirNative(${JSONObject.quote(callbackId)}, ${JSONObject.quote(meta.toString())}, null)"
                runOnUiThread { web.evaluateJavascript(js, null) }
            }.start()
        }

        /**
         * Try several ways to open something, in order; the first one Android can resolve is used.
         * Each: {data, action?, pkg?, component? "pkg/.Activity", flags?, extras?{k: string}}.
         * Lets the page use app-specific deep links (e.g. Netflix's netflix://title/<id>).
         */
        @JavascriptInterface
        fun openIntents(json: String): String {
            val list = try { JSONArray(json) } catch (e: Exception) { return JSONObject(mapOf("ok" to false, "message" to "Bad request")).toString() }
            for (i in 0 until list.length()) {
                val o = list.optJSONObject(i) ?: continue
                val uri = Uri.parse(o.optString("data"))
                if (uri.scheme == null || uri.scheme == "javascript" || uri.scheme == "file" || uri.scheme == "content") continue
                val intent = Intent(o.optString("action", Intent.ACTION_VIEW), uri)
                o.optString("pkg").takeIf { it.isNotEmpty() }?.let { intent.setPackage(it) }
                o.optString("component").takeIf { it.contains('/') }?.let { intent.component = ComponentName.unflattenFromString(it) }
                intent.addFlags(if (o.has("flags")) o.optInt("flags") else Intent.FLAG_ACTIVITY_NEW_TASK)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                o.optJSONObject("extras")?.let { ex -> ex.keys().forEach { k -> intent.putExtra(k, ex.optString(k)) } }
                if (intent.resolveActivity(packageManager) == null) continue
                return try {
                    runOnUiThread { startActivity(intent) }
                    JSONObject(mapOf("ok" to true, "message" to "Opened", "step" to i)).toString()
                } catch (e: Exception) { continue }
            }
            return JSONObject(mapOf("ok" to false, "message" to "No app on this device can open that")).toString()
        }

        /** Open a link in a specific app (falls back to whatever app handles it). */
        @JavascriptInterface
        fun openUrl(url: String, pkg: String?): String {
            val uri = Uri.parse(url)
            if (uri.scheme != "https" && uri.scheme != "http") return JSONObject(mapOf("ok" to false, "message" to "Not a web link")).toString()
            val base = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val tries = listOfNotNull(pkg?.takeIf { it.isNotEmpty() }?.let { Intent(base).setPackage(it) }, base)
            for (intent in tries) {
                if (intent.resolveActivity(packageManager) != null) {
                    return try {
                        runOnUiThread { startActivity(intent) }
                        JSONObject(mapOf("ok" to true, "message" to "Opened", "inApp" to (intent.`package` != null))).toString()
                    } catch (e: Exception) { JSONObject(mapOf("ok" to false, "message" to (e.message ?: "Couldn't open it"))).toString() }
                }
            }
            return JSONObject(mapOf("ok" to false, "message" to "No app on this device can open that link")).toString()
        }

        @JavascriptInterface
        fun updateStatus(): String = Updater.status().toString()

        @JavascriptInterface
        fun checkForUpdate() = Updater.check(force = true)

        @JavascriptInterface
        fun installUpdate() = Updater.install(this@MainActivity)

        @JavascriptInterface
        fun openSystemSettings() {
            runOnUiThread { startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    private fun toDataUrl(d: Drawable, maxW: Int, maxH: Int): String = Images.toDataUrl(d, maxW, maxH)

    private fun launchIntent(pkg: String): Intent? =
        packageManager.getLeanbackLaunchIntentForPackage(pkg) ?: packageManager.getLaunchIntentForPackage(pkg)

    private var installedCache: Pair<Long, List<Pair<String, String>>>? = null

    /** Launchable apps, cached briefly: querying the package manager is slow on streaming sticks. */
    private fun installed(): List<Pair<String, String>> {
        installedCache?.let { (at, list) -> if (SystemClock.elapsedRealtime() - at < 15_000) return list }
        return scanInstalled().also { installedCache = SystemClock.elapsedRealtime() to it }
    }

    private fun scanInstalled(): List<Pair<String, String>> {
        val pm = packageManager
        val out = LinkedHashMap<String, String>()
        for (cat in listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
            val q = Intent(Intent.ACTION_MAIN).addCategory(cat)
            for (ri in pm.queryIntentActivities(q, PackageManager.MATCH_ALL)) {
                val p = ri.activityInfo.packageName
                if (p != packageName) out.putIfAbsent(p, ri.loadLabel(pm).toString())
            }
        }
        return out.toList()
    }

    private fun offlinePage(url: String) = """
        <html><body style="background:#0B0912;color:#F8F7FC;font-family:sans-serif;display:flex;align-items:center;justify-content:center;height:100vh;margin:0">
        <div style="text-align:center;max-width:70%"><h1 style="font-weight:500;letter-spacing:.4em">NOIR</h1>
        <p style="color:#A9A3BA;font-size:22px">Can't reach the NOIR server at $url.<br>Retrying…<br><br>Hold BACK and clear the address to run NOIR on this device instead.</p></div>
        <script>setTimeout(function(){location.href='$url'},5000)</script></body></html>
    """.trimIndent()
}
