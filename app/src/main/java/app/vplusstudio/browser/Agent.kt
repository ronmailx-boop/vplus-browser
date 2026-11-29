package app.vplusstudio.browser

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Base64
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Executes commands that Claude Code sends through the relay.
 * Every command gets exactly one reply: {id, ok, result} or {id, ok:false, error}.
 */
class Agent(private val a: MainActivity) {

    private var busy = 0

    fun handle(cmd: JSONObject, reply: (JSONObject) -> Unit) {
        val id = cmd.optString("id")
        val action = cmd.optString("action")
        a.scope.launch {
            busy++
            a.setWorking(true)
            val out = JSONObject().put("id", id)
            try {
                if (a.paused && action != "status") throw Exception("paused by the user (the Stop button is on)")
                val confirmText = cmd.optString("confirm", "")
                if (confirmText.isNotEmpty() && !ask(confirmText)) throw Exception("the user declined: $confirmText")
                out.put("ok", true).put("result", run(action, cmd))
            } catch (e: Exception) {
                out.put("ok", false).put("error", e.message ?: e.toString())
                a.showStatus("Claude: " + (e.message ?: "שגיאה"))
            } finally {
                busy--
                if (busy == 0) a.setWorking(false)
            }
            reply(out)
        }
    }

    // "target":"panel" sends page commands (read, find, click, type, shot, js...) to the Claude panel.
    private var panel = false
    private val bridge: PageBridge
        get() = if (panel) a.claudeBridge ?: throw Exception("the Claude panel is not open") else a.bridge
    private val view: org.mozilla.geckoview.GeckoView get() = if (panel) a.claudeView() else a.geckoView()

    private suspend fun run(action: String, c: JSONObject): JSONObject {
        panel = c.optString("target") == "panel"
        if (panel && !a.claudePanelOpen) throw Exception("the Claude panel is not open (tap the blue bar)")
        return runAction(action, c)
    }

