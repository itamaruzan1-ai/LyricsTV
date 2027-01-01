package com.ozan.lyricstv

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The shape that is a line at one moment and a row of words at the next. Both are kept as
 * distance fields (how far is every point from the edge), and the picture between them is a
 * mix of the two, so nothing is cut and nothing jumps. Plain arithmetic, no Android here.
 */
class Melt(private val cols: Int, private val rows: Int, private val scale: Float, private val padX: Float, private val padY: Float,
           ink: ByteArray, private val unit: Float, private val from: Float, private val width: Float, private val rtl: Boolean) {
    private val far: FloatArray
    private val mid: FloatArray
    private val near: FloatArray
    private val glow = FloatArray(140) { i -> val d = i / 4f; exp(-d / 8f) * ((34 - d) / 20).coerceIn(0f, 1f) }
    private val z = FloatArray(cols)
    private val wa = FloatArray(cols)
    private val wb = FloatArray(cols)
    private val wc = FloatArray(cols)
    private val sharp = FloatArray(cols)
    private val light = FloatArray(cols)
    private val halo = FloatArray(cols)
    private val side = FloatArray(cols)

    init {
        val d = distances(ink, cols, rows)
        for (i in d.indices) d[i] /= scale
        // letters first as soft blobs, then rounder, then themselves
        far = blur(d, cols, rows, 7f * unit * scale)
        mid = blur(d, cols, rows, 3.2f * unit * scale)
        near = blur(d, cols, rows, 1.1f * unit * scale)
    }

    /**
     * [left]..[right], [y], [r]: the line, in the coordinates of the text. [q] 0 = line, 1 = words.
     * [lit] is the light on the line, [level] the brightness of the finished words.
     */
    fun draw(out: ByteArray, stride: Int, left: Float, right: Float, y: Float, r: Float, q: Float, lit: Float, level: Float) {
        val l = left + r
        val e = max(l, right - r)
        for (x in 0 until cols) {
            val at = (x + 0.5f) / scale - padX
            val way = if (rtl) from - at else at - from
            val lead = (q * 1.35f - 0.35f * way / width).coerceIn(0f, 1f)
            val k = lead * lead * (3 - 2 * lead)
            z[x] = k
            val u = (k * 1.15f).coerceAtMost(1f) * 2
            wa[x] = (1 - u).coerceAtLeast(0f) * k
            wb[x] = (1 - abs(u - 1)) * k
            wc[x] = (u - 1).coerceAtLeast(0f) * k
            val open = sin(PI.toFloat() * k)
            sharp[x] = 1 / (2 * max((0.9f + 3.4f * open) * unit, 0.7f / scale))
            light[x] = 255 * ((0.34f + 0.66f * lit) * (1 - k) + level * k)
            halo[x] = 255 * max(0.17f * lit * (1 - k) * (1 - k), 0.16f * open)
            side[x] = max(0f, max(l - at, at - e))
        }
        val fine = 4 / unit
        for (v in 0 until rows) {
            val dy = abs((v + 0.5f) / scale - padY - y)
            val flat = dy - r
            val dy2 = dy * dy
            var i = v * cols
            var o = v * stride
            for (x in 0 until cols) {
                val dx = side[x]
                val bar = if (dx == 0f) flat else sqrt(dx * dx + dy2) - r
                val d = bar * (1 - z[x]) + far[i] * wa[x] + mid[i] * wb[x] + near[i] * wc[x]
                var t = 0.5f - d * sharp[x]
                var ink = 0f
                if (t >= 1f) ink = light[x] else if (t > 0f) { t = t * t * (3 - 2 * t); ink = t * light[x] }
                if (d > 0f) {
                    val n = (d * fine).toInt()
                    if (n < 139) { val g = glow[n] * halo[x]; if (g > ink) ink = g }
                }
                out[o++] = (ink + 0.5f).toInt().coerceIn(0, 255).toByte()
                i++
            }
        }
    }

    companion object {
        /** Signed distance to the edge of the ink, in pixels; negative inside. */
        fun distances(ink: ByteArray, cols: Int, rows: Int): FloatArray {
            val a = squared(cols, rows) { (ink[it].toInt() and 255) > 127 }
            val b = squared(cols, rows) { (ink[it].toInt() and 255) <= 127 }
            return FloatArray(cols * rows) { sqrt(a[it]) - sqrt(b[it]) }
        }

        private const val FAR = 1e6f

        private inline fun squared(cols: Int, rows: Int, on: (Int) -> Boolean): FloatArray {
            val g = FloatArray(cols * rows) { if (on(it)) 0f else FAR }
            val n = max(cols, rows)
            val f = FloatArray(n)
            val d = FloatArray(n)
            val v = IntArray(n)
            val s = FloatArray(n + 1)
            for (x in 0 until cols) {
                for (y in 0 until rows) f[y] = g[y * cols + x]
                line(f, d, v, s, rows)
                for (y in 0 until rows) g[y * cols + x] = d[y]
            }
            for (y in 0 until rows) {
                for (x in 0 until cols) f[x] = g[y * cols + x]
                line(f, d, v, s, cols)
                for (x in 0 until cols) g[y * cols + x] = d[x]
            }
            return g
        }

        /** Exact distance along one line: the lowest of all parabolas (Felzenszwalb). */
        private fun line(f: FloatArray, d: FloatArray, v: IntArray, s: FloatArray, n: Int) {
            var k = 0
            v[0] = 0
            s[0] = -1e20f
            s[1] = 1e20f
            for (q in 1 until n) {
                var at: Float
                while (true) {
                    val p = v[k]
                    at = ((f[q] + q * q) - (f[p] + p * p)) / (2 * q - 2 * p)
                    if (at <= s[k] && k > 0) k-- else break
                }
                k++
                v[k] = q
                s[k] = at
                s[k + 1] = 1e20f
            }
            k = 0
            for (q in 0 until n) {
                while (s[k + 1] < q) k++
                val p = v[k]
                d[q] = (q - p) * (q - p).toFloat() + f[p]
            }
        }

        /** Gaussian blur; the edge values go on outside. */
        fun blur(src: FloatArray, cols: Int, rows: Int, sigma: Float): FloatArray {
            if (sigma < 0.2f) return src.copyOf()
            val r = (sigma * 2.6f).toInt().coerceAtLeast(1)
            val k = FloatArray(r + 1) { exp(-it * it / (2 * sigma * sigma)) }
            val sum = k[0] + 2 * (1..r).sumOf { k[it].toDouble() }.toFloat()
            for (i in k.indices) k[i] /= sum
            val tmp = FloatArray(src.size)
            val out = FloatArray(src.size)
            for (y in 0 until rows) {
                val o = y * cols
                for (x in 0 until cols) {
                    var t = src[o + x] * k[0]
                    for (i in 1..r) t += k[i] * (src[o + max(0, x - i)] + src[o + minOf(cols - 1, x + i)])
                    tmp[o + x] = t
                }
            }
            for (y in 0 until rows) {
                val o = y * cols
                for (x in 0 until cols) out[o + x] = tmp[o + x] * k[0]
                for (i in 1..r) {
                    val up = max(0, y - i) * cols
                    val dn = minOf(rows - 1, y + i) * cols
                    val m = k[i]
                    for (x in 0 until cols) out[o + x] += m * (tmp[up + x] + tmp[dn + x])
                }
            }
            return out
        }
    }
}
