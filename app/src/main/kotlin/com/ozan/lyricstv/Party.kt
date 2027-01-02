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
 * nothing else. It remembers how the light was before the music and brings it back afterwards.
 * Whoever changes the light from outside is the master: before every movement it is asked
 * whether it still shows what we gave it, and if not, we let go and say so.
 */
class LightKeeper(private val name: String, private val light: RoomLight, private val load: () -> String?, private val save: (String?) -> Unit,
                  private val seek: () -> Unit = {}, private val log: (String) -> Unit = {}, private val glideMs: Int = 2000, private val retryMs: Long = 30_000,
                  late: End = End.BEFORE, private val hand: () -> Unit = {}, private val keepMs: Long = 12_000) {
    /** [visit] is one time of playing. Without [moves] the music is over, and [end] counts. [shades]: all colours of the song. */
    private class Wish(val visit: Int, val moves: ((Int) -> List<Stage>)?, val shades: IntArray?, val least: Int, val end: End)

    private val lock = Object()
    private var wish: Wish? = null
    private var closed = false

    private var visit = -1
    @Volatile private var free = false
    private var before: JSONObject? = null
    private var base = 50
    /** what was asked for lately, with the time */
    private val recent = ArrayDeque<Pair<Long, Glow>>()
    private var movesUntil = 0L
    private var old: IntArray? = null
    private fun clock() = System.nanoTime() / 1_000_000

    init {
        runCatching {
            load()?.let { JSONObject(it) }?.let { o ->
                before = o.getJSONObject("before")
                old = o.optJSONArray("shades")?.let { a -> IntArray(a.length()) { a.getInt(it) } }
            }
        }
        Thread({ work() }, "light-$name").apply { isDaemon = true; priority = Thread.MIN_PRIORITY + 1 }.start()
        // the app was stopped in the middle of a song, so the light is still waiting
        if (before != null) end(late)
    }

    /**
     * A movement. [moves] is told the usual brightness of this light and answers with the stages.
     * [shades] comes with a new cover. A movement that is late is replaced by the next one.
     */
    fun move(visit: Int, shades: IntArray? = null, least: Int = 12, moves: (Int) -> List<Stage>) = synchronized(lock) {
        // a new cover that is still waiting must not lose its colours
        val s = shades ?: wish?.takeIf { it.visit == visit }?.shades
        wish = Wish(visit, moves, s, least, End.BEFORE)
        lock.notifyAll()
    }

    fun end(how: End = End.BEFORE) = synchronized(lock) { wish = Wish(-1, null, null, 0, how); lock.notifyAll() }
    fun close() = synchronized(lock) { closed = true; lock.notifyAll() }
    /** Somebody chose another light for the room: this one stays as it is, and is theirs. */
    fun letGo() { free = true }

    private fun newer() = synchronized(lock) { wish != null || closed }

    /** Sleeps; true if something new was asked for meanwhile. */
    private fun rest(ms: Long): Boolean = synchronized(lock) {
        val until = clock() + ms
        while (wish == null && !closed) {
            val left = until - clock()
            if (left <= 0) break
            lock.wait(left)
        }
        wish != null || closed
    }

    private fun work() {
        while (true) {
            val w = synchronized(lock) {
                while (wish == null && !closed) lock.wait()
                if (closed) { light.close(); return }
                wish!!.also { wish = null }
            }
            var tries = 0
            while (true) {
                val done = try {
                    if (w.moves == null) finish(w.end) else go(w, w.moves)
                    true
                } catch (e: Exception) {
                    log("$name: ${e.message}")
                    false
                }
                if (done) break
                // no electricity, no network, or a new address; the music does not notice
                if (tries == 0 || tries % 10 == 0) runCatching { seek() }
                if (w.moves == null && tries >= 6) break
                // the movements that came meanwhile would only meet the same silence
                val until = clock() + if (tries == 0) 1000 else retryMs
                while (clock() < until && !synchronized(lock) { closed || wish?.moves == null && wish != null }) Thread.sleep(50)
                if (newer()) break
                tries++
            }
        }
    }

    private fun keep() {
        val b = before
        save(if (b == null) null else JSONObject().put("before", b).apply { old?.let { o -> put("shades", org.json.JSONArray(o.toList())) } }.toString())
    }

    private fun forget() { before = null; fine = null; old = null; recent.clear(); keep() }

    /** Every place our movements led through: where they ended, and the ways between, for a light may be asked or stopped there. */
    private fun known(): List<Glow> {
        val now = clock()
        while (recent.size > 1 && now - recent.first().first > keepMs) recent.removeFirst()
        val at = recent.map { it.second }
        return at + at.zipWithNext { a, b -> (1..9).map { i -> Glow(CoverColours.mix(a.rgb, b.rgb, i / 10f), a.bright + (b.bright - a.bright) * i / 10) } }.flatten()
    }

    /** the last thing the light said that was in order. After a movement it may go on saying this, whatever it shows. */
    private var fine: JSONObject? = null

    private fun fits(r: JSONObject): Boolean {
        val f = fine
        val idle = clock() > movesUntil + 1000
        val ok = light.ours(r, known(), idle) || f != null && light.level(r) != null && !light.strange(r, idle) && light.same(r, f)
        if (ok) fine = r
        return ok
    }

    /**
     * Was the light changed from outside? Only what the light says again and again, without
     * moving and without our having asked for it, is somebody's choice; anything else is a doubt.
     */
    private fun touched(): Boolean {
        var r = light.read()
        if (fits(r)) return false
        var still = 0
        for (i in 1..6) {
            Thread.sleep(light.pause)
            val n = light.read()
            if (fits(n)) return false
            still = if (light.same(n, r)) still + 1 else 0
            r = n
            if (still == 2) break
        }
        log("$name: says $r, asked for ${recent.lastOrNull()?.second}")
        return true
    }

    private fun go(w: Wish, moves: (Int) -> List<Stage>) {
        val fresh = w.visit != visit
        if (!fresh && free) return
        var dark = false
        if (fresh) {
            val now = light.read()
            // left over from a song that was cut off: what was saved then is the true "before"
            val left = before != null && old?.any { c -> light.ours(now, (1..100 step 7).map { Glow(c, it) }, false) } == true
            if (!left) before = now
            recent.clear()
            fine = now
            base = light.level(before!!)?.coerceAtLeast(w.least) ?: 50
            dark = light.level(now) == null
            visit = w.visit
            free = false
        } else if (recent.isNotEmpty() && touched()) {
            log("$name: changed by hand")
            free = true
            forget()
            hand()
            return
        }
        if (free) return
        if (w.shades != null || fresh) { old = w.shades; keep() }
        val stages = moves(base)
        val now = clock()
        for (s in stages) recent.addLast(now to s.glow)
        movesUntil = now + stages.sumOf { it.ms }
        light.flow(stages, dark) { newer() }
        // once in every song the lamp is told plainly where it is, so that it reports it as well
        if (w.shades != null && !rest(movesUntil - clock() + 100)) light.settle(stages.last().glow)
    }

    private fun finish(how: End) {
        val b = before
        visit = -1
        if (b == null) { light.close(); return }
        val left = recent.isEmpty() && old?.let { o -> val now = light.read(); o.any { c -> light.ours(now, (1..100 step 7).map { Glow(c, it) }, false) } } == true
        if (free || !left && (recent.isEmpty() || touched())) log("$name: changed by hand, left as it is")
        else when (how) { End.BEFORE -> light.restore(b, glideMs); End.OFF -> light.off(b, glideMs); End.STAY -> light.settle(recent.lastOrNull()?.second ?: return forget()) }
        forget()
        light.close()
    }
}

