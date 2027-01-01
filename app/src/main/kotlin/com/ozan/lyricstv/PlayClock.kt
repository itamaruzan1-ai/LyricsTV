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
    private var markHeard = 0L
    private var markAt = 0L
    private var stoppedAt = 0L
    private var rest = 0.0
    private var ahead = 0
    private var everPlayed = false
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
            if (lastHeard < 0) {
                markHeard = heard
                markAt = now
            }
            lastHeard = heard
        }
        if (playing && now - markAt >= WINDOW_MS) {
            // real playing covers about as much sound as time; a shaky measurement does not
            val moved = diff(lastHeard, markHeard) / RATE
            if (moved < (now - markAt) * 0.4 && moved > -JUMP_MS) {
                playing = false
                stoppedAt = now
                rest = moved / 2 + diff(markHeard, current?.start ?: markHeard) / RATE
                ahead = 0
            }
            markHeard = lastHeard
            markAt = now
        }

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
            if (switched) rest = measured
            if (!playing && heard >= 0) {
                // starts again only after several measurements well past the resting point
                ahead = if (abs(measured - rest) > START_MS) ahead + 1 else 0
                if (ahead >= 3 || everPlayed.not()) {
                    playing = true
                    everPlayed = true
                    est = measured
                    markHeard = lastHeard
                    markAt = now
                }
            }
            val predicted = est + if (playing) dt.toDouble() else 0.0
            val err = measured - predicted
            est = when {
                switched -> measured
                playing -> if (abs(err) > SNAP_MS) measured else predicted + err * GAIN
                // paused: settle softly onto the resting point, then stand perfectly still
                now - stoppedAt < SETTLE_MS -> {
                    rest += (measured - rest) * 0.05
                    est + (rest - est) * 0.08
                }
                else -> est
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
        everPlayed = false
        ahead = 0
        est = 0.0
        estAt = 0
        playing = false
    }

    companion object {
        const val RATE = 44.1
        private const val WINDOW_MS = 260L
        private const val SETTLE_MS = 900L
        private const val START_MS = 150.0
        private const val JUMP_MS = 400.0
        private const val MAX_WAIT_MS = 3000L
        private const val SNAP_MS = 180.0
        private const val GAIN = 0.06
        private const val SLACK = 441L

        /** a - b on a 32-bit counter that wraps around. */
        fun diff(a: Long, b: Long): Long = (a - b).toInt().toLong()
    }
}
