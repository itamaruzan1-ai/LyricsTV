package com.ozan.lyricstv

import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/** A colour for a lamp: full-strength red, green, blue, and how bright, 1-100. */
data class Glow(val rgb: Int, val bright: Int)

/** The colours of a cover, as light. */
object CoverColours {
    /** A warm, dim white for covers without colour. */
    val WARM = Glow(0xFFB066, 18)

    /**
     * The leading colour and the second one, or null for a grey cover. Every pixel votes for
     * its hue, by how vivid it is; the second colour has to be clearly another one.
     */
    fun pick(px: IntArray): Pair<Int, Int>? = palette(px)?.let { it[0] to it[1] }

    /** Two to five colours of the cover, the leading one first. */
    fun palette(px: IntArray): IntArray? {
        val votes = FloatArray(BINS)
        val sat = FloatArray(BINS)
        var vivid = 0
        for (p in px) {
            val (h, s, v) = hsv(p)
            if (s < 0.22f || v < 0.16f) continue
            vivid++
            val w = s * s * v
            val b = (h / 360 * BINS).toInt().coerceIn(0, BINS - 1)
            votes[b] += w
            sat[b] += w * s
        }
        if (px.isEmpty() || vivid < px.size * 0.05f) return null
        val smooth = FloatArray(BINS) { votes[it] + 0.5f * (votes[(it + 1) % BINS] + votes[(it + BINS - 1) % BINS]) }
        fun colour(b: Int): Int {
            // the exact hue, from the winner and its neighbours
            var at = 0f
            var all = 0f
            var s = 0f
            for (d in -1..1) {
                val i = (b + d + BINS) % BINS
                at += votes[i] * d
                all += votes[i]
                s += sat[i]
            }
            val hue = ((b + 0.5f + at / all) * 360 / BINS + 360) % 360
            // printed colours look washed out as light, so they get more saturation
            return rgb(hue, (s / all * 1.2f + 0.12f).coerceIn(0.6f, 1f))
        }
        val taken = mutableListOf(smooth.indices.maxBy { smooth[it] })
        val least = smooth[taken[0]] * 0.1f
        while (taken.size < 5) {
            val apart = smooth.indices.filter { i -> taken.all { val d = abs(i - it); min(d, BINS - d) * 360 / BINS >= 45 } }
            val b = apart.maxByOrNull { smooth[it] } ?: break
            if (smooth[b] < least) break
            taken += b
        }
        val out = taken.map { colour(it) }
        if (out.size > 1) return out.toIntArray()
        // one single colour: the second light shows a softer shade of it
        val (h, s, _) = hsv(out[0])
        return intArrayOf(out[0], rgb(h, s * 0.72f))
    }

    /** Two warm whites, for covers without colour. Mixed from colours: the strip has no white of its own. */
    val WHITES = intArrayOf(0xFFB066, 0xFFC68C)

    private fun light(c: Int): Float {
        fun f(s: Int) = Math.pow((c shr s and 255) / 255.0, 2.2).toFloat()
        return 0.2126f * f(16) + 0.7152f * f(8) + 0.0722f * f(0)
    }

    /** The same hue, as bright as is needed to be seen from the sofa on dark glass, under a white knob. */
    fun readable(c: Int): Int {
        var v = c and 0xFFFFFF
        var n = 0
        while (light(v) < 0.24f && n++ < 20) v = mix(v, 0xFFFFFF, 0.08f)
        while (light(v) > 0.55f && n++ < 40) v = mix(v, 0, 0.05f)
        return v or (255 shl 24)
    }

    private const val BINS = 24

    fun hsv(p: Int): FloatArray {
        val r = (p shr 16 and 255) / 255f
        val g = (p shr 8 and 255) / 255f
        val b = (p and 255) / 255f
        val top = max(r, max(g, b))
        val d = top - min(r, min(g, b))
        if (d <= 0f) return floatArrayOf(0f, 0f, top)
        val h = when (top) { r -> (g - b) / d; g -> 2 + (b - r) / d; else -> 4 + (r - g) / d }
        return floatArrayOf((h * 60 + 360) % 360, d / top, top)
    }

