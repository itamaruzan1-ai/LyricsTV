package com.ozan.lyricstv

import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Log
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Looks after one light on a thread of its own, so a light that does not answer holds up
 * nothing else. It remembers how the light was before the music, brings it back afterwards,
 * and lets go the moment somebody else has changed it.
 */
class LightKeeper(private val name: String, private val light: RoomLight, private val load: () -> String?, private val save: (String?) -> Unit,
                  private val seek: () -> Unit = {}, private val log: (String) -> Unit = {}, private val glideMs: Int = 3000, private val retryMs: Long = 30_000, late: End = End.BEFORE) {
    /** [visit] is one time of playing; a colour of null means the music is over, and then [end] counts. */
    private class Wish(val visit: Int, val rgb: Int?, val fixed: Int?, val end: End = End.BEFORE, val ms: Int = 0, val least: Int = 10)
    private class Pulse(val visit: Int, val rgb: Int, val high: Float, val low: Float, val ms: Int, val at: Long)

    private val lock = Object()
    private var wish: Wish? = null
    private var pulse: Pulse? = null
    private var closed = false

    private var visit = -1
    private var letGo = false
    private var before: JSONObject? = null
    /** how the light looks after our last change; null while that is not known */
    private var ours: JSONObject? = null
    /** the light has shown that it reports colours the way they were sent */
    private var honest = false

    /** the colour of the last beat; null while nothing moves with the beat */
    private var beatRgb: Int? = null
    private var shownRgb = 0
    private var base = 50
    private var deafUntil = 0L
    private fun clock() = System.nanoTime() / 1_000_000

    init {
        runCatching {
            load()?.let { JSONObject(it) }?.let { before = it.getJSONObject("before"); ours = it.optJSONObject("ours") }
        }
        Thread({ work() }, "light-$name").apply { isDaemon = true; priority = Thread.MIN_PRIORITY + 1 }.start()
        // the app was stopped in the middle of a song, so the light is still waiting
        if (before != null) end(late)
    }

    fun paint(visit: Int, rgb: Int, fixed: Int?, ms: Int = glideMs, least: Int = 10) = put(Wish(visit, rgb, fixed, ms = ms, least = least))

    /** One beat. [high] and [low] are parts of the usual brightness. Late or needless ones are simply dropped. */
    fun beat(visit: Int, rgb: Int, high: Float, low: Float, ms: Int) =
        synchronized(lock) { pulse = Pulse(visit, rgb, high, low, ms, clock()); lock.notifyAll() }
    fun end(how: End = End.BEFORE) = put(Wish(-1, null, null, how))
    fun close() = synchronized(lock) { closed = true; lock.notifyAll() }

    private fun put(w: Wish) = synchronized(lock) { wish = w; lock.notifyAll() }
    private fun newer() = synchronized(lock) { wish != null || closed }

    /** Sleeps; true if something new was asked for meanwhile. */
    private fun rest(ms: Long): Boolean = synchronized(lock) {
        val until = System.nanoTime() + ms * 1_000_000
        while (wish == null && !closed) {
            val left = (until - System.nanoTime()) / 1_000_000
            if (left <= 0) break
            lock.wait(left)
        }
        wish != null || closed
    }

    private fun work() {
        while (true) {
            var p: Pulse? = null
            val w = synchronized(lock) {
                while (wish == null && pulse == null && !closed) lock.wait()
                if (closed) return
                p = pulse
                pulse = null
                wish.also { wish = null }
            }
            if (w == null) { p?.let { move(it) }; continue }
            var tries = 0
            while (true) {
                val done = try {
                    if (w.rgb == null) finish(w.end) else show(w)
                    true
                } catch (e: Exception) {
                    log("$name: ${e.message}")
                    false
                }
                if (done || newer()) break
                // no electricity, no network, or a new address; the music does not notice
                if (tries == 0 || tries % 10 == 0) runCatching { seek() }
                if (w.rgb == null && tries >= 6) break
                if (rest(if (tries == 0) 1000 else retryMs)) break
                tries++
            }
        }
    }

    private fun keep() {
        val b = before
        save(if (b == null) null else JSONObject().put("before", b).apply { ours?.let { put("ours", it) } }.toString())
    }

    private fun move(p: Pulse) {
        if (p.visit != visit || letGo || before == null || clock() - p.at > 300 || clock() < deafUntil) return
        try {
            val last = beatRgb ?: shownRgb
            light.peek()?.let { s ->
                if (light.keeps(s, last)) honest = true
                else if (honest || light.level(s) == null) {
                    log("$name: changed by hand")
                    letGo = true
                    forget()
                    beatRgb = null
                    light.calm()
                    return
                }
            }
            if (beatRgb == null) { ours = null; keep() }
            beatRgb = p.rgb
            fun part(f: Float) = (base * f).toInt().coerceIn(1, 100)
            light.beat(p.rgb, part(p.high), part(p.low), p.ms, p.rgb != last) { newer() }
        } catch (e: Exception) {
            log("$name: beat: ${e.message}")
            runCatching { light.calm() }
            deafUntil = clock() + 5000
        }
    }

    /** Has somebody else changed the light since our last touch? */
    private fun touched(now: JSONObject): Boolean {
        val b = beatRgb
        if (b != null) return !light.keeps(now, b) && (honest || light.level(now) == null)
        return ours != null && !light.alike(now, ours!!)
    }

    private fun forget() { before = null; ours = null; keep() }

    private fun show(w: Wish) {
        val fresh = w.visit != visit
        if (!fresh && letGo) return
        if (beatRgb != null) light.calm()
        val now = light.read()
        val touched = before != null && touched(now)
        beatRgb = null
        if (fresh) {
            visit = w.visit
            letGo = false
            // still ours from last time: what was saved then is the true "before"
            if (before == null || touched) before = now
        } else if (touched) {
            log("$name: changed by hand")
            letGo = true
            forget()
            return
        }
        // as bright as the light was before, so a dim room stays dim
        val g = Glow(w.rgb!!, w.fixed ?: light.level(before!!)?.coerceAtLeast(w.least) ?: 50)
        base = g.bright
        shownRgb = g.rgb
        ours = null
        keep()
        light.paint(now, g, w.ms) { newer() }
        if (rest(w.ms + 200L)) return
        light.settle(g)
        if (rest(300)) return
        var after = light.read()
        if (!light.shows(after, g)) { if (rest(1200)) return; after = light.read() }
        val right = light.shows(after, g)
        if (!right && honest) {
            log("$name: changed by hand during the change")
            letGo = true
            forget()
            return
        }
        if (right) honest = true
        ours = after
        keep()
    }

    private fun finish(how: End) {
        visit = -1
        if (beatRgb != null) light.calm()
        val b = before ?: return
        val hand = touched(light.read())
        beatRgb = null
        if (!hand) {
            when (how) { End.BEFORE -> light.restore(b, glideMs); End.OFF -> light.off(b, glideMs); End.STAY -> {} }
            // both return when the light has arrived, so a song starting right now saves no half-way colour
            if (how != End.STAY) Thread.sleep(200)
        } else log("$name: changed by hand, left as it is")
        forget()
    }
}

