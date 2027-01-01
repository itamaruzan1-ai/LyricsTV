package com.ozan.lyricstv

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Finds the pulse of the music from the strength of its bass, and says a beat a moment before
 * it is heard, because a lamp needs that moment to answer. Plain arithmetic, no Android here.
 */
class BeatTracker(private val leadMs: Long = 90) {
    private val rise = FloatArray(SIZE)
    private var count = 0
    private var frame = -1L
    private var held = 0f
    private var mean = 0f
    private var was = FloatArray(3)
    private var peak = 0f

    /** milliseconds between beats; 0 while the music has no clear pulse */
    var period = 0f
        private set
    private var next = 0.0
    private var lastBeat = 0L
    /** how strong the last beat was, 0..1 */
    var strength = 0.5f
        private set

    fun reset() {
        count = 0; frame = -1; period = 0f; next = 0.0; mean = 0f; peak = 0f
        rise.fill(0f); was.fill(0f)
    }

    /** [bass] is the loudness of the low notes since the last call (0 = nothing new). True on a beat. */
    fun tick(bass: Float, now: Long): Boolean {
        if (bass > 0f) held = bass
        val f = now / STEP
        if (frame < 0 || f - frame > 60) { reset(); frame = f - 1 }
        while (frame < f) {
            frame++
            mean += (held - mean) * if (count < 120) 0.05f else 0.008f
            val e = ln(1 + 1.5f * held / (mean + 1e-5f))
            val up = max(0f, e - was[(frame % 3).toInt()])
            was[(frame % 3).toInt()] = e
            rise[count % SIZE] = up
            count++
            peak = max(held, peak * 0.96f)
            if (count % 32 == 0 && count >= 160) measure()
        }
        if (period > 0f) {
            if (now < next - leadMs) return false
            next += period
            while (next - leadMs <= now) next += period
            return beat(now, (period * 0.6f).toLong())
        }
        // no clear pulse: only a real blow counts
        if (count < 60) return false
        var sum = 0f
        for (i in 1..60) sum += rise[(count - i) % SIZE]
        val blow = rise[(count - 1) % SIZE]
        return blow > 0.3f && blow > sum / 60 * 5 && beat(now, 380)
    }

    private fun beat(now: Long, gap: Long): Boolean {
        if (now - lastBeat < gap) return false
        lastBeat = now
        strength = (peak / (mean + 1e-5f) / 3f).coerceIn(0.25f, 1f)
        return true
    }

    private fun measure() {
        val n = minOf(count, SIZE)
        val x = FloatArray(n) { rise[(count - n + it) % SIZE] }
        val mid = x.average().toFloat()
        for (i in x.indices) x[i] -= mid
        fun like(lag: Int): Float {
            if (lag >= n) return 0f
            var s = 0f
            for (i in lag until n) s += x[i] * x[i - lag]
            return s / (n - lag)
        }
        val own = like(0)
        if (own < 1e-5f) { period = 0f; return }
        val all = FloatArray(LONG * 2 + 2) { if (it < SHORT) 0f else like(it) / own }
        // the blows are rarely on one exact step, so the neighbours help
        fun soft(l: Int) = all[l] + 0.5f * (all[l - 1] + all[l + 1])
        var best = 0
        var top = 0f
        for (l in SHORT + 1..LONG) {
            val far = ln(l * STEP / 500f) / ln(2f) / 0.75f
            val v = (soft(l) + 0.6f * soft(2 * l)) * exp(-0.5f * far * far)
            if (v > top) { top = v; best = l }
        }
        // strong and weak in turn: the strong ones are the beat
        for (l in best * 2 - 1..best * 2 + 1) if (l in SHORT + 1..LONG && soft(l) > soft(best) * 1.15f) { best = l; break }
        if (best == 0 || soft(best) < 0.35f) {
            // a quiet moment does not stop the count at once
            if (soft(best.coerceAtLeast(SHORT + 1)) < 0.2f) period = 0f
            return
        }
        // finer than one step, from the double distance
        var at = best * 2
        for (l in best * 2 - 2..best * 2 + 2) if (all[l] > all[at]) at = l
        val a = all[at - 1]
        val b = all[at]
        val c = all[at + 1]
        val bend = a - 2 * b + c
        val p = (at + if (bend < 0) (0.5f * (a - c) / bend).coerceIn(-0.5f, 0.5f) else 0f) / 2 * STEP
        period = if (period > 0 && abs(p - period) < period * 0.06f) period + (p - period) * 0.4f else p

        // where in that period the blows fall
        val steps = period / STEP
        var phase = 0f
        var most = -1e9f
        for (q in 0 until steps.roundToInt()) {
            var s = 0f
            var k = 0
            while (true) {
                val i = n - 1 - (q + k * steps).roundToInt()
                if (i < 1 || k > 9) break
                s += (x[i] + 0.5f * (x[i - 1] + if (i + 1 < n) x[i + 1] else 0f)) * (1 - 0.06f * k)
                k++
            }
            if (s > most) { most = s; phase = q.toFloat() }
        }
        val nowMs = (frame * STEP).toDouble()
        var fresh = nowMs - phase * STEP + period
        while (fresh - leadMs <= nowMs) fresh += period
        if (next > 0) {
            var off = (fresh - next) % period
            if (off > period / 2) off -= period
            if (off < -period / 2) off += period
            next += if (abs(off) < period / 4) off * 0.5 else off
            while (next - leadMs <= nowMs) next += period
        } else next = fresh
    }

    private companion object {
        const val STEP = 16L
        const val SIZE = 384
        /** 190 to 63 beats a minute */
        const val SHORT = 19
        const val LONG = 60
    }
}
