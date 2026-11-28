package app.vplusstudio.browser

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.mozilla.geckoview.WebExtension
import java.util.concurrent.atomic.AtomicInteger

/** Talks to the content script (assets/agent/agent.js) of the current page over a native port. */
class PageBridge(private val activity: MainActivity) : WebExtension.MessageDelegate {

    private var port: WebExtension.Port? = null
    private var portReady = CompletableDeferred<Unit>()
    private var pageLoaded = CompletableDeferred<Unit>()
    private val pending = HashMap<Int, CompletableDeferred<JSONObject>>()
    private val ids = AtomicInteger(1)

    val connected: Boolean get() = port != null

    override fun onConnect(p: WebExtension.Port) {
        port = p
        p.setDelegate(object : WebExtension.PortDelegate {
            override fun onPortMessage(message: Any, port: WebExtension.Port) {
                val obj = message as? JSONObject ?: return
                if (obj.has("hello")) {
                    if (!portReady.isCompleted) portReady.complete(Unit)
                    pushZoom(activity.textScale())
                    return
                }
                val d = pending.remove(obj.optInt("id", -1)) ?: return
                d.complete(obj)
            }

            override fun onDisconnect(port: WebExtension.Port) {
                if (this@PageBridge.port === port) {
                    this@PageBridge.port = null
                    portReady = CompletableDeferred()
                }
                pending.values.forEach { it.completeExceptionally(Exception("page changed during the command")) }
                pending.clear()
            }
        })
        if (!portReady.isCompleted) portReady.complete(Unit)
    }

    /** Fire-and-forget: tell the page its zoom factor (1.0 .. 2.0). */
    fun pushZoom(factor: Float) {
        try {
            port?.postMessage(JSONObject().put("id", -1).put("op", "zoom").put("factor", factor.toDouble()))
        } catch (_: Exception) {}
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

    suspend fun call(op: String, args: JSONObject = JSONObject(), timeoutMs: Long = 15_000): JSONObject {
        if (port == null) {
            try { withTimeout(5_000) { portReady.await() } } catch (_: Exception) {}
        }
        val p = port ?: throw Exception("page script not connected (about: pages and some built-in pages cannot be read)")
        val id = ids.getAndIncrement()
        val msg = JSONObject(args.toString()).put("id", id).put("op", op)
        val d = CompletableDeferred<JSONObject>()
        pending[id] = d
        p.postMessage(msg)
        val res = try { withTimeout(timeoutMs) { d.await() } } finally { pending.remove(id) }
        if (!res.optBoolean("ok")) throw Exception(res.optString("error", "page error"))
        return res.optJSONObject("result") ?: JSONObject()
    }
}
