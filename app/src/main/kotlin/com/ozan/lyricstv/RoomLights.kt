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

    /** Sends and waits for the answer with the same number; what the lamp says in between is skipped. */
    fun ask(o: JSONObject): JSONObject {
        socket.getOutputStream().apply { write((o.toString() + "\r\n").toByteArray()); flush() }
        val id = o.get(idKey).toString()
        val until = System.nanoTime() + 3_000_000_000
        while (System.nanoTime() < until) {
            val line = input.readLine() ?: throw IOException("closed")
            val a = runCatching { JSONObject(line) }.getOrNull() ?: continue
            if (a.opt(idKey)?.toString() == id) return a
        }
        throw IOException("no answer")
    }

    /** our own address, as the lamp sees it */
    val here: String get() = socket.localAddress.hostAddress!!

    override fun close() { runCatching { socket.close() } }
}

/** What one light can do for [LightKeeper]. Every call may throw IOException. */
interface RoomLight {
    /** Everything needed to bring the light back to how it is now. */
    fun read(): JSONObject
    /** Glides to the colour over [ms]; [now] is the state it starts from. Stops early when [stop] says so. */
    fun paint(now: JSONObject, to: Glow, ms: Int, stop: () -> Boolean)
    fun restore(saved: JSONObject, ms: Int)
    /** Fades into darkness; turned on again, it has the strength of [saved]. */
    fun off(saved: JSONObject, ms: Int)
    /** How bright the light was, or null if it was off. */
    fun level(s: JSONObject): Int?
    fun shows(s: JSONObject, g: Glow): Boolean
    fun alike(a: JSONObject, b: JSONObject): Boolean
    /** Says the same values once more in plain words, so that the light also reports them. */
    fun settle(g: Glow) {}

    // --- following the beat ---
    /** How the light is now, if it is time to look again. */
    fun peek(): JSONObject?
    /** Still on, and in the colour we gave it? The brightness moves all the time and does not count. */
    fun keeps(s: JSONObject, rgb: Int): Boolean
    /** One beat: to another colour when [change], otherwise up to [high] and softly down to [low] in [ms]. */
    fun beat(rgb: Int, high: Int, low: Int, ms: Int, change: Boolean, stop: () -> Boolean)
    /** The beat is over; ordinary commands follow. */
    fun calm()
}

private fun near(a: Int, b: Int, by: Int) = abs(a - b) <= by

/**
 * The coloured ring of the ceiling lamp (Yeelight, "LAN Control"). Only commands that begin
 * with bg_ are ever sent, so the main light is never touched.
 */
class CeilingRing(private val host: () -> String, private val port: Int = PORT) : RoomLight {
    private fun <T> talk(f: (LineClient) -> T): T = LineClient(host(), port, "id").use(f)

    private fun LineClient.call(method: String, vararg p: Any): JSONArray {
        check(method == "get_prop" || method == "set_music" || method.startsWith("bg_"))
        val a = ask(JSONObject().put("id", ids++).put("method", method).put("params", JSONArray(p.toList())))
        a.optJSONObject("error")?.let { throw IOException(it.optString("message")) }
        return a.optJSONArray("result") ?: JSONArray()
    }

    private var ids = 1

    override fun read(): JSONObject = talk { look(it) }

    private fun look(c: LineClient): JSONObject {
        val v = c.call("get_prop", *PROPS)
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
        return o
    }

    override fun paint(now: JSONObject, to: Glow, ms: Int, stop: () -> Boolean) = talk { c ->
        val step = "$ms,1,${to.rgb},${to.bright}"
        if (now.getBoolean("on")) {
            // colour and brightness in one command; two of them make the light jump
            c.call("bg_start_cf", 1, 1, step)
        } else {
            // out of the dark: already in the right colour, and then up
            val rise = "50,1,${to.rgb},1,$step"
            try {
                c.call("bg_set_scene", "cf", 2, 1, rise)
            } catch (e: IOException) {
                c.call("bg_set_power", "on", "smooth", 300)
                c.call("bg_start_cf", 2, 1, rise)
            }
        }
        Unit
    }

    override fun off(saved: JSONObject, ms: Int) {
        talk { c -> c.call("bg_set_power", "off", "smooth", ms) }
        Thread.sleep(ms + 200L)
    }

    /** After a glide the lamp goes on reporting its old colour until it is told plainly; nothing is seen. */
    override fun settle(g: Glow) { plain("bg_set_rgb", g.rgb, g.bright) }

    private fun plain(how: String, value: Int, bright: Int) {
        talk { c ->
            c.call(how, value, "sudden", 0)
            c.call("bg_set_bright", bright, "sudden", 0)
        }
    }

    // --- the beat ---

    private var live: Socket? = null
    private var liveFailed = 0L
    private var side: LineClient? = null
    private var asked = 0
    private var peeked = 0L
    private var slowAt = 0L

