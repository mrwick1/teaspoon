package dev.mrwick.scanner

import android.graphics.Bitmap
import dev.mrwick.pdfium.light
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

private const val SMALL = 300 // The long side of the small copy, in dots.
private const val EDGE = 8f // The least change of grey per dot that counts as an edge.
private const val SIDE = 0.8f // The part of each side that must lie on an edge.
private const val BRIGHTER = 8f // The paper must be this much brighter than the table.
private const val OUT = 0.015f // A corner may lie this far outside the photo. We move it in.

/** A line: the dots where x * [cos] + y * [sin] = [rho]. [angle] is in degrees, from 0 to 179. */
private class Line(val angle: Int, val rho: Double, val votes: Int) {
    val cos = cos(angle * PI / 180)
    val sin = sin(angle * PI / 180)
}

/** The photo in grey, [k] times smaller, with the change of grey in each dot. */
private class Small(gray: ByteArray, width: Int, height: Int, val k: Int) {
    val w = width / k
    val h = height / k
    val gx = FloatArray(w * h)
    val gy = FloatArray(w * h)
    val mag = FloatArray(w * h)
    private val g = FloatArray(w * h)

    init {
        for (y in 0 until h) for (x in 0 until w) {
            var sum = 0
            for (j in 0 until k) for (i in 0 until k) sum += gray[(y * k + j) * width + x * k + i].toInt() and 255
            g[y * w + x] = sum / (k * k).toFloat()
        }
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            gx[i] = (g[i - w + 1] + 2 * g[i + 1] + g[i + w + 1] - g[i - w - 1] - 2 * g[i - 1] - g[i + w - 1]) / 8
            gy[i] = (g[i + w - 1] + 2 * g[i + w] + g[i + w + 1] - g[i - w - 1] - 2 * g[i - w] - g[i - w + 1]) / 8
            mag[i] = hypot(gx[i], gy[i])
        }
    }

    /**
     * How much brighter it is to the right of the segment from ([ax], [ay]) to ([bx], [by]) than to the left. On both sides it takes the
     * brightest of three lines next to the segment. So a frame on the paper gives about 0, because there is paper on both sides of it.
     */
    fun brighter(ax: Double, ay: Double, bx: Double, by: Double): Float {
        val length = hypot(bx - ax, by - ay)
        val nx = (by - ay) / length // To the left of the way you go.
        val ny = (ax - bx) / length
        fun side(sign: Int) = listOf(3, 5, 8).maxOf { far ->
            val n = length.toInt()
            val greys = (0..n).mapNotNull { i ->
                val x = floor(ax + (bx - ax) * i / n + nx * far * sign).toInt()
                val y = floor(ay + (by - ay) * i / n + ny * far * sign).toInt()
                if (x in 0 until w && y in 0 until h) g[y * w + x] else null
            }.sorted()
            if (greys.size < n / 2) 0f else greys[greys.size / 2]
        }
        return side(-1) - side(1)
    }

    /**
     * The part of the segment from ([ax], [ay]) to ([bx], [by]) that lies on an edge, as two numbers: for an edge where the grey
     * rises to the right of the way you go, and for one where it rises to the left.
     */
    fun support(ax: Double, ay: Double, bx: Double, by: Double): FloatArray {
        val length = hypot(bx - ax, by - ay)
        val n = ceil(length).toInt()
        val nx = (by - ay) / length // To the left of the way you go.
        val ny = (ax - bx) / length
        var seen = 0
        var right = 0
        var left = 0
        for (i in 0..n) {
            val x = ax + (bx - ax) * i / n
            val y = ay + (by - ay) * i / n
            if (x < 3 || y < 3 || x > w - 3 || y > h - 3) continue
            seen++
            var toRight = false
            var toLeft = false
            for (o in -2..2) {
                val at = floor(y + ny * o).toInt() * w + floor(x + nx * o).toInt()
                if (mag[at] <= EDGE) continue
                val turn = (gx[at] * nx + gy[at] * ny) / mag[at]
                if (turn < -0.8f) toRight = true else if (turn > 0.8f) toLeft = true
            }
            if (toRight) right++
            if (toLeft) left++
            if (seen - right > (1 - SIDE) * n && seen - left > (1 - SIDE) * n) return NONE
        }
        return if (seen < n / 2) NONE else floatArrayOf(right.toFloat() / seen, left.toFloat() / seen)
    }
}

