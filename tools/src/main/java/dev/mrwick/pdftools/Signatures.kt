package dev.mrwick.pdftools

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.provider.DocumentsContract
import android.view.MotionEvent
import android.view.View
import dev.mrwick.photos.Photo
import dev.mrwick.photos.WHOLE
import dev.mrwick.photos.blackAndWhite
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.min

/** Your signatures, in the storage of the app. The newest one is first. */
class Signatures(private val context: Context) {
    private val folder = File(context.filesDir, "signatures")

    /** A file that is damaged does not count. */
    fun all(): List<Pair<File, Signature>> = folder.listFiles().orEmpty().filter { it.extension.isEmpty() }.sortedByDescending { it.name.toLong() }
        .mapNotNull { file -> runCatching { file to Signature(file.readBytes()) }.getOrNull() }

    fun add(bytes: ByteArray): Signature {
        folder.mkdirs()
        val name = max(System.currentTimeMillis(), (folder.list().orEmpty().mapNotNull { it.toLongOrNull() }.maxOrNull() ?: 0) + 1).toString()
        val part = File(folder, "$name.part")
        part.writeBytes(bytes)
        check(part.renameTo(File(folder, name)))
        return Signature(bytes)
    }

    /** Puts a picture of each signature in the folder [to] that you chose. */
    fun export(to: Uri) {
        val parent = DocumentsContract.buildDocumentUriUsingTree(to, DocumentsContract.getTreeDocumentId(to))
        all().reversed().forEachIndexed { i, (_, signature) ->
            val file = DocumentsContract.createDocument(context.contentResolver, parent, "image/png", context.getString(R.string.signature_file, i + 1))!!
            context.contentResolver.openOutputStream(file)!!.use { check(signature.picture(1200).compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
    }

    /** Takes the signature out of a photo and keeps it. Returns null if there is none to see. */
    fun fromPhoto(uri: Uri): Signature? {
        val copy = File.createTempFile("photo", null, context.cacheDir)
        try {
            context.contentResolver.openInputStream(uri)!!.use { from -> copy.outputStream().use(from::copyTo) }
            return add(inkOf(Photo(copy).flat(WHOLE, 0, most = 2_000_000)) ?: return null)
        } finally {
            copy.delete()
        }
    }
}

/** Only the dark lines of a photo of a signature, as a PNG with a clear background. Changes [photo]. */
fun inkOf(photo: Bitmap): ByteArray? {
    blackAndWhite(photo)
    val line = IntArray(photo.width)
    val across = IntArray(photo.width)
    val down = IntArray(photo.height)
    var darkest = 0
    for (y in down.indices) {
        photo.getPixels(line, 0, photo.width, 0, y, photo.width, 1)
        for (x in line.indices) {
            val ink = 255 - Color.red(line[x])
            darkest = max(darkest, ink)
            if (ink > 60) {
                across[x]++
                down[y]++
            }
        }
    }
    val ink = down.sum()
    // Too little is an empty paper, and too much is not a paper.
    if (ink < 100 || ink > photo.width * photo.height * 0.4) return null
    val columns = inside(across, ink)
    val rows = inside(down, ink)
    val scale = min(1f, 900f / max(columns.count(), rows.count()))
    val cut = Bitmap.createBitmap(max(1, (columns.count() * scale).toInt()), max(1, (rows.count() * scale).toInt()), Bitmap.Config.ARGB_8888)
    cut.eraseColor(Color.WHITE)
    Canvas(cut).drawBitmap(
        photo, null, RectF(-columns.first * scale, -rows.first * scale, (photo.width - columns.first) * scale, (photo.height - rows.first) * scale),
        Paint(Paint.FILTER_BITMAP_FLAG)
    )
    val dots = IntArray(cut.width * cut.height)
    cut.getPixels(dots, 0, cut.width, 0, 0, cut.width, cut.height)
    for (i in dots.indices) dots[i] = min(255, (255 - Color.red(dots[i])) * 255 / darkest) shl 24
    cut.setPixels(dots, 0, cut.width, 0, 0, cut.width, cut.height)
    return ByteArrayOutputStream().also { cut.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
}

/** Where the signature is. A speck of dirt far away from it does not count, but the thin end of a line does. */
private fun inside(counts: IntArray, all: Int): IntRange {
    val gap = max(2, counts.size / 50)
    var first = 0
    var left = all / 200
    while (left >= counts[first]) left -= counts[first++]
    var last = counts.size - 1
    left = all / 200
    while (left >= counts[last]) left -= counts[last--]
    while (true) first = (max(0, first - gap) until first).firstOrNull { counts[it] > 0 } ?: break
    while (true) last = (min(counts.size - 1, last + gap) downTo last + 1).firstOrNull { counts[it] > 0 } ?: break
    return max(0, first - 2)..min(counts.size - 1, last + 2)
}

/** A paper to draw your signature on. */
@SuppressLint("ViewConstructor")
class Pad(context: Context, private val changed: () -> Unit) : View(context) {
    private val density = resources.displayMetrics.density
    private val lines = ArrayList<ArrayList<Float>>() // In dp, so the pen is as thick on each phone.
    private val path = Path()
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Signature.PEN
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val rule = Paint().apply { color = 0xFFB4BBC1.toInt() }

    val isEmpty get() = lines.isEmpty()
    val bytes get() = Signature.of(lines.map { it.toFloatArray() })

    init {
        setBackgroundResource(R.drawable.paper)
        contentDescription = context.getString(R.string.pad)
    }

    fun clear() {
        lines.clear()
        path.reset()
        invalidate()
        changed()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) = setMeasuredDimension(MeasureSpec.getSize(widthSpec), (180 * density).toInt())

    @SuppressLint("ClickableViewAccessibility") // A click draws nothing. A photo is the way without drawing.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true) // The card scrolls.
                lines += ArrayList<Float>()
            }
            MotionEvent.ACTION_MOVE -> Unit
            else -> return true
        }
        val line = lines.lastOrNull() ?: return true
        for (i in 0 until event.historySize) line += listOf(event.getHistoricalX(i) / density, event.getHistoricalY(i) / density)
        line += listOf(event.x / density, event.y / density)
        path.rewind()
        lines.forEach { path.addLine(it.toFloatArray()) }
        invalidate()
        changed()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val y = height * 0.72f
        canvas.drawRect(16 * density, y, width - 16 * density, y + density, rule)
        canvas.clipRect(0, 0, width, height)
        canvas.scale(density, density)
        canvas.drawPath(path, pen)
    }
}
