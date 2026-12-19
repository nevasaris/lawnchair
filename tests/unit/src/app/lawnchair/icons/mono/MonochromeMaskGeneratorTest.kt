/*
 * Copyright 2026, Lawnchair
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package app.lawnchair.icons.mono

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for [MonochromeMaskGenerator]. */
class MonochromeMaskGeneratorTest {

    private val size = 64

    // ---- Native-style glyph (what a <monochrome> layer looks like) ----

    @Test
    fun `transparent glyph keeps its exact shape`() {
        val fg = layer { x, y -> if (inSquare(x, y, 20, 44)) WHITE else CLEAR }

        val mask = generate(fg)

        assertEquals(255, mask.at(32, 32))
        assertEquals(0, mask.at(5, 5))
        assertEquals(0, mask.at(60, 32))
    }

    // ---- Adaptive icon without monochrome layer ----

    @Test
    fun `adaptive icon drops uniform background layer`() {
        val bg = layer { _, _ -> BLUE }
        val fg = layer { x, y -> if (inCircle(x, y, 16f)) WHITE else CLEAR }

        val mask = generate(fg, bg)

        assertTrue("glyph should be opaque", mask.at(32, 32) > 240)
        assertEquals("background should be removed", 0, mask.at(2, 2))
    }

    @Test
    fun `adaptive icon keeps transparent holes in the foreground`() {
        val bg = layer { _, _ -> WHITE }
        val fg = layer { x, y ->
            if (inCircle(x, y, 20f) && !inCircle(x, y, 8f)) DARK_GREEN else CLEAR
        }

        val mask = generate(fg, bg)

        assertTrue("ring should be opaque", mask.at(32 + 14, 32) > 240)
        assertEquals("hole should stay transparent", 0, mask.at(32, 32))
        assertEquals(0, mask.at(1, 1))
    }

    @Test
    fun `adaptive icon with non uniform background is not a solid silhouette`() {
        // Full-bleed gradient background with a white glyph on top.
        val bg = layer { x, _ -> argb(255, x * 4, 60, 160) }
        val fg = layer { x, y -> if (inSquare(x, y, 24, 40)) WHITE else CLEAR }

        val mask = generate(fg, bg)

        assertTrue("glyph should stand out", mask.at(32, 32) > mask.at(4, 32) + 60)
        assertNotSolid(mask)
    }

    // ---- Legacy icons (bitmap with its own backdrop) ----

    @Test
    fun `legacy icon plate is removed and glyph kept`() {
        val fg = legacyIcon(plate = RED, glyph = WHITE)

        val mask = generate(fg)

        assertEquals("plate removed", 0, mask.at(16, 32))
        assertTrue("glyph opaque", mask.at(32 + 7, 32) > 240)
        assertEquals("outside transparent", 0, mask.at(2, 2))
    }

    @Test
    fun `legacy icon keeps internal negative space`() {
        val fg = legacyIcon(plate = RED, glyph = WHITE)

        val mask = generate(fg)

        // The glyph's counter is plate coloured but not connected to the plate's outline.
        assertEquals(0, mask.at(32, 32))
    }

    @Test
    fun `legacy icon with dark glyph on light plate`() {
        val fg = legacyIcon(plate = WHITE, glyph = BLACK)

        val mask = generate(fg)

        assertEquals(0, mask.at(16, 32))
        assertTrue(mask.at(32 + 7, 32) > 240)
        assertEquals(0, mask.at(32, 32))
    }

    @Test
    fun `wrapped legacy icon behaves like unwrapped`() {
        val fg = legacyIcon(plate = RED, glyph = WHITE)

        assertArrayEquals(generate(fg), generate(fg, layer { _, _ -> CLEAR }))
    }

    // ---- Transparent icons ----

    @Test
    fun `fully transparent icon yields empty mask`() {
        val mask = generate(layer { _, _ -> CLEAR }, layer { _, _ -> CLEAR })

        assertTrue(mask.all { it == 0.toByte() })
    }

