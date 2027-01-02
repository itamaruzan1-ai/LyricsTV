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
    /** the timestamp at which the sound stood still, and when it started again */
    private var restHeard = 0L
    private var againAt = 0L
    /** the phone may count on during a pause; until it says where the song is now, we know it ourselves */
    private var shift = 0.0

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
     * [sounding]: whether anything but silence leaves the speakers, if that is known.
     * Returns true when the listener has just crossed into a new range (new song or a seek).
     */
    @Synchronized
    fun tick(heard: Long, now: Long, sounding: Boolean? = null): Boolean {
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
                rest = moved / 2 + diff(markHeard, current?.start ?: markHeard) / RATE - shift
                restHeard = lastHeard
                ahead = 0
            }
            markHeard = lastHeard
            markAt = now
        }

        var switched = false
        pending?.let { p ->
            val reached = heard >= 0 && diff(heard, p.curr) >= -SLACK
            if (everPlayed && !playing && current != null) {
                // told during a pause: nothing old is left to be heard, so it counts at once
                current = p
                pending = null
                shift = 0.0
                val at = diff(p.curr, p.start) / RATE
                // another place or another song; otherwise the words stay exactly where they stopped
                if (abs(at - rest) > ELSEWHERE_MS) {
                    rest = at
                    est = at
                    switched = true
                }
            } else if (current == null || reached || now - p.at > MAX_WAIT_MS ||
                // just after a pause everything that is heard is new already
                againAt != 0L && now - againAt < FRESH_MS && heard >= 0 && diff(heard, p.start) >= -SLACK) {
                // the next song is announced before its first note is heard: otherwise wait for the note
                current = p
                pending = null
                shift = 0.0
                switched = true
            }
        }

        val c = current
        if (c != null && lastHeard >= 0) {
            val measured = diff(lastHeard, c.start) / RATE
            if (!playing && heard >= 0) {
                val moved = abs(diff(lastHeard, restHeard) / RATE)
                // starts again after several measurements well past the resting point, or at once when it is heard
                ahead = if (moved > START_MS || sounding == true && moved > HEARD_MS) ahead + 1 else 0
                if (ahead >= (if (sounding == true) 2 else 3) || everPlayed.not()) {
                    playing = true
                    if (everPlayed) {
                        againAt = now
                        // the count has run on while nothing played: go on from where the song stopped
                        shift = if (abs(measured - rest) > ELSEWHERE_MS) measured - rest - moved.coerceAtMost(START_MS) else 0.0
                    }
                    everPlayed = true
                    est = measured - shift
                    ahead = 0
                    markHeard = lastHeard
                    markAt = now
                }
            }
            val place = measured - shift
            val predicted = est + if (playing) dt.toDouble() else 0.0
            val err = place - predicted
            est = when {
                playing && switched -> place
                playing -> if (abs(err) > SNAP_MS) place else predicted + err * GAIN
                // paused: settle softly onto the resting point, then stand perfectly still
                now - stoppedAt < SETTLE_MS && abs(place - rest) < ELSEWHERE_MS -> {
                    rest += (place - rest) * 0.05
                    restHeard = lastHeard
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
        againAt = 0
        shift = 0.0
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
        private const val HEARD_MS = 30.0
        private const val ELSEWHERE_MS = 1200.0
        private const val FRESH_MS = 4000L
        private const val JUMP_MS = 400.0
        private const val MAX_WAIT_MS = 3000L
        private const val SNAP_MS = 180.0
        private const val GAIN = 0.06
        private const val SLACK = 441L

        /** a - b on a 32-bit counter that wraps around. */
        fun diff(a: Long, b: Long): Long = (a - b).toInt().toLong()
    }
}