private val NONE = floatArrayOf(0f, 0f)

/**
 * The straight lines of the edges, the strongest first. Each edge dot votes for the lines that it can be on. After each line,
 * the dots of that line stop voting, so a weaker line next to a strong one is still found.
 */
private fun lines(e: Small): List<Line> {
    val diag = ceil(hypot(e.w.toDouble(), e.h.toDouble())).toInt() + 1
    val rows = 2 * diag + 1
    val acc = IntArray(180 * rows)
    val edge = IntArray(e.w * e.h)
    val angle = IntArray(edge.size)
    var count = 0
    for (i in edge.indices) {
        if (e.mag[i] <= EDGE) continue
        edge[count] = i
        angle[count++] = (atan2(e.gy[i].toDouble(), e.gx[i].toDouble()).let { if (it < 0) it + PI else it } * 180 / PI).roundToInt() % 180
    }
    fun vote(k: Int, by: Int) {
        val x = edge[k] % e.w + 0.5
        val y = edge[k] / e.w + 0.5
        for (b in angle[k] - 1..angle[k] + 1) {
            val at = (x * cos(b * PI / 180) + y * sin(b * PI / 180)).roundToInt() + diag
            // The turn from 179 to 0 degrees also flips the side of the line.
            acc[(b + 180) % 180 * rows + if (b in 0..179) at else rows - 1 - at] += by
        }
    }
    for (k in 0 until count) vote(k, 1)
    fun cell(a: Int, row: Int) = acc[a * rows + row - 1] + acc[a * rows + row] + acc[a * rows + row + 1]
    val least = (0.2 * min(e.w, e.h)).toInt()
    // Votes only go down, so the cells that start below [least] can never be a line.
    val cells = (0 until 180 * rows).filter { it % rows in 1 until rows - 1 && cell(it / rows, it % rows) >= least }
    val active = BooleanArray(count) { true }
    val found = mutableListOf<Line>()
    while (found.size < 80) {
        val at = cells.maxByOrNull { cell(it / rows, it % rows) } ?: break
        val a = at / rows
        val r = at % rows
        val votes = cell(a, r)
        if (votes < least) break
        val line = Line(a, r - diag + (acc[a * rows + r + 1] - acc[a * rows + r - 1]).toDouble() / votes, votes)
        found += line
        var removed = 0
        for (k in 0 until count) {
            if (!active[k]) continue
            val d = abs((edge[k] % e.w + 0.5) * line.cos + (edge[k] / e.w + 0.5) * line.sin - line.rho)
            val turn = abs(angle[k] - a)
            if (d <= 2.5 && min(turn, 180 - turn) <= 6) {
                vote(k, -1)
                active[k] = false
                removed++
            }
        }
        if (removed == 0) break
    }
    return found
}

/** The dot where two lines cross, or null. */
private fun cross(a: Line, b: Line): DoubleArray? {
    val d = a.cos * b.sin - a.sin * b.cos
    if (abs(d) < 1e-6) return null
    return doubleArrayOf((a.rho * b.sin - a.sin * b.rho) / d, (a.cos * b.rho - a.rho * b.cos) / d)
}

private fun area(c: FloatArray) = abs((0..3).sumOf { (c[it * 2] * c[(it + 1) % 4 * 2 + 1] - c[(it + 1) % 4 * 2] * c[it * 2 + 1]).toDouble() }) / 2

private fun Small.turn(l: Line, vertical: Boolean) = if (vertical) (if (l.angle < 90) l.angle else l.angle - 180) else l.angle - 90

private fun Small.place(l: Line, vertical: Boolean) = if (vertical) (l.rho - h / 2 * l.sin) / l.cos else (l.rho - w / 2 * l.cos) / l.sin

