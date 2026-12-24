package dev.mrwick.passport

import kotlin.math.max
import kotlin.math.min

/**
 * The part of a photo that you keep. The photo has [across] by [down] dots, and [left], [top], [width] and [height] are in these dots.
 * The part has the shape of the [size], and it never goes out of the photo: we would have to make up what is there.
 */
class Crop(private val across: Float, private val down: Float, private val size: Size) {
    private val ratio = size.width.toFloat() / size.height
    private val widest = min(across, down * ratio)
    var left = 0f
        private set
    var top = 0f
        private set
    var width = 0f
        private set
    val height get() = width / ratio

    init {
        set((across - widest) / 2, (down - widest / ratio) / 2, widest)
    }

    /** Returns false if it had to change what you asked for. */
    fun set(left: Float, top: Float, width: Float): Boolean {
        this.width = width.coerceIn(widest / 15, widest)
        this.left = left.coerceIn(0f, max(0f, across - this.width))
        this.top = top.coerceIn(0f, max(0f, down - height))
        return this.width == width && this.left == left && this.top == top
    }

    fun move(x: Float, y: Float) = set(left + x, top + y, width)

    /** Shows more of the photo if [by] is above 1. The place [x], [y] stays where it is. Both go from 0 to 1 across this part. */
    fun zoom(by: Float, x: Float = 0.5f, y: Float = 0.5f) {
        val new = (width * by).coerceIn(widest / 15, widest)
        set(left + (width - new) * x, top + (width - new) / ratio * y, new)
    }

    /** Puts the head where the office wants it. Returns false if the photo has too little room around the head. */
    fun place(face: Face): Boolean {
        val high = (face.chin - face.crown) * down / size.aim
        return set(face.middle * across - high * ratio / 2, face.crown * down - size.top * high, high * ratio)
    }

    /** The four corners for Photo.flat. */
    val corners: FloatArray
        get() {
            val right = (left + width) / across
            val bottom = (top + height) / down
            return floatArrayOf(left / across, top / down, right, top / down, right, bottom, left / across, bottom)
        }
}
