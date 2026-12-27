package mon.launcher.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AccentColorTest {
    private val width = 160
    private val height = 90
    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()

    private fun picture(background: (x: Int, y: Int) -> Int) = IntArray(width * height) { background(it % width, it / width) }

    private fun IntArray.box(x0: Int, y0: Int, x1: Int, y1: Int, color: Int) = apply {
        for (y in y0 until y1) for (x in x0 until x1) this[y * width + x] = color
    }

    private fun accent(pixels: IntArray) = accentColor(pixels, width, height)
    private fun red(c: Int) = (c shr 16) and 0xFF
    private fun green(c: Int) = (c shr 8) and 0xFF
    private fun blue(c: Int) = c and 0xFF

    @Test
    fun `the logo's color wins over a background that covers more`() {
        assertEquals(0xFFFF9900.toInt(), accent(picture { _, _ -> 0xFF1040C0.toInt() }.box(60, 30, 100, 60, 0xFFFF9900.toInt())))
    }

    @Test
    fun `a small colored mark wins over white text`() {
        val art = picture { _, _ -> 0xFF101418.toInt() }.box(50, 30, 140, 60, white).box(20, 35, 40, 55, 0xFF30D060.toInt())
        assertEquals(0xFF30D060.toInt(), accent(art))
    }

    @Test
    fun `a white logo on a colored background gives white`() {
        assertEquals(white, accent(picture { _, _ -> 0xFFE01020.toInt() }.box(50, 30, 110, 60, white)))
    }

    @Test
    fun `smoothed outlines of a white logo don't count as a color`() {
        val art = picture { _, _ -> 0xFFE01020.toInt() }.box(49, 29, 111, 61, 0xFFF08890.toInt()).box(50, 30, 110, 60, white)
        assertEquals(white, accent(art))
    }

    @Test
    fun `a background gradient isn't the accent`() {
        val art = picture { x, _ -> (0xFF shl 24) or (20 shl 16) or (40 shl 8) or (80 + x) }.box(60, 30, 100, 60, 0xFFFFCC00.toInt())
        assertEquals(0xFFFFCC00.toInt(), accent(art))
    }

    @Test
    fun `background seen through the logo isn't the accent`() {
        val art = picture { _, _ -> 0xFF1040C0.toInt() }.box(50, 20, 110, 70, white).box(65, 30, 95, 60, 0xFF1040C0.toInt())
        assertEquals(white, accent(art))
    }

    @Test
    fun `a black logo uses the background's color`() {
        assertEquals(0xFFFFE000.toInt(), accent(picture { _, _ -> 0xFFFFE000.toInt() }.box(50, 30, 110, 60, black)))
    }

    @Test
    fun `black on white gives white`() {
        assertEquals(white, accent(picture { _, _ -> white }.box(50, 30, 110, 60, black)))
    }

    @Test
    fun `one flat color gives that color`() {
        assertEquals(0xFF30D060.toInt(), accent(picture { _, _ -> 0xFF30D060.toInt() }))
    }

    @Test
    fun `a logo on a transparent background gives the logo's color`() {
        assertEquals(0xFF30D060.toInt(), accent(picture { _, _ -> 0 }.box(50, 30, 110, 60, 0xFF30D060.toInt())))
    }

    @Test
    fun `an empty or tiny picture gives white`() {
        assertEquals(white, accent(picture { _, _ -> 0 }))
        assertEquals(white, accentColor(intArrayOf(black), 1, 1))
    }

    @Test
    fun `reds on both sides of the hue circle count as one color`() {
        val art = picture { _, _ -> black }
            .box(20, 20, 60, 50, 0xFFF02010.toInt()).box(60, 20, 100, 50, 0xFFF01020.toInt())
            .box(20, 55, 75, 80, 0xFF20D040.toInt())
        val color = accent(art)
        assertTrue(red(color) > 200 && green(color) < 60, "red: ${Integer.toHexString(color)}")
    }

    @Test
    fun `a dark accent is lightened but keeps its color`() {
        val color = accent(picture { _, _ -> white }.box(50, 30, 110, 60, 0xFF000090.toInt()))
        assertTrue(blue(color) > 200 && red(color) < blue(color) - 60, "still blue: ${Integer.toHexString(color)}")
        assertTrue(red(color) > 80, "lightened: ${Integer.toHexString(color)}")
    }

    @Test
    fun `one small colored word wins over a big dark logo`() {
        val art = picture { _, _ -> white }.box(10, 10, 70, 75, 0xFF2D2A3D.toInt()).box(85, 30, 140, 50, black)
        // Letters with strokes one pixel wide.
        for (x in 85 until 105 step 3) art.box(x, 55, x + 1, 64, 0xFFB98AFF.toInt())
        assertEquals(0xFFB98AFF.toInt(), accent(art))
    }

    @Test
    fun `a cream logo gives cream`() {
        assertEquals(0xFFF5F0E8.toInt(), accent(picture { _, _ -> 0xFF101622.toInt() }.box(50, 30, 110, 60, 0xFFF5F0E8.toInt())))
    }

    @Test
    fun `a dark slate logo gives its tint, strong enough to see`() {
        val color = accent(picture { _, _ -> 0xFFEDEAE2.toInt() }.box(50, 30, 110, 60, 0xFF3C3B48.toInt()))
        assertTrue(blue(color) > red(color) + 60 && red(color) in 100..200, "slate: ${Integer.toHexString(color)}")
    }
}