/** Pairs of lines that are about as turned as each other and far enough apart, the first before the second. */
private fun Small.pairs(lines: List<Line>, vertical: Boolean) = buildList {
    for (a in lines) for (b in lines) if (place(a, vertical) + 0.15 * (if (vertical) w else h) < place(b, vertical) && abs(turn(a, vertical) - turn(b, vertical)) <= 20) add(a to b)
}

/**
 * The corners of the paper in [photo], from 0 to 1 as in [WHOLE], or null if it is not sure. Each of the
 * four sides must lie on an edge for most of its length, and the paper must be brighter than the table next to it.
 */
fun findCorners(photo: Bitmap): FloatArray? {
    val width = photo.width
    val height = photo.height
    val gray = ByteArray(width * height)
    val row = IntArray(width)
    for (y in 0 until height) {
        photo.getPixels(row, 0, width, 0, y, width, 1)
        for (x in 0 until width) gray[y * width + x] = light(row[x]).toByte()
    }
    val e = Small(gray, width, height, max(1, (max(width, height) + SMALL / 2) / SMALL))
    val found = lines(e)
    // The edges of paper go across or up and down. Other lines, such as the boards of a table, can be many.
    val across = found.filter { it.sin >= 0.7071 }.take(40)
    val down = found.filter { it.sin < 0.7071 }.take(40)
    val acrossPairs = e.pairs(across, false)
    val downPairs = e.pairs(down, true)
    // Try each pair of one kind with each line of the other kind. The kind with fewer pairs goes first.
    val vertical = downPairs.size <= acrossPairs.size
    val others = if (vertical) across else down

    var best: DoubleArray? = null
    var bestScore = 0f
    fun inBox(c: DoubleArray) = c.indices.all { c[it] / (if (it % 2 == 0) e.w else e.h) in -0.05..1.05 }
    for ((first, second) in if (vertical) downPairs else acrossPairs) {
        // A line of the other kind is only worth trying if it lies on an edge between these two.
        val fit = others.filter { line ->
            val a = cross(line, first)
            val b = cross(line, second)
            a != null && b != null && inBox(a + b) && e.support(a[0], a[1], b[0], b[1]).max() >= SIDE
        }
        for (one in fit) for (two in fit) {
            if (e.place(one, !vertical) + 0.15 * (if (vertical) e.h else e.w) >= e.place(two, !vertical) || abs(e.turn(one, !vertical) - e.turn(two, !vertical)) > 20) continue
            if (abs(e.turn(one, !vertical) - e.turn(first, vertical)) > 30) continue
            val (top, bottom, left, right) = if (vertical) listOf(one, two, first, second) else listOf(first, second, one, two)
            val c = listOf(top to left, top to right, bottom to right, bottom to left).mapNotNull { (a, b) -> cross(a, b) }.flatMap { it.asList() }.toDoubleArray()
            if (c.size < 8 || !inBox(c)) continue
            val normal = FloatArray(8) { (c[it] / if (it % 2 == 0) e.w else e.h).toFloat() }
            if (!isPaper(normal) || area(normal) < 0.2) continue
            // The paper is the bright side of each edge. The sides go clockwise, so it is always to the right.
            val sides = (0..3).map { doubleArrayOf(c[it * 2], c[it * 2 + 1], c[(it + 1) % 4 * 2], c[(it + 1) % 4 * 2 + 1]) }
            val support = sides.map { (ax, ay, bx, by) -> e.support(ax, ay, bx, by)[0] }
            val score = support.average().toFloat()
            if (support.any { it < SIDE } || score <= bestScore || sides.any { (ax, ay, bx, by) -> e.brighter(ax, ay, bx, by) < BRIGHTER }) continue
            bestScore = score
            best = c
        }
    }
    val quad = refine(gray, width, height, e.k, best?.map { it * e.k }?.toDoubleArray() ?: return null) ?: return null
    val corners = FloatArray(8) { (quad[it] / if (it % 2 == 0) width else height).toFloat() }
    if (corners.any { it < -OUT || it > 1 + OUT }) return null
    for (i in corners.indices) corners[i] = corners[i].coerceIn(0f, 1f)
    return if (isPaper(corners) && area(corners) >= 0.2) corners else null
}

