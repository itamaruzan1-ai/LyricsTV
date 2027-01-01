package com.ozan.lyricstv

import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread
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
        lamp["bg_bright"] = last[3].toString()
        if (last[1] == 2) { lamp["bg_lmode"] = "2"; lamp["bg_ct"] = last[2].toString() } else { lamp["bg_lmode"] = "1"; lamp["bg_rgb"] = last[2].toString() }
    }

    private val yee = Fake { o ->
        val p = o.getJSONArray("params")
        var r: Any = JSONArray(listOf("ok"))
        when (o.getString("method")) {
            "get_prop" -> r = JSONArray((0 until p.length()).map { lamp[p.getString(it)] ?: "" })
            "bg_start_cf" -> flow(p.getString(2))
            "bg_set_scene" -> { lamp["bg_power"] = "on"; flow(p.getString(3)) }
            "bg_set_power" -> lamp["bg_power"] = p.getString(0)
            else -> throw AssertionError(o.toString())
        }
        listOf(JSONObject("""{"method":"props","params":{"x":"1"}}"""), JSONObject().put("id", o.get("id")).put("result", r))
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

    @Test fun roomFollowsTheMusicAndComesBack() {
        var savedA: String? = null
        var savedB: String? = null
        val a = LightKeeper("ring", ring, { savedA }, { savedA = it }, glideMs = 300)
        val b = LightKeeper("strip", strip, { savedB }, { savedB = it }, glideMs = 500)
        a.paint(1, 0xFF4000, null); b.paint(1, 0x0040FF, null)
        wait("ring") { lamp["bg_rgb"] == "${0xFF4000}" && savedA?.contains("ours") == true }
        wait("strip") { led["1"] == 1 && led["4"] == 500 && led["5"] == 225 && savedB?.contains("ours") == true }
        // the ring keeps the brightness it had, and gets everything in one command
        assertEquals("35", lamp["bg_bright"])
        assertEquals(1, yee.heard.count { it.getString("method") != "get_prop" })
        // the strip went there step by step
        assertTrue(cozy.heard.count { it.getInt("cmd") == 3 } >= 2)
        a.paint(1, CoverColours.WARM.rgb, CoverColours.WARM.bright)
        wait("grey cover") { lamp["bg_bright"] == "18" && savedA?.contains("ours") == true }
        a.end(); b.end()
        wait("ring back") { lamp["bg_rgb"] == "255" && lamp["bg_bright"] == "35" && savedA == null }
        wait("strip back") { led["1"] == 0 && led["5"] == 120 && led["6"] == 900 && led["4"] == 800 && savedB == null }
        // the main light was never touched
        assertTrue(yee.heard.all { it.getString("method").let { m -> m == "get_prop" || m.startsWith("bg_") } })
        assertEquals("on", lamp["main_power"])
        a.close(); b.close()
    }

    @Test fun aHandOnTheLightWins() {
        var saved: String? = null
        val a = LightKeeper("ring", ring, { saved }, { saved = it }, glideMs = 100)
        a.paint(1, 0xFF4000, null)
        wait("first") { saved?.contains("ours") == true }
        lamp["bg_rgb"] = "65280"
        a.paint(1, 0x0000FF, null)
        wait("let go") { saved == null }
        a.paint(1, 0xFF00FF, null)
        a.end()
        Thread.sleep(600)
        assertEquals("65280", lamp["bg_rgb"])
        // the next time of playing it joins again, and the chosen colour is what comes back
        a.paint(2, 0xFF00FF, null)
        wait("next visit") { lamp["bg_rgb"] == "${0xFF00FF}" && saved?.contains("ours") == true }
        a.end()
        wait("back") { lamp["bg_rgb"] == "65280" && saved == null }
        a.close()
    }

    @Test fun aRestartInTheMiddleStillBringsTheLightBack() {
        var saved: String? = null
        val a = LightKeeper("ring", ring, { saved }, { saved = it }, glideMs = 100)
        a.paint(1, 0xFF4000, null)
        wait("painted") { saved?.contains("ours") == true }
        a.close()
        val b = LightKeeper("ring", ring, { saved }, { saved = it }, glideMs = 100)
        wait("back") { lamp["bg_rgb"] == "255" && saved == null }
        b.close()
    }

    @Test fun offRingRisesAndGoesOffAgain() {
        lamp["bg_power"] = "off"
        var saved: String? = null
        val a = LightKeeper("ring", ring, { saved }, { saved = it }, glideMs = 100)
        a.paint(1, 0xFF4000, null)
        wait("on") { lamp["bg_power"] == "on" && lamp["bg_bright"] == "50" && saved?.contains("ours") == true }
        a.end()
        wait("off") { lamp["bg_power"] == "off" && saved == null }
        // straight to dark: no other colour was shown on the way
        assertEquals("${0xFF4000}", lamp["bg_rgb"])
        a.close()
    }

    @Test fun theEndIsAsChosen() {
        var saved: String? = null
        led["1"] = 1
        val a = LightKeeper("ring", ring, { saved }, { saved = it }, glideMs = 100)
        val b = LightKeeper("strip", strip, { null }, { }, glideMs = 300)
        a.paint(1, 0xFF4000, null); b.paint(1, 0x0040FF, null)
        wait("painted") { saved?.contains("ours") == true && led["5"] == 225 }
        Thread.sleep(1200)
        a.end(End.STAY); b.end(End.OFF)
        wait("strip dark, its old colour kept") { led["1"] == 0 && led["5"] == 120 && led["4"] == 800 }
        wait("ring stays") { saved == null }
        assertEquals("${0xFF4000}", lamp["bg_rgb"])
        assertEquals("on", lamp["bg_power"])
        a.close(); b.close()
    }

    @Test fun aDeadLightHoldsNothingUp() {
        var sought = 0
        val a = LightKeeper("dead", CeilingRing({ "127.0.0.1" }, 9), { null }, { }, { sought++ }, glideMs = 100, retryMs = 50)
        val t = System.nanoTime()
        repeat(50) { a.paint(1, it, null) }
        assertTrue((System.nanoTime() - t) / 1e6 < 200)
        wait("looked for it") { sought > 0 }
        a.close()
        assertFalse(sought == 0)
    }
}
