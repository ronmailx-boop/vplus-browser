package app.vplusstudio.browser

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebRequestError

class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var gecko: GeckoView
    private lateinit var urlBar: EditText
    private lateinit var progress: ProgressBar
    private lateinit var agentStatus: TextView
    private lateinit var btnPause: Button
    private lateinit var agentBar: LinearLayout

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** One browser tab: its own Gecko session, page bridge and navigation state. */
    inner class Tab(val session: GeckoSession) {
        val bridge = PageBridge(this@MainActivity)
        var url = ""
        var title = ""
        var canGoBack = false
        var canGoForward = false
        var opener: Tab? = null
        var desktopFallback = false
        /** Small picture of the page for the tab grid (taken when the grid opens or the tab is left). */
        var thumb: android.graphics.Bitmap? = null
    }

    val tabs = ArrayList<Tab>()
    lateinit var current: Tab
        private set
    private var extension: WebExtension? = null
    private lateinit var tabCount: TextView

    // The agent and the rest of the UI always act on the current tab.
    val session: GeckoSession get() = current.session
    val bridge: PageBridge get() = current.bridge
    val currentUrl: String get() = current.url
    val currentTitle: String get() = current.title
    val canGoBack: Boolean get() = current.canGoBack
    val canGoForward: Boolean get() = current.canGoForward

    private lateinit var agent: Agent
    private lateinit var relay: RelayClient

    var paused = false
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        // With edge-to-edge (targetSdk 35+) the window no longer shrinks for the keyboard: pad the content by
        // the larger of the system bars and the keyboard, so the bottom (Claude's send arrow) stays visible.
        val root = findViewById<View>(android.R.id.content)
        // Edge-to-edge ignores statusBarColor: paint the strip behind the status bar (and navigation bar) dark blue,
        // so the phone's white clock and icons stay visible instead of white on white.
        root.setBackgroundColor(0xFF1F3A5F.toInt())
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
            val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            android.view.WindowInsets.CONSUMED
        }

        gecko = findViewById(R.id.gecko)
        urlBar = findViewById(R.id.urlBar)
        progress = findViewById(R.id.progress)
        agentStatus = findViewById(R.id.agentStatus)
        btnPause = findViewById(R.id.btnPause)
        agentBar = findViewById(R.id.agentBar)

        tabCount = findViewById(R.id.tabCount)
        tabCount.setOnClickListener { showTabs() }

        val runtime = (application as App).runtime
        applyAdBlocking()
        val saved = prefs.tabUrls
        val urls = if (saved.isEmpty()) listOf(prefs.lastUrl) else saved
        urls.forEach { u -> newTab(u, switch = false).thumb = loadThumb(u) }
        switchTo(tabs[prefs.tabIndex.coerceIn(0, tabs.size - 1)])
        intent?.data?.let { newTab(it.toString()) }

        runtime.webExtensionController
            .ensureBuiltIn("resource://android/assets/agent/", "agent@vplus.app")
            .accept({ ext -> if (ext != null) attachExtension(ext) },
                { e -> showStatus("שגיאה בטעינת רכיב הסוכן: " + (e?.message ?: "")) })

        agent = Agent(this)
        relay = RelayClient(
            urlProvider = { prefs.relayUrl },
            tokenProvider = { prefs.token },
            onState = ::onRelayState,
            onCommand = { cmd -> agent.handle(cmd) { reply -> relay.send(reply) } },
        )

        // Same as the phone's Back: go back in the tab, or close a tab that has nothing to go back to.
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener {
            when {
                canGoBack -> session.goBack()
                tabs.size > 1 -> closeTab(current)
            }
        }
        findViewById<ImageButton>(R.id.btnReload).setOnClickListener { session.reload() }
        findViewById<ImageButton>(R.id.btnMenu).setOnClickListener { showMenu() }
        btnPause.setOnClickListener { togglePause() }
        // Tapping the blue Claude bar opens / hides the Claude Code conversation under the page.
        agentBar.setOnClickListener { toggleClaudePanel() }
        agentBar.setOnLongClickListener { toggleBigPanel(); true }
        agentStatus.setOnLongClickListener { toggleBigPanel(); true }
        agentStatus.setOnClickListener { toggleClaudePanel() }
        findViewById<TextView>(R.id.panelToggle).setOnClickListener { toggleClaudePanel() }
        setupTextPinch()
        urlBar.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                loadInput(urlBar.text.toString())
                hideKeyboard()
                true
            } else false
        }

        if (prefs.remoteEnabled) relay.start() else onRelayState(RelayClient.State.OFF, "")
        App.lastCrash(this)?.let { crash ->
            AlertDialog.Builder(this)
                .setTitle("האפליקציה נסגרה בפעם הקודמת בגלל שגיאה")
                .setMessage("Claude יכול לקרוא את הפרטים (פקודת info). פרטים:\n\n" + crash.take(600))
                .setPositiveButton("הבנתי", null)
                .show()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.data?.let { newTab(it.toString()) }
    }

    override fun onPause() {
        super.onPause()
        captureThumb {}
    }

    override fun onResume() {
        super.onResume()
        session.setActive(true)
        // After the app was in the background the old socket may be dead without OkHttp knowing yet:
        // always reconnect so the status bar never shows a stale "connected".
        if (prefs.remoteEnabled) relay.restart()
    }

    /** Android may kill Gecko's content process while we are in the background: reopen and reload. */
    fun recoverSession(reason: String, tab: Tab = current) {
        if (!tab.session.isOpen) tab.session.open((application as App).runtime)
        tab.session.loadUri(tab.url.ifEmpty { prefs.lastUrl })
        if (tab === current) showStatus("הדף נטען מחדש ($reason)")
    }

    override fun onDestroy() {
        relay.stop()
        scope.cancel()
        tabs.forEach { it.session.close() }
        claudeSession?.close()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            claudePanelOpen -> toggleClaudePanel()
            canGoBack -> session.goBack()
            tabs.size > 1 -> closeTab(current)
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    private fun buildSettings(): GeckoSessionSettings {
        val b = GeckoSessionSettings.Builder()
        if (prefs.desktopMode) {
            b.userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_DESKTOP)
            b.viewportMode(GeckoSessionSettings.VIEWPORT_MODE_DESKTOP)
        }
        return b.build()
    }

    // ---- text size per site (two-finger pinch) ----

    /** The site key for per-site text size: host without "www." / "m.". */
    fun siteKey(url: String = currentUrl): String {
        val h = try { Uri.parse(url).host ?: "" } catch (_: Exception) { "" }
        return h.lowercase().removePrefix("www.").removePrefix("m.")
    }

    fun textScale(): Float = prefs.siteScale(siteKey())

    private var appliedScale = -1f

    /** Applies the current site's text size to the engine (cheap; called on page and tab changes). */
    fun applySiteTextSize() {
        // The engine has one text size for all pages and it always follows the current site. The Claude panel
        // gets its own size through its page (pushPanelText), so opening or closing the panel never changes the
        // page above it (changing it left zoomed-out pages like Gmail stuck at the wrong width).
        val s = textScale().coerceIn(1f, 2f)
        pushPanelText()
        if (s == appliedScale) return
        appliedScale = s
        pushPanelText()
        val settings = (application as App).runtime.settings
        settings.setAutomaticFontSizeAdjustment(false)
        settings.setFontSizeFactor(s)
        refitPage()
    }

    private var pushedPanelPct = -1

    /** Sets the panel's text size relative to the engine's: claude.ai sizes everything in rem (root font size). */
    private fun pushPanelText() {
        val pb = claudeBridge ?: return
        if (!pb.connected || appliedScale <= 0f) return
        val pct = Math.round(prefs.panelScale.coerceIn(1f, 1.5f) / appliedScale * 100f)
        if (pct == pushedPanelPct) return
        pushedPanelPct = pct
        scope.launch {
            try {
                pb.call("js", org.json.JSONObject().put("code", "document.documentElement.style.fontSize='" + pct + "%';1"), 5_000)
            } catch (_: Exception) {
                pushedPanelPct = -1
            }
        }
    }

    /**
     * The text size changes the CSS pixel size, but Gecko keeps the old zoom of a zoomed-out page (Gmail's desktop
     * site, Facebook), which then fills only part of the width. A width change makes it fit the page again, as after
     * rotating the phone: narrow the page view by one pixel for a moment.
     */
    private fun refitPage() {
        if (!::gecko.isInitialized) return
        gecko.postDelayed({
            val lp = gecko.layoutParams
            val w = gecko.width
            if (w <= 1) return@postDelayed
            val old = lp.width
            lp.width = w - 1
            gecko.layoutParams = lp
            gecko.postDelayed({
                lp.width = old
                gecko.layoutParams = lp
            }, 200)
        }, 300)
    }

    /**
     * "Fit to screen width": zooms the page out until it fits the screen. A real pinch on the page changes the text
     * size (attachPinch), so a page that Gecko left zoomed in (seen in YouTube Studio, desktop mode: only a third of
     * the width visible) could not be zoomed out. This sends a synthetic two-finger pinch straight to Gecko's pan/zoom
     * controller, past that listener; Gecko stops at its minimum zoom, which is the page width. Two gestures, in case
     * one is not enough. A page that already fits does not change.
     */
    fun fitToWidth() {
        if (!::gecko.isInitialized) return
        val w = gecko.width.toFloat()
        val h = gecko.height.toFloat()
        if (w < 50f || h < 50f) return
        val pzc = gecko.panZoomController
        val cx = w / 2f
        val cy = h / 2f
        val steps = 10
        val frame = 16L
        fun ev(down: Long, time: Long, action: Int, d: Float, pointers: Int): android.view.MotionEvent {
            val props = Array(pointers) { i ->
                android.view.MotionEvent.PointerProperties().apply { id = i; toolType = android.view.MotionEvent.TOOL_TYPE_FINGER }
            }
            val coords = Array(pointers) { i ->
                android.view.MotionEvent.PointerCoords().apply {
                    x = if (i == 0) cx - d else cx + d; y = cy; pressure = 1f; size = 1f
                }
            }
            return android.view.MotionEvent.obtain(down, time, action, pointers, props, coords, 0, 0, 1f, 1f, 0, 0,
                android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
        }
        fun send(e: android.view.MotionEvent) {
            try { pzc.onTouchEvent(e) } catch (_: Exception) {}
            e.recycle()
        }
        fun gesture(startDelay: Long) {
            val far = w * 0.42f
            val near = w * 0.04f
            val secondDown = android.view.MotionEvent.ACTION_POINTER_DOWN or (1 shl android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            val secondUp = android.view.MotionEvent.ACTION_POINTER_UP or (1 shl android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            gecko.postDelayed({
                val t0 = android.os.SystemClock.uptimeMillis()
                send(ev(t0, t0, android.view.MotionEvent.ACTION_DOWN, far, 1))
                send(ev(t0, t0, secondDown, far, 2))
                for (s in 1..steps) {
                    gecko.postDelayed({
                        val d = far + (near - far) * s / steps
                        send(ev(t0, android.os.SystemClock.uptimeMillis(), android.view.MotionEvent.ACTION_MOVE, d, 2))
                    }, s * frame)
                }
                gecko.postDelayed({
                    val t = android.os.SystemClock.uptimeMillis()
                    send(ev(t0, t, secondUp, near, 2))
                    send(ev(t0, t, android.view.MotionEvent.ACTION_UP, near, 1))
                }, (steps + 1) * frame)
            }, startDelay)
        }
        gesture(0)
        gesture((steps + 2) * frame + 250)
    }

    /** Sets the text size of the current site (1.0..2.0) and applies it right away. */
    fun setSiteTextSize(scale: Float, announce: Boolean) {
        val s = (Math.round(scale.coerceIn(1f, 2f) * 10f) / 10f)
        val key = siteKey()
        prefs.setSiteScale(key, s)
        applySiteTextSize()
        if (announce) Toast.makeText(this, "גודל טקסט ב-" + key + ": " + Math.round(s * 100) + "%", Toast.LENGTH_SHORT).show()
    }

    private var pinchScale = 1f

    /**
     * Two fingers change a text size live (steps of 10%): on the page the size of this site (100..200%),
     * in the Claude panel the panel's size (100..150%). One finger still goes to the page as usual.
     */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun attachPinch(target: View, max: Float, get: () -> Float, set: (Float, Boolean) -> Unit) {
        val detector = android.view.ScaleGestureDetector(this,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(d: android.view.ScaleGestureDetector): Boolean {
                    pinchScale = get()
                    return true
                }

                override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
                    pinchScale = (pinchScale * d.scaleFactor).coerceIn(1f, max)
                    val stepped = Math.round(pinchScale * 10f) / 10f
                    if (stepped != get()) set(stepped, false)
                    return true
                }

                override fun onScaleEnd(d: android.view.ScaleGestureDetector) = set(get(), true)
            })
        var pinching = false
        target.setOnTouchListener { v, ev ->
            detector.onTouchEvent(ev)
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_POINTER_DOWN -> if (!pinching) {
                    pinching = true
                    // The page already got the first finger: cancel it so it does not scroll or click.
                    val cancel = android.view.MotionEvent.obtain(ev)
                    cancel.action = android.view.MotionEvent.ACTION_CANCEL
                    v.onTouchEvent(cancel)
                    cancel.recycle()
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    val was = pinching
                    pinching = false
                    if (was) return@setOnTouchListener true
                }
            }
            pinching
        }
    }

    private fun setupTextPinch() {
        attachPinch(gecko, 2f, { textScale() }, { v, announce -> setSiteTextSize(v, announce) })
        attachPinch(findViewById(R.id.claudeGecko), 1.5f, { prefs.panelScale }, { v, announce -> setPanelTextSize(v, announce) })
    }

    /** Text size of the Claude panel (100..150%); the page above keeps its own size. */
    fun setPanelTextSize(scale: Float, announce: Boolean) {
        val s = Math.round(scale.coerceIn(1f, 1.5f) * 10f) / 10f
        prefs.panelScale = s
        applySiteTextSize()
        if (announce) Toast.makeText(this, "גודל טקסט בשיחה: " + Math.round(s * 100) + "%", Toast.LENGTH_SHORT).show()
    }

    private fun choosePanelTextSize() {
        val options = intArrayOf(100, 110, 120, 130, 140, 150)
        val now = Math.round(prefs.panelScale * 100)
        val labels = options.map { (if (now == it) "● " else "") + it + "%" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("גודל טקסט בשיחה עם Claude")
            .setItems(labels) { _, i -> setPanelTextSize(options[i] / 100f, announce = true) }
            .setNegativeButton("ביטול", null)
            .show()
    }

    private fun chooseTextSize() {
        val options = intArrayOf(100, 125, 150, 175, 200)
        val now = Math.round(textScale() * 100)
        val labels = options.map { (if (now == it) "● " else "") + it + "%" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("גודל טקסט ב-" + siteKey())
            .setItems(labels) { _, i -> setSiteTextSize(options[i] / 100f, announce = true) }
            .setNegativeButton("ביטול", null)
            .show()
    }

    fun setDesktopMode(desktop: Boolean) {
        if (prefs.desktopMode == desktop) return
        prefs.desktopMode = desktop
        applyDesktopMode()
    }

    /** Switch between mobile and desktop site right away (user agent + viewport), then reload. */
    private fun applyDesktopMode() {
        val d = prefs.desktopMode
        for (t in tabs) {
            t.session.settings.userAgentMode =
                if (d) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP else GeckoSessionSettings.USER_AGENT_MODE_MOBILE
            t.session.settings.viewportMode =
                if (d) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP else GeckoSessionSettings.VIEWPORT_MODE_MOBILE
        }
        session.reload()
        Toast.makeText(this, if (d) "מצב מחשב" else "מצב נייד", Toast.LENGTH_SHORT).show()
    }

    var extensionAttached = false
        private set

    private fun attachExtension(ext: WebExtension) {
        extension = ext
        extensionAttached = true
        claudeSession?.let { cs -> claudeBridge?.let { cs.webExtensionController.setMessageDelegate(ext, it, "browser") } }
        for (t in tabs) {
            t.session.webExtensionController.setMessageDelegate(ext, t.bridge, "browser")
            // Pages may have loaded before the extension was ready; reload so their script connects.
            if (t.session.isOpen) t.session.reload()
        }
    }

    // ---- tabs ----

    /** Creates a tab. With [url] == null the session is left closed (Gecko opens it for window.open). */
    fun newTab(url: String?, switch: Boolean = true, opener: Tab? = null): Tab {
        val tab = Tab(GeckoSession(buildSettings()))
        tab.opener = opener
        setupDelegates(tab)
        // Ads off everywhere: every new page of this tab hides its ads as soon as its script connects.
        tab.bridge.onTopReady = { if (prefs.hideAds) scope.launch { try { tab.bridge.call("hideads", org.json.JSONObject(), 10_000) } catch (_: Exception) {} } }
        extension?.let { tab.session.webExtensionController.setMessageDelegate(it, tab.bridge, "browser") }
        val i = if (opener != null) tabs.indexOf(opener) + 1 else tabs.size
        tabs.add(i.coerceIn(0, tabs.size), tab)
        if (url != null) {
            tab.session.open((application as App).runtime)
            tab.url = url
            tab.session.loadUri(url)
        }
        if (switch) switchTo(tab)
        saveTabs()
        return tab
    }

    fun switchTo(tab: Tab) {
        if (!tab.session.isOpen) {
            // Gecko is still opening a window.open() session; try again shortly.
            gecko.postDelayed({ if (tab in tabs) switchTo(tab) }, 100)
            return
        }
        if (::current.isInitialized && current !== tab) current.session.setActive(false)
        current = tab
        if (gecko.session !== tab.session) {
            gecko.releaseSession()
            gecko.setSession(tab.session)
        }
        tab.session.setActive(true)
        if (!urlBar.hasFocus()) urlBar.setText(tab.url)
        applySiteTextSize()
        progress.visibility = View.GONE
        updateTabCount()
        saveTabs()
    }

    fun closeTab(tab: Tab) {
        val i = tabs.indexOf(tab)
        if (i < 0) return
        tabs.removeAt(i)
        if (tabs.isEmpty()) newTab(Prefs.HOME, switch = false)
        if (tab === current) {
            val next = tab.opener?.takeIf { it in tabs } ?: tabs[(i - 1).coerceAtLeast(0).coerceAtMost(tabs.size - 1)]
            switchTo(next)
        }
        gecko.post { tab.session.close() }
        updateTabCount()
        saveTabs()
    }

    private fun updateTabCount() {
        if (!::tabCount.isInitialized) return
        tabCount.text = tabs.size.toString()
    }

    private fun saveTabs() {
        if (!::current.isInitialized) return
        prefs.tabUrls = tabs.map { it.url }.filter { it.startsWith("http") }
        prefs.tabIndex = tabs.filter { it.url.startsWith("http") }.indexOf(current).coerceAtLeast(0)
    }

    /** Takes a small picture of the visible tab (top of the page, 3:4), then runs [then] on the UI thread. */
    private fun captureThumb(then: () -> Unit) {
        val tab = if (::current.isInitialized) current else return then()
        if (gecko.session !== tab.session) return then()
        try {
            gecko.capturePixels().accept({ bmp ->
                if (bmp != null && bmp.width > 0) {
                    val w = 360
                    val scale = w.toFloat() / bmp.width
                    val h = (w * 4 / 3).coerceAtMost((bmp.height * scale).toInt())
                    val scaled = android.graphics.Bitmap.createScaledBitmap(bmp, w, (bmp.height * scale).toInt().coerceAtLeast(1), true)
                    tab.thumb = android.graphics.Bitmap.createBitmap(scaled, 0, 0, w, h.coerceAtLeast(1))
                    if (scaled !== tab.thumb) scaled.recycle()
                    saveThumb(tab)
                }
                then()
            }, { then() })
        } catch (e: Exception) {
            then()
        }
    }

    private fun thumbFile(url: String) =
        java.io.File(java.io.File(cacheDir, "thumbs").apply { mkdirs() }, Integer.toHexString(url.hashCode()) + ".jpg")

    /** Pictures are kept on disk by page address, so the grid still shows them after the app restarts. */
    private fun saveThumb(tab: Tab) {
        val b = tab.thumb ?: return
        val url = tab.url.takeIf { it.startsWith("http") } ?: return
        try {
            thumbFile(url).outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 75, it) }
        } catch (_: Exception) {
        }
    }

    private fun loadThumb(url: String): android.graphics.Bitmap? = try {
        thumbFile(url).takeIf { it.exists() }?.let { android.graphics.BitmapFactory.decodeFile(it.path) }
    } catch (_: Exception) {
        null
    }

    /** Tabs as a grid of page pictures (like Chrome): tap a card to open it, ✕ to close it. */
    private fun showTabs() = captureThumb { showTabGrid() }

    private fun showTabGrid() {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(8), px(4), px(8), px(4))
        }
        val scroll = android.widget.ScrollView(this).apply { addView(grid) }
        val dialog = AlertDialog.Builder(this)
            .setTitle("כרטיסיות (" + tabs.size + ")")
            .setView(scroll)
            .setPositiveButton("+ כרטיסייה חדשה") { _, _ -> newTab(Prefs.HOME); urlBar.requestFocus() }
            .setNegativeButton("סגור", null)
            .create()
        val blue = 0xFF1F3A5F.toInt()
        var row: LinearLayout? = null
        var currentCard: View? = null
        val active = current
        tabs.forEachIndexed { i, t ->
            val isActive = t === active
            if (i % 2 == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                grid.addView(row)
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 10 * dp
                    setColor(0xFFF1F3F6.toInt())
                    setStroke(if (isActive) px(3) else px(1), if (isActive) blue else 0xFFCCD2DA.toInt())
                }
                setPadding(px(3), px(3), px(3), px(3))
                clipToOutline = true
                setOnClickListener { dialog.dismiss(); if (t !== active) switchTo(t) }
            }
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            head.addView(TextView(this).apply {
                text = t.title.ifEmpty { siteKey(t.url).ifEmpty { "דף חדש" } }
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                textSize = 13f
                setTextColor(0xFF222222.toInt())
                setPadding(px(6), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            head.addView(TextView(this).apply {
                text = "✕"
                textSize = 16f
                contentDescription = "סגור כרטיסייה"
                setPadding(px(10), px(6), px(8), px(6))
                setOnClickListener {
                    closeTab(t)
                    dialog.dismiss()
                    if (tabs.size > 1) showTabGrid()
                }
            })
            card.addView(head)
            val pic: View = t.thumb?.let { b ->
                android.widget.ImageView(this).apply {
                    setImageBitmap(b)
                    scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    setBackgroundColor(0xFFFFFFFF.toInt())
                }
            } ?: TextView(this).apply {
                // No picture yet (the tab was not shown since the app started): the site's first letter.
                text = siteKey(t.url).take(1).uppercase().ifEmpty { "+" }
                textSize = 40f
                gravity = android.view.Gravity.CENTER
                setTextColor(blue)
                setBackgroundColor(0xFFFFFFFF.toInt())
            }
            card.addView(pic, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(190)))
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins(px(4), px(4), px(4), px(4))
            row!!.addView(card, lp)
            if (isActive) currentCard = card
        }
        // An odd number of tabs: keep the last card half wide.
        if (tabs.size % 2 == 1) row?.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { setMargins(px(4), 0, px(4), 0) })
        dialog.show()
        currentCard?.let { c -> scroll.post { scroll.scrollTo(0, ((c.parent as View).top - px(8)).coerceAtLeast(0)) } }
    }

    private fun setupDelegates(tab: Tab) {
        val session = tab.session
        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean,
            ) {
                tab.url = url ?: ""
                // Reels, videos and shared posts stay blank on Facebook's mobile site (it does not always try to
                // open the app, so the redirect check above can miss them): switch this tab to desktop right away.
                if (!tab.desktopFallback && !prefs.desktopMode && isFacebookVideo(tab.url)) facebookDesktop(tab, tab.url)
                if (tab === current && !urlBar.hasFocus()) urlBar.setText(tab.url)
                if (tab === current) applySiteTextSize()
                if (tab.url.startsWith("http")) {
                    if (tab === current) prefs.lastUrl = tab.url
                    saveTabs()
                }
            }

            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                tab.canGoBack = canGoBack
            }

            override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {
                tab.canGoForward = canGoForward
            }

            // Links for other apps. The owner wants sites in this browser, so:
            // - Facebook's "open the app" upsell page is blocked (stay on the site);
            // - a page that tries to open an app by itself (no tap) is blocked silently;
            // - tel:/mailto:/sms:/whatsapp: that the owner tapped open directly; other app links ask first.
            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest,
            ): GeckoResult<org.mozilla.geckoview.AllowOrDeny>? {
                val uri = request.uri
                val scheme = uri.substringBefore(':').lowercase()
                if (scheme in WEB_SCHEMES) {
                    // The desktop switch for Facebook videos is per tab: leaving Facebook returns the tab to mobile
                    // (otherwise Gmail and other sites stayed in their desktop version in that tab).
                    if (tab.desktopFallback && !prefs.desktopMode && !siteKey(uri).endsWith("facebook.com")) {
                        tab.desktopFallback = false
                        session.settings.userAgentMode = GeckoSessionSettings.USER_AGENT_MODE_MOBILE
                        session.settings.viewportMode = GeckoSessionSettings.VIEWPORT_MODE_MOBILE
                        gecko.postDelayed({ session.loadUri(uri) }, 100)
                        return GeckoResult.fromValue(org.mozilla.geckoview.AllowOrDeny.DENY)
                    }
                    if (isAppUpsell(uri)) {
                        if (tab === current) showStatus("נשארים בדפדפן (פתיחת האפליקציה נחסמה)")
                        // A redirect to the "open the app" page would leave a blank tab: load the page Facebook
                        // meant to show (curr_url), or its home page, instead.
                        if (request.isRedirect || !request.hasUserGesture) {
                            val target = try { Uri.parse(uri).getQueryParameter("curr_url") } catch (_: Exception) { null }
                            val next = if (target != null && target.startsWith("https://") && !isAppUpsell(target) &&
                                target != upsellFallbackFrom) target else "https://www.facebook.com/"
                            upsellFallbackFrom = next
                            gecko.post { session.loadUri(next) }
                        }
                        return GeckoResult.fromValue(org.mozilla.geckoview.AllowOrDeny.DENY)
                    }
                    return null
                }
                // Facebook's mobile site sends videos (Reels) only to its app, which leaves a blank tab. The desktop
                // site shows them: switch just this tab to desktop and load the page again (once per tab).
                if (!request.hasUserGesture && !tab.desktopFallback && siteKey(tab.url).endsWith("facebook.com")) {
                    facebookDesktop(tab, tab.url)
                    return GeckoResult.fromValue(org.mozilla.geckoview.AllowOrDeny.DENY)
                }
                if (request.hasUserGesture) {
                    if (scheme in DIRECT_SCHEMES) openExternal(uri, session)
                    else AlertDialog.Builder(this@MainActivity)
                        .setMessage("האתר רוצה לפתוח אפליקציה אחרת. לפתוח אותה?")
                        .setPositiveButton("פתח") { _, _ -> openExternal(uri, session) }
                        .setNegativeButton("הישאר בדפדפן", null)
                        .show()
                }
                return GeckoResult.fromValue(org.mozilla.geckoview.AllowOrDeny.DENY)
            }

            // target=_blank / window.open: a new tab (keeps window.opener, needed by sign-in popups).
            override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                val t = newTab(null, switch = false, opener = tab)
                t.url = uri
                gecko.post { switchTo(t) }
                return GeckoResult.fromValue(t.session)
            }

            override fun onLoadError(
                session: GeckoSession,
                uri: String?,
                error: WebRequestError,
            ): GeckoResult<String>? {
                if (tab === current) showStatus("הדף לא נטען (" + error.code + ")")
                return null
            }
        }

        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                if (tab === current) {
                    progress.visibility = View.VISIBLE
                    progress.progress = 5
                }
                tab.bridge.onPageStart()
            }

            override fun onProgressChange(session: GeckoSession, progress: Int) {
                if (tab === current) this@MainActivity.progress.progress = progress
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                if (tab === current) progress.visibility = View.GONE
                tab.bridge.onPageStop()
                // Keep the tab's picture fresh: take it a moment after the page finished loading.
                if (success) gecko.postDelayed({ if (tab === current) captureThumb {} }, 1500)
            }
        }

        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(session: GeckoSession, title: String?) {
                tab.title = title ?: ""
            }

            override fun onCloseRequest(session: GeckoSession) = closeTab(tab)

            override fun onExternalResponse(session: GeckoSession, response: org.mozilla.geckoview.WebResponse) =
                download(response)

            override fun onKill(session: GeckoSession) = recoverSession("kill", tab)

            override fun onCrash(session: GeckoSession) = recoverSession("crash", tab)
        }

        session.promptDelegate = Prompts(this)

        session.permissionDelegate = object : GeckoSession.PermissionDelegate {
            override fun onContentPermissionRequest(
                session: GeckoSession,
                perm: GeckoSession.PermissionDelegate.ContentPermission,
            ): GeckoResult<Int>? =
                GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
        }
    }

    private fun loadInput(raw: String) {
        val t = raw.trim()
        if (t.isEmpty()) return
        val url = when {
            t.startsWith("http://") || t.startsWith("https://") || t.startsWith("about:") -> t
            !t.contains(' ') && t.contains('.') -> "https://$t"
            else -> "https://www.google.com/search?q=" + Uri.encode(t)
        }
        session.loadUri(url)
        gecko.requestFocus()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(urlBar.windowToken, 0)
    }

    // ---- agent status bar ----

    private fun onRelayState(state: RelayClient.State, why: String) {
        val text = when (state) {
            RelayClient.State.OFF -> "Claude: שליטה מרחוק כבויה"
            RelayClient.State.CONNECTING -> "Claude: מתחבר…"
            RelayClient.State.CONNECTED -> if (paused) "Claude: מושהה (לחץ המשך)" else "Claude: מחובר וממתין"
            RelayClient.State.ERROR -> "Claude: לא מחובר" + (if (why.isNotEmpty()) " ($why)" else "") + ", מנסה שוב…"
        }
        agentStatus.text = text
        relayConnected = state == RelayClient.State.CONNECTED
        updateKeepScreenOn()
        agentBar.setBackgroundColor(
            when (state) {
                RelayClient.State.CONNECTED -> 0xFF1F3A5F.toInt()
                RelayClient.State.OFF -> 0xFF6B7280.toInt()
                else -> 0xFF8A4B14.toInt()
            }
        )
    }

    fun showStatus(text: String) {
        agentStatus.text = text
    }

    private var claudeWorking = false
    private var relayConnected = false

    /** Keep the screen on while Claude works, so Android does not pause the app mid-task. */
    fun setWorking(working: Boolean) {
        claudeWorking = working
        updateKeepScreenOn()
    }

    /**
     * The screen stays on while the browser is connected to Claude (blue bar) or Claude is running a command:
     * when the screen turns off, Android pauses the app and Claude loses the browser mid-task.
     */
    private fun updateKeepScreenOn() {
        if (claudeWorking || relayConnected) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun togglePause() {
        paused = !paused
        btnPause.text = if (paused) "המשך" else "עצור"
        showStatus(if (paused) "Claude: מושהה. הוא לא יכול לבצע פעולות עד שתלחץ המשך." else "Claude: מחובר וממתין")
    }

    private fun isFacebookVideo(url: String): Boolean {
        val u = try { Uri.parse(url) } catch (_: Exception) { return false }
        if (u.host?.let { it == "facebook.com" || it.endsWith(".facebook.com") } != true) return false
        val p = u.path ?: return false
        return p.startsWith("/reel") || p.startsWith("/watch") || p.startsWith("/share/r/") || p.startsWith("/share/v/") ||
            p == "/story.php" || p.contains("/videos/")
    }

    /** Facebook shows videos only on its desktop site: switch just this tab to desktop and load [url] again. */
    private fun facebookDesktop(tab: Tab, url: String) {
        tab.desktopFallback = true
        tab.session.settings.userAgentMode = GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
        tab.session.settings.viewportMode = GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
        gecko.postDelayed({ tab.session.loadUri(url) }, 300) // after Gecko has finished the current (denied) load
        if (tab === current) showStatus("פייסבוק: הסרטון נפתח בתצוגת מחשב")
    }

    // ---- menu ----

    /** versionName from the build (0.1.<build number>), shown in the menu so the owner can tell which APK he has. */
    val appVersion: String by lazy {
        try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" } catch (e: Exception) { "?" }
    }

    private fun showMenu() {
        val items = arrayOf(
            if (prefs.hideAds) "✓ פרסומות מוסתרות בכל האתרים (לביטול)" else "🚫 הסתר פרסומות בכל האתרים",
            "כרטיסייה חדשה",
            "שיחה חדשה עם Claude",
            "צימוד עם Claude Code (טוקן)",
            if (prefs.remoteEnabled) "כבה שליטה מרחוק" else "הפעל שליטה מרחוק",
            if (prefs.desktopMode) "מצב נייד" else "מצב מחשב (Desktop)",
            "↔ התאם לרוחב המסך",
            "גודל טקסט באתר הזה: " + Math.round(textScale() * 100) + "%",
            "גודל טקסט בשיחה עם Claude: " + Math.round(prefs.panelScale * 100) + "%",
            "הורדות",
            "קדימה",
            "דף הבית",
            "כתובת השרת",
        )
        AlertDialog.Builder(this).setTitle("Vplus Browser · גרסה " + appVersion).setItems(items) { _, which ->
            when (which) {
                0 -> hideAds()
                1 -> captureThumb { newTab(Prefs.HOME); urlBar.requestFocus() }
                2 -> newClaudeChat()
                3 -> showPairing()
                4 -> {
                    prefs.remoteEnabled = !prefs.remoteEnabled
                    if (prefs.remoteEnabled) relay.start() else relay.stop()
                }
                5 -> {
                    prefs.desktopMode = !prefs.desktopMode
                    applyDesktopMode()
                }
                6 -> fitToWidth()
                7 -> chooseTextSize()
                8 -> choosePanelTextSize()
                9 -> showDownloads()
                10 -> if (canGoForward) session.goForward()
                11 -> session.loadUri(Prefs.HOME)
                12 -> editRelayUrl()
            }
        }.show()
    }

    /**
     * With ad hiding on, the engine also blocks requests to known ad servers (Firefox's tracking-protection ad list):
     * that is what stops most ads before a video, which are not page elements but requests made by the player.
     */
    fun applyAdBlocking() {
        val cb = (application as App).runtime.settings.contentBlocking
        val base = org.mozilla.geckoview.ContentBlocking.AntiTracking.DEFAULT
        cb.setAntiTracking(if (prefs.hideAds) base or org.mozilla.geckoview.ContentBlocking.AntiTracking.AD else base)
    }

    /** Turns ad hiding on or off for every site and page (stays until the owner turns it off). */
    private fun hideAds() {
        val on = !prefs.hideAds
        prefs.hideAds = on
        applyAdBlocking()
        scope.launch {
            var n = 0
            for (t in tabs.toList()) {
                try {
                    val r = t.bridge.call(if (on) "hideads" else "showads", org.json.JSONObject(), 10_000)
                    if (t === current) n = r.optInt("total")
                } catch (_: Exception) {
                }
            }
            Toast.makeText(this@MainActivity,
                if (on) "פרסומות מוסתרות בכל האתרים" + (if (n > 0) " (בדף הזה: $n)" else "") + ". לביטול: שוב בתפריט."
                else "הפרסומות חזרו", Toast.LENGTH_LONG).show()
        }
    }

    private fun showPairing() {
        val token = prefs.token
        AlertDialog.Builder(this)
            .setTitle("צימוד עם Claude Code")
            .setMessage(
                "הטוקן מחבר את הדפדפן הזה לסשנים שלך ב-Claude Code.\n\n" +
                    "1. לחץ \"העתק\".\n" +
                    "2. כש-Claude מבקש את הטוקן, הדבק אותו בטופס המאובטח שנפתח (לא בצ'אט).\n\n" +
                    "אל תשתף אותו עם אף אחד: מי שמחזיק בו יכול לשלוט בדפדפן."
            )
            .setPositiveButton("העתק") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("token", token))
                Toast.makeText(this, "הטוקן הועתק", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("טוקן חדש") { _, _ ->
                AlertDialog.Builder(this)
                    .setMessage("טוקן חדש מנתק את הצימוד הקיים. Claude יצטרך לאפס את הצימוד בשרת ולקבל את הטוקן החדש. להמשיך?")
                    .setPositiveButton("כן") { _, _ -> prefs.newToken(); relay.restart() }
                    .setNegativeButton("ביטול", null)
                    .show()
            }
            .setNegativeButton("סגור", null)
            .show()
    }

    private fun editRelayUrl() {
        val input = EditText(this).apply {
            setText(prefs.relayUrl)
            textDirection = View.TEXT_DIRECTION_LTR
        }
        AlertDialog.Builder(this)
            .setTitle("כתובת השרת")
            .setView(input)
            .setPositiveButton("שמור") { _, _ ->
                prefs.relayUrl = input.text.toString().trim().ifEmpty { Prefs.DEFAULT_RELAY }
                relay.restart()
            }
            .setNeutralButton("ברירת מחדל") { _, _ -> prefs.relayUrl = Prefs.DEFAULT_RELAY; relay.restart() }
            .setNegativeButton("ביטול", null)
            .show()
    }

    // ---- Claude panel ----

    private var claudeSession: GeckoSession? = null
    var claudeBridge: PageBridge? = null
        private set
    private var bigPanel = false

    /** Long press on the blue bar: the panel takes almost the whole screen (or back to half). */
    private fun toggleBigPanel() {
        if (!claudePanelOpen) toggleClaudePanel()
        bigPanel = !bigPanel
        val panel = findViewById<View>(R.id.claudePanel)
        (panel.layoutParams as LinearLayout.LayoutParams).weight = if (bigPanel) 5f else 1f
        panel.requestLayout()
        Toast.makeText(this, if (bigPanel) "שיחה במסך כמעט מלא" else "שיחה בחצי מסך", Toast.LENGTH_SHORT).show()
    }

    val claudePanelOpen: Boolean
        get() = findViewById<View>(R.id.claudePanel).visibility == View.VISIBLE

    /**
     * Leaves the remembered conversation: the panel opens claude.ai/code (new session and the session list),
     * and that becomes the panel's start page until another session is opened in it.
     */
    private fun newClaudeChat() {
        prefs.claudeUrl = Prefs.CLAUDE_HOME
        claudeSession?.loadUri(Prefs.CLAUDE_HOME) // a panel opened for the first time loads it by itself
        if (findViewById<View>(R.id.claudePanel).visibility != View.VISIBLE) toggleClaudePanel()
    }

    /** Shows the Claude Code conversation (claude.ai/code) in the lower half; the page stays in the upper half. */
    fun toggleClaudePanel() {
        val panel = findViewById<View>(R.id.claudePanel)
        val label = findViewById<TextView>(R.id.panelToggle)
        if (panel.visibility == View.VISIBLE) {
            panel.visibility = View.GONE
            label.text = "שיחה ▲"
            applySiteTextSize()
            return
        }
        val view = findViewById<GeckoView>(R.id.claudeGecko)
        if (claudeSession == null) {
            val cs = GeckoSession(GeckoSessionSettings.Builder().build())
            cs.promptDelegate = Prompts(this)
            cs.navigationDelegate = object : GeckoSession.NavigationDelegate {
                override fun onLocationChange(
                    session: GeckoSession,
                    url: String?,
                    perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                    hasUserGesture: Boolean,
                ) {
                    val u = url ?: return
                    if (Uri.parse(u).host?.endsWith("claude.ai") == true) prefs.claudeUrl = u
                }

                // Windows opened from the conversation (links, and the Google sign-in popup) become a browser tab
                // that stays linked to the panel (window.opener), so a sign-in can report back and close itself.
                override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                    val t = newTab(null, switch = false)
                    t.url = uri
                    gecko.post { switchTo(t) }
                    return GeckoResult.fromValue(t.session)
                }

                override fun onLoadRequest(
                    session: GeckoSession,
                    request: GeckoSession.NavigationDelegate.LoadRequest,
                ): GeckoResult<org.mozilla.geckoview.AllowOrDeny>? {
                    val scheme = request.uri.substringBefore(':').lowercase()
                    if (scheme in WEB_SCHEMES) return null
                    if (request.hasUserGesture) openExternal(request.uri, session)
                    return GeckoResult.fromValue(org.mozilla.geckoview.AllowOrDeny.DENY)
                }
            }
            cs.contentDelegate = object : GeckoSession.ContentDelegate {
                override fun onExternalResponse(session: GeckoSession, response: org.mozilla.geckoview.WebResponse) =
                    download(response)

                override fun onKill(session: GeckoSession) { session.loadUri(prefs.claudeUrl) }
                override fun onCrash(session: GeckoSession) {
                    if (!session.isOpen) session.open((application as App).runtime)
                    session.loadUri(prefs.claudeUrl)
                }
            }
            val pb = PageBridge(this)
            claudeBridge = pb
            pb.onTopReady = { pushedPanelPct = -1; pushPanelText() }
            extension?.let { cs.webExtensionController.setMessageDelegate(it, pb, "browser") }
            cs.progressDelegate = object : GeckoSession.ProgressDelegate {
                override fun onPageStart(session: GeckoSession, url: String) = pb.onPageStart()
                override fun onPageStop(session: GeckoSession, success: Boolean) = pb.onPageStop()
            }
            cs.open((application as App).runtime)
            cs.loadUri(prefs.claudeUrl)
            claudeSession = cs
            view.setSession(cs)
        }
        panel.visibility = View.VISIBLE
        label.text = "שיחה ▼"
        applySiteTextSize()
    }

    // ---- downloads ----

    fun download(response: org.mozilla.geckoview.WebResponse) {
        showStatus("מוריד קובץ…")
        scope.launch {
            try {
                val item = Downloads.save(this@MainActivity, response)
                showStatus("הורד: " + item.name)
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("הקובץ ירד")
                    .setMessage(item.name + " (" + Downloads.sizeText(item.size) + ")\nבתיקייה Downloads/Vplus Browser")
                    .setPositiveButton("פתח") { _, _ -> openDownload(item) }
                    .setNegativeButton("סגור", null)
                    .show()
            } catch (e: Exception) {
                showStatus("ההורדה נכשלה")
                Toast.makeText(this@MainActivity, "ההורדה נכשלה: " + (e.message ?: ""), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openDownload(item: Downloads.Item) {
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(item.uri, item.mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Toast.makeText(this, "אין אפליקציה שיכולה לפתוח את הקובץ", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showDownloads() {
        val items = synchronized(Downloads.recent) { Downloads.recent.toList() }
        if (items.isEmpty()) {
            Toast.makeText(this, "עוד לא הורדו קבצים (הם נשמרים ב-Downloads/Vplus Browser)", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("הורדות")
            .setItems(items.map { it.name + "  (" + Downloads.sizeText(it.size) + ")" }.toTypedArray()) { _, i ->
                openDownload(items[i])
            }
            .setNegativeButton("סגור", null)
            .show()
    }

    // ---- links for other apps ----

    private var upsellFallbackFrom: String? = null

    private fun isAppUpsell(uri: String): Boolean {
        val u = try { Uri.parse(uri) } catch (_: Exception) { return false }
        val host = (u.host ?: "").lowercase()
        return host.endsWith("facebook.com") && (u.path ?: "").startsWith("/mobile/android/upsell")
    }

    /** Opens an app link with Android; for intent: links without an installed app, loads the fallback URL. */
    private fun openExternal(uri: String, from: GeckoSession) {
        try {
            val intent = if (uri.startsWith("intent:")) {
                Intent.parseUri(uri, Intent.URI_INTENT_SCHEME).apply {
                    // Never let a web page target a specific (possibly private) component.
                    component = null
                    selector = null
                    addCategory(Intent.CATEGORY_BROWSABLE)
                }
            } else Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addCategory(Intent.CATEGORY_BROWSABLE)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                startActivity(intent)
            } catch (e: android.content.ActivityNotFoundException) {
                val fallback = intent.getStringExtra("browser_fallback_url")
                when {
                    fallback != null && fallback.startsWith("http") -> from.loadUri(fallback)
                    intent.`package` != null -> startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + intent.`package`))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    else -> Toast.makeText(this, "אין אפליקציה שיכולה לפתוח את הקישור", Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "לא ניתן לפתוח את הקישור", Toast.LENGTH_SHORT).show()
        }
    }

    // ---- file upload ----

    private var filePrompt: Pair<GeckoSession.PromptDelegate.FilePrompt, GeckoResult<GeckoSession.PromptDelegate.PromptResponse>>? = null
    private var pendingUpload: java.io.File? = null
    private var pendingUploadAt = 0L

    /** A file from Claude, used by the next file chooser the page opens (within 60 s). */
    fun setPendingUpload(f: java.io.File) {
        pendingUpload = f
        pendingUploadAt = System.currentTimeMillis()
    }

    fun takePendingUpload(): java.io.File? {
        val f = pendingUpload ?: return null
        pendingUpload = null
        return if (System.currentTimeMillis() - pendingUploadAt < 60_000) f else null
    }

    fun hasPendingUpload() = pendingUpload != null

    fun pickFiles(
        prompt: GeckoSession.PromptDelegate.FilePrompt,
        result: GeckoResult<GeckoSession.PromptDelegate.PromptResponse>,
    ) {
        val intent = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE)
        intent.type = "*/*"
        val types = prompt.mimeTypes?.filter { it.contains('/') }.orEmpty()
        if (types.isNotEmpty()) intent.putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
        if (prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE)
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        filePrompt = prompt to result
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent.createChooser(intent, "בחר קובץ"), REQ_FILE)
        } catch (e: Exception) {
            filePrompt = null
            result.complete(prompt.dismiss())
            Toast.makeText(this, "לא נמצאה אפליקציה לבחירת קבצים", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FILE) return
        val (prompt, result) = filePrompt ?: return
        filePrompt = null
        val uris = ArrayList<Uri>()
        data?.clipData?.let { c -> for (k in 0 until c.itemCount) uris.add(c.getItemAt(k).uri) }
        if (uris.isEmpty()) data?.data?.let { uris.add(it) }
        if (resultCode != RESULT_OK || uris.isEmpty()) { result.complete(prompt.dismiss()); return }
        // The engine cannot read content:// links from the gallery / photo picker: copy the files to the cache first
        // (like Firefox for Android) and hand over file:// links.
        scope.launch {
            val files = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { uris.map { copyToCache(it) } }
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "לא הצלחתי לקרוא את הקובץ: " + (e.message ?: ""), Toast.LENGTH_LONG).show()
                result.complete(prompt.dismiss()); return@launch
            }
            result.complete(
                if (files.size == 1) prompt.confirm(this@MainActivity, files[0])
                else prompt.confirm(this@MainActivity, files.toTypedArray())
            )
        }
    }

    private fun copyToCache(uri: Uri): Uri {
        if (uri.scheme == "file") return uri
        var name = "file"
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) name = c.getString(0)
        }
        name = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "file" }
        if (!name.contains('.')) {
            contentResolver.getType(uri)?.let { t ->
                android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(t)?.let { name += ".$it" }
            }
        }
        val dir = java.io.File(cacheDir, "picked/" + System.currentTimeMillis()).apply { mkdirs() }
        val out = java.io.File(dir, name)
        contentResolver.openInputStream(uri)!!.use { input -> out.outputStream().use { input.copyTo(it) } }
        return Uri.fromFile(out)
    }

    // ---- used by Agent ----

    fun geckoView(): GeckoView = gecko

    fun claudeView(): GeckoView = findViewById(R.id.claudeGecko)

    fun loadUrl(url: String) = session.loadUri(url)

    fun confirmAction(text: String, onResult: (Boolean) -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("Claude מבקש אישור")
            .setMessage(text)
            .setCancelable(false)
            .setPositiveButton("אשר") { _, _ -> onResult(true) }
            .setNegativeButton("דחה") { _, _ -> onResult(false) }
            .show()
    }

    fun say(text: String) {
        AlertDialog.Builder(this).setTitle("הודעה מ-Claude").setMessage(text).setPositiveButton("הבנתי", null).show()
    }

    companion object {
        private const val REQ_FILE = 41
        private val DIRECT_SCHEMES = setOf("tel", "mailto", "sms", "smsto", "whatsapp", "geo")
        private val WEB_SCHEMES = setOf("http", "https", "about", "data", "blob", "file", "resource", "moz-extension", "javascript")
    }
}
