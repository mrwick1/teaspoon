package dev.mrwick.ui

import android.app.Activity
import android.content.res.Configuration
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout

/** Puts the second part of the view `parts` next to the first one when the phone lies on its side, because below it there is no room. */
fun Activity.placeParts(config: Configuration) {
    val wide = config.orientation == Configuration.ORIENTATION_LANDSCAPE
    val parts = findViewById<LinearLayout>(R.id.parts) ?: return
    parts.orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
    parts.getChildAt(0).layoutParams = if (wide) LinearLayout.LayoutParams(0, MATCH_PARENT, 1f) else LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
    val buttons = parts.getChildAt(1) as LinearLayout
    buttons.layoutParams = if (wide) LinearLayout.LayoutParams(0, MATCH_PARENT, 1f) else LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
    buttons.gravity = Gravity.BOTTOM
}
