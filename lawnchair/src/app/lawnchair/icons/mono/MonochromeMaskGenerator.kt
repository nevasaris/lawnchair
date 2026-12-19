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

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Generates an alpha mask, comparable to a native `<monochrome>` layer, from the rasterized layers
 * of an icon which does not provide one.
 *
 * Pure Kotlin on ARGB (non-premultiplied, [android.graphics.Color] packing) pixel arrays so that it
 * can be unit tested on the JVM and run on any worker thread. Pipeline:
 *  1. Drop a uniform background layer, otherwise composite foreground over background.
 *  2. Remove a solid "plate" (full-bleed background or legacy squircle/circle backdrop) by flood
 *     filling from the outer boundary of the opaque region. Disconnected areas of the plate
 *     colour (internal negative space) are kept as holes.
 *  3. Map Rec. 709 luminance to alpha: contrast against the removed background when known,
 *     otherwise percentile-normalized luminance with automatic polarity.
 *  4. Guard against solid silhouettes by mixing in local edge magnitude.
 */
object MonochromeMaskGenerator {

    /** Bump when the output changes, so that cached icons get regenerated. */
    const val VERSION = 1

    private const val CONTENT_ALPHA = 0.04f
    private const val OPAQUE_ALPHA = 0.5f

    /** Max RGB distance (0..1 per channel, Euclidean) to consider two colours equal. */
    private const val COLOR_TOLERANCE = 0.16f
    private const val UNIFORM_FRACTION = 0.95f
    private const val PLATE_SEED_FRACTION = 0.6f

    /**
     * Plate removal is reverted if less than this fraction of the canvas would remain, or if what
     * remains is small compared to the removed region (then the "plate" was the figure itself).
     */
    private const val MIN_REMAINING_FRACTION = 0.005f
    private const val MIN_REMAINING_TO_REMOVED = 0.08f

    /** Luminance spread below which content is treated as flat (single colour). */
    private const val FLAT_RANGE = 0.1f

    /** Residual opacity of the lowest-contrast parts when the shape comes from real alpha. */
    private const val SHAPE_FLOOR = 0.4f

    private const val SOLID_VALUE = 0.85f
    private const val BLOB_SOLID_FRACTION = 0.85f
    private const val BLOB_CONTENT_FRACTION = 0.3f
    private const val BLOB_FLOOR = 0.3f

    /** Luminance edge strength treated as a full-strength edge at minimum (avoids noise gain). */
    private const val MIN_EDGE = 0.1f

    /**
     * @param foreground foreground (or only) layer, `size * size` ARGB pixels
     * @param background optional background layer, `size * size` ARGB pixels
     * @return `size * size` alpha values, row-major, ready for an `ALPHA_8` bitmap
     */
    fun generate(foreground: IntArray, background: IntArray?, size: Int): ByteArray {
        val n = size * size
        require(foreground.size == n) { "foreground must be size * size" }
        require(background == null || background.size == n) { "background must be size * size" }
        if (n == 0) return ByteArray(0)

        // 1. Background layer
        var reference = Float.NaN
        var floor = SHAPE_FLOOR
        val pixels: IntArray
        if (background == null) {
            pixels = foreground
        } else {
            val uniform = uniformColor(background)
            if (uniform != null) {
                pixels = foreground
                if (uniform != TRANSPARENT_UNIFORM) reference = luminance(uniform)
            } else {
                pixels = IntArray(n) { compositeOver(foreground[it], background[it]) }
            }
        }

        val alpha = FloatArray(n) { (pixels[it] ushr 24) / 255f }
        val lum = FloatArray(n) { luminance(pixels[it]) }

        // 2. Plate removal
        val plateLum = removePlate(pixels, alpha, size)
        if (!plateLum.isNaN()) {
            reference = plateLum
            // Pixels matching the plate colour are negative space.
            floor = 0f
        }

        var contentCount = 0
        for (a in alpha) if (a > CONTENT_ALPHA) contentCount++
        if (contentCount == 0) return ByteArray(n)

        // 3. Luminance -> alpha
        val detail = FloatArray(n)
        val hasReference = !reference.isNaN()
        val raw = FloatArray(n)
        if (hasReference) {
            for (i in 0 until n) raw[i] = abs(lum[i] - reference)
        } else {
            val invert = weightedMean(lum, alpha) > 0.5f
            for (i in 0 until n) raw[i] = if (invert) 1f - lum[i] else lum[i]
        }
        val lo = if (hasReference) 0f else weightedPercentile(raw, alpha, 0.05f)
        val hi = weightedPercentile(raw, alpha, 0.95f)
        val lumSpread = weightedPercentile(lum, alpha, 0.95f) - weightedPercentile(lum, alpha, 0.05f)
        val flat = lumSpread < FLAT_RANGE || hi - lo < 1e-4f
        for (i in 0 until n) {
            detail[i] = if (flat) 1f else smoothstep(((raw[i] - lo) / (hi - lo)).coerceIn(0f, 1f))
        }

        val mask = FloatArray(n) { alpha[it] * (floor + (1f - floor) * detail[it]) }

        // 4. Anti-blob guard
        var solidCount = 0
        for (i in 0 until n) if (alpha[i] > CONTENT_ALPHA && mask[i] > SOLID_VALUE) solidCount++
        val isBlob = contentCount.toFloat() / n > BLOB_CONTENT_FRACTION &&
            solidCount.toFloat() / contentCount > BLOB_SOLID_FRACTION
        if (isBlob) {
            val edges = edgeMap(lum, alpha, size)
            for (i in 0 until n) {
                val d = if (flat) 0f else detail[i]
                mask[i] = alpha[i] * (BLOB_FLOOR + (1f - BLOB_FLOOR) * max(edges[i], d * d))
            }
        }

        return ByteArray(n) { (mask[it].coerceIn(0f, 1f) * 255f).roundToInt().toByte() }
    }

