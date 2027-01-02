package com.ozan.lyricstv

import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** An imitation light on this computer, speaking one JSON object per line. */
private class Fake(val answer: (JSONObject) -> List<JSONObject>) {
    val heard: MutableList<JSONObject> = Collections.synchronizedList(mutableListOf())
    private val server = ServerSocket(0)
    val port get() = server.localPort
    init { thread(isDaemon = true) { runCatching { while (true) { val s = server.accept(); thread(isDaemon = true) { runCatching { serve(s) } } } } } }
    private fun serve(s: Socket) = s.use {
        val input = s.getInputStream().bufferedReader()
        while (true) {
            val o = JSONObject(input.readLine() ?: return)
            heard += o
            for (a in synchronized(this) { answer(o) }) s.getOutputStream().write((a.toString() + "\r\n").toByteArray())
        }
    }
    fun close() = server.close()
}

class LightsTest {
    private val lamp = java.util.concurrent.ConcurrentHashMap(mapOf("main_power" to "on", "bg_power" to "on", "bg_lmode" to "1",
        "bg_rgb" to "255", "bg_ct" to "4000", "bg_hue" to "0", "bg_sat" to "0", "bg_bright" to "35", "bg_flowing" to "0", "bg_flow_params" to ""))
    private val led = java.util.concurrent.ConcurrentHashMap<String, Any>(mapOf("1" to 0, "2" to 0, "3" to 1000, "4" to 800, "5" to 120, "6" to 900))

    private fun flow(expr: String) {
        val v = expr.split(",").map { it.toInt() }
        assertEquals(0, v.size % 4)
        val last = v.takeLast(4)
        assertTrue(last[3] in 1..100)
        // like the real lamp: after a flow it shows one thing and goes on reporting another
        shown = last[2] to last[3]
    }

    @Volatile private var shown = 0 to 0

    private fun plain(o: JSONObject): Boolean {
        val p = o.getJSONArray("params")
        when (o.getString("method")) {
            "bg_start_cf" -> flow(p.getString(2))
            "bg_set_rgb" -> { lamp["bg_lmode"] = "1"; lamp["bg_rgb"] = p.get(0).toString(); shown = p.getInt(0) to shown.second }
            "bg_set_ct_abx" -> { lamp["bg_lmode"] = "2"; lamp["bg_ct"] = p.get(0).toString() }
            "bg_set_bright" -> { lamp["bg_bright"] = p.get(0).toString(); shown = shown.first to p.getInt(0) }
            else -> return false
        }
        return true
    }

    private val yee = Fake { o ->
        val p = o.getJSONArray("params")
        var r: Any = JSONArray(listOf("ok"))
        when (o.getString("method")) {
            "get_prop" -> r = JSONArray((0 until p.length()).map { lamp[p.getString(it)] ?: "" })
            "bg_set_scene" -> { lamp["bg_power"] = "on"; flow(p.getString(3)) }
            "bg_set_power" -> lamp["bg_power"] = p.getString(0)
            else -> if (!plain(o)) throw AssertionError(o.toString())
        }
        listOf(JSONObject("""{"method":"props","params":{"bg_flowing":"1"}}"""), JSONObject().put("id", o.get("id")).put("result", r))
    }
    private val cozy = Fake { o ->
        val msg = o.getJSONObject("msg")
        val r = when (o.getInt("cmd")) {
            0 -> JSONObject().put("did", "629168597cb94c4c1d8f").put("dtp", "01")
            2 -> JSONObject().put("data", JSONObject(led.toMap()))
            else -> { val d = msg.getJSONObject("data"); assertEquals(d.length(), msg.getJSONArray("attr").length()); for (k in d.keys()) led[k] = d.get(k); msg }
        }
        listOf(JSONObject("""{"cmd":10,"pv":0,"sn":"1","msg":{}}"""), JSONObject().put("cmd", o.get("cmd")).put("sn", o.get("sn")).put("msg", r).put("res", 0))
    }

    @After fun off() { yee.close(); cozy.close() }

    private val ring = CeilingRing({ "127.0.0.1" }, yee.port)
    private val strip = TvStrip({ "127.0.0.1" }, cozy.port)

