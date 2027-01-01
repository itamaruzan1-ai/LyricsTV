package com.ozan.lyricstv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.view.KeyEvent
import kotlin.math.abs
import kotlin.math.exp

/** One row of the settings. Without [act] it only tells something. */
class Row(val title: String, val icon: Int = 0, val note: String? = null, val value: String? = null, val on: Boolean? = null,
          val header: Boolean = false,
          /** three pictures side by side; they unfold only while [unfold] */
          val cards: List<Card>? = null, val unfold: Boolean = true, val act: (() -> Unit)? = null)

/** One of several choices: [art] is the illustrator's picture, [icon] stands in for it. */
class Card(val title: String, val note: String, val art: Bitmap?, val icon: Int, val chosen: Boolean, val pick: () -> Unit)

/** A page of the settings; [rows] is asked again after every change. */
class Page(val title: String, val rows: () -> List<Row>)

/**
 * Everything that lies above the music for a moment: the player's buttons, the small bubble
 * in the corner, and the glass panel of the settings.
 */
class Overlay(private val ctx: Context, private val bold: Typeface) {
    private var w = 1f
    private var h = 1f
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val inkPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val clip = Path()
    private val matrix = Matrix()
    private val icons = HashMap<Int, Bitmap>()

    /** the two colours of the cover on the screen */
    var lead = 0xFFC8622F.toInt()
    var second = 0xFF7A2A63.toInt()
    private val leadNow = FloatArray(3)
    private val secondNow = FloatArray(3)
    private var tinted = false

    private fun near(a: Float, b: Float, rate: Float, dt: Float): Float {
        val v = a + (b - a) * (1 - exp(-rate * dt))
        return if (abs(b - v) < 0.0005f) b else v
    }

    private fun ease(x: Float): Float { val v = x.coerceIn(0f, 1f); return v * v * (3 - 2 * v) }

    private fun towards(now: FloatArray, to: Int, k: Float): Int {
        for (i in 0..2) now[i] += ((to shr (16 - 8 * i) and 255) - now[i]) * k
        return Color.rgb(now[0].toInt().coerceIn(0, 255), now[1].toInt().coerceIn(0, 255), now[2].toInt().coerceIn(0, 255))
    }

    private var one = 0
    private var two = 0

    fun size(nw: Float, nh: Float) { w = nw; h = nh; icons.clear() }

    /** White pictures of the icons; only their shape is used, the colour comes from the paint. */
    private fun icon(id: Int): Bitmap = icons.getOrPut(id) {
        val n = (h * 0.045f).toInt().coerceAtLeast(24)
        val b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        ctx.getDrawable(id)!!.apply { setBounds(0, 0, n, n); draw(Canvas(b)) }
        b.extractAlpha()
    }

    private fun drawIcon(c: Canvas, id: Int, x: Float, y: Float, size: Float, colour: Int, a: Float, tint: Boolean = false) {
        if (a <= 0.003f) return
        val b = icon(id)
        inkPaint.shader = if (!tint) null else LinearGradient(x + size / 2, y - size / 2, x - size / 2, y + size / 2, one, two, Shader.TileMode.CLAMP)
        inkPaint.color = colour
        inkPaint.alpha = (255 * a).toInt().coerceIn(0, 255)
        rect.set(x - size / 2, y - size / 2, x + size / 2, y + size / 2)
        c.drawBitmap(b, null, rect, inkPaint)
        inkPaint.shader = null
    }


    private fun write(c: Canvas, s: String, x: Float, y: Float, size: Float, a: Float, strong: Boolean, align: Paint.Align, room: Float) {
        if (a <= 0.003f || s.isEmpty()) return
        text.textSize = size
        text.typeface = if (strong) bold else Typeface.DEFAULT
        text.textAlign = align
        text.alpha = (255 * a).toInt().coerceIn(0, 255)
        val t = TextUtils.ellipsize(s, text, room, TextUtils.TruncateAt.END)
        c.drawText(t, 0, t.length, x, y, text)
    }

    /** [glass] paints the moving colours behind everything, already out of focus. */
    fun draw(c: Canvas, dt: Float, now: Long, x: Float, playing: Boolean, party: Boolean, glass: (Canvas) -> Unit) {
        val k = if (tinted) 1 - exp(-2.5f * dt) else 1f
        tinted = true
        // the colours of the cover, made bright enough to be read on dark glass
        one = towards(leadNow, CoverColours.readable(lead), k)
        two = towards(secondNow, CoverColours.readable(second), k)
        drawControls(c, dt, now, x, playing, party)
        drawPanel(c, dt, glass)
        drawBubble(c, dt, now, glass)
    }