    private suspend fun runAction(action: String, c: JSONObject): JSONObject = when (action) {
        "status" -> info().put("paused", a.paused)
            .put("sessionOpen", a.session.isOpen)
            .put("extension", a.extensionAttached)
            .put("pageScript", a.bridge.connected)
            .put("tabCount", a.tabs.size)
            .put("lastCrash", App.crashText(a).take(1500))
            .put("site", a.siteKey())
            .put("textSize", Math.round(a.textScale() * 100))
            .put("desktopMode", Prefs(a).desktopMode)

        "tabs" -> tabsInfo()

        "tab_new" -> {
            status("פותח כרטיסייה חדשה")
            a.newTab(c.optString("url").ifEmpty { Prefs.HOME })
            bridge.waitForPage()
            tabsInfo()
        }

        "tab_switch" -> {
            val t = a.tabs.getOrNull(c.getInt("index")) ?: throw Exception("no tab " + c.optInt("index"))
            a.switchTo(t)
            delay(300)
            tabsInfo()
        }

        "tab_close" -> {
            val t = a.tabs.getOrNull(c.getInt("index")) ?: throw Exception("no tab " + c.optInt("index"))
            status("סוגר כרטיסייה")
            a.closeTab(t)
            tabsInfo()
        }

        "recover" -> { a.recoverSession("Claude"); bridge.waitForPage(); info().put("pageScript", a.bridge.connected) }

        "goto" -> {
            val url = c.getString("url")
            status("פותח " + url)
            a.loadUrl(url)
            bridge.waitForPage()
            info()
        }

        "back" -> { status("חוזר אחורה"); a.session.goBack(); bridge.waitForPage(15_000); info() }
        "forward" -> { status("קדימה"); a.session.goForward(); bridge.waitForPage(15_000); info() }
        "reload" -> { status("מרענן"); a.session.reload(); bridge.waitForPage(); info() }
        "wait" -> { delay(c.optLong("ms", 1000).coerceIn(0, 30_000)); bridge.waitForPage(10_000); info() }

        "read" -> {
            status("קורא את הדף")
            bridge.call("read", JSONObject().put("maxText", c.optInt("maxText", 6000)))
        }

        "find" -> bridge.call("find", JSONObject().put("query", c.optString("query")))

        "shot" -> { status("מצלם את המסך"); screenshot(c.optInt("maxWidth", 720)) }

        "click" -> {
            val index = c.getInt("index")
            val loc = bridge.call("locate", JSONObject().put("index", index))
            val label = loc.optString("label")
            if (isSensitive(label) && c.optString("confirm").isEmpty() &&
                !ask("ללחוץ על \"$label\"?")
            ) throw Exception("the user declined clicking \"$label\"")
            status("לוחץ על \"$label\"")
            if (c.optBoolean("js")) bridge.call("jsclick", JSONObject().put("index", index))
            else tap(loc.getDouble("x").toFloat(), loc.getDouble("y").toFloat())
            settle()
            info().put("clicked", label)
        }

        "tap" -> {
            // x/y in the coordinates of the last screenshot; scale maps them back to view pixels.
            val scale = c.optDouble("scale", 1.0).toFloat().takeIf { it > 0 } ?: 1f
            val x = c.getDouble("x").toFloat() / scale
            val y = c.getDouble("y").toFloat() / scale
            if (c.optString("confirm").isEmpty() && c.optBoolean("sensitive") && !ask("ללחוץ במסך?"))
                throw Exception("the user declined")
            status("לוחץ במסך")
            tap(x, y)
            settle()
            info()
        }

        "type" -> {
            val index = c.getInt("index")
            val text = c.optString("text")
            status("מקליד")
            val r = bridge.call(
                "type",
                JSONObject().put("index", index).put("text", text).put("append", c.optBoolean("append"))
            )
            if (c.optBoolean("enter")) { key("Enter"); settle() }
            r.put("url", a.currentUrl)
        }

        "key" -> { status("מקש " + c.optString("key")); key(c.optString("key", "Enter")); settle(); info() }

        "select" -> {
            status("בוחר אפשרות")
            bridge.call("select", JSONObject().put("index", c.getInt("index")).put("option", c.optString("option")))
        }

        "scroll" -> {
            val args = JSONObject().put("dir", c.optString("dir", "down"))
            if (c.has("index")) args.put("index", c.getInt("index"))
            bridge.call("scroll", args)
        }

        "js" -> { status("מריץ בדיקה בדף"); bridge.call("js", JSONObject().put("code", c.getString("code")), 20_000) }

        "upload" -> {
            val name = c.optString("name").ifEmpty { "file" }.replace(Regex("[^\\w.\\- ]"), "_")
            val data = c.getString("data")
            val dir = java.io.File(a.cacheDir, "uploads").apply { mkdirs() }
            val file = java.io.File(dir, name)
            file.writeBytes(Base64.decode(data, Base64.DEFAULT))
            status("מעלה את הקובץ " + name)
            val args = JSONObject().put("name", name).put("mime", c.optString("mime")).put("data", data)
            if (c.has("index")) args.put("index", c.getInt("index"))
            try {
                // 1) put the file straight into the page's <input type=file>
                bridge.call("setfile", args, 30_000).put("method", "input")
            } catch (e: Exception) {
                // 2) fall back to tapping the element and answering the file chooser it opens
                if (!c.has("index")) throw Exception("could not set the file (" + e.message + "); pass the index of the upload button")
                a.setPendingUpload(file)
                val loc = bridge.call("locate", JSONObject().put("index", c.getInt("index")))
                tap(loc.getDouble("x").toFloat(), loc.getDouble("y").toFloat())
                delay(1500)
                if (a.hasPendingUpload()) {
                    a.takePendingUpload()
                    throw Exception("no file chooser opened (" + e.message + ")")
                }
                settle()
                JSONObject().put("set", name).put("method", "chooser")
            }
        }

        "mode" -> {
            val m = c.optString("mode")
            if (m != "desktop" && m != "mobile") throw Exception("mode must be desktop or mobile")
            status(if (m == "desktop") "עובר למצב מחשב" else "עובר למצב נייד")
            a.setDesktopMode(m == "desktop")
            bridge.waitForPage()
            info().put("mode", m)
        }

        "zoom", "textsize" -> {
            val pct = c.getInt("percent").coerceIn(100, 200)
            a.setSiteTextSize(pct / 100f, announce = true)
            delay(500)
            info().put("site", a.siteKey()).put("textSize", pct)
        }

        "downloads" -> {
            val list = org.json.JSONArray()
            synchronized(Downloads.recent) {
                Downloads.recent.forEachIndexed { i, d ->
                    list.put(JSONObject().put("index", i).put("name", d.name).put("mime", d.mime)
                        .put("size", d.size).put("time", d.time))
                }
            }
            JSONObject().put("downloads", list)
        }

        "getdownload" -> {
            val d = synchronized(Downloads.recent) { Downloads.recent.getOrNull(c.optInt("index", 0)) }
                ?: throw Exception("no such download")
            if (d.size > 10L * 1024 * 1024) throw Exception("file is larger than 10 MB")
            val bytes = a.contentResolver.openInputStream(d.uri)!!.use { it.readBytes() }
            JSONObject().put("name", d.name).put("mime", d.mime)
                .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
        }

        "paneltext" -> {
            val pct = c.getInt("percent").coerceIn(100, 150)
            a.setPanelTextSize(pct / 100f, announce = true)
            JSONObject().put("panelTextSize", pct)
        }

        "say" -> { a.say(c.getString("text")); JSONObject().put("shown", true) }

        "ask" -> JSONObject().put("approved", ask(c.getString("text")))

        else -> throw Exception("unknown action: $action")
    }

