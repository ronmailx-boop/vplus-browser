package app.vplusstudio.browser

import android.app.AlertDialog
import android.net.Uri
import android.widget.EditText
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.PromptDelegate
import org.mozilla.geckoview.GeckoSession.PromptDelegate.PromptResponse

/** Minimal native dialogs for alert / confirm / prompt / <select>. */
class Prompts(private val activity: MainActivity) : PromptDelegate {

    override fun onAlertPrompt(session: GeckoSession, prompt: PromptDelegate.AlertPrompt): GeckoResult<PromptResponse>? {
        val r = GeckoResult<PromptResponse>()
        AlertDialog.Builder(activity)
            .setTitle(prompt.title)
            .setMessage(prompt.message)
            .setPositiveButton("אישור") { _, _ -> r.complete(prompt.dismiss()) }
            .setOnCancelListener { r.complete(prompt.dismiss()) }
            .show()
        return r
    }

    override fun onButtonPrompt(session: GeckoSession, prompt: PromptDelegate.ButtonPrompt): GeckoResult<PromptResponse>? {
        val r = GeckoResult<PromptResponse>()
        AlertDialog.Builder(activity)
            .setTitle(prompt.title)
            .setMessage(prompt.message)
            .setPositiveButton("אישור") { _, _ -> r.complete(prompt.confirm(PromptDelegate.ButtonPrompt.Type.POSITIVE)) }
            .setNegativeButton("ביטול") { _, _ -> r.complete(prompt.confirm(PromptDelegate.ButtonPrompt.Type.NEGATIVE)) }
            .setOnCancelListener { r.complete(prompt.dismiss()) }
            .show()
        return r
    }

    override fun onTextPrompt(session: GeckoSession, prompt: PromptDelegate.TextPrompt): GeckoResult<PromptResponse>? {
        val r = GeckoResult<PromptResponse>()
        val input = EditText(activity).apply { setText(prompt.defaultValue ?: "") }
        AlertDialog.Builder(activity)
            .setTitle(prompt.title)
            .setMessage(prompt.message)
            .setView(input)
            .setPositiveButton("אישור") { _, _ -> r.complete(prompt.confirm(input.text.toString())) }
            .setNegativeButton("ביטול") { _, _ -> r.complete(prompt.dismiss()) }
            .setOnCancelListener { r.complete(prompt.dismiss()) }
            .show()
        return r
    }

    override fun onChoicePrompt(session: GeckoSession, prompt: PromptDelegate.ChoicePrompt): GeckoResult<PromptResponse>? {
        val flat = ArrayList<PromptDelegate.ChoicePrompt.Choice>()
        fun walk(list: Array<PromptDelegate.ChoicePrompt.Choice>) {
            for (c in list) {
                val kids = c.items
                if (kids != null) walk(kids) else if (!c.separator) flat.add(c)
            }
        }
        walk(prompt.choices)
        val r = GeckoResult<PromptResponse>()
        val labels = flat.map { it.label }.toTypedArray()
        if (prompt.type == PromptDelegate.ChoicePrompt.Type.MULTIPLE) {
            val checked = BooleanArray(flat.size) { flat[it].selected }
            AlertDialog.Builder(activity)
                .setTitle(prompt.title)
                .setMultiChoiceItems(labels, checked) { _, i, v -> checked[i] = v }
                .setPositiveButton("אישור") { _, _ ->
                    r.complete(prompt.confirm(flat.filterIndexed { i, _ -> checked[i] }.toTypedArray()))
                }
                .setOnCancelListener { r.complete(prompt.dismiss()) }
                .show()
        } else {
            AlertDialog.Builder(activity)
                .setTitle(prompt.title)
                .setItems(labels) { _, i -> r.complete(prompt.confirm(flat[i])) }
                .setOnCancelListener { r.complete(prompt.dismiss()) }
                .show()
        }
        return r
    }

    override fun onFilePrompt(session: GeckoSession, prompt: PromptDelegate.FilePrompt): GeckoResult<PromptResponse>? {
        // A file Claude sent (upload command) is used instead of opening the picker.
        activity.takePendingUpload()?.let { f ->
            return GeckoResult.fromValue(prompt.confirm(activity, Uri.fromFile(f)))
        }
        val r = GeckoResult<PromptResponse>()
        activity.pickFiles(prompt, r)
        return r
    }
}