    /** Full strength; the brightness is set apart. */
    fun rgb(hue: Float, sat: Float): Int {
        fun f(n: Int): Int {
            val k = (n + hue / 60) % 6
            return ((1 - sat * max(0f, min(1f, min(k, 4 - k)))) * 255).roundToInt()
        }
        return f(5) shl 16 or (f(3) shl 8) or f(1)
    }

    /**
     * What the lights play with during a song: the colours of the cover, and then the same ones
     * again leaning a little to each side, so that it goes on changing and still looks like the cover.
     */
    fun shades(palette: IntArray): IntArray = IntArray(palette.size * 3) { i ->
        val c = palette[i % palette.size]
        val (h, s, _) = hsv(c)
        when (i / palette.size) {
            0 -> c
            1 -> rgb((h + 14) % 360, s)
            else -> rgb((h + 346) % 360, s * 0.84f)
        }
    }

    fun mix(a: Int, b: Int, t: Float): Int {
        fun c(s: Int) = ((a shr s and 255) + ((b shr s and 255) - (a shr s and 255)) * t).roundToInt() shl s
        return c(16) or c(8) or c(0)
    }
}

/** One connection that talks JSON, one object per line. Both lamps work this way. */
class LineClient(host: String, port: Int, private val idKey: String, connectMs: Int = 2000) : Closeable {
    private val socket = Socket()
    private val input by lazy { socket.getInputStream().bufferedReader() }

    init {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 2500
            socket.connect(InetSocketAddress(host, port), connectMs)
        } catch (e: IOException) {
            socket.close()
            throw e
        }
    }

    /** What the lamp said by itself since the last look: somebody has changed something. */
    val said = ArrayList<JSONObject>()

    /** Sends and waits for the answer with the same number. */
    fun ask(o: JSONObject): JSONObject {
        socket.getOutputStream().apply { write((o.toString() + "\r\n").toByteArray()); flush() }
        val id = o.get(idKey).toString()
        val until = System.nanoTime() + 3_000_000_000
        while (System.nanoTime() < until) {
            val line = input.readLine() ?: throw IOException("closed")
            val a = runCatching { JSONObject(line) }.getOrNull() ?: continue
            if (a.opt(idKey)?.toString() == id) return a
            if (said.size < 40) said += a
        }
        throw IOException("no answer")
    }

    override fun close() { runCatching { socket.close() } }
}

/** One part of a movement: to this colour and strength, in [ms]. */
class Stage(val glow: Glow, val ms: Int)

/** What one light can do for [LightKeeper]. Every call may throw IOException. */
interface RoomLight {
    /** Everything needed to bring the light back to how it is now. */
    fun read(): JSONObject
    /** One soft movement. [dark]: the light is off now. */
    fun flow(stages: List<Stage>, dark: Boolean, stop: () -> Boolean)
    /** Says the last values once more in plain words, so that the light also reports them. */
    fun settle(g: Glow) {}
    fun restore(saved: JSONObject, ms: Int)
    /** Fades into darkness; turned on again, it has the strength of [saved]. */
    fun off(saved: JSONObject, ms: Int)
    /** How bright the light was, or null if it was off. */
    fun level(s: JSONObject): Int?
    /** Could everything in [s] come from us? [recent] is what we asked for lately, [idle] that nothing of ours moves now. */
    fun ours(s: JSONObject, recent: Collection<Glow>, idle: Boolean): Boolean
    /** Is the light carrying out a movement that is not ours? */
    fun strange(s: JSONObject, idle: Boolean) = false
    /** Do two readings tell of the same light? */
    fun same(a: JSONObject, b: JSONObject): Boolean
    /** After a doubt, how long to wait before asking again. */
    val pause: Long
    fun close()
}

private fun near(a: Int, b: Int, by: Int) = abs(a - b) <= by

/**
 * The coloured ring of the ceiling lamp (Yeelight, "LAN Control"). Only commands that begin
 * with bg_ are ever sent, so the main light is never touched.
 */
class CeilingRing(private val host: () -> String, private val port: Int = PORT) : RoomLight {
    private var line: LineClient? = null
    private var asked = 0
    private var ids = 1

