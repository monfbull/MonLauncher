package mon.launcher.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The color that stands out inside a banner or logo: the logo's, not the background's.
 * [pixels] are ARGB, row by row. The result is opaque, and light enough to show on dark glass.
 *
 * The background is what can be reached from the picture's edges without a sudden change of color, so
 * gradients count as background too. In what's left, the hue with the most color in it wins, even if it's
 * only one colored word. A white or cream logo gives its own shade, and a dark slate one gives its tint,
 * made stronger. A pure black one, or a picture of a single color, gives the background's color if it has one.
 */
fun accentColor(pixels: IntArray, width: Int, height: Int): Int {
    if (width < 3 || height < 3) return WHITE
    val background = backgroundMask(pixels, width, height)
    val edge = commonEdgeColor(pixels, width, height)
    val edgeHue = edge?.takeIf { chroma(it) >= COLORFUL }?.let(::hue)

    val hues = Array(HUES) { Average() }
    val light = Average()
    val dark = Average()
    var opaque = 0
    var inside = 0
    var colored = 0
    for (y in 1 until height - 1) for (x in 1 until width - 1) {
        val i = y * width + x
        val p = pixels[i]
        if (!isOpaque(p)) continue
        opaque++
        // The second check catches background seen through a logo, like the middle of an O.
        if (background[i] || (edge != null && distance(p, edge) < SAME_COLOR)) continue
        inside++
        val flat = distance(p, pixels[i + 1]) <= FLAT && distance(p, pixels[i + width]) <= FLAT
        val chroma = chroma(p)
        if (chroma < COLORFUL) {
            if (flat) (if (luminance(p) > 0.4) light else dark).add(p, 1.0)
            continue
        }
        // The smoothed outline of a white logo is a paler version of the background's color, not a color of its own.
        if (!flat && edgeHue != null && hueDistance(hue(p), edgeHue) < 0.08) continue
        colored++
        // Strong colors and flat areas count more. Thin letters have no flat areas, so outlines count too.
        val strength = chroma / 255.0
        hues[(hue(p) * HUES).toInt().coerceIn(0, HUES - 1)].add(p, strength * strength * if (flat) 4 else 1)
    }

    // A few stray pixels aren't a logo.
    val enough = max(4, opaque / 500)
    if (colored >= enough && colored >= inside * 0.01) {
        // Neighbours count too, so a color on the border between two bins isn't split. Hue is a circle.
        val sums = hues.indices.map { Average().apply { for (d in -1..1) add(hues[(it + d + HUES) % HUES]) } }
        return readable(sums.maxBy { it.weight }.color)
    }
    val shade = if (light.weight >= dark.weight) light else dark
    if (shade === dark && shade.weight >= enough && chroma(shade.color) >= TINTED) return vivid(shade.color)
    if (light.weight >= enough) return readable(light.color)
    return if (edgeHue != null) readable(edge) else WHITE
}

/** A weighted average of colors. */
private class Average {
    var weight = 0.0
        private set
    private var red = 0.0
    private var green = 0.0
    private var blue = 0.0

    fun add(p: Int, w: Double) {
        weight += w
        red += w * r(p)
        green += w * g(p)
        blue += w * b(p)
    }

    fun add(other: Average) {
        weight += other.weight
        red += other.red
        green += other.green
        blue += other.blue
    }

    val color get() = rgb(red / weight, green / weight, blue / weight)
}

/** Marks the pixels reached from the edges by small steps in color. */
private fun backgroundMask(pixels: IntArray, width: Int, height: Int): BooleanArray {
    val mask = BooleanArray(pixels.size)
    val queue = IntArray(pixels.size)
    var end = 0
    fun add(i: Int) {
        if (!mask[i] && isOpaque(pixels[i])) {
            mask[i] = true
            queue[end++] = i
        }
    }
    for (x in 0 until width) { add(x); add((height - 1) * width + x) }
    for (y in 0 until height) { add(y * width); add(y * width + width - 1) }
    var next = 0
    while (next < end) {
        val i = queue[next++]
        val x = i % width
        if (x > 0 && distance(pixels[i], pixels[i - 1]) <= STEP) add(i - 1)
        if (x < width - 1 && distance(pixels[i], pixels[i + 1]) <= STEP) add(i + 1)
        if (i >= width && distance(pixels[i], pixels[i - width]) <= STEP) add(i - width)
        if (i < width * (height - 1) && distance(pixels[i], pixels[i + width]) <= STEP) add(i + width)
    }
    return mask
}

