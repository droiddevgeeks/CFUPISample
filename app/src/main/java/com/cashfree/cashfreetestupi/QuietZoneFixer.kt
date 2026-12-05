package com.cashfree.cashfreetestupi

import android.graphics.Bitmap
import java.util.ArrayDeque
import kotlin.math.max
import kotlin.math.min

/**
 * Rescues QR codes shown on a dark page without a white "quiet zone" (e.g. the Cashfree
 * checkout page in dark mode). There, the QR's outer black ring merges with the page, and
 * on camera the bright modules bleed into the dark ones, so decoders can't find the three
 * corner squares.
 *
 * We find the QR region in a grayscale frame, binarize it with a cut-off nearer the white
 * level (undoing the bleed), turn page background that leaked into the crop white (so each
 * corner square's outer ring is one module thick again), and paste it onto a white canvas.
 */
object QuietZoneFixer {

    private const val BLOCK = 16

    /**
     * Binarization cut-offs to try, as a fraction of the way from the QR's dark level to its
     * bright level. Lighting varies, so the scanner cycles through these across frames.
     * Measured on real camera frames of the dark-mode checkout: 0.7 decodes most often.
     */
    val CUTS = floatArrayOf(0.7f, 0.6f, 0.5f)

    /** @param luma 8-bit grayscale pixels, row-major, [width] x [height]. */
    fun fix(luma: ByteArray, width: Int, height: Int, cutFraction: Float = CUTS[0]): Bitmap? {
        if (width < BLOCK * 4 || height < BLOCK * 4) return null
        val threshold = otsuThreshold(luma, width, height)

        // 1. Mark blocks that look like QR texture: neither mostly dark nor mostly bright.
        val bw = width / BLOCK
        val bh = height / BLOCK
        val textured = BooleanArray(bw * bh)
        for (by in 0 until bh) for (bx in 0 until bw) {
            var bright = 0
            var total = 0
            var y = by * BLOCK
            while (y < (by + 1) * BLOCK) {
                var x = bx * BLOCK
                val row = y * width
                while (x < (bx + 1) * BLOCK) {
                    if ((luma[row + x].toInt() and 0xFF) > threshold) bright++
                    total++
                    x += 2
                }
                y += 2
            }
            val frac = bright.toFloat() / total
            textured[by * bw + bx] = frac in 0.15f..0.9f
        }

        // 2. Largest 4-connected group of textured blocks = QR candidate.
        val box = largestComponentBox(textured, bw, bh) ?: return null
        val (bx0, by0, bx1, by1) = box
        val boxW = bx1 - bx0 + 1
        val boxH = by1 - by0 + 1
        if (boxW < 4 || boxH < 4) return null
        val aspect = boxW.toFloat() / boxH
        if (aspect < 0.6f || aspect > 1.66f) return null

        // 3. Tighten to the outermost bright pixels (outer QR modules), searching one
        //    block beyond the candidate so edge modules aren't clipped.
        val sx0 = max(0, (bx0 - 1) * BLOCK)
        val sy0 = max(0, (by0 - 1) * BLOCK)
        val sx1 = min(width - 1, (bx1 + 2) * BLOCK - 1)
        val sy1 = min(height - 1, (by1 + 2) * BLOCK - 1)

        val colCount = IntArray(sx1 - sx0 + 1)
        val rowCount = IntArray(sy1 - sy0 + 1)
        for (y in sy0..sy1) {
            val row = y * width
            for (x in sx0..sx1) {
                if ((luma[row + x].toInt() and 0xFF) > threshold) {
                    colCount[x - sx0]++
                    rowCount[y - sy0]++
                }
            }
        }
        val minHits = 3
        val left = sx0 + (colCount.indexOfFirst { it >= minHits }.takeIf { it >= 0 } ?: return null)
        val right = sx0 + colCount.indexOfLast { it >= minHits }
        val top = sy0 + (rowCount.indexOfFirst { it >= minHits }.takeIf { it >= 0 } ?: return null)
        val bottom = sy0 + rowCount.indexOfLast { it >= minHits }
        if (right - left < 40 || bottom - top < 40) return null
        val qrW = right - left + 1
        val qrH = bottom - top + 1

        // 4. Binarize the crop with a cut-off between its dark and bright levels.
        var darkSum = 0L; var darkN = 0; var brightSum = 0L; var brightN = 0
        for (y in top..bottom) {
            val row = y * width
            for (x in left..right) {
                val v = luma[row + x].toInt() and 0xFF
                if (v > threshold) { brightSum += v; brightN++ } else { darkSum += v; darkN++ }
            }
        }
        if (darkN == 0 || brightN == 0) return null
        val dark = darkSum / darkN
        val bright = brightSum / brightN
        val cut = (dark + (bright - dark) * cutFraction).toInt()
        val white = BooleanArray(qrW * qrH)
        for (y in 0 until qrH) {
            val src = (top + y) * width + left
            for (x in 0 until qrW) white[y * qrW + x] = (luma[src + x].toInt() and 0xFF) > cut
        }

        // 5. Page background that leaked into the (axis-aligned) crop would thicken the
        //    corner squares' outer black ring. Dark pixels more than one module from any
        //    white pixel and connected to the crop edge are background: make them white.
        val module = estimateModule(white, qrW, qrH)
        val nearWhite = dilate(white, qrW, qrH, module)
        val background = BooleanArray(qrW * qrH)
        val queue = ArrayDeque<Int>()
        fun seed(i: Int) {
            if (!background[i] && !white[i] && !nearWhite[i]) {
                background[i] = true
                queue.add(i)
            }
        }
        for (x in 0 until qrW) { seed(x); seed((qrH - 1) * qrW + x) }
        for (y in 0 until qrH) { seed(y * qrW); seed(y * qrW + qrW - 1) }
        while (queue.isNotEmpty()) {
            val i = queue.poll()!!
            val x = i % qrW
            if (x > 0) seed(i - 1)
            if (x < qrW - 1) seed(i + 1)
            if (i >= qrW) seed(i - qrW)
            if (i < qrW * (qrH - 1)) seed(i + qrW)
        }

        // 6. Paste onto a white canvas with a generous quiet zone.
        val margin = max(24, max(qrW, qrH) / 8)
        val outW = qrW + margin * 2
        val outH = qrH + margin * 2
        val pixels = IntArray(outW * outH) { WHITE }
        for (y in 0 until qrH) {
            val dst = (margin + y) * outW + margin
            for (x in 0 until qrW) {
                val i = y * qrW + x
                if (!white[i] && !background[i]) pixels[dst + x] = BLACK
            }
        }
        return Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
    }