    private fun call(method: String, vararg p: Any): JSONArray {
        check(method == "get_prop" || method.startsWith("bg_"))
        for (turn in 0..1) {
            // the lamp counts 60 questions on a line, so the line is renewed before that
            val old = line
            if (asked >= 50 && old != null) { old.close(); line = null }
            try {
                val c = line ?: LineClient(host(), port, "id").also { n -> old?.let { n.said += it.said }; line = n; asked = 0 }
                asked++
                val a = c.ask(JSONObject().put("id", ids++).put("method", method).put("params", JSONArray(p.toList())))
                val e = a.optJSONObject("error") ?: return a.optJSONArray("result") ?: JSONArray()
                val why = e.optString("message")
                if (turn == 0 && "quota" in why) { c.close(); line = null; continue }
                throw Refused(why)
            } catch (e: Refused) {
                throw e
            } catch (e: IOException) {
                line?.close()
                line = null
                if (turn == 1) throw e
            }
        }
        throw IOException("no answer")
    }

    private class Refused(why: String) : IOException(why)

    override val pause get() = 700L
    override fun close() { line?.close(); line = null }

    override fun read(): JSONObject {
        val v = call("get_prop", *PROPS)
        if (v.length() != PROPS.size) throw IOException("get_prop")
        val p = PROPS.indices.associate { PROPS[it] to v.get(it).toString() }
        if (p["bg_power"].isNullOrEmpty()) throw IOException("no ring")
        val mode = p["bg_lmode"]
        val rgb = if (mode == "3") CoverColours.rgb((p["bg_hue"]?.toFloatOrNull() ?: 0f) % 360, (p["bg_sat"]?.toFloatOrNull() ?: 0f) / 100)
            else p["bg_rgb"]?.toIntOrNull() ?: 0xFFFFFF
        val o = JSONObject().put("on", p["bg_power"] == "on").put("bright", (p["bg_bright"]?.toIntOrNull() ?: 50).coerceIn(1, 100))
            .put("rgb", rgb)
        if (mode == "2") p["bg_ct"]?.toIntOrNull()?.takeIf { it > 0 }?.let { o.put("ct", it) }
        if (p["bg_flowing"] == "1") o.put("flow", p["bg_flow_params"].orEmpty())
        line?.said?.clear()
        return o
    }

    /** The whole movement in one command, which the lamp carries out by itself; two of them would make it jump. */
    override fun flow(stages: List<Stage>, dark: Boolean, stop: () -> Boolean) {
        sent.addLast(stages[0].let { "${it.ms.coerceAtLeast(50)},1,${it.glow.rgb},${it.glow.bright.coerceIn(1, 100)}" })
        if (dark) sent.addLast("50,1,${stages[0].glow.rgb},1")
        while (sent.size > 8) sent.removeFirst()
        fun text(l: List<Stage>) = l.joinToString(",") { "${it.ms.coerceAtLeast(50)},1,${it.glow.rgb},${it.glow.bright.coerceIn(1, 100)}" }
        if (!dark) {
            call("bg_start_cf", stages.size, 1, text(stages))
            return
        }
        // out of the dark: already in the right colour, and then up
        val all = listOf(Stage(Glow(stages[0].glow.rgb, 1), 50)) + stages
        try {
            call("bg_set_scene", "cf", all.size, 1, text(all))
        } catch (e: Refused) {
            call("bg_set_power", "on", "smooth", 300)
            call("bg_start_cf", all.size, 1, text(all))
        }
    }

    override fun off(saved: JSONObject, ms: Int) {
        call("bg_set_power", "off", "smooth", ms)
        Thread.sleep(ms + 200L)
    }

    /** After a glide the lamp goes on reporting its old colour until it is told plainly; nothing is seen. */
    override fun settle(g: Glow) { plain("bg_set_rgb", g.rgb, g.bright) }

    private fun plain(how: String, value: Int, bright: Int) {
        call(how, value, "sudden", 0)
        call("bg_set_bright", bright, "sudden", 0)
    }

