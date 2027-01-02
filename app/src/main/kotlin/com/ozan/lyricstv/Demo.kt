package com.ozan.lyricstv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import kotlin.math.max

/**
 * Two made-up songs without sound, for checking the look on an emulator:
 * adb shell am start -n com.ozan.lyricstv/.MainActivity --ez demo true
 */
class Demo(stage: StageView) : Source {
    override var track: Track? = null
    override val clock = PlayClock()
    override var beat = 0f
    private val main = Handler(Looper.getMainLooper())
    private val born = Ticks.now()
    private var rtpBase = 0L
    private var songAt = 0L

    private fun cover(a: Int, b: Int): Cover {
        val bmp = Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = LinearGradient(0f, 0f, 600f, 600f, a, b, Shader.TileMode.CLAMP) }
        Canvas(bmp).apply {
            drawRect(0f, 0f, 600f, 600f, p)
            p.shader = null
            p.color = 0xDDFFFFFF.toInt()
            drawCircle(390f, 240f, 110f, p)
        }
        return Artwork.prepare(bmp, 800)
    }

    private fun line(start: Long, text: String, step: Long = 420, words: Boolean = true, backing: LyricLine? = null, last: Long = step): LyricLine {
        var at = start
        var from = 0
        val all = text.split(" ")
        val list = all.mapIndexed { i, s ->
            val d = if (i == all.lastIndex) last else step
            val w = Word(at, at + d, from, from + s.length)
            at += d
            from += s.length + 1
            w
        }
        return LyricLine(start, at, text, if (words) list else emptyList(), backing)
    }

    private fun play(t: Track, seconds: Int) {
        songAt = Ticks.now()
        rtpBase += 44_100L * 1000
        clock.onProgress(rtpBase, rtpBase, rtpBase + 44_100L * seconds, songAt)
        track = t
    }

    private val hebrew = Track("בדיקה בעברית", "להקת הדגמה", "אלבום הדגמה", 60_000).apply {
        cover = cover(0xFFFF6A3D.toInt(), 0xFF5A1FD0.toInt())
    }
    private val hebrewWords = Lyrics(listOf(
            line(1500, "הבוקר מתחיל עם צליל קטן", 500),
            line(4200, "ואור ראשון נכנס דרך החלון", 500, backing = line(5200, "(לאט לאט)", 500)),
            line(7600, "אני שר לך שיר ארוך מאוד שלא נכנס בשורה אחת על המסך", 330),
            line(12_600, "והלב עונה בקצב", 1700),
            line(23_500, "אחרי הסולו חוזרים לשיר", 500),
            line(26_500, "Girl, why can't you wait?", 380, last = 1700),
            line(30_500, "שורה אחרונה להיום", 600),
        ), "Demo", 90)
    private val english = Track("Second Demo Song With a Fairly Long Name", "Demo Artist", "Demo", 40_000).apply {
        cover = cover(0xFF00C2B8.toInt(), 0xFF0B2A8A.toInt())
        lyrics = Lyrics(listOf(
            line(1000, "Every line here lights up whole", words = false),
            line(4000, "Nothing sweeps across the words", words = false),
            line(7000, "Simple timing, still in sync", words = false),
            line(10_000, "Then the demo ends", words = false),
        ), "Demo", 50)
        searched = true
    }
    private val sister = Track("עוד שיר מאותו אלבום", "Demo Artist", "Demo", 40_000).apply {
        cover = cover(0xFF00C2B8.toInt(), 0xFF0B2A8A.toInt())
        lyrics = english.lyrics
        searched = true
    }
    private val bare = Track("No Lyrics Here", "Demo Artist", "Demo", 40_000).apply { searched = true }

    private var step = 0
    private val tick = object : Runnable {
        override fun run() {
            val now = Ticks.now()
            val age = now - born - 7000
            if (step == 0 && age > 4000) { step = 1; play(hebrew, 60) }
            if (step == 1 && age > 6200 && hebrew.lyrics == null) { hebrew.lyrics = hebrewWords; hebrew.searched = true }
            if (step == 1 && age > 38_000) { step = 2; play(english, 40) }
            if (step == 2 && age > 46_500 && track === english) play(sister, 40)
            if (step == 2 && age > 50_000) { step = 3; play(bare, 40) }
            if (step == 3 && age > 60_000) { step = 4; play(hebrew, 60) }
            // a pause: the sound stands still
            val heard = if (step == 4) minOf(now - songAt, 6000L) else now - songAt
            if (step > 0) clock.tick(rtpBase + (heard * 44.1).toLong(), now)
            beat = max(beat * 0.86f, if (now % 520 < 20) 1f else 0f)
            main.postDelayed(this, 16)
        }
    }

    init {
        stage.service = this
        main.post(tick)
    }

    /** Only for checking on the emulator: does a real album's moving cover arrive and play? */
    fun film(ctx: android.content.Context, artist: String, title: String, album: String) = kotlin.concurrent.thread {
        hebrew.motion = MotionCovers(ctx).find(Track(title, artist, album, 0), null)
        android.util.Log.i("LyricsTV", "film: ${hebrew.motion?.length()}")
    }

    fun stop() = main.removeCallbacks(tick)
}