/** Moves each side of [quad] to the sharpest edge close to it in the full photo, and returns the new corners, or null. */
private fun refine(gray: ByteArray, width: Int, height: Int, k: Int, quad: DoubleArray): DoubleArray? {
    fun at(x: Double, y: Double): Double {
        val fx = (x - 0.5).coerceIn(0.0, width - 1.001)
        val fy = (y - 0.5).coerceIn(0.0, height - 1.001)
        val i = fy.toInt() * width + fx.toInt()
        val u = fx - fx.toInt()
        val v = fy - fy.toInt()
        fun g(j: Int) = (gray[j].toInt() and 255).toDouble()
        return (g(i) * (1 - u) + g(i + 1) * u) * (1 - v) + (g(i + width) * (1 - u) + g(i + width + 1) * u) * v
    }
    val reach = 2.5 * k
    val steps = (reach * 4).toInt() // Half a dot each, to both sides.
    val lines = (0..3).map { side ->
        val ax = quad[side * 2]
        val ay = quad[side * 2 + 1]
        val bx = quad[(side + 1) % 4 * 2]
        val by = quad[(side + 1) % 4 * 2 + 1]
        val length = hypot(bx - ax, by - ay)
        val dx = (bx - ax) / length
        val dy = (by - ay) / length
        val samples = (length * 0.8 / 4).toInt()
        val points = mutableListOf<DoubleArray>()
        for (s in 0 until samples) {
            val t = 0.1 + 0.8 * s / samples
            val cx = ax + (bx - ax) * t
            val cy = ay + (by - ay) * t
            // The grey from inside to outside, in steps of half a dot, a little smoothed along the side.
            val grey = DoubleArray(steps + 7) { j ->
                val o = (j - 3 - steps / 2) / 2.0
                (-2..2 step 2).sumOf { at(cx + dx * it + dy * o, cy + dy * it - dx * o) } / 3
            }
            var most = 2 * EDGE.toDouble()
            var place = Double.NaN
            for (j in 3 until steps + 4) {
                val change = grey[j - 3] - grey[j + 3]
                if (change > most) {
                    most = change
                    place = (j - 3 - steps / 2) / 2.0
                }
            }
            if (!place.isNaN()) points += doubleArrayOf(cx + dy * place, cy - dx * place)
        }
        fit(points, samples) ?: return null
    }
    val c = (0..3).flatMap { corner ->
        val a = lines[(corner + 3) % 4]
        val b = lines[corner]
        val d = a[2] * b[3] - a[3] * b[2]
        if (abs(d) < 1e-6) return null
        val t = ((b[0] - a[0]) * b[3] - (b[1] - a[1]) * b[2]) / d
        listOf(a[0] + t * a[2], a[1] + t * a[3])
    }
    return c.toDoubleArray()
}

/** The line through [points] as (x, y, direction x, direction y), without the points that are far from it. Null if it is not sure. */
private fun fit(points: List<DoubleArray>, count: Int): DoubleArray? {
    var use = points
    var line = doubleArrayOf()
    repeat(2) {
        if (use.size < max(8, count / 2)) return null
        val mx = use.sumOf { it[0] } / use.size
        val my = use.sumOf { it[1] } / use.size
        val sxx = use.sumOf { (it[0] - mx) * (it[0] - mx) }
        val syy = use.sumOf { (it[1] - my) * (it[1] - my) }
        val sxy = use.sumOf { (it[0] - mx) * (it[1] - my) }
        val angle = atan2(2 * sxy, sxx - syy) / 2
        line = doubleArrayOf(mx, my, cos(angle), sin(angle))
        val off = points.map { abs((it[0] - mx) * line[3] - (it[1] - my) * line[2]) }
        val limit = max(1.0, 2 * off.sorted()[off.size / 2])
        use = points.filterIndexed { i, _ -> off[i] <= limit }
    }
    return if (use.size >= max(8, count / 2)) line else null
}