    /** Rec. 709 luma of the colour channels, 0..1 (alpha ignored). */
    fun luminance(argb: Int): Float {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
    }

    // Sentinel for "fully transparent layer".
    private const val TRANSPARENT_UNIFORM = 0x00000000

    /**
     * Returns the colour of a layer whose opaque pixels are (almost) all one colour,
     * [TRANSPARENT_UNIFORM] for an (almost) empty layer, or null otherwise.
     */
    private fun uniformColor(layer: IntArray): Int? {
        var opaque = 0
        for (p in layer) if ((p ushr 24) / 255f > OPAQUE_ALPHA) opaque++
        if (opaque < layer.size * (1f - UNIFORM_FRACTION)) return TRANSPARENT_UNIFORM
        if (opaque < layer.size / 2) return null
        val median = medianColor(layer) { (it ushr 24) / 255f > OPAQUE_ALPHA }
        var matching = 0
        for (p in layer) {
            if ((p ushr 24) / 255f > OPAQUE_ALPHA && colorDistance(p, median) <= COLOR_TOLERANCE) {
                matching++
            }
        }
        return if (matching >= opaque * UNIFORM_FRACTION) median or (0xFF shl 24) else null
    }

    /**
     * Removes a plate connected to the outer boundary of the opaque region by zeroing [alpha].
     * @return luminance of the removed plate colour, or NaN when nothing was removed
     */
    private fun removePlate(pixels: IntArray, alpha: FloatArray, size: Int): Float {
        val n = size * size
        val seeds = ArrayList<Int>()
        for (y in 0 until size) {
            for (x in 0 until size) {
                val i = y * size + x
                if (alpha[i] <= OPAQUE_ALPHA) continue
                val boundary = x == 0 || y == 0 || x == size - 1 || y == size - 1 ||
                    alpha[i - 1] <= OPAQUE_ALPHA || alpha[i + 1] <= OPAQUE_ALPHA ||
                    alpha[i - size] <= OPAQUE_ALPHA || alpha[i + size] <= OPAQUE_ALPHA
                if (boundary) seeds.add(i)
            }
        }
        if (seeds.isEmpty()) return Float.NaN

        val seedPixels = IntArray(seeds.size) { pixels[seeds[it]] }
        val plate = medianColor(seedPixels) { true }
        val matchingSeeds = seeds.filter { colorDistance(pixels[it], plate) <= COLOR_TOLERANCE }
        if (matchingSeeds.size < seeds.size * PLATE_SEED_FRACTION) return Float.NaN

        val removed = BooleanArray(n)
        val queue = IntArray(n)
        var head = 0
        var tail = 0
        for (s in matchingSeeds) {
            removed[s] = true
            queue[tail++] = s
        }
        while (head < tail) {
            val i = queue[head++]
            val x = i % size
            val y = i / size
            if (x > 0) tail = visit(i - 1, pixels, alpha, plate, removed, queue, tail)
            if (x < size - 1) tail = visit(i + 1, pixels, alpha, plate, removed, queue, tail)
            if (y > 0) tail = visit(i - size, pixels, alpha, plate, removed, queue, tail)
            if (y < size - 1) tail = visit(i + size, pixels, alpha, plate, removed, queue, tail)
        }

        var remaining = 0
        for (i in 0 until n) if (!removed[i] && alpha[i] > CONTENT_ALPHA) remaining++
        if (remaining < n * MIN_REMAINING_FRACTION || remaining < tail * MIN_REMAINING_TO_REMOVED) {
            return Float.NaN
        }

        // Soften anti-aliased pixels bordering the removed region.
        for (i in 0 until n) {
            if (removed[i]) continue
            val x = i % size
            val y = i / size
            val touches = (x > 0 && removed[i - 1]) || (x < size - 1 && removed[i + 1]) ||
                (y > 0 && removed[i - size]) || (y < size - 1 && removed[i + size])
            if (touches) {
                val d = colorDistance(pixels[i], plate)
                if (d < 2 * COLOR_TOLERANCE) {
                    alpha[i] *= ((d - COLOR_TOLERANCE) / COLOR_TOLERANCE).coerceIn(0f, 1f)
                }
            }
        }
        for (i in 0 until n) if (removed[i]) alpha[i] = 0f
        return luminance(plate)
    }