/** The most common color along the edges. Null if they're transparent. */
private fun commonEdgeColor(pixels: IntArray, width: Int, height: Int): Int? {
    val counts = HashMap<Int, IntArray>()
    fun count(p: Int) {
        if (!isOpaque(p)) return
        val sum = counts.getOrPut((r(p) shr 5 shl 6) or (g(p) shr 5 shl 3) or (b(p) shr 5)) { IntArray(4) }
        sum[0]++; sum[1] += r(p); sum[2] += g(p); sum[3] += b(p)
    }
    for (x in 0 until width) { count(pixels[x]); count(pixels[(height - 1) * width + x]) }
    for (y in 1 until height - 1) { count(pixels[y * width]); count(pixels[y * width + width - 1]) }
    val sum = counts.values.maxByOrNull { it[0] } ?: return null
    return rgb(sum[1].toDouble() / sum[0], sum[2].toDouble() / sum[0], sum[3].toDouble() / sum[0])
}

/** Lightens the color until it shows on dark glass: brighter first, which keeps it colorful, then toward white. */
private fun readable(color: Int): Int {
    var mixed = color
    val brightest = 255.0 / max(1, max(r(color), max(g(color), b(color))))
    var step = 0
    while (luminance(mixed) < MIN_LUMINANCE && step < 50) {
        step++
        val gain = 1 + (brightest - 1) * min(step / 25.0, 1.0)
        val white = max(step - 25, 0) / 25.0
        fun lift(v: Int) = v * gain + (255 - v * gain) * white
        mixed = rgb(lift(r(color)), lift(g(color)), lift(b(color)))
    }
    return mixed
}

/** Brings out the slight tint of a dark gray. Only made lighter, it would look white as a glow. */
private fun vivid(color: Int): Int {
    val strongest = max(r(color), max(g(color), b(color)))
    val spread = 110.0 / chroma(color)
    fun lift(v: Int) = 225 - (strongest - v) * spread
    return readable(rgb(lift(r(color)), lift(g(color)), lift(b(color))))
}

private const val WHITE = 0xFFFFFFFF.toInt()
private const val HUES = 24
/** Differences are the largest of the red, green and blue ones, 0 to 255. */
private const val STEP = 10
private const val FLAT = 24
private const val SAME_COLOR = 32
/** Less difference than this between the strongest and weakest channel looks gray. */
private const val COLORFUL = 48
/** Enough of a tint to tell a dark slate from black. */
private const val TINTED = 10
private const val MIN_LUMINANCE = 0.2

private fun r(p: Int) = (p shr 16) and 0xFF
private fun g(p: Int) = (p shr 8) and 0xFF
private fun b(p: Int) = p and 0xFF
private fun isOpaque(p: Int) = (p ushr 24) > 200
private fun rgb(r: Double, g: Double, b: Double) =
    (0xFF shl 24) or (r.roundToInt().coerceIn(0, 255) shl 16) or (g.roundToInt().coerceIn(0, 255) shl 8) or b.roundToInt().coerceIn(0, 255)

private fun distance(a: Int, b: Int) = max(abs(r(a) - r(b)), max(abs(g(a) - g(b)), abs(b(a) - b(b))))
private fun chroma(p: Int) = max(r(p), max(g(p), b(p))) - min(r(p), min(g(p), b(p)))

/** 0 to 1. Only for colors with some [chroma]. */
private fun hue(p: Int): Double {
    val c = chroma(p).toDouble()
    val sixth = when (max(r(p), max(g(p), b(p)))) {
        r(p) -> ((g(p) - b(p)) / c + 6) % 6
        g(p) -> (b(p) - r(p)) / c + 2
        else -> (r(p) - g(p)) / c + 4
    }
    return sixth / 6
}

private fun hueDistance(a: Double, b: Double) = abs(a - b).let { min(it, 1 - it) }

private fun luminance(p: Int) = 0.2126 * LINEAR[r(p)] + 0.7152 * LINEAR[g(p)] + 0.0722 * LINEAR[b(p)]

/** Light output for each channel value. Looked up, as this runs for most of a picture's pixels. */
private val LINEAR = DoubleArray(256) { (it / 255.0).pow(2.2) }
