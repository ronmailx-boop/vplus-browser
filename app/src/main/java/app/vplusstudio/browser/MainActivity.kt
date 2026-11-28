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

    lateinit var session: GeckoSession
        private set
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    lateinit var bridge: PageBridge
        private set
    private lateinit var agent: Agent
    private lateinit var relay: RelayClient

    var currentUrl: String = ""
        private set
    var currentTitle: String = ""
        private set
    var canGoBack = false
        private set
    var canGoForward = false
        private set
    var paused = false
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        gecko = findViewById(R.id.gecko)
        urlBar = findViewById(R.id.urlBar)
        progress = findViewById(R.id.progress)
        agentStatus = findViewById(R.id.agentStatus)
        btnPause = findViewById(R.id.btnPause)
        agentBar = findViewById(R.id.agentBar)

        val runtime = (application as App).runtime
        session = GeckoSession(buildSettings())
        bridge = PageBridge(this)
        setupDelegates()
        session.open(runtime)
        gecko.setSession(session)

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

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { if (canGoBack) session.goBack() }
        findViewById<ImageButton>(R.id.btnReload).setOnClickListener { session.reload() }
        findViewById<ImageButton>(R.id.btnMenu).setOnClickListener { showMenu() }
        btnPause.setOnClickListener { togglePause() }
        urlBar.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                loadInput(urlBar.text.toString())
                hideKeyboard()
                true
            } else false
        }

        val start = intent?.data?.toString() ?: prefs.lastUrl
        session.loadUri(start)
        if (prefs.remoteEnabled) relay.start() else onRelayState(RelayClient.State.OFF, "")
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.data?.let { session.loadUri(it.toString()) }
    }

    override fun onResume() {
        super.onResume()
        session.setActive(true)
        // After the app was in the background the old socket may be dead without OkHttp knowing yet:
        // always reconnect so the status bar never shows a stale "connected".
        if (prefs.remoteEnabled) relay.restart()
    }

    /** Android may kill Gecko's content process while we are in the background: reopen and reload. */
    fun recoverSession(reason: String) {
        if (!session.isOpen) session.open((application as App).runtime)
        session.loadUri(prefs.lastUrl)
        showStatus("הדף נטען מחדש ($reason)")
    }

    override fun onDestroy() {
        relay.stop()
        scope.cancel()
        session.close()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (canGoBack) session.goBack() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    private fun buildSettings(): GeckoSessionSettings {
        val b = GeckoSessionSettings.Builder()
        if (prefs.desktopMode) {
            b.userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_DESKTOP)
            b.viewportMode(GeckoSessionSettings.VIEWPORT_MODE_DESKTOP)
        }
        return b.build()
    }

    /** Switch between mobile and desktop site right away (user agent + viewport), then reload. */
    private fun applyDesktopMode() {
        val d = prefs.desktopMode
        session.settings.userAgentMode =
            if (d) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP else GeckoSessionSettings.USER_AGENT_MODE_MOBILE
        session.settings.viewportMode =
            if (d) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP else GeckoSessionSettings.VIEWPORT_MODE_MOBILE
        session.reload()
        Toast.makeText(this, if (d) "מצב מחשב" else "מצב נייד", Toast.LENGTH_SHORT).show()
    }

    var extensionAttached = false
        private set

    private fun attachExtension(ext: WebExtension) {
        session.webExtensionController.setMessageDelegate(ext, bridge, "browser")
        extensionAttached = true
        // The first page may have loaded before the extension was ready; reload so its script connects.
        session.reload()
    }

    private fun setupDelegates() {
        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean,
            ) {
                currentUrl = url ?: ""
                if (!urlBar.hasFocus()) urlBar.setText(currentUrl)
                if (currentUrl.startsWith("http")) prefs.lastUrl = currentUrl
            }

            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                this@MainActivity.canGoBack = canGoBack
            }

            override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {
                this@MainActivity.canGoForward = canGoForward
            }

            // target=_blank / window.open: open in the same tab (single-tab browser for now).
            override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                session.loadUri(uri)
                return null
            }

            override fun onLoadError(
                session: GeckoSession,
                uri: String?,
                error: WebRequestError,
            ): GeckoResult<String>? {
                showStatus("הדף לא נטען (" + error.code + ")")
                return null
            }
        }

        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                progress.visibility = View.VISIBLE
                progress.progress = 5
                bridge.onPageStart()
            }

            override fun onProgressChange(session: GeckoSession, progress: Int) {
                this@MainActivity.progress.progress = progress
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                progress.visibility = View.GONE
                bridge.onPageStop()
            }
        }

        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(session: GeckoSession, title: String?) {
                currentTitle = title ?: ""
            }

            override fun onKill(session: GeckoSession) = recoverSession("kill")

            override fun onCrash(session: GeckoSession) = recoverSession("crash")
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

    /** Keep the screen on while Claude works, so Android does not pause the app mid-task. */
    fun setWorking(working: Boolean) {
        if (working) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun togglePause() {
        paused = !paused
        btnPause.text = if (paused) "המשך" else "עצור"
        showStatus(if (paused) "Claude: מושהה. הוא לא יכול לבצע פעולות עד שתלחץ המשך." else "Claude: מחובר וממתין")
    }

    // ---- menu ----

    private fun showMenu() {
        val items = arrayOf(
            "צימוד עם Claude Code (טוקן)",
            if (prefs.remoteEnabled) "כבה שליטה מרחוק" else "הפעל שליטה מרחוק",
            if (prefs.desktopMode) "מצב נייד" else "מצב מחשב (Desktop)",
            "קדימה",
            "דף הבית",
            "כתובת השרת",
        )
        AlertDialog.Builder(this).setItems(items) { _, which ->
            when (which) {
                0 -> showPairing()
                1 -> {
                    prefs.remoteEnabled = !prefs.remoteEnabled
                    if (prefs.remoteEnabled) relay.start() else relay.stop()
                }
                2 -> {
                    prefs.desktopMode = !prefs.desktopMode
                    applyDesktopMode()
                }
                3 -> if (canGoForward) session.goForward()
                4 -> session.loadUri(Prefs.HOME)
                5 -> editRelayUrl()
            }
        }.show()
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

    // ---- used by Agent ----

    fun geckoView(): GeckoView = gecko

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
}
