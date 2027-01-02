package com.ozan.lyricstv

import kotlin.math.abs
import kotlin.math.exp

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
    /** what the screen shows: it follows the measured position by running a little faster or slower, never by leaps */
    private var shown = 0.0
    private var shownAt = 0L
    private var pace = 0.0
    private var leap = true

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
        // while sound is heard it is no pause; only the measurement is still finding its place
        if (playing && now - markAt >= if (sounding == true) WINDOW_MS * 4 else WINDOW_MS) {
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
                    if (sounding != true) restHeard = lastHeard
                    est + (rest - est) * 0.08
                }
                else -> est
            }
        }
        // another song or another place in it; what comes just after a pause is only a correction
        if (switched && abs(est - shown) > ELSEWHERE_MS / 3 && !(againAt != 0L && now - againAt < FRESH_MS)) leap = true
        estAt = now
        return switched
    }

    /**
     * Position for drawing. The measurement may correct itself several times, mostly just after
     * a pause; the words then hurry or wait until they meet it, as one soft movement.
     */
    @Synchronized
    fun positionMs(now: Long): Long {
        val real = est + if (playing) (now - estAt).coerceIn(-50, 200).toDouble() else 0.0
        val dt = now - shownAt
        if (leap || dt > 400 || dt < -100 || abs(real - shown) > LEAP_MS) {
            leap = false
            shown = real
            shownAt = now
            pace = if (playing) 1.0 else 0.0
        } else if (dt > 0) {
            val go = if (playing) 1.0 else 0.0
            val err = real - shown - go * dt
            val want = (go + err / MEET_MS).coerceIn(0.0, 2.2)
            pace += (want - pace) * (1 - exp(-dt / 70.0))
            shown += pace * dt
            shownAt = now
        }
        return shown.toLong().coerceAtLeast(0)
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
        leap = true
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
        private const val LEAP_MS = 1500.0
        private const val MEET_MS = 220.0
        private const val SNAP_MS = 180.0
        private const val GAIN = 0.06
        private const val SLACK = 441L

        /** a - b on a 32-bit counter that wraps around. */
        fun diff(a: Long, b: Long): Long = (a - b).toInt().toLong()
    }
}