    @Test
    fun `semi transparent glyph keeps partial alpha`() {
        val fg = layer { x, y -> if (inSquare(x, y, 20, 44)) argb(128, 255, 255, 255) else CLEAR }

        val mask = generate(fg)

        assertEquals(128f, mask.at(32, 32).toFloat(), 2f)
        assertEquals(0, mask.at(4, 4))
    }

    // ---- Complex multicolour icons ----

    @Test
    fun `multicolor icon keeps shape and internal detail`() {
        val fg = layer { x, y ->
            if (!inCircle(x, y, 26f)) {
                CLEAR
            } else {
                when {
                    x < 32 && y < 32 -> RED
                    x >= 32 && y < 32 -> YELLOW
                    x < 32 -> BLUE
                    else -> GREEN
                }
            }
        }

        val mask = generate(fg)

        assertEquals("outside the shape", 0, mask.at(1, 1))
        val inside = listOf(mask.at(20, 20), mask.at(44, 20), mask.at(20, 44), mask.at(44, 44))
        assertTrue("whole shape stays visible: $inside", inside.all { it > 0 })
        assertTrue("quadrants are distinguishable: $inside", inside.toSet().size >= 3)
        assertNotSolid(mask)
    }

    @Test
    fun `large low contrast shape is not a featureless silhouette`() {
        // Big navy disc with a subtle, slightly lighter stripe: too small to be a plate figure,
        // too low contrast for luminance mapping, so only the edge guard can keep the detail.
        val fg = layer { x, y ->
            when {
                !inCircle(x, y, 28f) -> CLEAR
                y in 31..32 && x in 20..44 -> argb(255, 30, 30, 120)
                else -> argb(255, 20, 20, 100)
            }
        }

        val mask = generate(fg)

        assertTrue("stripe edge visible", mask.at(32, 31) > mask.at(32, 20))
        assertTrue("interior not saturated", mask.at(32, 20) < 200)
        assertEquals(0, mask.at(1, 1))
    }

    @Test
    fun `luminance uses rec709 weights`() {
        assertEquals(0.2126f, MonochromeMaskGenerator.luminance(RED), 0.001f)
        assertEquals(0.7152f, MonochromeMaskGenerator.luminance(argb(255, 0, 255, 0)), 0.001f)
        assertEquals(1f, MonochromeMaskGenerator.luminance(WHITE), 0.001f)
    }

    // ---- Helpers ----

    /** Rounded-ish plate in the middle with a ring glyph inside it, on a transparent canvas. */
    private fun legacyIcon(plate: Int, glyph: Int) = layer { x, y ->
        when {
            !inSquare(x, y, 10, 54) -> CLEAR
            inCircle(x, y, 11f) && !inCircle(x, y, 4f) -> glyph
            else -> plate
        }
    }

    private fun generate(fg: IntArray, bg: IntArray? = null) =
        MonochromeMaskGenerator.generate(fg, bg, size)

    private fun layer(color: (Int, Int) -> Int) = IntArray(size * size) { color(it % size, it / size) }

    private fun ByteArray.at(x: Int, y: Int) = this[y * size + x].toInt() and 0xFF

    private fun inSquare(x: Int, y: Int, from: Int, to: Int) = x in from until to && y in from until to

    private fun inCircle(x: Int, y: Int, r: Float): Boolean {
        val dx = x + 0.5f - size / 2f
        val dy = y + 0.5f - size / 2f
        return dx * dx + dy * dy <= r * r
    }

    private fun assertNotSolid(mask: ByteArray) {
        val content = mask.count { it != 0.toByte() }
        val solid = mask.count { (it.toInt() and 0xFF) > 217 }
        assertTrue("mask should not be empty", content > 0)
        assertTrue("mask is a solid silhouette ($solid / $content)", solid < content * 0.85f)
    }

    private companion object {
        fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b

        val CLEAR = 0
        val WHITE = argb(255, 255, 255, 255)
        val BLACK = argb(255, 0, 0, 0)
        val RED = argb(255, 255, 0, 0)
        val GREEN = argb(255, 0, 160, 60)
        val DARK_GREEN = argb(255, 0, 90, 40)
        val BLUE = argb(255, 30, 80, 220)
        val YELLOW = argb(255, 250, 200, 0)
    }
}
