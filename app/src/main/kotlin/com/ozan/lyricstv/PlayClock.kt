package com.ozan.lyricstv

import kotlin.math.abs

/**
 * Song position taken from the sound itself.
 *
 * The iPhone tells us, in RTP timestamps, where the song starts and ends. The audio engine
 * tells us which RTP timestamp is leaving the speakers. The difference is the position, so
 * network and buffer delays cancel out, and pausing freezes the lyrics by itself.
 */
class PlayClock {
    private class Anchor(val start: Long, val curr: Long, val end: Long, val at: Long)

    private var current: Anchor? = null
    private var pending: Anchor? = null
    private var lastHeard = -1L
    private var lastMoveAt = 0L
    private var est = 0.0
    private var estAt = 0L

    var playing = false
        private set

    val durationMs: Long
        @Synchronized get() = current?.let { (diff(it.end, it.start) / RATE).toLong() } ?: 0L

    @Synchronized
    fun onProgress(start: Long, curr: Long, end: Long, now: Long) {
        // pausing sends an empty range; keep the last good one
        if (diff(end, start) <= 0) return
        val c = current
        if (c != null && c.start == start && c.end == end) {
            pending = null
            return
        }
        pending = Anchor(start, curr, end, now)
    }

    /**
     * Feed the timestamp being heard now (-1 = unknown), a few dozen times a second.
     * Returns true when the listener has just crossed into a new range (new song or a seek).
     */
    @Synchronized
    fun tick(heard: Long, now: Long): Boolean {
        val dt = if (estAt == 0L) 0L else now - estAt
        if (heard >= 0) {
            if (heard != lastHeard) {
                if (lastHeard < 0 || diff(heard, lastHeard) != 0L) lastMoveAt = now
                lastHeard = heard
            }
        }
        playing = lastMoveAt != 0L && now - lastMoveAt < STALL_MS

        var switched = false
        pending?.let { p ->
            // the next song is announced before its first note is heard: wait for the note
            val reached = heard >= 0 && diff(heard, p.curr) >= -SLACK
            if (current == null || reached || now - p.at > MAX_WAIT_MS) {
                current = p
                pending = null
                switched = true
            }
        }

        val c = current
        if (c != null && lastHeard >= 0) {
            val measured = diff(lastHeard, c.start) / RATE
            val predicted = est + if (playing) dt.toDouble() else 0.0
            val err = measured - predicted
            est = when {
                switched || !playing || abs(err) > SNAP_MS -> measured
                else -> predicted + err * GAIN
            }
        }
        estAt = now
        return switched
    }

    /** Smooth position for drawing, extrapolated between ticks. */
    @Synchronized
    fun positionMs(now: Long): Long {
        val extra = if (playing) (now - estAt).coerceIn(0, 200) else 0
        return (est + extra).toLong().coerceAtLeast(0)
    }

    @Synchronized
    fun reset() {
        current = null
        pending = null
        lastHeard = -1
        lastMoveAt = 0
        est = 0.0
        estAt = 0
        playing = false
    }

    companion object {
        const val RATE = 44.1
        private const val STALL_MS = 350L
        private const val MAX_WAIT_MS = 3000L
        private const val SNAP_MS = 180.0
        private const val GAIN = 0.06
        private const val SLACK = 441L

        /** a - b on a 32-bit counter that wraps around. */
        fun diff(a: Long, b: Long): Long = (a - b).toInt().toLong()
    }
}