/** How the lights move with the music. */
enum class Rhythm { CALM, BEAT, WILD }

/** What happens to the lights when the music is over. */
enum class End { BEFORE, OFF, STAY }

/** "A party in the room": while music plays, the lights take the colours of the cover. */
class Party(private val prefs: SharedPreferences) {
    private fun keeper(name: String, light: RoomLight) = LightKeeper(name, light, { prefs.getString("party_$name", null) },
        { prefs.edit().apply { if (it == null) remove("party_$name") else putString("party_$name", it) }.apply() },
        { find() }, { Log.i("LyricsTV", it) }, late = end(prefs))

    private val ceiling = keeper("ceiling", CeilingRing({ prefs.getString(CEILING, null) ?: HOME }))
    private val strip = keeper("strip", TvStrip({ prefs.getString(STRIP, null) ?: throw java.io.IOException("not found yet") }))

    val on get() = on(prefs)

    private var visit = 0
    private var playing = false
    private var lastSound = 0L
    private var seen: Cover? = null
    private var shown: Cover? = null
    private var shownOf: Track? = null

    /** Called many times a second from the player; decides, and leaves the work to the keepers. */
    fun update(t: Track?, sound: Boolean) {
        val now = SystemClock.elapsedRealtime()
        // turned off by hand: always back to how the room was
        if (!on) { stop(End.BEFORE); return }
        if (t != null && sound) {
            lastSound = now
            if (!playing) { playing = true; visit++; seen = null; shown = null; shownOf = null }
            move(now)
            val c = t.cover ?: return
            if (c === seen) return
            seen = c
            val was = shownOf
            // the same album, or the same picture in a better quality: nothing changes
            if (was != null && was !== t && t.album.isNotBlank() && t.album == was.album && t.artist == was.artist || c.looksLike(shown)) return
            shown = c
            shownOf = t
            val v = visit
            light(c, v, now)
        } else if (playing && now - lastSound > if (t == null) 5_000 else 60_000) stop(end(prefs))
    }