/** How the lights move with the music. */
enum class Rhythm { CALM, BEAT, WILD }

/** What happens to the lights when the music is over. */
enum class End { BEFORE, OFF, STAY }

/**
 * "A party in the room": while music plays, the ceiling and the light behind the television
 * play with the colours of the cover, and with each other: when one grows, the other steps
 * back, and the colour passes between them. Everything glides; the music only says when.
 */
class Party(private val prefs: SharedPreferences) {
    private fun keeper(name: String, light: RoomLight) = LightKeeper(name, light, { prefs.getString("party_$name", null) },
        { prefs.edit().apply { if (it == null) remove("party_$name") else putString("party_$name", it) }.apply() },
        { find() }, { Log.i("LyricsTV", it) }, late = end(prefs), hand = { yielded() })

    private val ceiling = keeper("ceiling", CeilingRing({ prefs.getString(CEILING, null) ?: HOME }))
    private val strip = keeper("strip", TvStrip({ prefs.getString(STRIP, null) ?: throw java.io.IOException("not found yet") }))

    val on get() = on(prefs)

    /** somebody chose a light of their own during the music; the room is theirs until the party is called again */
    @Volatile var free = false
        private set
    var onFree: (() -> Unit)? = null

    private fun yielded() {
        if (free) return
        free = true
        ceiling.letGo()
        strip.letGo()
        onFree?.invoke()
    }

