package com.ozan.lyricstv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CoreTest {
    private val wrap = 1L shl 32

    /** Plays [ms] of sound with jittery measurements; returns the largest position error. */
    private fun play(c: PlayClock, from: Long, songStart: Long, t0: Long, ms: Int): Double {
        var worst = 0.0
        for (t in 0..ms step 16) {
            val jitter = listOf(0, 180, -120, 60, -200)[(t / 16) % 5]
            c.tick((from + (t * 44.1).toLong() + jitter + wrap) % wrap, t0 + t)
            val real = PlayClock.diff((from + (t * 44.1).toLong()) % wrap, songStart) / 44.1
            if (t > 300) worst = maxOf(worst, abs(c.positionMs(t0 + t) - real))
        }
        return worst
    }

    @Test fun followsTheSoundAcrossCounterWrap() {
        val c = PlayClock()
        val start = wrap - 44_100
        c.onProgress(start, start, (start + 44_100 * 200) % wrap, 1000)
        assertTrue(play(c, start, start, 1000, 5000) < 12)
        assertEquals(200_000L, c.durationMs)
    }

    @Test fun pauseStandsStillEvenWhenTheMeasurementShakes() {
        for (shake in listOf(0, 300, 1500, 4000)) {
            val rnd = java.util.Random(7)
            fun noise() = if (shake == 0) 0 else rnd.nextInt(2 * shake) - shake
            val c = PlayClock()
            c.onProgress(1000, 1000, 1000 + 44_100 * 100, 1000)
            for (t in 0..3000 step 16) c.tick(5000 + (t * 44.1).toLong() + noise(), 1000L + t)
            assertTrue(c.playing)
            val stop = 5000 + 44_100L * 3
            var t = 4000L
            while (t < 5600) { c.tick(stop + noise(), t); t += 16 }
            val p = c.positionMs(t)
            while (t < 15_000) {
                c.tick(stop + noise(), t)
                assertFalse(c.playing)
                assertEquals(p, c.positionMs(t + 8))
                t += 16
            }
            assertEquals(3090.0, p.toDouble(), 90.0)
            // and it goes on from there
            val again = t
            while (t < again + 1500) { c.tick(stop + ((t - again) * 44.1).toLong() + noise(), t); t += 16 }
            assertTrue(c.playing)
            assertEquals(3090.0 + (t - 16 - again), c.positionMs(t - 16).toDouble(), 45.0)
        }
    }

    @Test fun nextSongWaitsForItsFirstNote() {
        val c = PlayClock()
        c.onProgress(0, 0, 44_100 * 10, 1000)
        assertTrue(c.tick(0, 1000))
        val next = 44_100L * 10
        c.onProgress(next, next, next + 44_100 * 50, 1100)
        assertFalse(c.tick(next - 44_100, 1200))
        assertEquals(10_000L, c.durationMs)
        assertTrue(c.tick(next + 10, 2200))
        assertEquals(50_000L, c.durationMs)
    }

    @Test fun seekJumps() {
        val c = PlayClock()
        c.onProgress(500_000, 500_000, 500_000 + 44_100 * 200, 1000)
        play(c, 500_000, 500_000, 1000, 2000)
        val now = 500_000 + 88_200L
        c.onProgress(now - 44_100 * 90, now, now + 44_100 * 110, 3010)
        assertTrue(c.tick(now, 3016))
        assertEquals(90_000.0, c.positionMs(3016).toDouble(), 3.0)
    }

    @Test fun lrcLinesAndGaps() {
        val l = LyricsParser.lrc("[ti:x]\n[00:10.50]שלום עולם\n[00:14.00]\n[00:25.00]second  line\n")
        assertEquals(2, l.size)
        assertEquals(10_500L, l[0].start)
        assertEquals(14_000L, l[0].end)
        assertEquals("second line", l[1].text)
    }

    @Test fun enhancedLrcWords() {
        val l = LyricsParser.lrc("[00:01.00]<00:01.00>Hel<00:01.20>lo <00:01.60>you<00:02.00>\n[00:05.00]x")
        assertEquals("Hello you", l[0].text)
        assertEquals(listOf("Hel", "lo", "you"), l[0].words.map { l[0].text.substring(it.from, it.to) })
        assertEquals(2000L, l[0].words[2].end)
    }

    @Test fun ttmlWordsBackingAndDuet() {
        val x = """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata"><body><div>
          <p begin="9.5" end="12.0" ttm:agent="v1"><span begin="9.5" end="9.9">One</span> <span begin="9.9" end="10.2">mo</span><span begin="10.2" end="10.9">re</span><span ttm:role="x-bg"><span begin="11.0" end="11.4">(oh</span> <span begin="11.4" end="11.9">yeah)</span></span></p>
          <p begin="1:02.250" end="1:04.0" ttm:agent="v2">Plain line</p></div></body></tt>"""
        val l = LyricsParser.ttml(x)
        assertEquals("One more", l[0].text)
        assertEquals(listOf("One", "mo", "re"), l[0].words.map { l[0].text.substring(it.from, it.to) })
        assertEquals("(oh yeah)", l[0].backing!!.text)
        assertFalse(l[0].second)
        assertEquals(62_250L, l[1].start)
        assertTrue(l[1].second)
        assertTrue(LyricsParser.ttml("<!DOCTYPE a><tt/>").isEmpty())
    }

    @Test fun syllablesAreFoundInsideTheFullLine() {
        val l = LyricsParser.build(0, 900, listOf(Token(0, 300, "אני"), Token(300, 600, "פה")), "אני, פה!")
        assertEquals("אני, פה!", l.text)
        assertEquals("פה", l.text.substring(l.words[1].from, l.words[1].to))
    }

    @Test fun sourcesVoteOnTiming() {
        val text = listOf("first line here", "second one now", "third goes on", "fourth is short", "fifth again", "sixth and last")
        fun at(ms: Long, rank: Int) = Lyrics(text.mapIndexed { i, s ->
            LyricLine(i * 4000L + ms, i * 4000L + ms + 3000, s, listOf(Word(i * 4000L + ms, i * 4000L + ms + 500, 0, 5))) }, "", rank)
        val early = at(1000, 90)
        val fixed = LyricsParser.settle(early, listOf(early, at(1600, 50), at(1650, 44)))
        assertEquals(1650L, fixed.lines[0].start)
        assertEquals(1650L, fixed.lines[0].words[0].start)
        val apple = at(1000, LyricsParser.RANK_APPLE)
        assertTrue(LyricsParser.settle(apple, listOf(apple, at(1600, 50), at(1650, 44))) === apple)
        // one other opinion, or two that disagree, change nothing
        assertTrue(LyricsParser.settle(early, listOf(early, at(1600, 50))) === early)
        assertTrue(LyricsParser.settle(early, listOf(early, at(1600, 50), at(300, 44))) === early)
        assertTrue(LyricsParser.settle(early, listOf(early, at(1040, 50), at(1060, 44))) === early)
        // a recording at another speed is not comparable
        val fast = early.copy(lines = early.lines.mapIndexed { i, l -> l.copy(start = l.start + i * 900L) })
        assertNull(LyricsParser.delay(early, fast))
    }

    @Test fun wrongSongIsRejected() {
        fun lyr(rank: Int, vararg t: String) = Lyrics(t.mapIndexed { i, s -> LyricLine(i * 5000L + 1, i * 5000L + 4000, s) }, "", rank)
        val exact = lyr(LyricsParser.RANK_EXACT_LINES, "red apple tree", "green river stone", "blue window")
        val wrong = lyr(90, "yellow car", "fast street night", "lonely moon")
        val right = lyr(80, "Red apple tree", "green river, stone", "blue window")
        assertTrue(LyricsParser.best(listOf(exact, wrong)) === exact)
        assertTrue(LyricsParser.best(listOf(wrong, right, exact)) === right)
        assertNull(LyricsParser.best(emptyList()))
        assertFalse(LyricsParser.plausible(exact.lines, "שיר אחד", "זמר טוב", 60_000))
        assertFalse(LyricsParser.plausible(exact.lines, "a", "b", 3000))
        assertTrue(LyricsParser.plausible(exact.lines, "a", "b", 60_000))
    }

    /** The line-to-words shape: exactly the line at first, exactly the ink at the end, never empty between. */
    @Test fun lineBecomesWords() {
        val cols = 200
        val rows = 60
        val ink = ByteArray(cols * rows) { i -> if (i % cols in 120..180 && i / cols in 20..40) -1 else 0 }
        val d = Melt.distances(ink, cols, rows)
        assertEquals(-1.0, d[30 * cols + 120].toDouble(), 0.01)
        assertEquals(5.0, d[30 * cols + 115].toDouble(), 0.01)
        val m = Melt(cols, rows, 0.5f, 20f, 20f, ink, 1.5f, 342f, 122f, true)
        val out = ByteArray(cols * rows)
        fun at(x: Int, y: Int) = out[y * cols + x].toInt() and 255
        m.draw(out, cols, 40f, 342f, 40f, 15f, 0f, 1f, 0.4f)
        assertEquals(255, at(100, 30)); assertTrue(at(100, 2) < 4); assertTrue(at(15, 30) < 30)
        m.draw(out, cols, 40f, 342f, 40f, 15f, 1f, 1f, 0.4f)
        assertEquals(102, at(150, 30)); assertEquals(0, at(100, 30)); assertEquals(0, at(60, 30))
        var q = 0f
        while (q <= 1f) { m.draw(out, cols, 40f, 342f, 40f, 15f, q, 1f, 0.4f); assertTrue(at(165, 30) > 60); q += 0.05f }
        val t = System.nanoTime()
        repeat(200) { m.draw(out, cols, 40f, 342f, 40f, 15f, 0.5f, 1f, 0.4f) }
        println("melt: ${(System.nanoTime() - t) / 200 / 1000} us per ${cols * rows} points")
    }

    /** Kicks over a bass line; the beats have to fall on the kicks, a little early. */
    @Test fun theBeatIsFound() {
        for (bpm in intArrayOf(75, 92, 110, 128, 150)) {
            val t = BeatTracker(90)
            val step = 60_000.0 / bpm
            val noise = java.util.Random(7)
            val beats = mutableListOf<Long>()
            var now = 5_000L
            while (now < 35_000) {
                val since = (now - 5000) % step
                val off = (now - 5000 + step / 2) % step
                // a kick, a softer bass note between the kicks, and noise
                val v = 0.30 * Math.exp(-since / 70) + 0.10 * Math.exp(-off / 90) + 0.03 + 0.02 * noise.nextDouble()
                if (t.tick(v.toFloat(), now)) beats += now
                now += 14 + noise.nextInt(6)
            }
            val late = beats.filter { it > 17_000 }
            val wanted = 18_000 / step
            val hits = late.count { b -> val d = (b + 90 - 5000) % step; minOf(d, step - d) < 50 }
            println("beat: $bpm bpm, period ${t.period}, ${late.size} beats of ${wanted.toInt()}, $hits on time")
            assertTrue("$bpm: ${late.size} of $wanted", late.size > wanted * 0.9 && late.size < wanted * 1.1)
            assertTrue("$bpm: $hits of ${late.size}", hits > late.size * 0.85)
        }
        // silence and a steady hum have no beat
        val t = BeatTracker()
        var n = 0
        for (ms in 0L..20_000L step 16) if (t.tick(0.1f, ms)) n++
        assertTrue("$n", n < 3)
    }

    /** However the phone counts after a pause, the words are right at once. */
    @Test fun afterAPauseTheWordsAreRightAtOnce() {
        // the phone's count: goes on from the same place, or has run on during the pause
        for (jump in longArrayOf(0, 44_100L * 7, 44_100L * 60)) {
            // and it tells the new place during the pause, with the sound, later, or never
            for (told in longArrayOf(-1500, 0, 900, 2500, 99_999)) {
                if (jump == 0L && told != 99_999L) continue
                for (known in listOf(true, false)) {
                    val c = PlayClock()
                    val start = 1000L
                    c.onProgress(start, start, start + 44_100 * 200, 1000)
                    var t = 1000L
                    while (t < 11_000) { c.tick(start + ((t - 1000) * 44.1).toLong(), t, if (known) true else null); t += 16 }
                    val stop = start + 441_000
                    while (t < 18_000) {
                        if (told == -1500L && t in 16_500..16_515) c.onProgress(start + jump, stop + jump, start + jump + 44_100 * 200, t)
                        c.tick(stop, t, if (known) false else null)
                        t += 16
                    }
                    assertFalse(c.playing)
                    assertEquals(10_000.0, c.positionMs(t).toDouble(), 40.0)
                    var worst = 0.0
                    var said = false
                    var was = c.positionMs(t)
                    var step = 0L
                    while (t < 24_000) {
                        val since = t - 18_000
                        if (!said && told in 0..since) {
                            said = true
                            val cur = stop + jump + (since * 44.1).toLong()
                            c.onProgress(start + jump, cur, start + jump + 44_100 * 200, t)
                        }
                        c.tick(stop + jump + (since * 44.1).toLong(), t, if (known) true else null)
                        val p = c.positionMs(t)
                        // it catches up as one movement: never back, and never a leap
                        assertTrue(p >= was)
                        step = maxOf(step, p - was)
                        was = p
                        if (since > 1700) worst = maxOf(worst, abs(p - (10_000.0 + since)))
                        t += 16
                    }
                    assertTrue("jump $jump told $told known $known: off by $worst", worst < 170)
                    assertTrue("jump $jump told $told known $known: a leap of $step", step <= 40)
                }
            }
        }
    }

    /** What was seen on the television: the measurement needs several tries after a pause. */
    @Test fun aRestlessMeasurementAfterAPauseIsNotSeen() {
        val c = PlayClock()
        c.onProgress(0, 0, 44_100 * 100, 1000)
        var t = 1000L
        while (t < 11_000) { c.tick(((t - 1000) * 44.1).toLong(), t, true); c.positionMs(t); t += 16 }
        while (t < 14_000) { c.tick(441_000, t, false); c.positionMs(t); t += 16 }
        var was = c.positionMs(t)
        var moves = 0
        while (t < 18_000) {
            val since = t - 14_000
            val wrong = when (since) { in 200..450 -> 380; in 451..700 -> -260; in 701..950 -> 300; else -> 0 }
            c.tick(((10_000 + since + wrong) * 44.1).toLong(), t, true)
            val p = c.positionMs(t)
            assertTrue("back at $since", p >= was)
            assertTrue("leap of ${p - was} at $since", p - was <= 40)
            if (since > 1000 && p - was !in 8..26) moves++
            if (since > 1900) assertEquals((10_000 + since).toDouble(), p.toDouble(), 30.0)
            was = p
            t += 16
        }
        assertTrue("restless for $moves frames", moves < 45)
    }

    @Test fun anotherSongDuringAPause() {
        val c = PlayClock()
        c.onProgress(0, 0, 44_100 * 100, 1000)
        var t = 1000L
        while (t < 6000) { c.tick(((t - 1000) * 44.1).toLong(), t); t += 16 }
        val stop = 220_500L
        while (t < 9000) { c.tick(stop, t); t += 16 }
        val next = 9_000_000L
        c.onProgress(next, next, next + 44_100 * 50, t)
        assertTrue(c.tick(stop, t))
        assertEquals(0L, c.positionMs(t))
        assertEquals(50_000L, c.durationMs)
        val again = t
        while (t < again + 2000) { c.tick(next + ((t - again) * 44.1).toLong(), t); t += 16 }
        assertEquals((t - 16 - again).toDouble(), c.positionMs(t - 16).toDouble(), 40.0)
    }

    @Test fun onlyHeldWordsFloat() {
        fun w(ms: Long, letters: Int = 4) = Word(0, ms, 0, letters)
        val usual = Lyrics.usual(listOf(LyricLine(0, 9, "x", listOf(w(300), w(350), w(400), w(450), w(2500)))))
        assertEquals(400L, usual)
        assertTrue(Lyrics.held(w(400), usual) == 0f)
        assertTrue(Lyrics.held(w(900), usual) == 0f)
        assertTrue(Lyrics.held(w(1100, 9), usual) == 0f)
        assertTrue(Lyrics.held(w(1500), usual) > 0.5f)
        // in a slow song a second is nothing special
        assertTrue(Lyrics.held(w(1200), 800) == 0f)
    }
}
