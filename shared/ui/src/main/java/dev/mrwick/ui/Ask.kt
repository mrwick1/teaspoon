package dev.mrwick.ui

import android.app.Activity
import android.app.Dialog
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * A question on a card at the bottom, near the thumb. The [yes] button says what it does, closes the
 * card and calls [onYes]. The [no] button, Back and a tap next to the card all cancel it.
 */
class Ask(
    private val activity: Activity, title: Int, text: CharSequence, yes: Int, no: Int = R.string.cancel, onYes: () -> Unit
) : Dialog(activity, R.style.Ask) {
    init {
        setContentView(R.layout.ask)
        setTitle(title) // A screen reader says this when the card opens.
        findViewById<TextView>(R.id.ask_title).setText(title)
    }

    val text: TextView = findViewById<TextView>(R.id.ask_text).also {
        it.text = text
        if (text.isEmpty()) it.visibility = View.GONE
    }

    val yes: Button = findViewById<Button>(R.id.ask_yes).also {
        it.setText(yes)
        it.setOnClickListener {
            dismiss()
            onYes()
        }
    }

    init {
        findViewById<Button>(R.id.ask_no).also {
            it.setText(no)
            it.setOnClickListener { cancel() }
        }
    }

    /** Puts [view] under the text. */
    fun add(view: View) = (text.parent as ViewGroup).addView(view)

    /** Shows the input box and opens the keyboard. Its Done key presses [yes], but if the text can have many lines, that key starts a new line. */
    fun input(hint: Int, type: Int): EditText {
        val field = findViewById<EditText>(R.id.ask_field)
        val typeface = field.typeface
        field.inputType = type
        field.typeface = typeface // Android gives a password field another font.
        field.setHint(hint)
        field.visibility = View.VISIBLE
        field.requestFocus()
        if (type and InputType.TYPE_TEXT_FLAG_MULTI_LINE == 0) field.setOnEditorActionListener { _, _, _ -> !yes.isEnabled || yes.performClick() }
        window!!.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        return field
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val resources = activity.resources
        val margin = resources.getDimensionPixelSize(R.dimen.ask_margin)
        val window = window!!
        window.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        window.attributes = window.attributes.also { it.y = margin }
        window.setLayout(
            minOf(resources.displayMetrics.widthPixels - 2 * margin, resources.getDimensionPixelSize(R.dimen.ask_width)),
            WindowManager.LayoutParams.WRAP_CONTENT,
        )
    }
}

/** A list of things to choose, for a card. */
fun Activity.choiceList() = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, 0)
}

/** Adds a thing to choose to [list]. */
fun Activity.addChoice(list: LinearLayout, name: String, detail: String, action: () -> Unit) {
    val row = layoutInflater.inflate(R.layout.choice, list, false)
    row.findViewById<TextView>(R.id.name).text = name
    row.findViewById<TextView>(R.id.detail).text = detail
    row.setOnClickListener { action() }
    list.addView(row)
}
