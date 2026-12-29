package dev.mrwick.passport

import android.content.Context
import kotlin.math.roundToInt

/**
 * A photo that an office asks for. [width] and [height] are in pixels. [wide] is the width on paper in mm, or 0 if nobody prints it.
 * [head] is how much of the height the head fills, from the chin to the top of the hair. It is null for a signature, which has no head.
 * [top] is the space above the hair.
 * [most] and [least] are for the file, in bytes.
 */
class Size(
    val name: String, val width: Int, val height: Int, val wide: Float, val head: ClosedFloatingPointRange<Float>?, val top: Float,
    val most: Int = Int.MAX_VALUE, val least: Int = 0, val warning: Int? = null,
) {
    val high get() = wide * height / width
    val dotsPerInch get() = if (wide > 0) (width * MM_PER_INCH / wide).roundToInt() else 300
    val aim get() = head?.let { (it.start + it.endInclusive) / 2 } ?: 0f
}

const val MM_PER_INCH = 25.4f

/** The rules that we read on 2026-12-24 are in docs/passport-sizes.md. Check them again a few times a year. */
fun Context.sizes() = listOf(
    Size(getString(R.string.india), 630, 810, 35f, 0.80f..0.85f, 0.07f, most = 250_000),
    Size(getString(R.string.us), 600, 600, 50.8f, 0.50f..0.69f, 0.10f, most = 240_000, warning = R.string.us_warning),
    Size(getString(R.string.other_countries), 827, 1063, 35f, 0.70f..0.80f, 0.10f, warning = R.string.other_countries_warning),
    Size(getString(R.string.bank_exam), 200, 230, 0f, 0.65f..0.80f, 0.10f, most = 50_000, least = 20_480),
    Size(getString(R.string.bank_exam_signature), 140, 60, 0f, null, 0f, most = 20_000, least = 10_240),
)

/** The size that you typed. Its [width] and [height] are in mm or in pixels. [kb] is 0 without a limit. */
class OwnSize(val width: Int, val height: Int, val mm: Boolean, val kb: Int) {
    val valid get() = (if (mm) 10..150 else 50..3000).let { width in it && height in it } && (kb == 0 || kb in 5..10_000) && width in height / 4..height * 4

    fun size(context: Context): Size {
        fun pixels(length: Int) = if (mm) (length / MM_PER_INCH * 300).roundToInt() else length
        return Size(
            context.getString(if (mm) R.string.own_mm else R.string.own_pixels, width, height), pixels(width), pixels(height),
            if (mm) width.toFloat() else 0f, 0.60f..0.80f, 0.10f, most = if (kb == 0) Int.MAX_VALUE else kb * 1000,
        )
    }
}

/** The last size that you typed. */
var Context.ownSize: OwnSize?
    get() = getSharedPreferences("settings", Context.MODE_PRIVATE).run {
        OwnSize(getInt("width", 0), getInt("height", 0), getBoolean("mm", true), getInt("kb", 0)).takeIf { it.valid }
    }
    set(value) = getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putInt("width", value!!.width).putInt("height", value.height)
        .putBoolean("mm", value.mm).putInt("kb", value.kb).apply()