    private fun wait(what: String, ok: () -> Boolean) {
        repeat(300) { if (ok()) return; Thread.sleep(20) }
        throw AssertionError("never: $what; lamp $lamp led $led")
    }

    private fun cover(vararg parts: Pair<Int, Int>) = IntArray(2304).also { a -> var i = 0; for ((c, n) in parts) repeat(n) { a[i++] = c }; while (i < a.size) a[i++] = 0x101010 }

    private fun hue(c: Int) = CoverColours.hsv(c)[0]

    @Test fun coloursOfACover() {
        val (a, b) = CoverColours.pick(cover(0xD04020 to 900, 0x2050C0 to 400, 0xEEEEEE to 500))!!
        assertEquals(11.0, hue(a).toDouble(), 8.0)
        assertEquals(222.0, hue(b).toDouble(), 8.0)
        assertNull(CoverColours.pick(cover(0x808080 to 1200, 0xD0D0D0 to 900, 0xFF0000 to 40)))
        val (c, d) = CoverColours.pick(cover(0x30A050 to 1500))!!
        assertEquals(hue(c).toDouble(), hue(d).toDouble(), 3.0)
        assertNotEquals(c, d)
        for (rgb in intArrayOf(0xFF0000, 0x00FF7F, 0x8000FF)) { val (h, s, _) = CoverColours.hsv(rgb); assertEquals(rgb, CoverColours.rgb(h, s)) }
    }

    @Test fun lampsAreFound() {
        assertTrue(CeilingRing.probe("127.0.0.1", yee.port)!!.ceiling)
        assertEquals("629168597cb94c4c1d8f", TvStrip.probe("127.0.0.1", cozy.port)!!.id)
        assertNull(CeilingRing.probe("127.0.0.1", 9))
    }

    private fun to(rgb: Int, part: Float = 1f, ms: Int = 200): (Int) -> List<Stage> = { listOf(Stage(Glow(rgb, (it * part).toInt()), ms)) }
    private val song = intArrayOf(0xFF4000, 0x0040FF, 0x00FF40)
    private var saved: String? = null
    private var hands = 0
    private fun onRing() = LightKeeper("ring", ring, { saved }, { saved = it }, glideMs = 100, hand = { hands++ })
    private fun reported(c: Int) = lamp["bg_rgb"] == "$c"

    @Test fun roomFollowsTheMusicAndComesBack() {
        var other: String? = null
        val a = onRing()
        val b = LightKeeper("strip", strip, { other }, { other = it }, glideMs = 100)
        a.move(1, song, moves = to(0xFF4000)); b.move(1, song, moves = to(0x0040FF))
        wait("ring") { reported(0xFF4000) }
        wait("strip") { led["1"] == 1 && led["4"] == 500 && led["5"] == 225 }
        // as bright as it was before, colour and brightness in one command
        assertEquals("35", lamp["bg_bright"])
        assertEquals(1, yee.heard.count { it.getString("method") == "bg_start_cf" })
        // the strip is told once and then left alone to glide
        assertEquals(1, cozy.heard.count { it.getInt("cmd") == 3 })
        for (i in 1..3) {
            Thread.sleep(700)
            a.move(1, moves = to(song[i % 3], if (i % 2 == 0) 1f else 0.5f)); b.move(1, moves = to(song[(i + 1) % 3], if (i % 2 == 0) 0.5f else 1f))
            wait("way $i") { shown.first == song[i % 3] }
        }
        Thread.sleep(600)
        assertEquals(0, hands)
        a.end(); b.end()
        wait("ring back") { reported(255) && lamp["bg_bright"] == "35" && saved == null }
        wait("strip back") { led["1"] == 0 && led["5"] == 120 && led["6"] == 900 && led["4"] == 800 && other == null }
        assertTrue(yee.heard.all { it.getString("method").let { m -> m == "get_prop" || m.startsWith("bg_") } })
        assertEquals("on", lamp["main_power"])
        a.close(); b.close()
    }