    override fun restore(saved: JSONObject, ms: Int) {
        // it was dark: straight back to dark, without showing another colour on the way
        if (!saved.getBoolean("on")) return off(saved, ms)
        val bright = saved.getInt("bright")
        val flow = saved.optString("flow").split(",").map { it.trim() }
        if (flow.size >= 6 && flow.size % 4 == 2 && flow.all { it.toIntOrNull() != null }) {
            call("bg_start_cf", flow[0].toInt(), flow[1].toInt(), flow.drop(2).joinToString(","))
            return
        }
        val white = saved.has("ct")
        val value = saved.getInt(if (white) "ct" else "rgb")
        call("bg_start_cf", 1, 1, "$ms,${if (white) 2 else 1},$value,$bright")
        Thread.sleep(ms + 200L)
        plain(if (white) "bg_set_ct_abx" else "bg_set_rgb", value, bright)
    }

    override fun level(s: JSONObject) = if (s.getBoolean("on")) s.getInt("bright") else null

    /** the beginnings of the movements we gave lately: how the lamp names the one it is carrying out */
    private val sent = ArrayDeque<String>()

    private fun mine(flow: String) = flow.split(",").map { it.trim() }.drop(2).take(4).joinToString(",").let { it in sent }

    /** this lamp names its movements in the way we do, so a strange one can be told apart at once */
    private var speaks = false

    override fun strange(s: JSONObject, idle: Boolean): Boolean {
        if (!s.has("flow")) return false
        if (mine(s.getString("flow"))) { speaks = true; return false }
        return idle || speaks
    }

    override fun same(a: JSONObject, b: JSONObject) = listOf("on", "bright", "rgb", "ct").all { a.opt(it) == b.opt(it) }

    override fun ours(s: JSONObject, recent: Collection<Glow>, idle: Boolean): Boolean {
        // we never turn it off and never make it white
        if (!s.getBoolean("on") || s.has("ct")) return false
        if (strange(s, idle)) return false
        // one of our own movements, though it may have begun late
        if (s.has("flow") && mine(s.getString("flow"))) return true
        val rgb = s.getInt("rgb")
        return recent.any { g -> near(s.getInt("bright"), g.bright, 8) && intArrayOf(16, 8, 0).all { near(rgb shr it and 255, g.rgb shr it and 255, 26) } }
    }

    companion object {
        const val PORT = 55443
        private val PROPS = arrayOf("bg_power", "bg_lmode", "bg_hue", "bg_sat", "bg_rgb", "bg_ct", "bg_bright", "bg_flowing", "bg_flow_params")

        fun probe(host: String, port: Int = PORT): Found? = runCatching {
            LineClient(host, port, "id", 800).use { c ->
                val r = c.ask(JSONObject().put("id", 1).put("method", "get_prop").put("params", JSONArray(listOf("bg_power"))))
                // only lamps with a coloured ring answer this one
                if (r.optJSONArray("result")?.optString(0).isNullOrEmpty()) null else Found(true, host, "")
            }
        }.getOrNull()
    }
}

/**
 * The LED behind the TV (CozyLife). Attributes: 1 power, 2 mode, 3 warmth, 4 brightness 0-1000,
 * 5 hue 0-360, 6 saturation 0-1000, 7 and 8 the moving scene.
 */
class TvStrip(private val host: () -> String, private val port: Int = PORT) : RoomLight {
    private var line: LineClient? = null
    private var serial = 0L

    private fun call(cmd: Int, msg: JSONObject): JSONObject {
        for (turn in 0..1) {
            try {
                val c = line ?: LineClient(host(), port, "sn").also { line = it }
                serial = max(serial + 1, System.currentTimeMillis())
                val a = c.ask(JSONObject().put("cmd", cmd).put("pv", 0).put("sn", serial.toString()).put("msg", msg))
                c.said.clear()
                if (a.optInt("res") != 0) throw IOException("refused ${a.optInt("res")}")
                return a.optJSONObject("msg") ?: JSONObject()
            } catch (e: IOException) {
                line?.close()
                line = null
                if (turn == 1) throw e
            }
        }
        throw IOException("no answer")
    }

    /** It tells of the way between two colours too, so after a doubt the way is waited for. */
    override val pause get() = FADE + 200L
    override fun close() { line?.close(); line = null }