    private fun clock() = System.nanoTime() / 1_000_000

    /** An ordinary connection beside the fast one. The lamp counts 60 questions on each, so it is renewed. */
    private fun side(): LineClient {
        side?.let { if (asked < 50) { asked++; return it }; it.close() }
        asked = 1
        return LineClient(host(), port, "id").also { side = it }
    }

    /**
     * "Music mode": the lamp calls us back, and on that line it takes commands without a limit.
     * Null if it will not; then the beat is followed at the ordinary pace.
     */
    private fun live(): Socket? {
        live?.let { return it }
        if (liveFailed != 0L && clock() - liveFailed < 60_000) return null
        return try {
            java.net.ServerSocket(0, 1).use { door ->
                door.soTimeout = 2000
                val c = side()
                c.call("set_music", 1, c.here, door.localPort)
                door.accept().also { it.tcpNoDelay = true; live = it }
            }
        } catch (e: IOException) {
            liveFailed = clock()
            null
        }
    }

    override fun peek(): JSONObject? {
        if (clock() - peeked < 1100) return null
        peeked = clock()
        return look(side())
    }

    override fun keeps(s: JSONObject, rgb: Int) = s.getBoolean("on") && (s.has("flow") || !s.has("ct") && close(s.getInt("rgb"), rgb))

    override fun beat(rgb: Int, high: Int, low: Int, ms: Int, change: Boolean, stop: () -> Boolean) {
        val fast = live()
        if (fast == null) {
            // about one command in a second is all it takes
            if (!change && clock() - slowAt < 2200 || clock() - slowAt < 1100) return
            slowAt = clock()
            side().call("bg_set_rgb", rgb, "smooth", 500)
            return
        }
        val o = JSONObject().put("id", ids++)
        // a colour goes in plain words, a pulse as one command that rises and falls; never off
        if (change) o.put("method", "bg_set_rgb").put("params", JSONArray(listOf(rgb, "smooth", 260)))
        else o.put("method", "bg_start_cf").put("params", JSONArray(listOf(2, 1, "${(ms / 4).coerceAtLeast(60)},1,$rgb,$high,${ms * 3 / 4},1,$rgb,$low")))
        fast.getOutputStream().apply { write((o.toString() + "\r\n").toByteArray()); flush() }
    }

    override fun calm() {
        if (live != null) {
            runCatching { side().call("set_music", 0) }
            runCatching { live?.close() }
            live = null
        }
        side?.close()
        side = null
    }

    override fun restore(saved: JSONObject, ms: Int) {
        // it was dark: straight back to dark, without showing another colour on the way
        if (!saved.getBoolean("on")) return off(saved, ms)
        val bright = saved.getInt("bright")
        val flow = saved.optString("flow").split(",").map { it.trim() }
        if (flow.size >= 6 && flow.size % 4 == 2 && flow.all { it.toIntOrNull() != null }) {
            talk { c -> c.call("bg_start_cf", flow[0].toInt(), flow[1].toInt(), flow.drop(2).joinToString(",")) }
            return
        }
        val white = saved.has("ct")
        val value = saved.getInt(if (white) "ct" else "rgb")
        talk { c -> c.call("bg_start_cf", 1, 1, "$ms,${if (white) 2 else 1},$value,$bright") }
        Thread.sleep(ms + 200L)
        plain(if (white) "bg_set_ct_abx" else "bg_set_rgb", value, bright)
    }

    override fun level(s: JSONObject) = if (s.getBoolean("on")) s.getInt("bright") else null

    private fun close(a: Int, b: Int) = intArrayOf(16, 8, 0).all { near(a shr it and 255, b shr it and 255, 14) }

    override fun shows(s: JSONObject, g: Glow) =
        s.getBoolean("on") && !s.has("flow") && !s.has("ct") && near(s.getInt("bright"), g.bright, 3) && close(s.getInt("rgb"), g.rgb)

    override fun alike(a: JSONObject, b: JSONObject) = a.getBoolean("on") == b.getBoolean("on") &&
        a.has("flow") == b.has("flow") && (!a.getBoolean("on") || near(a.getInt("bright"), b.getInt("bright"), 3) &&
        near(a.optInt("ct"), b.optInt("ct"), 100) && (a.has("ct") || close(a.getInt("rgb"), b.getInt("rgb"))))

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
    private fun <T> talk(f: (LineClient) -> T): T = LineClient(host(), port, "sn").use(f)

    private fun LineClient.call(cmd: Int, msg: JSONObject): JSONObject {
        serial = max(serial + 1, System.currentTimeMillis())
        val a = ask(JSONObject().put("cmd", cmd).put("pv", 0).put("sn", serial.toString()).put("msg", msg))
        if (a.optInt("res") != 0) throw IOException("refused ${a.optInt("res")}")
        return a.optJSONObject("msg") ?: JSONObject()
    }

    private var serial = 0L