    /** The lamp app glides first and says it plainly afterwards. Whatever it chose has to stay. */
    @Test fun theLampAppIsTheMaster() {
        val a = onRing()
        a.move(1, song, moves = to(0xFF4000))
        wait("first") { reported(0xFF4000) }
        Thread.sleep(500)
        plain(JSONObject("""{"method":"bg_set_rgb","params":[16777215,"sudden",0]}"""))
        plain(JSONObject("""{"method":"bg_set_bright","params":[80,"sudden",0]}"""))
        a.move(1, moves = to(0x0040FF))
        wait("let go") { saved == null && hands == 1 }
        a.move(1, moves = to(0x00FF40))
        a.end()
        Thread.sleep(600)
        assertTrue(reported(0xFFFFFF))
        assertEquals(0xFFFFFF to 80, shown)
        // called back, it joins again, and the chosen light is what comes back at the end
        a.move(2, song, moves = to(0x0040FF))
        wait("again") { reported(0x0040FF) }
        a.end()
        wait("back") { reported(0xFFFFFF) && lamp["bg_bright"] == "80" && saved == null }
        a.close()
    }

    /**
     * The message "the lights are yours" came although nobody had touched them: the lamp went on
     * reporting a colour from the beginning of the song, and the strip was stopped halfway.
     */
    @Test fun nobodyTouchedAnything() {
        val a = LightKeeper("ring", ring, { null }, { }, glideMs = 100, hand = { hands++ }, keepMs = 300)
        a.move(1, song, moves = to(0xFF4000))
        wait("first") { reported(0xFF4000) }
        for (i in 1..5) {
            Thread.sleep(500)
            a.move(1, moves = to(song[i % 3], 0.6f))
            wait("way $i") { shown.first == song[i % 3] }
            // it still tells of the first colour
            assertTrue(reported(0xFF4000))
        }
        led["1"] = 1
        val b = LightKeeper("strip", strip, { null }, { }, glideMs = 100, hand = { hands++ })
        b.move(1, song, moves = to(0xFF4000))
        wait("strip") { led["5"] == 15 }
        b.move(1, moves = to(0x0040FF, ms = 4000))
        Thread.sleep(700)
        // cut off in the middle, and once more, and one look at it on its way
        b.move(1, moves = to(0x00FF40, ms = 4000))
        Thread.sleep(700)
        led["5"] = 77; led["6"] = 400
        b.move(1, moves = to(0xFF4000))
        Thread.sleep(600)
        led["5"] = 135; led["6"] = 1000
        wait("goes on") { led["5"] == 15 }
        assertEquals(0, hands)
        a.close(); b.close()
    }

    @Test fun turningTheLightOffIsObeyed() {
        val a = onRing()
        a.move(1, song, moves = to(0xFF4000))
        wait("first") { reported(0xFF4000) }
        Thread.sleep(500)
        lamp["bg_power"] = "off"
        a.move(1, moves = to(0x0040FF))
        wait("let go") { hands == 1 }
        a.end()
        Thread.sleep(300)
        assertEquals("off", lamp["bg_power"])
        // the strip as well
        led["1"] = 1
        var gone = 0
        val b = LightKeeper("strip", strip, { null }, { }, glideMs = 100, hand = { gone++ })
        b.move(1, song, moves = to(0x0040FF))
        wait("strip") { led["5"] == 225 }
        Thread.sleep(400)
        led["5"] = 30; led["6"] = 500
        b.move(1, moves = to(0xFF4000))
        wait("strip let go") { gone == 1 }
        assertEquals(30, led["5"])
        a.close(); b.close()
    }

    @Test fun aRestartInTheMiddleStillBringsTheLightBack() {
        val a = onRing()
        a.move(1, song, moves = to(0xFF4000))
        wait("painted") { reported(0xFF4000) }
        Thread.sleep(300)
        a.close()
        val b = onRing()
        wait("back") { reported(255) && saved == null }
        b.close()
    }

    @Test fun theEndIsAsChosen() {
        lamp["bg_power"] = "off"
        led["1"] = 1
        val a = onRing()
        val b = LightKeeper("strip", strip, { null }, { }, glideMs = 100)
        a.move(1, song, moves = to(0xFF4000)); b.move(1, song, moves = to(0x0040FF))
        wait("on") { lamp["bg_power"] == "on" && reported(0xFF4000) && lamp["bg_bright"] == "50" && led["5"] == 225 }
        Thread.sleep(500)
        a.end(); b.end(End.OFF)
        wait("off") { lamp["bg_power"] == "off" && saved == null }
        wait("strip dark, its old colour kept") { led["1"] == 0 && led["5"] == 120 && led["4"] == 800 }
        b.close()
        a.close()
    }