    private fun info(): JSONObject = JSONObject()
        .put("url", a.currentUrl)
        .put("title", a.currentTitle)
        .put("canGoBack", a.canGoBack)
        .put("tab", a.tabs.indexOf(a.current))
        .put("tabCount", a.tabs.size)

    private fun tabsInfo(): JSONObject {
        val list = org.json.JSONArray()
        a.tabs.forEachIndexed { i, t ->
            list.put(JSONObject().put("index", i).put("current", t === a.current).put("title", t.title).put("url", t.url))
        }
        return JSONObject().put("tabs", list)
    }

    private fun status(text: String) = a.showStatus("🤖 Claude: $text")

    private suspend fun settle() {
        delay(700)
        bridge.waitForPage(8_000)
    }

    private suspend fun ask(text: String): Boolean = suspendCancellableCoroutine { c ->
        a.confirmAction(text) { ok -> if (c.isActive) c.resume(ok) }
    }

    private fun isSensitive(label: String): Boolean {
        val l = label.lowercase()
        val en = Regex("\\b(submit|pay|purchase|buy|checkout|order|delete|remove|destroy|send|publish|deploy|transfer|revoke|disable|unsubscribe|cancel subscription|place order)\\b")
        val he = listOf("שלח", "תשלום", "לשלם", "קנה", "רכוש", "הזמן", "מחק", "הסר", "פרסם", "בטל מנוי", "העבר")
        return en.containsMatchIn(l) || he.any { l.contains(it) }
    }

    private suspend fun tap(x: Float, y: Float) {
        val v = view
        val t = SystemClock.uptimeMillis()
        fun ev(action: Int, time: Long): MotionEvent {
            val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
            val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f })
            return MotionEvent.obtain(t, time, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        }
        val down = ev(MotionEvent.ACTION_DOWN, t)
        v.dispatchTouchEvent(down); down.recycle()
        delay(70)
        val up = ev(MotionEvent.ACTION_UP, t + 70)
        v.dispatchTouchEvent(up); up.recycle()
    }

    private fun key(name: String) {
        val code = when (name.lowercase()) {
            "enter" -> KeyEvent.KEYCODE_ENTER
            "tab" -> KeyEvent.KEYCODE_TAB
            "escape", "esc" -> KeyEvent.KEYCODE_ESCAPE
            "backspace" -> KeyEvent.KEYCODE_DEL
            "down" -> KeyEvent.KEYCODE_DPAD_DOWN
            "up" -> KeyEvent.KEYCODE_DPAD_UP
            "space" -> KeyEvent.KEYCODE_SPACE
            else -> throw Exception("unsupported key $name (Enter, Tab, Escape, Backspace, Up, Down, Space)")
        }
        val v = view
        v.requestFocus()
        v.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        v.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private suspend fun screenshot(maxWidth: Int): JSONObject {
        val bmp: Bitmap = try {
            view.capturePixels().await() ?: throw Exception("screenshot failed")
        } catch (e: Exception) {
            throw Exception("screenshot failed (" + e.message + "); the page may be blank - try the recover command")
        }
        val scale = if (bmp.width > maxWidth) maxWidth.toFloat() / bmp.width else 1f
        val out = if (scale < 1f)
            Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true)
        else bmp
        val buf = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, 70, buf)
        return info()
            .put("image", Base64.encodeToString(buf.toByteArray(), Base64.NO_WRAP))
            .put("width", out.width).put("height", out.height).put("scale", scale.toDouble())
    }
}

suspend fun <T> GeckoResult<T>.await(): T? = suspendCancellableCoroutine { c ->
    accept({ v -> if (c.isActive) c.resume(v) }, { e -> if (c.isActive) c.resumeWithException(e ?: Exception("gecko error")) })
}