    // ---------- the player's buttons ----------

    private var until = 0L
    private var shown = 0f
    private var spot = PLAY
    private val grow = FloatArray(5)
    private var partyShow = 0f
    /** something made of glass is on the screen */
    val glassy get() = open || slide > 0.01f || say > 0.01f || Ticks.now() < sayUntil
    val controls get() = until > Ticks.now()
    /** how much of the buttons is seen */
    val controlsShow get() = shown

    fun showControls(at: Int? = null) {
        if (!controls) spot = at ?: PLAY
        until = Ticks.now() + 4500
    }

    fun hideControls() { until = 0 }
    fun step(right: Boolean) { spot = (spot + if (right) 1 else -1).coerceIn(0, 4); showControls() }
    fun chosen(): Int { showControls(); return spot }

    private fun drawControls(c: Canvas, dt: Float, now: Long, x: Float, playing: Boolean, party: Boolean) {
        shown = near(shown, if (now < until && !open) 1f else 0f, 8f, dt)
        partyShow = near(partyShow, if (party) 1f else 0f, 6f, dt)
        if (shown < 0.01f) return
        val a = ease(shown)
        val y = h * 0.908f + (1 - a) * h * 0.02f
        for (i in 0..4) {
            grow[i] = near(grow[i], if (i == spot) 1f else 0f, 14f, dt)
            val f = grow[i]
            val cx = x + (i - 2) * h * 0.083f
            val r = h * 0.031f * (1 + 0.14f * f)
            fill.style = Paint.Style.FILL
            fill.color = Color.WHITE
            fill.alpha = (255 * a * (0.14f + 0.81f * f)).toInt()
            val lit = if (i == SPARK) partyShow else 0f
            if (lit < 1f) c.drawCircle(cx, y, r, fill)
            if (lit > 0f) {
                fill.shader = LinearGradient(cx + r, y - r, cx - r, y + r, one, two, Shader.TileMode.CLAMP)
                fill.alpha = (255 * a * lit).toInt()
                c.drawCircle(cx, y, r, fill)
                fill.shader = null
                fill.style = Paint.Style.STROKE
                fill.strokeWidth = h * 0.003f
                fill.color = Color.WHITE
                fill.alpha = (255 * a * lit * f).toInt()
                c.drawCircle(cx, y, r + h * 0.004f, fill)
                fill.style = Paint.Style.FILL
            }
            val id = when (i) { SPARK -> R.drawable.i_spark; 1 -> R.drawable.i_prev; PLAY -> if (playing) R.drawable.i_pause else R.drawable.i_play; 3 -> R.drawable.i_next; else -> R.drawable.i_gear }
            // dark on the white circle, white on everything else
            val dark = f * (1 - lit)
            drawIcon(c, id, cx, y, r * 1.12f, CoverColours.mix(0xFFFFFF, 0x1A1418, dark) or (255 shl 24), a)
        }
    }

    // ---------- the bubble ----------

    private var saying = ""
    private var sayingLit = false
    private var sayUntil = 0L
    private var say = 0f

    /** Two seconds in the corner. [lit] paints the sparkle in the colours of the cover. */
    fun bubble(s: String, lit: Boolean, ms: Long = 2000) { saying = s; sayingLit = lit; sayUntil = Ticks.now() + ms }

    private fun drawBubble(c: Canvas, dt: Float, now: Long, glass: (Canvas) -> Unit) {
        say = near(say, if (now < sayUntil) 1f else 0f, if (now < sayUntil) 9f else 6f, dt)
        if (say < 0.01f) return
        val a = ease(say)
        text.textSize = h * 0.028f
        text.typeface = bold
        val wide = text.measureText(saying) + h * 0.115f
        // beside the settings when they are open, never over their title
        val right = w - h * 0.055f - (w * 0.32f + h * 0.02f) * ease(slide)
        val top = h * 0.05f - (1 - a) * h * 0.02f
        val tall = h * 0.072f
        pane(c, right - wide, top, right, top + tall, tall / 2, a, glass)
        drawIcon(c, R.drawable.i_spark, right - h * 0.045f, top + tall / 2, h * 0.036f, Color.WHITE, if (sayingLit) a else a * 0.6f, sayingLit)
        write(c, saying, right - h * 0.078f, top + tall * 0.64f, h * 0.028f, a, true, Paint.Align.RIGHT, wide)
    }