    private fun LineClient.set(d: JSONObject) {
        call(3, JSONObject().put("attr", JSONArray(d.keys().asSequence().map { it.toInt() }.sorted().toList())).put("data", d))
    }

    override fun read(): JSONObject = talk { c ->
        c.call(2, JSONObject().put("attr", JSONArray(listOf(0)))).optJSONObject("data")?.takeIf { it.has("1") } ?: throw IOException("no data")
    }

    private fun JSONObject.coloured() = optInt("5", 65535) <= 360 && optInt("6", 65535) <= 1000
    private fun JSONObject.on() = optInt("1") > 0

    private fun colour(rgb: Int, bright: Int): JSONObject {
        val (h, s, _) = CoverColours.hsv(rgb)
        return JSONObject().put("1", 1).put("2", 0).put("4", bright * 10).put("5", h.roundToInt() % 360).put("6", (s * 1000).roundToInt())
    }

    override fun paint(now: JSONObject, to: Glow, ms: Int, stop: () -> Boolean) = talk { c ->
        // it has no slow change of its own, so it is led there in small steps
        val lit = now.on()
        val from = when {
            !lit -> to.rgb
            now.coloured() && now.optInt("2") == 0 -> CoverColours.rgb(now.getInt("5") % 360f, now.getInt("6") / 1000f)
            else -> 0xFFD0A0
        }
        val low = if (lit) (now.optInt("4", 500) / 10f).coerceIn(1f, 100f) else 1f
        val begin = System.nanoTime()
        val steps = (ms / 250).coerceAtLeast(1)
        for (i in 1..steps) {
            val t = i / steps.toFloat()
            val k = t * t * (3 - 2 * t)
            c.set(if (i == steps) colour(to.rgb, to.bright) else colour(CoverColours.mix(from, to.rgb, k), (low + (to.bright - low) * k).roundToInt().coerceIn(1, 100)))
            if (i < steps) {
                if (stop()) return@talk
                val left = ms.toLong() * i / steps - (System.nanoTime() - begin) / 1_000_000
                if (left > 0) Thread.sleep(left)
            }
        }
    }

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
        val now = read()
        if (!now.on()) return
        if (now.coloured() && now.optInt("2") == 0)
            paint(now, Glow(CoverColours.rgb(now.getInt("5") % 360f, now.getInt("6") / 1000f), 1), ms) { false }
        // dark, and in the same breath its old colour for the next time
        talk { c -> c.set(look(saved).put("1", 0)) }
    }

    override fun restore(saved: JSONObject, ms: Int) {
        if (!saved.on()) return off(saved, ms)
        if (saved.coloured() && saved.optInt("2") == 0) {
            val rgb = CoverColours.rgb(saved.getInt("5") % 360f, saved.getInt("6") / 1000f)
            paint(read(), Glow(rgb, (saved.optInt("4", 500) / 10).coerceIn(1, 100)), ms) { false }
        }
        talk { c -> c.set(look(saved).put("1", saved.get("1"))) }
    }

    override fun level(s: JSONObject) = if (s.on()) (s.optInt("4", 500) / 10).coerceIn(1, 100) else null

    // --- the beat ---

    private var side: LineClient? = null
    private fun side() = side ?: LineClient(host(), port, "sn").also { side = it }

    /** It has no limit on questions, so it is asked before every step. */
    override fun peek(): JSONObject? =
        side().call(2, JSONObject().put("attr", JSONArray(listOf(0)))).optJSONObject("data")?.takeIf { it.has("1") }

    override fun keeps(s: JSONObject, rgb: Int): Boolean {
        val want = colour(rgb, 50)
        return s.on() && s.optInt("2") == 0 && s.coloured() && near(s.getInt("6"), want.getInt("6"), 60) &&
            (want.getInt("6") < 60 || hue(s.getInt("5"), want.getInt("5")))
    }

    override fun beat(rgb: Int, high: Int, low: Int, ms: Int, change: Boolean, stop: () -> Boolean) {
        val c = side()
        c.set(colour(rgb, high))
        if (low == high) return
        Thread.sleep((ms * 2 / 5).toLong().coerceIn(60, 220))
        if (!stop()) c.set(colour(rgb, low))
    }

    override fun calm() { side?.close(); side = null }

    private fun hue(a: Int, b: Int) = abs(a - b).let { min(it, 360 - it) <= 5 }

    override fun shows(s: JSONObject, g: Glow) = alike(s, colour(g.rgb, g.bright))

    override fun alike(a: JSONObject, b: JSONObject) = a.on() == b.on() && (!a.on() ||
        a.optInt("2") == b.optInt("2") && near(a.optInt("4"), b.optInt("4"), 30) && a.coloured() == b.coloured() &&
        (!a.coloured() || near(a.getInt("6"), b.getInt("6"), 40) && (a.getInt("6") < 60 || hue(a.getInt("5"), b.getInt("5")))))

    companion object {
        const val PORT = 5555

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
