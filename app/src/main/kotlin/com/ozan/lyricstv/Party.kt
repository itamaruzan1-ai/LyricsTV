package com.ozan.lyricstv

import android.content.SharedPreferences
import android.graphics.Bitmap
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
                  private val seek: () -> Unit = {}, private val log: (String) -> Unit = {}, private val glideMs: Int = 3000, private val retryMs: Long = 30_000) {
    /** [visit] is one time of playing; a colour of null means the music is over. */
    private class Wish(val visit: Int, val rgb: Int?, val fixed: Int?)

    private val lock = Object()
    private var wish: Wish? = null
    private var closed = false

    private var visit = -1
    private var letGo = false
    private var before: JSONObject? = null
    /** how the light looks after our last change; null while that is not known */
    private var ours: JSONObject? = null
    /** the light has shown that it reports colours the way they were sent */
    private var honest = false

    init {
        runCatching {
            load()?.let { JSONObject(it) }?.let { before = it.getJSONObject("before"); ours = it.optJSONObject("ours") }
        }
        Thread({ work() }, "light-$name").apply { isDaemon = true; priority = Thread.MIN_PRIORITY + 1 }.start()
        // the app was stopped in the middle of a song, so the light is still waiting
        if (before != null) end()
    }

    fun paint(visit: Int, rgb: Int, fixed: Int?) = put(Wish(visit, rgb, fixed))
    fun end() = put(Wish(-1, null, null))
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
            val w = synchronized(lock) {
                while (wish == null && !closed) lock.wait()
                if (closed) return
                wish!!.also { wish = null }
            }
            var tries = 0
            while (true) {
                val done = try {
                    if (w.rgb == null) finish() else show(w)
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

    private fun forget() { before = null; ours = null; keep() }

    private fun show(w: Wish) {
        val fresh = w.visit != visit
        if (!fresh && letGo) return
        val now = light.read()
        val touched = before != null && ours != null && !light.alike(now, ours!!)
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
        val g = Glow(w.rgb!!, w.fixed ?: light.level(before!!)?.coerceAtLeast(10) ?: 50)
        ours = null
        keep()
        light.paint(now, g, glideMs) { newer() }
        if (rest(glideMs + 700L)) return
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

    private fun finish() {
        visit = -1
        val b = before ?: return
        if (ours == null || light.alike(light.read(), ours!!)) {
            light.restore(b, glideMs)
            // let it arrive, so that a song starting right now does not save a half-way colour
            Thread.sleep(glideMs + 500L)
        } else log("$name: changed by hand, left as it is")
        forget()
    }
}

/** "A party in the room": while music plays, the lights take the colours of the cover. */
class Party(private val prefs: SharedPreferences) {
    private val one = Executors.newSingleThreadExecutor { r -> Thread(r, "party").apply { isDaemon = true; priority = Thread.MIN_PRIORITY + 1 } }

    private fun keeper(name: String, light: RoomLight) = LightKeeper(name, light, { prefs.getString("party_$name", null) },
        { prefs.edit().apply { if (it == null) remove("party_$name") else putString("party_$name", it) }.apply() },
        { find() }, { Log.i("LyricsTV", it) })

    private val ceiling = keeper("ceiling", CeilingRing({ prefs.getString(CEILING, null) ?: HOME }))
    private val strip = keeper("strip", TvStrip({ prefs.getString(STRIP, null) ?: throw java.io.IOException("not found yet") }))

    val on get() = prefs.getBoolean(ON, false)

    private var visit = 0
    private var playing = false
    private var lastSound = 0L
    private var seen: Cover? = null
    private var shown: Cover? = null
    private var shownOf: Track? = null

    /** Called many times a second from the player; decides, and leaves the work to the keepers. */
    fun update(t: Track?, sound: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!on) { stop(); return }
        if (t != null && sound) {
            lastSound = now
            if (!playing) { playing = true; visit++; seen = null; shown = null; shownOf = null }
            val c = t.cover ?: return
            if (c === seen) return
            seen = c
            val was = shownOf
            // the same album, or the same picture in a better quality: nothing changes
            if (was != null && was !== t && t.album.isNotBlank() && t.album == was.album && t.artist == was.artist || c.looksLike(shown)) return
            shown = c
            shownOf = t
            val v = visit
            one.execute { runCatching { light(c, v) }.onFailure { Log.w("LyricsTV", "party", it) } }
        } else if (playing && now - lastSound > if (t == null) 5_000 else 60_000) stop()
    }

    private fun light(c: Cover, v: Int) {
        val n = 48
        val small = Bitmap.createScaledBitmap(c.picture, n, n, true)
        val px = IntArray(n * n)
        small.getPixels(px, 0, n, 0, 0, n, n)
        val two = CoverColours.pick(px)
        val dim = if (two == null) CoverColours.WARM.bright else null
        ceiling.paint(v, two?.first ?: CoverColours.WARM.rgb, dim)
        strip.paint(v, two?.second ?: CoverColours.WARM.rgb, dim)
    }

    private fun stop() {
        if (!playing) return
        playing = false
        // after the colours of the last cover, if they are still being worked out
        one.execute { ceiling.end(); strip.end() }
    }

    fun close() { ceiling.close(); strip.close(); one.shutdown() }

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
    fun turn(on: Boolean) = prefs.edit().putBoolean(ON, on).apply()

    private companion object {
        const val ON = "party"
        const val CEILING = "party_ceiling_host"
        const val STRIP = "party_strip_host"
        const val STRIP_ID = "party_strip_id"
        /** the lamp in Itamar's room */
        const val HOME = "10.0.0.18"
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
