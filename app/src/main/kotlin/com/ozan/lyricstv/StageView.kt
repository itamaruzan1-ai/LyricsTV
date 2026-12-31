package com.ozan.lyricstv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

/** The whole screen: moving cover colours, the cover, and the lyrics. Drawn once per frame. */
class StageView(ctx: Context) : View(ctx) {
    var service: Source? = null
    var offsetMs = 0L
    var deviceName = "LyricsTV"

    private var w = 1f
    private var h = 1f
    private var lastFrame = 0L
    private var time = 0f

    private val bold: Typeface = if (android.os.Build.VERSION.SDK_INT >= 28)
        Typeface.create(Typeface.SANS_SERIF, 800, false) else Typeface.DEFAULT_BOLD
    private val lyricPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = bold; color = Color.WHITE }
    private val backPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = bold; color = Color.WHITE }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER }
    private val picture = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val sweep = LinearGradient(0f, 0f, 1f, 0f, Color.WHITE, 0x00FFFFFF, Shader.TileMode.CLAMP)
    private val matrix = Matrix()
    private val rect = RectF()
    private val rows = Array(8) { RectF() }

    private fun asset(name: String): Bitmap? {
        @Suppress("DiscouragedApi")
        val id = resources.getIdentifier(name, "drawable", context.packageName)
        if (id == 0) return null
        val o = BitmapFactory.Options().apply { inScaled = false; inSampleSize = 2 }
        return BitmapFactory.decodeResource(resources, id, o)
    }

    // The illustrator's pictures. A missing file is replaced by a simple drawing.
    private val artNote by lazy { asset("note_solo") }
    private val artSmall by lazy { listOf(asset("note_1"), asset("note_2"), asset("note_3")) }
    private val artWaiting by lazy { asset("waiting") }
    private val artLogo by lazy { asset("logo_wide") }
    private val artNoLyrics by lazy { asset("no_lyrics") }
    private val artVinyl by lazy { asset("vinyl") }
    private val artPause by lazy { asset("pause") }
    private val artSync by lazy { asset("sync") }

    // ---------- lyrics prepared for drawing ----------

    private class Spot(val word: Word, val box: RectF, val row: Int, val rtl: Boolean)

    private class Item(val start: Long, val end: Long, val line: LyricLine?, val main: StaticLayout?, val spots: List<Spot>,
                       val back: StaticLayout?, val backSpots: List<Spot>, val rtl: Boolean, val size: Float) {
        var y = Float.NaN
        var glow = 0f
        var open = if (line == null) 0f else 1f
        var top = 0f
    }

    /** One song on screen. The previous one stays for a moment while it leaves. */
    private class Scene(val track: Track) {
        var items: List<Item> = emptyList()
        var built: Lyrics? = null
        var show = 0f
        var lyricsShow = 0f
        var split = 0f
        var cover: Cover? = null
        var oldCover: Cover? = null
        var coverMix = 1f
        var age = 0f
        var searchedAge = 0f
    }

    private var scene: Scene? = null
    private var leaving: Scene? = null
    private var idle = 1f
    private var playScale = 1f
    private var pauseShow = 0f
    private var note: String? = null
    private var noteUntil = 0L
    private var noteShow = 0f
    private var noteSync = false

    fun toast(text: String, sync: Boolean = false) {
        note = text
        noteSync = sync
        noteUntil = SystemClock.elapsedRealtime() + 1800
        invalidate()
    }

    override fun onSizeChanged(nw: Int, nh: Int, ow: Int, oh: Int) {
        w = nw.toFloat()
        h = nh.toFloat()
        lyricPaint.textSize = h * 0.056f
        backPaint.textSize = h * 0.034f
        scene?.built = null
        leaving = null
    }

    private fun layout(text: String, p: TextPaint, second: Boolean): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, p, (w * 0.46f).toInt().coerceAtLeast(1))
            .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
            .setAlignment(if (second) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.06f).setIncludePad(false).build()

    private fun spots(line: LyricLine, l: StaticLayout): List<Spot> {
        if (line.words.size < 2) return emptyList()
        val path = Path()
        return line.words.map {
            path.reset()
            l.getSelectionPath(it.from, it.to, path)
            val r = RectF()
            path.computeBounds(r, true)
            Spot(it, r, l.getLineForOffset(it.from), l.isRtlCharAt(it.from))
        }
    }

    private fun build(lyrics: Lyrics): List<Item> {
        val out = mutableListOf<Item>()
        var heard = 0L
        val gap = h * 0.036f
        for (line in lyrics.lines) {
            if (line.start - heard >= 5000) out += Item(heard, line.start, null, null, emptyList(), null, emptyList(), false, h * 0.23f)
            val main = layout(line.text, lyricPaint, line.second)
            val back = line.backing?.let { layout(it.text, backPaint, line.second) }
            val size = main.height + gap + (back?.let { it.height + gap * 0.3f } ?: 0f)
            val right = (main.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT) != line.second
            out += Item(line.start, line.end, line, main, spots(line, main), back,
                if (back != null) spots(line.backing!!, back) else emptyList(), right, size)
            heard = maxOf(heard, line.end)
        }
        return out
    }

    // ---------- frame ----------

    private fun near(a: Float, b: Float, rate: Float, dt: Float): Float {
        val v = a + (b - a) * (1 - exp(-rate * dt))
        return if (abs(b - v) < 0.0005f) b else v
    }

    private fun ease(x: Float): Float { val v = x.coerceIn(0f, 1f); return v * v * (3 - 2 * v) }

    override fun onDraw(c: Canvas) {
        val now = SystemClock.elapsedRealtime()
        val dt = if (lastFrame == 0L) 0.016f else ((now - lastFrame) / 1000f).coerceIn(0.001f, 0.05f)
        lastFrame = now
        time += dt
        val s = service
        val track = s?.track
        if (track !== scene?.track) {
            scene?.let { leaving = it }
            scene = track?.let { Scene(it) }
        }

        c.drawColor(Color.BLACK)
        idle = near(idle, if (scene == null) 1f else 0f, 3.5f, dt)
        if (idle > 0.002f) drawBackdrop(c, idleBlur, 1f)

        leaving?.let {
            it.show = near(it.show, 0f, 4.5f, dt)
            if (it.show < 0.01f) leaving = null
        }
        scene?.let { advance(it, dt) }
        // colours of both songs melt into each other
        leaving?.let { backdrop(c, it, it.show) }
        scene?.let { backdrop(c, it, if (leaving == null) it.show else 1f - (leaving?.show ?: 0f)) }
        c.drawColor(Color.argb(70, 0, 0, 0))

        val playing = s?.clock?.playing == true
        playScale = near(playScale, if (playing) 1f else 0.9f, 7f, dt)
        val paused = scene != null && !playing && (scene?.age ?: 0f) > 1.5f
        pauseShow = near(pauseShow, if (paused) 1f else 0f, 7f, dt)

        val pos = (s?.clock?.positionMs(now) ?: 0L) + offsetMs
        leaving?.let { drawSong(c, it, pos + it.track.offsetMs, dt, true) }
        scene?.let { drawSong(c, it, pos + it.track.offsetMs, dt, false) }
        if (idle > 0.002f) drawIdle(c, idle)
        drawToast(c, now, dt)

        if (scene == null && leaving == null && idle >= 1f && noteShow == 0f) postInvalidateDelayed(33) else postInvalidateOnAnimation()
    }

    private fun advance(s: Scene, dt: Float) {
        s.age += dt
        s.show = near(s.show, 1f, 3.2f, dt)
        val cover = s.track.cover
        if (cover !== s.cover) {
            s.oldCover = s.cover
            s.cover = cover
            s.coverMix = 0f
        }
        s.coverMix = near(s.coverMix, 1f, 4f, dt)
        if (s.coverMix == 1f) s.oldCover = null
        val l = s.track.lyrics
        if (l != null && l !== s.built) {
            val upgrade = s.items.isNotEmpty()
            s.items = build(l)
            s.built = l
            if (!upgrade) s.lyricsShow = 0f
        }
        s.lyricsShow = near(s.lyricsShow, if (s.items.isEmpty()) 0f else 1f, 2.6f, dt)
        s.split = near(s.split, if (s.items.isEmpty()) 0f else 1f, 3.4f, dt)
        if (s.track.searched && s.items.isEmpty()) s.searchedAge += dt
    }

    // ---------- background ----------

    private val idleBlur: Bitmap by lazy {
        val b = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val cv = Canvas(b)
        cv.drawColor(0xFF120A3A.toInt())
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        fun blob(x: Float, y: Float, r: Float, col: Int) {
            p.shader = android.graphics.RadialGradient(x, y, r, col, col and 0x00FFFFFF, Shader.TileMode.CLAMP)
            cv.drawCircle(x, y, r, p)
        }
        blob(14f, 16f, 34f, 0xFF3B1FD6.toInt())
        blob(52f, 20f, 28f, 0xFF00A99D.toInt())
        blob(40f, 54f, 32f, 0xFFD6453B.toInt())
        b
    }

    private fun backdrop(c: Canvas, s: Scene, alpha: Float) {
        val a = ease(alpha)
        val o = s.oldCover
        // before the cover arrives, or without one, the app's own colours
        drawBackdrop(c, o?.blur ?: idleBlur, if (o != null || s.cover == null || s.coverMix < 1f) a else 0f)
        s.cover?.let { drawBackdrop(c, it.blur, a * s.coverMix) }
    }

    private fun drawBackdrop(c: Canvas, b: Bitmap, alpha: Float) {
        if (alpha <= 0.003f) return
        fun layer(turn: Float, size: Float, dx: Float, dy: Float, a: Float) {
            val k = w * size / b.width
            matrix.setTranslate(-b.width / 2f, -b.height / 2f)
            matrix.postRotate(turn)
            matrix.postScale(k, k)
            matrix.postTranslate(w / 2 + dx, h / 2 + dy)
            picture.alpha = (255 * a).toInt()
            c.drawBitmap(b, matrix, picture)
        }
        layer(time * 3.2f, 1.75f, 0f, 0f, alpha)
        layer(140 - time * 4.6f, 1.9f, w * 0.24f * sin(time * 0.11f), h * 0.2f * sin(time * 0.17f), alpha * 0.45f)
        picture.alpha = 255
    }

    // ---------- song ----------

    private fun drawSong(c: Canvas, s: Scene, pos: Long, dt: Float, out: Boolean) {
        val a = ease(s.show)
        if (a <= 0.003f) return
        val split = ease(s.split)
        val cx = w * (0.5f - 0.265f * split)
        val lift = if (out) -(1 - a) * h * 0.05f else (1 - a) * h * 0.06f
        drawCover(c, s, cx, h * 0.385f + lift, a, out)
        drawTitles(c, s, cx, lift, a, out)
        if (s.items.isNotEmpty()) drawLyrics(c, s, pos, dt, a, out)
        else if (s.searchedAge > 0.4f && !out) {
            val k = ease((s.searchedAge - 0.4f) * 2) * ease((8f - s.searchedAge) / 1.2f) * a
            if (k > 0.003f) {
                artNoLyrics?.let { drawArt(c, it, w * 0.84f, h * 0.36f, h * 0.2f, 0f, k) }
                label(c, context.getString(R.string.no_lyrics), w * 0.84f, h * 0.52f, h * 0.028f, 0.65f * k, false)
            }
        }
    }

    private fun drawCover(c: Canvas, s: Scene, cx: Float, cy: Float, a: Float, out: Boolean) {
        val beat = if (out) 0f else (service?.beat ?: 0f)
        val size = h * 0.5f * playScale * (if (out) 0.9f + 0.1f * a else 0.82f + 0.18f * a) * (1f + beat * 0.006f)
        val cover = s.cover
        if (cover == null) {
            if (s.age < 0.7f) return
            val k = a * ease((s.age - 0.7f) * 2)
            val v = artVinyl
            if (v != null) drawArt(c, v, cx, cy, size, time * 40f, k) else drawVinyl(c, cx, cy, size / 2, k)
            return
        }
        rect.set(cx - size / 2, cy - size / 2, cx + size / 2, cy + size / 2)
        shadow(c, rect, a)
        s.oldCover?.let {
            picture.alpha = (255 * a).toInt()
            c.drawBitmap(it.picture, null, rect, picture)
        }
        picture.alpha = (255 * a * s.coverMix).toInt()
        c.drawBitmap(cover.picture, null, rect, picture)
        picture.alpha = 255
        if (!out && pauseShow > 0.01f) artPause?.let { drawArt(c, it, cx, cy, h * 0.16f * (0.7f + 0.3f * pauseShow), 0f, pauseShow * a) }
    }

    private val shadowPicture: Bitmap by lazy {
        val b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; maskFilter = android.graphics.BlurMaskFilter(11f, android.graphics.BlurMaskFilter.Blur.NORMAL) }
        Canvas(b).drawRoundRect(18f, 18f, 78f, 78f, 4f, 4f, p)
        b
    }

    private fun shadow(c: Canvas, r: RectF, a: Float) {
        val m = r.width() * 0.3f
        val box = RectF(r.left - m, r.top - m + r.height() * 0.04f, r.right + m, r.bottom + m + r.height() * 0.04f)
        picture.alpha = (130 * a).toInt()
        c.drawBitmap(shadowPicture, null, box, picture)
        picture.alpha = 255
    }

    private fun drawTitles(c: Canvas, s: Scene, cx: Float, lift: Float, a: Float, out: Boolean) {
        val y = h * 0.715f + lift * 1.4f
        label(c, s.track.title, cx, y, h * 0.038f, a, true)
        label(c, s.track.artist, cx, y + h * 0.045f, h * 0.029f, a * 0.7f, false)
        val clock = service?.clock ?: return
        val total = clock.durationMs
        if (out || total <= 0) return
        val at = clock.positionMs(SystemClock.elapsedRealtime()).coerceAtMost(total)
        val half = w * 0.13f
        val by = y + h * 0.085f
        val t = h * 0.0032f
        fill.alpha = (70 * a).toInt()
        c.drawRoundRect(cx - half, by - t, cx + half, by + t, t, t, fill)
        fill.alpha = (220 * a).toInt()
        c.drawRoundRect(cx - half, by - t, cx - half + 2 * half * at / total, by + t, t, t, fill)
        fill.alpha = 255
        label(c, clockText(at), cx - half + h * 0.02f, by + h * 0.034f, h * 0.02f, a * 0.55f, false)
        label(c, "-" + clockText(total - at), cx + half - h * 0.02f, by + h * 0.034f, h * 0.02f, a * 0.55f, false)
    }

    private fun clockText(ms: Long) = "%d:%02d".format(java.util.Locale.US, ms / 60000, ms / 1000 % 60)

    private fun label(c: Canvas, text: String, x: Float, y: Float, size: Float, a: Float, strong: Boolean) {
        if (text.isEmpty() || a <= 0.003f) return
        textPaint.textSize = size
        textPaint.typeface = if (strong) bold else Typeface.DEFAULT
        textPaint.alpha = (255 * a).toInt().coerceIn(0, 255)
        val fit = TextUtils.ellipsize(text, textPaint, w * 0.36f, TextUtils.TruncateAt.END)
        c.drawText(fit, 0, fit.length, x, y, textPaint)
    }

    // ---------- lyrics ----------

    private fun drawLyrics(c: Canvas, s: Scene, pos: Long, dt: Float, a: Float, out: Boolean) {
        val items = s.items
        val x = w * 0.475f
        var active = 0
        if (!out) {
            // the list starts moving a touch before the line is sung
            for (i in items.indices) if (items[i].start <= pos + 180) active = i else break
            var top = 0f
            for (it in items) {
                if (it.line == null) {
                    val on = pos >= it.start - 100 && pos < it.end - 350
                    it.open = near(it.open, if (on) 1f else 0f, 6f, dt)
                }
                it.top = top
                top += it.size * it.open
            }
        }
        val anchor = h * 0.3f
        val base = items[active].top
        val intro = ease(s.lyricsShow)
        for (i in items.indices) {
            val it = items[i]
            if (!out) {
                val target = anchor + it.top - base
                if (it.y.isNaN()) it.y = target + h * 0.12f + (i - active).coerceIn(0, 8) * h * 0.035f
                // lines further down follow a little later, like a wave
                val lag = (i - active).coerceIn(0, 7)
                it.y = if (abs(it.y - target) > h * 1.6f) target else near(it.y, target, 9.5f - lag * 0.85f, dt)
                val singing = if (it.line == null) it.open else {
                    val on = pos >= it.start - 60 && (i == active || pos < it.end)
                    if (on) 1f else 0f
                }
                it.glow = near(it.glow, singing, if (singing > it.glow) 11f else 5f, dt)
            }
            val y = it.y - if (out) (1 - a) * h * 0.08f else 0f
            if (y > h || y + it.size < 0) continue
            val mid = y + it.size / 2
            val edge = ease(mid / (h * 0.24f)) * ease((h * 1.0f - mid) / (h * 0.3f))
            val alpha = a * intro * edge
            if (alpha <= 0.004f) continue
            if (it.line == null) {
                if (it.open > 0.02f) drawSolo(c, it, x + w * 0.23f, y + it.size * it.open * 0.45f, pos, alpha * it.open)
                continue
            }
            val main = it.main ?: continue
            val g = it.glow
            c.save()
            c.translate(x, y)
            val k = 0.94f + 0.06f * g
            c.scale(k, k, if (it.rtl) main.width.toFloat() else 0f, main.height / 2f)
            drawText(c, main, lyricPaint, it.spots, pos, alpha, g)
            it.back?.let { b ->
                c.translate(0f, main.height + h * 0.011f)
                drawText(c, b, backPaint, it.backSpots, pos, alpha * 0.8f, g)
            }
            c.restore()
        }
        lyricPaint.alpha = 255
    }

    private fun drawText(c: Canvas, l: StaticLayout, p: TextPaint, spots: List<Spot>, pos: Long, alpha: Float, g: Float) {
        p.shader = null
        if (spots.isEmpty()) {
            p.alpha = (255 * alpha * (0.3f + 0.7f * g)).toInt()
            l.draw(c)
            return
        }
        p.alpha = (255 * alpha * (0.3f + 0.1f * g)).toInt()
        l.draw(c)
        val bright = alpha * g
        if (bright <= 0.01f) return
        // finished words, one rectangle per row
        var used = 0
        for (r in rows) r.setEmpty()
        var current: Spot? = null
        for (sp in spots) {
            if (pos >= sp.word.end) {
                if (sp.row < rows.size) {
                    rows[sp.row].union(sp.box)
                    used = maxOf(used, sp.row + 1)
                }
            } else if (pos >= sp.word.start && current == null) current = sp
        }
        p.alpha = (255 * bright).toInt()
        for (i in 0 until used) if (!rows[i].isEmpty) {
            c.save()
            c.clipRect(rows[i])
            l.draw(c)
            c.restore()
        }
        val sp = current ?: return
        val span = (sp.word.end - sp.word.start).coerceAtLeast(1)
        val f = ((pos - sp.word.start).toFloat() / span).coerceIn(0f, 1f)
        val soft = p.textSize * 0.45f
        val b = sp.box
        val run = f * (b.width() + soft)
        if (sp.rtl) {
            matrix.setScale(-soft, 1f)
            matrix.postTranslate(b.right + soft - run, 0f)
        } else {
            matrix.setScale(soft, 1f)
            matrix.postTranslate(b.left - soft + run, 0f)
        }
        sweep.setLocalMatrix(matrix)
        p.shader = sweep
        // long notes breathe with a soft glow
        val hold = ((span - 700) / 900f).coerceIn(0f, 1f) * sin(f * PI.toFloat())
        val pad = if (hold > 0.02f) p.textSize * 0.4f else 0f
        if (pad > 0) p.setShadowLayer(p.textSize * 0.32f * hold, 0f, 0f, Color.argb((170 * hold * bright).toInt(), 255, 255, 255))
        c.save()
        c.clipRect(b.left - if (sp.rtl) pad else 0f, b.top - pad, b.right + if (sp.rtl) 0f else pad, b.bottom + pad)
        l.draw(c)
        c.restore()
        if (pad > 0) p.clearShadowLayer()
        p.shader = null
    }

    // ---------- instrumental part ----------

    private fun drawSolo(c: Canvas, it: Item, cx: Float, cy: Float, pos: Long, a: Float) {
        val beat = service?.beat ?: 0f
        val left = it.end - pos
        // leans back and jumps out just before the singing starts
        val leave = ((900 - left) / 550f).coerceIn(0f, 1f)
        val size = h * 0.115f * (0.75f + 0.25f * it.open) * (1f + 0.14f * beat - 0.12f * sin(leave * PI.toFloat()))
        for (i in 0..2) {
            val f = (time / 2.8f + i / 3f) % 1f
            val fade = sin(f * PI.toFloat()) * a * (0.35f + 0.5f * beat) * (1 - leave)
            val nx = cx + (i - 1) * h * 0.095f + sin(time * 1.3f + i * 2) * h * 0.02f
            val ny = cy + h * 0.05f - f * h * 0.13f
            val turn = sin(time * 1.7f + i) * 16
            val img = artSmall[i]
            if (img != null) drawArt(c, img, nx, ny, h * 0.045f, turn, fade) else drawNote(c, nx, ny, h * 0.036f, turn, fade)
        }
        val jump = -beat * h * 0.022f - leave * leave * h * 0.05f
        val turn = sin(time * 2.1f) * 6
        val img = artNote
        if (img != null) drawArt(c, img, cx, cy + jump, size, turn, a) else drawNote(c, cx, cy + jump, size, turn, a)
        // three dots fill up until the singing comes back
        val done = ((pos - it.start).toFloat() / (it.end - it.start).coerceAtLeast(1)).coerceIn(0f, 1f) * 3
        for (i in 0..2) {
            val on = (done - i).coerceIn(0f, 1f)
            fill.alpha = (255 * a * (0.22f + 0.78f * on)).toInt()
            c.drawCircle(cx + (i - 1) * h * 0.026f, cy + h * 0.088f, h * (0.0052f + 0.0018f * on), fill)
        }
        fill.alpha = 255
    }

    private val notePath = Path().apply {
        addOval(-0.42f, 0.18f, 0.08f, 0.5f, Path.Direction.CW)
        addRect(-0.01f, -0.5f, 0.08f, 0.34f, Path.Direction.CW)
        moveTo(0.08f, -0.5f)
        cubicTo(0.12f, -0.28f, 0.44f, -0.26f, 0.32f, 0.08f)
        cubicTo(0.33f, -0.1f, 0.2f, -0.16f, 0.08f, -0.18f)
        close()
    }

    private fun drawNote(c: Canvas, x: Float, y: Float, size: Float, turn: Float, a: Float) {
        if (a <= 0.003f) return
        c.save()
        c.translate(x, y)
        c.rotate(turn)
        c.scale(size, size)
        fill.alpha = (255 * a).toInt().coerceIn(0, 255)
        c.drawPath(notePath, fill)
        fill.alpha = 255
        c.restore()
    }

    private fun drawArt(c: Canvas, b: Bitmap, x: Float, y: Float, size: Float, turn: Float, a: Float) {
        if (a <= 0.003f) return
        val k = size / maxOf(b.width, b.height)
        matrix.setTranslate(-b.width / 2f, -b.height / 2f)
        matrix.postScale(k, k)
        matrix.postRotate(turn)
        matrix.postTranslate(x, y)
        picture.alpha = (255 * a).toInt().coerceIn(0, 255)
        c.drawBitmap(b, matrix, picture)
        picture.alpha = 255
    }

    private fun drawVinyl(c: Canvas, x: Float, y: Float, r: Float, a: Float) {
        fill.color = 0xFF16161C.toInt()
        fill.alpha = (255 * a).toInt()
        c.drawCircle(x, y, r, fill)
        fill.style = Paint.Style.STROKE
        fill.strokeWidth = r * 0.006f
        fill.color = Color.WHITE
        for (i in 0..5) {
            fill.alpha = (26 * a).toInt()
            c.drawCircle(x, y, r * (0.5f + i * 0.085f), fill)
        }
        fill.style = Paint.Style.FILL
        fill.color = 0xFFFF5C39.toInt()
        fill.alpha = (255 * a).toInt()
        c.drawCircle(x, y, r * 0.36f, fill)
        fill.color = Color.WHITE
        drawNote(c, x, y, r * 0.36f, time * 40f % 360, a)
    }

    // ---------- waiting screen and messages ----------

    private fun drawIdle(c: Canvas, a: Float) {
        val e = ease(a)
        val cy = h * 0.4f + sin(time * 0.9f) * h * 0.012f - (1 - e) * h * 0.06f
        val art = artWaiting
        if (art != null) drawArt(c, art, w / 2, cy, h * 0.42f, 0f, e) else {
            for (i in 0..4) {
                val f = (time / 5f + i / 5f) % 1f
                drawNote(c, w / 2 + (i - 2) * h * 0.12f + sin(time + i) * h * 0.02f, cy + h * 0.16f - f * h * 0.34f,
                    h * (0.05f + 0.012f * (i % 3)), sin(time * 1.4f + i) * 14, sin(f * PI.toFloat()) * 0.35f * e)
            }
            drawNote(c, w / 2, cy, h * 0.2f, sin(time * 1.2f) * 5, e)
        }
        val logo = artLogo
        if (logo != null) drawArt(c, logo, w / 2, h * 0.68f, h * 0.3f, 0f, e)
        else label(c, context.getString(R.string.app_name), w / 2, h * 0.7f, h * 0.06f, e, true)
        label(c, context.getString(R.string.how_to), w / 2, h * 0.785f, h * 0.031f, e * 0.8f, false)
        label(c, "\u2068$deviceName\u2069", w / 2, h * 0.835f, h * 0.031f, e, true)
    }

    private fun drawToast(c: Canvas, now: Long, dt: Float) {
        noteShow = near(noteShow, if (now < noteUntil) 1f else 0f, 9f, dt)
        val t = note ?: return
        if (noteShow < 0.01f) return
        textPaint.textSize = h * 0.028f
        textPaint.typeface = bold
        val img = if (noteSync) artSync else null
        val half = textPaint.measureText(t) / 2 + h * 0.035f
        val extra = if (img != null) h * 0.05f else 0f
        val y = h * 0.93f + (1 - noteShow) * h * 0.03f
        fill.color = Color.BLACK
        fill.alpha = (150 * noteShow).toInt()
        c.drawRoundRect(w / 2 - half, y - h * 0.032f, w / 2 + half + extra, y + h * 0.032f, h * 0.032f, h * 0.032f, fill)
        fill.color = Color.WHITE
        label(c, t, w / 2, y + h * 0.01f, h * 0.028f, noteShow, true)
        img?.let { drawArt(c, it, w / 2 + half + h * 0.01f, y, h * 0.05f, 0f, noteShow) }
    }
}