    private fun set(d: JSONObject) {
        call(3, JSONObject().put("attr", JSONArray(d.keys().asSequence().map { it.toInt() }.sorted().toList())).put("data", d))
    }

    override fun read(): JSONObject =
        call(2, JSONObject().put("attr", JSONArray(listOf(0)))).optJSONObject("data")?.takeIf { it.has("1") } ?: throw IOException("no data")

    private fun JSONObject.coloured() = optInt("5", 65535) <= 360 && optInt("6", 65535) <= 1000
    private fun JSONObject.on() = optInt("1") > 0

    private fun colour(rgb: Int, bright: Int): JSONObject {
        val (h, s, _) = CoverColours.hsv(rgb)
        return JSONObject().put("1", 1).put("2", 0).put("4", bright * 10).put("5", h.roundToInt() % 360).put("6", (s * 1000).roundToInt())
    }

    /**
     * The strip changes softly by itself, always in about [FADE]. Told something new before
     * that is over, it only gets restless. So it hears where to go and is then left alone; a
     * longer way has one stop in the middle.
     */
    override fun flow(stages: List<Stage>, dark: Boolean, stop: () -> Boolean) {
        val last = stages.last().glow
        if (stages.sumOf { it.ms } >= FADE * 2 && !dark) {
            from?.let { f ->
                val half = Glow(CoverColours.mix(f.rgb, last.rgb, 0.5f), (f.bright + last.bright) / 2)
                set(colour(half.rgb, half.bright))
                from = half
                val until = System.nanoTime() + (FADE - 150) * 1_000_000L
                while (System.nanoTime() < until) { if (stop()) return; Thread.sleep(50) }
            }
        }
        from = last
        set(colour(last.rgb, last.bright))
    }

    private var from: Glow? = null

    /** What was there: a colour, plain white, or a moving scene. */
    private fun look(saved: JSONObject) = JSONObject().apply {
        val keys = when {
            saved.optInt("2") > 0 -> listOf("2", "4", "7", "8")
            saved.coloured() -> listOf("2", "4", "5", "6")
            else -> listOf("2", "3", "4")
        }
        for (k in keys) if (saved.has(k)) put(k, saved.get(k))
    }

    override fun off(saved: JSONObject, ms: Int) {
        from = null
        // dark, and in the same breath its old colour for the next time
        set(look(saved).put("1", 0))
        Thread.sleep(FADE.toLong())
    }

    override fun restore(saved: JSONObject, ms: Int) {
        if (!saved.on()) return off(saved, ms)
        from = null
        set(look(saved).put("1", saved.get("1")))
        Thread.sleep(FADE.toLong())
    }

    override fun level(s: JSONObject) = if (s.on()) (s.optInt("4", 500) / 10).coerceIn(1, 100) else null

    override fun same(a: JSONObject, b: JSONObject) = listOf("1", "2", "3", "4", "5", "6").all { a.opt(it)?.toString() == b.opt(it)?.toString() }

    override fun ours(s: JSONObject, recent: Collection<Glow>, idle: Boolean) = s.on() && s.optInt("2") == 0 && s.coloured() && recent.any { g ->
        val want = colour(g.rgb, g.bright)
        near(s.optInt("4"), want.getInt("4"), 80) && near(s.getInt("6"), want.getInt("6"), 120) &&
            (want.getInt("6") < 150 || abs(s.getInt("5") - want.getInt("5")).let { min(it, 360 - it) <= 12 })
    }

    companion object {
        const val PORT = 5555
        /** measured: how long the strip takes from one colour to the next */
        const val FADE = 1600

        fun probe(host: String, port: Int = PORT): Found? = runCatching {
            LineClient(host, port, "sn", 800).use { c ->
                val m = c.ask(JSONObject().put("cmd", 0).put("pv", 0).put("sn", System.currentTimeMillis().toString()).put("msg", JSONObject()))
                    .optJSONObject("msg") ?: return null
                val did = m.optString("did")
                // dtp 00 is a plug or a switch, not a light
                if (did.isEmpty() || m.optString("dtp") == "00") null else Found(false, host, did)
            }
        }.getOrNull()
    }
}

/** A light found on the home network. */
data class Found(val ceiling: Boolean, val host: String, val id: String)