    /** Dark glass: the soft colours behind it go on moving, without the sharp words. */
    private fun pane(c: Canvas, l: Float, t: Float, r: Float, b: Float, round: Float, a: Float, glass: (Canvas) -> Unit) {
        clip.rewind()
        clip.addRoundRect(l, t, r, b, round, round, Path.Direction.CW)
        val layer = a < 0.995f
        if (layer) c.saveLayerAlpha(l - 2, t - 2, r + 2, b + 2, (255 * a).toInt())
        c.save()
        c.clipPath(clip)
        glass(c)
        c.drawColor(0x730E0A10)
        // light caught by the upper edge of the glass
        fill.shader = LinearGradient(0f, t, 0f, t + (b - t) * 0.3f, 0x1EFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
        fill.alpha = 255
        c.drawRect(l, t, r, b, fill)
        fill.shader = null
        c.restore()
        fill.style = Paint.Style.STROKE
        fill.strokeWidth = h * 0.0014f
        fill.color = Color.WHITE
        fill.alpha = 54
        c.drawRoundRect(l, t, r, b, round, round, fill)
        fill.style = Paint.Style.FILL
        if (layer) c.restore()
    }

    // ---------- the settings ----------

    private val pages = ArrayList<Page>()
    private val marks = ArrayList<Int>()
    private var rows: List<Row> = emptyList()
    private var title = ""
    private var mark = 0
    private var slide = 0f
    private var turn = 1f
    private var scroll = 0f
    private var light = Float.NaN
    private var lightTall = 0f
    private val knobs = HashMap<String, Float>()
    private var unfolded = 0f
    private var card = 0
    private val rise = FloatArray(3)
    private val glow = FloatArray(3)
    val open get() = pages.isNotEmpty()

    fun openPage(p: Page) {
        hideControls()
        marks += mark
        pages += p
        arrive(0)
    }

    private fun arrive(at: Int) {
        val p = pages.last()
        title = p.title
        rows = p.rows()
        mark = at
        if (rows.getOrNull(mark)?.act == null) mark = rows.indexOfFirst { it.act != null }.coerceAtLeast(0)
        turn = 0f
        scroll = 0f
        light = Float.NaN
    }

    fun back() {
        pages.removeAt(pages.lastIndex)
        val at = marks.removeAt(marks.lastIndex)
        if (open) arrive(at)
    }

    fun close() { pages.clear(); marks.clear() }

    /** Something outside has changed what the rows say. */
    fun refresh() {
        if (!open) return
        rows = pages.last().rows()
        mark = mark.coerceIn(0, rows.lastIndex)
        if (rows[mark].act == null) mark = rows.indices.filter { rows[it].act != null }.minByOrNull { abs(it - mark) } ?: 0
    }

    fun key(code: Int, first: Boolean) {
        val cards = rows.getOrNull(mark)?.cards
        val was = mark
        when (code) {
            // from right to left, as they are read
            KeyEvent.KEYCODE_DPAD_LEFT -> if (cards != null) card = (card + 1).coerceAtMost(cards.lastIndex)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (cards != null) card = (card - 1).coerceAtLeast(0)
            KeyEvent.KEYCODE_DPAD_DOWN -> ((mark + 1)..rows.lastIndex).firstOrNull { rows[it].act != null }?.let { mark = it }
            KeyEvent.KEYCODE_DPAD_UP -> (mark - 1 downTo 0).firstOrNull { rows[it].act != null }?.let { mark = it }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (first) {
                if (cards != null) cards[card].pick() else rows.getOrNull(mark)?.act?.invoke()
                refresh()
            }
        }
        // arriving at the cards, the chosen one is first
        if (mark != was) rows[mark].cards?.let { l -> card = l.indexOfFirst { it.chosen }.coerceAtLeast(0) }
    }

    private fun tall(r: Row) = h * when {
        r.cards != null -> 0.212f * ease(unfolded)
        r.header -> 0.062f
        r.note != null -> 0.088f
        else -> 0.062f
    }

    private fun drawPanel(c: Canvas, dt: Float, glass: (Canvas) -> Unit) {
        slide = near(slide, if (open) 1f else 0f, if (open) 8f else 10f, dt)
        if (slide < 0.004f) { slide = if (open) slide else 0f; if (!open) return }
        turn = near(turn, 1f, 9f, dt)
        c.drawColor(Color.argb((95 * slide).toInt(), 0, 0, 0))
        val gap = h * 0.035f
        val wide = w * 0.32f
        val right = w - gap + (1 - slide) * (wide + gap * 2)
        val left = right - wide
        val top = gap
        val bottom = h - gap
        pane(c, left, top, right, bottom, h * 0.032f, 1f, glass)
        val edge = right - h * 0.032f
        val begin = left + h * 0.032f
        unfolded = near(unfolded, if (rows.any { it.cards != null && it.unfold }) 1f else 0f, 8f, dt)
        val a = ease(turn)
        write(c, title, edge, top + h * 0.072f, h * 0.04f, a, true, Paint.Align.RIGHT, wide * 0.85f)
        val listTop = top + h * 0.098f
        val room = bottom - h * 0.015f - listTop

        // keep the chosen row, and the heading above it, in sight
        var y = 0f
        var from = 0f
        var size = 0f
        rows.forEachIndexed { i, r -> if (i == mark) { from = y; size = tall(r) }; y += tall(r) }
        val all = y
        val want = if (all <= room) 0f else (from + size / 2 - room / 2).coerceIn(0f, all - room)
        scroll = if (light.isNaN()) want else near(scroll, want, 9f, dt)
        light = if (light.isNaN()) from else near(light, from, 16f, dt)
        lightTall = if (lightTall == 0f) size else near(lightTall, size, 16f, dt)

        c.save()
        c.clipRect(left, listTop, right, bottom - h * 0.012f)
        c.translate((1 - a) * h * 0.02f, listTop - scroll)
        if (rows.getOrNull(mark)?.act != null) {
            fill.color = Color.WHITE
            // the cards show by themselves which one is chosen
            fill.alpha = ((if (rows[mark].cards != null) 0 else 66) * a).toInt()
            val s = h * 0.013f
            c.drawRoundRect(left + s, light + h * 0.002f, right - s, light + lightTall - h * 0.002f, h * 0.02f, h * 0.02f, fill)
        }
        y = 0f
        val whole = a
        rows.forEachIndexed { i, r ->
            val t = tall(r)
            val mid = y + t / 2
            // a row that leaves the glass fades instead of being cut
            val at = mid - scroll
            val a = whole * ease((at / t - 0.1f) / 0.4f) * ease(((room - at) / t - 0.1f) / 0.4f)
            if (r.cards != null) {
                if (unfolded > 0.01f) drawCards(c, r.cards, left + h * 0.022f, right - h * 0.022f, y, a * ease((unfolded - 0.25f) / 0.75f), i == mark, dt)
            } else if (r.header) {
                write(c, r.title, edge, y + t * 0.76f, h * 0.0255f, 0.82f * a, true, Paint.Align.RIGHT, wide)
            } else {
                val hot = i == mark
                c.save()
                // the chosen row comes a little closer
                val near = if (hot) 1f - (abs(light - y) / t).coerceIn(0f, 1f) else 0f
                c.scale(1 + 0.02f * near, 1 + 0.02f * near, (left + right) / 2, mid)
                val b = a * if (hot || r.act == null) 1f else 0.86f
                val spark = r.icon == R.drawable.i_spark
                if (r.icon != 0) drawIcon(c, r.icon, edge - h * 0.016f, mid, h * if (spark) 0.034f else 0.029f, Color.WHITE, if (spark && r.on == true) a else b * 0.8f, spark && r.on == true)
                val tx = if (r.icon != 0) edge - h * 0.052f else edge
                var end = begin
                if (r.on != null) { drawSwitch(c, r, begin, mid, a, dt); end += h * 0.075f }
                text.textSize = h * 0.027f
                text.typeface = bold
                val need = text.measureText(r.title)
                val line = if (r.note != null) mid - h * 0.004f else mid + h * 0.0095f
                write(c, r.title, tx, line, h * 0.027f, b, hot, Paint.Align.RIGHT, tx - end)
                r.note?.let { write(c, it, tx, mid + h * 0.0265f, h * 0.0195f, 0.58f * a, false, Paint.Align.RIGHT, tx - end) }
                r.value?.let { write(c, it, begin, mid + h * 0.0085f, h * 0.0225f, 0.6f * a, false, Paint.Align.LEFT, (tx - need - h * 0.02f - begin).coerceAtLeast(h * 0.05f)) }
                c.restore()
            }
            y += t
        }
        c.restore()
    }

    private val artPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    private fun drawCards(c: Canvas, cards: List<Card>, left: Float, right: Float, y: Float, a: Float, here: Boolean, dt: Float) {
        val gap = h * 0.012f
        val cw = (right - left - gap * (cards.size - 1)) / cards.size
        val top = y + h * 0.008f
        val ch = h * 0.19f
        val round = h * 0.022f
        cards.forEachIndexed { i, k ->
            rise[i] = near(rise[i], if (here && i == card) 1f else 0f, 13f, dt)
            glow[i] = near(glow[i], if (k.chosen) 1f else 0f, 9f, dt)
            val r = right - i * (cw + gap)
            val l = r - cw
            val cx = (l + r) / 2
            val cy = top + ch / 2
            c.save()
            c.scale(1 + 0.03f * rise[i], 1 + 0.03f * rise[i], cx, cy)
            if (glow[i] > 0.01f) {
                // a soft halo in the colours of the cover
                fill.shader = LinearGradient(r, top, l, top + ch, one, two, Shader.TileMode.CLAMP)
                for (n in 5 downTo 1) {
                    val g = n * h * 0.0022f
                    fill.alpha = (30 * a * glow[i]).toInt()
                    c.drawRoundRect(l - g, top - g, r + g, top + ch + g, round + g, round + g, fill)
                }
                fill.alpha = (84 * a * glow[i]).toInt()
                c.drawRoundRect(l, top, r, top + ch, round, round, fill)
                fill.shader = null
            }
            fill.color = Color.WHITE
            fill.alpha = ((20 + (50 - 26 * glow[i]) * rise[i]) * a).toInt()
            c.drawRoundRect(l, top, r, top + ch, round, round, fill)
            if (glow[i] > 0.01f) {
                fill.style = Paint.Style.STROKE
                fill.strokeWidth = h * 0.0022f
                fill.alpha = (235 * a * glow[i]).toInt()
                c.drawRoundRect(l, top, r, top + ch, round, round, fill)
                fill.style = Paint.Style.FILL
            }
            val quiet = a * (0.72f + 0.28f * maxOf(rise[i], glow[i]))
            val size = h * 0.1f
            val art = k.art
            if (art != null) {
                artPaint.alpha = (255 * quiet).toInt()
                rect.set(cx - size / 2, top + h * 0.012f, cx + size / 2, top + h * 0.012f + size)
                c.drawBitmap(art, null, rect, artPaint)
            } else drawIcon(c, k.icon, cx, top + h * 0.06f, h * 0.05f, Color.WHITE, quiet)
            write(c, k.title, cx, top + h * 0.142f, h * 0.0255f, quiet, true, Paint.Align.CENTER, cw - gap)
            write(c, k.note, cx, top + h * 0.17f, h * 0.0178f, 0.72f * quiet, false, Paint.Align.CENTER, cw - gap / 2)
            c.restore()
        }
    }

    private fun drawSwitch(c: Canvas, r: Row, x: Float, y: Float, a: Float, dt: Float) {
        val to = if (r.on == true) 1f else 0f
        val k = near(knobs[r.title] ?: to, to, 13f, dt)
        knobs[r.title] = k
        val tw = h * 0.056f
        val th = h * 0.033f
        fill.color = Color.WHITE
        fill.alpha = (56 * a).toInt()
        c.drawRoundRect(x, y - th / 2, x + tw, y + th / 2, th / 2, th / 2, fill)
        if (k > 0f) {
            // the colours of the song
            fill.shader = LinearGradient(x + tw, y, x, y, one, two, Shader.TileMode.CLAMP)
            fill.alpha = (255 * a * k).toInt()
            c.drawRoundRect(x, y - th / 2, x + tw, y + th / 2, th / 2, th / 2, fill)
            fill.shader = null
        }
        fill.color = Color.WHITE
        fill.alpha = (255 * a).toInt()
        c.drawCircle(x + th / 2 + (tw - th) * k, y, th * 0.39f, fill)
    }

    companion object {
        const val SPARK = 0
        const val PREV = 1
        const val PLAY = 2
        const val NEXT = 3
        const val GEAR = 4
    }
}
