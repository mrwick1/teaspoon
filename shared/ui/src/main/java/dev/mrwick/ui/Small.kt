package dev.mrwick.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.TextView
import android.widget.Toast

/** Shows a short message. It stays also if you leave the screen. */
fun Context.tell(text: CharSequence) = Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()

fun Context.tell(text: Int) = tell(getText(text))

/** Turns a button on or off. A button that is off is pale. */
fun View.enable(on: Boolean) {
    isEnabled = on
    alpha = if (on) 1f else 0.4f
}

/** Runs [action] after each change of the text. */
fun TextView.onChange(action: () -> Unit) = addTextChangedListener(object : TextWatcher {
    override fun beforeTextChanged(text: CharSequence, start: Int, count: Int, after: Int) = Unit
    override fun onTextChanged(text: CharSequence, start: Int, before: Int, count: Int) = Unit
    override fun afterTextChanged(text: Editable) = action()
})

/** Shows the real address of a link in a file, and opens it if you say yes. A file can show one address and open another one. */
fun Activity.askLink(link: String) {
    val address = Uri.parse(link)
    if (address.scheme?.lowercase() !in setOf("http", "https", "mailto", "tel")) return tell(R.string.cannot_follow)
    Ask(this, R.string.link_title, link, R.string.link_open) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, address.normalizeScheme()))
        } catch (e: RuntimeException) { // No app can open it.
            tell(R.string.cannot_follow)
        }
    }.show()
}