    /** Called back after [free]: as if the music had just begun. */
    fun again() { if (free) { playing = false; free = false; palette = IntArray(0) } }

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
            if (!playing) { playing = true; visit++; free = false; seen = null; shown = null; shownOf = null }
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
    private var dim = false
    private var turn = 0
    private var beats = 0
    private var movedAt = 0L
    private var energy = 0.6f

    /** the beat is only looked for when a light needs it */
    val listening get() = playing && !free && palette.isNotEmpty() && rhythm(prefs) != Rhythm.CALM

    /** A new cover: both lights glide to it together with the picture. */
    private fun light(c: Cover, v: Int, now: Long) {
        dim = c.colours == null
        palette = CoverColours.shades(c.colours ?: CoverColours.WHITES)
        turn = 0
        beats = 0
        movedAt = now + 1200
        val least = least()
        val (a, b) = Dance.place(0, palette, rhythm(prefs), energy)
        ceiling.move(v, palette, least) { listOf(Stage(Dance.glow(a, it, dim), 2400)) }
        strip.move(v, palette, least) { listOf(Stage(Dance.glow(b, it, dim), 2400)) }
    }

    /** a movement in a nearly dark room would not be seen */
    private fun least() = if (rhythm(prefs) == Rhythm.CALM) 15 else 35

    /** Without a beat to follow, the clock says when. */
    private fun move(now: Long) {
        if (palette.isEmpty() || free) return
        val wait = when (rhythm(prefs)) { Rhythm.CALM -> 6000; Rhythm.BEAT -> 3600; Rhythm.WILD -> 2400 }
        if (now - movedAt >= wait) step(now, 0f, 0)
    }

    /** A beat is heard. The lights set out on a beat, every few of them, so that each way has time to be soft. */
    fun beat(strength: Float, period: Float, now: Long) {
        if (!listening) return
        energy += (strength - energy) * 0.12f
        beats++
        val many = Dance.beats(rhythm(prefs), period)
        // a little before the full count is still the same beat
        if (beats >= many && now - movedAt >= many * period * 0.8f) step(now, period, many)
    }