    private fun visit(
        i: Int,
        pixels: IntArray,
        alpha: FloatArray,
        plate: Int,
        removed: BooleanArray,
        queue: IntArray,
        tail: Int,
    ): Int {
        if (removed[i] || alpha[i] <= CONTENT_ALPHA) return tail
        if (colorDistance(pixels[i], plate) > COLOR_TOLERANCE) return tail
        removed[i] = true
        queue[tail] = i
        return tail + 1
    }

    /**
     * Per-pixel edge strength 0..1: Sobel on luminance inside the shape (normalized, so internal
     * detail survives) combined with the outline of the shape from alpha.
     */
    private fun edgeMap(lum: FloatArray, alpha: FloatArray, size: Int): FloatArray {
        val n = size * size
        val lumEdge = FloatArray(n)
        val alphaEdge = FloatArray(n)
        for (y in 0 until size) {
            for (x in 0 until size) {
                val i = y * size + x
                fun idx(dx: Int, dy: Int) =
                    (y + dy).coerceIn(0, size - 1) * size + (x + dx).coerceIn(0, size - 1)
                // Transparent neighbours take the centre value, so the outline is not a lum edge.
                fun l(dx: Int, dy: Int): Float {
                    val j = idx(dx, dy)
                    return if (alpha[j] > OPAQUE_ALPHA) lum[j] else lum[i]
                }
                fun a(dx: Int, dy: Int) = alpha[idx(dx, dy)]
                lumEdge[i] = sobel { dx, dy -> l(dx, dy) }
                alphaEdge[i] = (sobel { dx, dy -> a(dx, dy) } / 4f).coerceIn(0f, 1f)
            }
        }
        val hi = max(weightedPercentile(lumEdge, alpha, 0.95f), MIN_EDGE)
        return FloatArray(n) { max((lumEdge[it] / hi).coerceIn(0f, 1f), alphaEdge[it]) }
    }

    private inline fun sobel(v: (Int, Int) -> Float): Float {
        val gx = (v(1, -1) + 2 * v(1, 0) + v(1, 1)) - (v(-1, -1) + 2 * v(-1, 0) + v(-1, 1))
        val gy = (v(-1, 1) + 2 * v(0, 1) + v(1, 1)) - (v(-1, -1) + 2 * v(0, -1) + v(1, -1))
        return sqrt(gx * gx + gy * gy)
    }

    private fun compositeOver(fg: Int, bg: Int): Int {
        val fa = (fg ushr 24) / 255f
        val ba = (bg ushr 24) / 255f
        val outA = fa + ba * (1 - fa)
        if (outA <= 0f) return 0
        fun ch(shift: Int): Int {
            val f = (fg shr shift) and 0xFF
            val b = (bg shr shift) and 0xFF
            return ((f * fa + b * ba * (1 - fa)) / outA).roundToInt().coerceIn(0, 255)
        }
        return ((outA * 255).roundToInt() shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private fun colorDistance(a: Int, b: Int): Float {
        val dr = (((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) / 255f
        val dg = (((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) / 255f
        val db = ((a and 0xFF) - (b and 0xFF)) / 255f
        return sqrt((dr * dr + dg * dg + db * db) / 3f)
    }

    private fun medianColor(pixels: IntArray, include: (Int) -> Boolean): Int {
        val r = IntArray(256)
        val g = IntArray(256)
        val b = IntArray(256)
        var count = 0
        for (p in pixels) {
            if (!include(p)) continue
            r[(p shr 16) and 0xFF]++
            g[(p shr 8) and 0xFF]++
            b[p and 0xFF]++
            count++
        }
        fun median(h: IntArray): Int {
            var acc = 0
            for (v in 0..255) {
                acc += h[v]
                if (acc * 2 >= count) return v
            }
            return 255
        }
        return (0xFF shl 24) or (median(r) shl 16) or (median(g) shl 8) or median(b)
    }

    private fun weightedMean(values: FloatArray, weights: FloatArray): Float {
        var sum = 0f
        var total = 0f
        for (i in values.indices) {
            val w = if (weights[i] > CONTENT_ALPHA) weights[i] else 0f
            sum += values[i] * w
            total += w
        }
        return if (total > 0f) sum / total else 0f
    }

    /** Percentile of [values] (expected 0..1) over content pixels, weighted by alpha. */
    private fun weightedPercentile(values: FloatArray, weights: FloatArray, p: Float): Float {
        val bins = FloatArray(256)
        var total = 0f
        for (i in values.indices) {
            val w = weights[i]
            if (w <= CONTENT_ALPHA) continue
            bins[(values[i].coerceIn(0f, 1f) * 255f).roundToInt()] += w
            total += w
        }
        if (total <= 0f) return 0f
        val target = total * p
        var acc = 0f
        for (v in 0..255) {
            acc += bins[v]
            if (acc >= target) return v / 255f
        }
        return 1f
    }

    private fun smoothstep(t: Float): Float = t * t * (3f - 2f * t)
}