    private var palette = IntArray(0)
    private var dim: Int? = null
    private var at = 0
    private var stepAt = 0L
    private var beats = 0
    private var beatAt = 0L

    /** the beat is only looked for when a light needs it */
    val listening get() = playing && palette.isNotEmpty() && rhythm(prefs) != Rhythm.CALM

    private fun colour(i: Int) = palette[i % palette.size]

    /** A new cover: both lights glide to it together with the picture. */
    private fun light(c: Cover, v: Int, now: Long) {
        palette = c.colours ?: CoverColours.WHITES
        dim = if (c.colours == null) CoverColours.WARM.bright else null
        at = 0
        beats = 0
        stepAt = now + 10_000
        show(v, 3000)
    }

    private fun show(v: Int, ms: Int) {
        // a beat in a nearly dark room would not be seen
        val least = if (rhythm(prefs) == Rhythm.CALM) 10 else 35
        ceiling.paint(v, colour(at), dim, ms, least)
        strip.paint(v, colour(at + 1), dim, ms, least)
    }

    private fun move(now: Long) {
        if (palette.isEmpty()) return
        if (rhythm(prefs) == Rhythm.CALM) {
            // five seconds of change and five of rest
            if (now < stepAt) return
            stepAt = now + 10_000
            at++
            show(visit, 5000)
        } else {
            // leaving this rhythm later, the calm one begins at once
            stepAt = minOf(stepAt, now + 10_000)
            // no beat to follow: a slow change goes on
            if (now - beatAt > 2600) { beatAt = now; at++; step(1f, 1f) }
        }
    }

    private fun step(high: Float, low: Float) {
        ceiling.beat(visit, colour(at), high, low, 380)
        strip.beat(visit, colour(at + 1), high, low, 380)
    }

    /**
     * A beat is heard. Nothing here ever goes dark, and nothing changes more than about 2.5 times
     * a second: flashes faster than three a second are dangerous to some people.
     */
    fun beat(strength: Float, now: Long) {
        if (!listening || now - beatAt < 370) return
        beatAt = now
        beats++
        if (rhythm(prefs) == Rhythm.BEAT) {
            // a pulse on every beat, as strong as the bass; a new colour on every fourth
            if (beats % 4 == 0) at++
            step(0.8f + 0.2f * strength, 0.58f)
        } else {
            // the ceiling and the television throw the colours to each other
            if (beats % 8 == 0) at++
            val a = colour(at)
            val b = colour(at + 1)
            val turn = beats % 2 == 0
            ceiling.beat(visit, if (turn) a else b, 1f, 1f, 300)
            strip.beat(visit, if (turn) b else a, 1f, 1f, 300)
        }
    }