    @Test fun aDeadLightHoldsNothingUp() {
        var sought = 0
        val a = LightKeeper("dead", CeilingRing({ "127.0.0.1" }, 9), { null }, { }, { sought++ }, glideMs = 100, retryMs = 50)
        val t = System.nanoTime()
        repeat(50) { i -> a.move(1, song, moves = to(i)) }
        assertTrue((System.nanoTime() - t) / 1e6 < 200)
        wait("looked for it") { sought > 0 }
        a.close()
    }

    /** Soft ways, never dark, no flashing, the two lights never alike for long, and always new colours. */
    @Test fun theDanceIsSoftAndNeverStandsStill() {
        val shades = CoverColours.shades(intArrayOf(0xFF4000, 0x0040FF))
        assertEquals(6, shades.size)
        for (how in Rhythm.entries) for (bpm in intArrayOf(0, 62, 90, 128, 175)) {
            val period = if (bpm == 0) 0f else 60_000f / bpm
            val many = if (bpm == 0) 0 else Dance.beats(how, period)
            val seen = HashSet<Int>()
            for (turn in 1..48) {
                val was = Dance.place(turn - 1, shades, how, 0.7f)
                val now = Dance.place(turn, shades, how, 0.7f)
                seen += now.first.rgb
                val l = Dance.sway(was.first, now.first, 50, false, how, period, many)
                assertTrue(l.all { it.glow.bright >= 8 && it.ms >= 50 })
                val whole = l.sumOf { it.ms }
                assertTrue("$how $bpm $whole", whole >= 750)
                if (many > 0 && how != Rhythm.CALM) assertTrue("$how $bpm: busy to the end", whole <= many * period)
                // ups and downs in a second
                assertTrue(l.size / 2f / (whole / 1000f) < 3f || l.size < 3)
                for (i in 1 until l.size) assertTrue(abs(l[i].glow.bright - l[i - 1].glow.bright) <= 34)
            }
            assertEquals(6, seen.size)
        }
    }

    @Test fun switchesStayReadable() {
        for (c in intArrayOf(0x101010, 0x200030, 0x0000FF, 0x600000, 0x808080, 0xFFFFFF, 0xFFFF00)) {
            val v = CoverColours.readable(c)
            val l = listOf(16 to 0.2126, 8 to 0.7152, 0 to 0.0722).sumOf { (s, k) -> k * Math.pow((v shr s and 255) / 255.0, 2.2) }
            assertTrue("$c $l", l in 0.22..0.6)
        }
    }
}

class PlaylistTest {
    @Test fun theRightQualityIsTaken() {
        val m = """#EXTM3U
#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=900000,BANDWIDTH=1000000,CODECS="avc1.64001f",RESOLUTION=486x486,FRAME-RATE=29.970
small.m3u8
#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=900000,BANDWIDTH=1000000,CODECS="hvc1.2.4.L90",RESOLUTION=600x600
hevc.m3u8
#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=900000,BANDWIDTH=3000000,CODECS="avc1.64001f",RESOLUTION=768x768
better.m3u8
#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=900000,BANDWIDTH=9000000,CODECS="avc1.64001f",RESOLUTION=2160x2160
huge.m3u8"""
        val c = Playlist.choose(m, "https://a.apple.com/x/y/all.m3u8", 540)!!
        assertEquals("https://a.apple.com/x/y/better.m3u8", c.url)
        assertEquals(486, Playlist.choose(m, "https://a.apple.com/x/y/all.m3u8", 400)!!.side)
        val one = "#EXTM3U\n#EXT-X-MAP:URI=\"f.mp4\",BYTERANGE=\"900@0\"\n#EXTINF:3,\n#EXT-X-BYTERANGE:5@900\nf.mp4\n#EXTINF:3,\nf.mp4\n"
        assertEquals(listOf("https://a.apple.com/x/f.mp4"), Playlist.pieces(one, "https://a.apple.com/x/q.m3u8"))
    }
}