    private const val WHITE = -0x1 // 0xFFFFFFFF
    private const val BLACK = -0x1000000 // 0xFF000000

    /** Module size in px: the most common run length (either colour) along rows. */
    private fun estimateModule(s: BooleanArray, w: Int, h: Int): Int {
        val hist = IntArray(128)
        for (y in 0 until h step 2) {
            var run = 1
            for (x in 1 until w) {
                if (s[y * w + x] == s[y * w + x - 1]) run++
                else { if (run < hist.size) hist[run]++; run = 1 }
            }
        }
        var best = 3
        for (i in 3 until hist.size) if (hist[i] > hist[best]) best = i
        return best
    }

    /** Pixels within [k] px (Chebyshev distance) of a true pixel in [s]. */
    private fun dilate(s: BooleanArray, w: Int, h: Int, k: Int): BooleanArray {
        val rows = BooleanArray(w * h)
        for (y in 0 until h) {
            var last = -k - 1
            for (x in 0 until w) { if (s[y * w + x]) last = x; rows[y * w + x] = x - last <= k }
            last = w + k
            for (x in w - 1 downTo 0) { if (s[y * w + x]) last = x; if (last - x <= k) rows[y * w + x] = true }
        }
        val out = BooleanArray(w * h)
        for (x in 0 until w) {
            var last = -k - 1
            for (y in 0 until h) { if (rows[y * w + x]) last = y; out[y * w + x] = y - last <= k }
            last = h + k
            for (y in h - 1 downTo 0) { if (rows[y * w + x]) last = y; if (last - y <= k) out[y * w + x] = true }
        }
        return out
    }

    private fun otsuThreshold(luma: ByteArray, width: Int, height: Int): Int {
        val hist = IntArray(256)
        var n = 0
        var i = 0
        while (i < width * height) {
            hist[luma[i].toInt() and 0xFF]++
            n++
            i += 7
        }
        var sum = 0.0
        for (t in 0..255) sum += t * hist[t].toDouble()
        var sumB = 0.0
        var wB = 0
        var best = 0.0
        var threshold = 128
        for (t in 0..255) {
            wB += hist[t]
            if (wB == 0) continue
            val wF = n - wB
            if (wF == 0) break
            sumB += t * hist[t].toDouble()
            val mB = sumB / wB
            val mF = (sum - sumB) / wF
            val between = wB.toDouble() * wF * (mB - mF) * (mB - mF)
            if (between > best) {
                best = between
                threshold = t
            }
        }
        return threshold
    }

    /** Returns [x0, y0, x1, y1] (block coords) of the largest connected true-region. */
    private fun largestComponentBox(grid: BooleanArray, w: Int, h: Int): IntArray? {
        val seen = BooleanArray(grid.size)
        var bestSize = 0
        var best: IntArray? = null
        val queue = ArrayDeque<Int>()
        for (start in grid.indices) {
            if (!grid[start] || seen[start]) continue
            var size = 0
            var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
            seen[start] = true
            queue.add(start)
            while (queue.isNotEmpty()) {
                val idx = queue.poll()!!
                val x = idx % w
                val y = idx / w
                size++
                x0 = min(x0, x); y0 = min(y0, y); x1 = max(x1, x); y1 = max(y1, y)
                if (x > 0) visit(idx - 1, grid, seen, queue)
                if (x < w - 1) visit(idx + 1, grid, seen, queue)
                if (y > 0) visit(idx - w, grid, seen, queue)
                if (y < h - 1) visit(idx + w, grid, seen, queue)
            }
            if (size > bestSize) {
                bestSize = size
                best = intArrayOf(x0, y0, x1, y1)
            }
        }
        return if (bestSize >= 12) best else null
    }

    private fun visit(idx: Int, grid: BooleanArray, seen: BooleanArray, queue: ArrayDeque<Int>) {
        if (grid[idx] && !seen[idx]) {
            seen[idx] = true
            queue.add(idx)
        }
    }
}