    private fun stop(how: End) {
        if (!playing) return
        playing = false
        palette = IntArray(0)
        ceiling.end(how)
        strip.end(how)
    }

    fun close() { ceiling.close(); strip.close() }

    private var soughtAt = 0L

    /** A light did not answer: it may have a new address. At most once in five minutes. */
    @Synchronized private fun find() {
        val now = SystemClock.elapsedRealtime()
        if (soughtAt != 0L && now - soughtAt < 300_000) return
        soughtAt = now
        adopt(Seeker.all())
    }

    /** Takes what is certain; returns the strips to choose from when there are several. */
    fun adopt(list: List<Found>): List<Found> {
        val e = prefs.edit()
        list.filter { it.ceiling }.let { l -> if (l.none { it.host == prefs.getString(CEILING, HOME) }) l.singleOrNull()?.let { e.putString(CEILING, it.host) } }
        val strips = list.filter { !it.ceiling }
        val mine = strips.firstOrNull { it.id == prefs.getString(STRIP_ID, null) } ?: strips.singleOrNull().takeIf { prefs.getString(STRIP_ID, null) == null }
        mine?.let { e.putString(STRIP, it.host).putString(STRIP_ID, it.id) }
        e.apply()
        return if (mine == null) strips else emptyList()
    }

    fun choose(f: Found) = prefs.edit().putString(STRIP, f.host).putString(STRIP_ID, f.id).apply()

    companion object {
        fun on(p: SharedPreferences) = p.getBoolean(ON, false)
        fun turn(p: SharedPreferences, on: Boolean) = p.edit().putBoolean(ON, on).apply()
        /** the lights of this room were found once, so the shortcut works at once */
        fun known(p: SharedPreferences) = p.getBoolean(KNOWN, p.contains(ON))
        fun know(p: SharedPreferences) = p.edit().putBoolean(KNOWN, true).apply()
        fun end(p: SharedPreferences) = End.entries.getOrElse(p.getInt(END, 0)) { End.BEFORE }
        fun setEnd(p: SharedPreferences, e: End) = p.edit().putInt(END, e.ordinal).apply()
        fun rhythm(p: SharedPreferences) = Rhythm.entries.getOrElse(p.getInt(RHYTHM, 1)) { Rhythm.BEAT }
        fun setRhythm(p: SharedPreferences, r: Rhythm) = p.edit().putInt(RHYTHM, r.ordinal).apply()
        private const val RHYTHM = "party_rhythm"
        private const val KNOWN = "party_known"
        private const val END = "party_end"
        private const val ON = "party"
        private const val CEILING = "party_ceiling_host"
        private const val STRIP = "party_strip_host"
        private const val STRIP_ID = "party_strip_id"
        /** the lamp in Itamar's room */
        private const val HOME = "10.0.0.18"
    }
}

/** Knocks on every address of the home network. */
object Seeker {
    fun all(): List<Found> {
        val me = NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }.filter { it is Inet4Address && it.isSiteLocalAddress }.map { it.hostAddress!! }.toList()
        val hosts = me.map { it.substringBeforeLast('.') }.distinct().flatMap { p -> (1..254).map { "$p.$it" } } - me.toSet()
        // a few at a time, so that the Wi-Fi stays free for the music
        val pool = Executors.newFixedThreadPool(24) { r -> Thread(r, "seek").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
        try {
            return pool.invokeAll(hosts.flatMap { h -> listOf(Callable { CeilingRing.probe(h) }, Callable { TvStrip.probe(h) }) })
                .mapNotNull { runCatching { it.get() }.getOrNull() }
        } finally {
            pool.shutdownNow()
        }
    }
}