    private fun step(now: Long, period: Float, many: Int) {
        movedAt = now
        beats = 0
        turn++
        val how = rhythm(prefs)
        val was = Dance.place(turn - 1, palette, how, energy)
        val to = Dance.place(turn, palette, how, energy)
        ceiling.move(visit, least = least()) { Dance.sway(was.first, to.first, it, dim, how, period, many) }
        strip.move(visit, least = least()) { Dance.sway(was.second, to.second, it, dim, how, period, many) }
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

/** The steps of the two lights. Only arithmetic. */
object Dance {
    /** a colour, and a part of the usual brightness */
    class Spot(val rgb: Int, val part: Float)

    fun glow(s: Spot, base: Int, dim: Boolean) = Glow(s.rgb, ((if (dim) minOf(base, 30) else base) * s.part).toInt().coerceIn(3, 100))

    /** How many beats one way takes: enough for it to be soft. */
    fun beats(how: Rhythm, period: Float): Int {
        if (period <= 0f) return 4
        val least = if (how == Rhythm.WILD) 1000f else 1700f
        return intArrayOf(1, 2, 4, 8).first { it * period >= least || it == 8 }
    }

    /**
     * Where both lights stand after [turn] ways: the ceiling first, the television second.
     * Three figures take turns, eight ways each, so that it never becomes a habit.
     */
    fun place(turn: Int, shades: IntArray, how: Rhythm, energy: Float): Pair<Spot, Spot> {
        fun c(i: Int) = shades[i % shades.size]
        val high = when (how) { Rhythm.CALM -> 0.9f; Rhythm.BEAT -> 0.85f + 0.15f * energy; Rhythm.WILD -> 1f }
        val low = when (how) { Rhythm.CALM -> 0.5f; Rhythm.BEAT -> 0.55f - 0.2f * energy; Rhythm.WILD -> 0.28f }
        val even = turn % 2 == 0
        // a colour stays for a whole exchange and then makes room for the next one
        val i = turn / if (how == Rhythm.WILD) 2 else 4
        return when (turn / 8 % 3) {
            // the strong light wanders: the television throws it, the ceiling catches it
            0 -> if (even) Spot(c(i + 1), low) to Spot(c(i), high) else Spot(c(i), high) to Spot(c(i + 1), low)
            // both are equally strong and trade their colours
            1 -> ((high + low) / 2 * 1.1f).let { m -> if (even) Spot(c(i), m) to Spot(c(i + 1), m) else Spot(c(i + 1), m) to Spot(c(i), m) }
            // the whole room in one colour breathes in and out
            else -> if (even) Spot(c(i), high) to Spot(c(i), high) else Spot(c(i + 1), low * 1.2f) to Spot(c(i + 1), low * 1.2f)
        }
    }

    /**
     * The way from one place to the next. With a beat, the light also sways on it: a little up
     * and a little down while it travels. Never dark, and never more than about 2.7 times a second.
     */
    fun sway(from: Spot, to: Spot, base: Int, dim: Boolean, how: Rhythm, period: Float, many: Int): List<Stage> {
        val end = glow(to, base, dim)
        if (period <= 0f || many == 0 || how == Rhythm.CALM) return listOf(Stage(end, when (how) { Rhythm.CALM -> 4600; Rhythm.BEAT -> 2400; Rhythm.WILD -> 1700 }))
        val start = glow(from, base, dim)
        val slow = if (period < 370f) 2 else 1
        val count = (many / slow).coerceAtLeast(1)
        val one = period * slow
        val depth = if (how == Rhythm.WILD) 0.24f else 0.16f
        val out = ArrayList<Stage>(count * 2)
        for (i in 0 until count) {
            fun at(t: Float, k: Float) = ease(t).let { e ->
                Glow(CoverColours.mix(start.rgb, end.rgb, e), ((start.bright + (end.bright - start.bright) * e) * k).toInt().coerceIn(3, 100))
            }
            out += Stage(at((i + 0.45f) / count, 1f), (one * 0.45f).toInt())
            // the last one is shorter, so that the lamp is free again when the next way begins
            out += Stage(at((i + 1f) / count, 1f - depth), (one * if (i == count - 1) 0.33f else 0.55f).toInt())
        }
        return out
    }

    private fun ease(x: Float): Float { val v = x.coerceIn(0f, 1f); return v * v * (3 - 2 * v) }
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
