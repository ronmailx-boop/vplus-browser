package app.vplusstudio.browser

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.mozilla.geckoview.WebExtension
import java.util.concurrent.atomic.AtomicInteger

/** Talks to the content script (assets/agent/agent.js) of the current page over a native port. */
class PageBridge(private val activity: MainActivity) : WebExtension.MessageDelegate {

    /** A frame inside the page (iframe) with its own copy of the page script. */
    class Frame(val port: WebExtension.Port, var href: String)

    private var port: WebExtension.Port? = null
    private var portReady = CompletableDeferred<Unit>()
    private var pageLoaded = CompletableDeferred<Unit>()
    private val pending = HashMap<Int, Pair<CompletableDeferred<JSONObject>, WebExtension.Port>>()
    private val ids = AtomicInteger(1)
    private val frameList = ArrayList<Frame>()

    val connected: Boolean get() = port != null

    /** Called on the UI thread each time the page's top-frame script connects (a new page). */
    var onTopReady: (() -> Unit)? = null

    /** Frames of the current page whose script is connected (snapshot). */
    val frames: List<Frame> get() = frameList.toList()

    override fun onConnect(p: WebExtension.Port) {
        val top = try { p.sender.isTopLevel } catch (_: Exception) { true }
        // Pages full of ad frames: connect at most 10 frames.
        if (!top && frameList.size >= 10) { try { p.disconnect() } catch (_: Exception) {}; return }
        val frame = if (top) null else Frame(p, try { p.sender.url } catch (_: Exception) { "" }).also { frameList.add(it) }
        if (top) port = p
        p.setDelegate(object : WebExtension.PortDelegate {
            override fun onPortMessage(message: Any, port: WebExtension.Port) {
                val obj = message as? JSONObject ?: return
                if (obj.has("hello")) {
                    if (frame != null) frame.href = obj.optString("hello", frame.href)
                    else if (!portReady.isCompleted) portReady.complete(Unit)
                    return
                }
                val d = pending.remove(obj.optInt("id", -1)) ?: return
                d.first.complete(obj)
            }

            override fun onDisconnect(port: WebExtension.Port) {
                if (frame != null) frameList.remove(frame)
                if (this@PageBridge.port === port) {
                    this@PageBridge.port = null
                    portReady = CompletableDeferred()
                }
                val gone = pending.filter { it.value.second === port }
                gone.forEach { (k, v) ->
                    pending.remove(k)
                    v.first.completeExceptionally(Exception("page changed during the command"))
                }
            }
        })
        if (top && !portReady.isCompleted) portReady.complete(Unit)
        if (top) onTopReady?.invoke()
    }

    fun onPageStart() {
        if (pageLoaded.isCompleted) pageLoaded = CompletableDeferred()
    }

    fun onPageStop() {
        if (!pageLoaded.isCompleted) pageLoaded.complete(Unit)
    }

    /** Wait until the page finished loading and its content script is connected. */
    suspend fun waitForPage(timeoutMs: Long = 30_000) {
        try { withTimeout(timeoutMs) { pageLoaded.await() } } catch (_: Exception) {}
        try { withTimeout(5_000) { portReady.await() } } catch (_: Exception) {}
        delay(300)
    }

    suspend fun call(
        op: String,
        args: JSONObject = JSONObject(),
        timeoutMs: Long = 15_000,
        target: WebExtension.Port? = null,
    ): JSONObject {
        if (target == null && port == null) {
            try { withTimeout(5_000) { portReady.await() } } catch (_: Exception) {}
        }
        val p = target ?: port
            ?: throw Exception("page script not connected (about: pages and some built-in pages cannot be read)")
        val id = ids.getAndIncrement()
        val msg = JSONObject(args.toString()).put("id", id).put("op", op)
        val d = CompletableDeferred<JSONObject>()
        pending[id] = d to p
        p.postMessage(msg)
        val res = try { withTimeout(timeoutMs) { d.await() } } finally { pending.remove(id) }
        if (!res.optBoolean("ok")) throw Exception(res.optString("error", "page error"))
        return res.optJSONObject("result") ?: JSONObject()
    }
}
