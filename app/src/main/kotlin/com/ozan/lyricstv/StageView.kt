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
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.TextUtils
import android.view.TextureView
import android.view.ViewGroup
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/** The screen's clock. The demo can slow it down to film the animations frame by frame. */
object Ticks {
    var slow = 1L
    private val zero = android.os.SystemClock.elapsedRealtime()
    /** the moment this frame belongs to; even steps make movements even */
    fun frame(drawing: Long): Long = if (slow == 1L) drawing + android.os.SystemClock.elapsedRealtime() - android.os.SystemClock.uptimeMillis() else now()
    fun now(): Long = if (slow == 1L) android.os.SystemClock.elapsedRealtime() else zero + (android.os.SystemClock.elapsedRealtime() - zero) / slow
}

/** The whole screen: moving cover colours, the cover, and the lyrics. Drawn once per frame. */
class StageView(ctx: Context) : ViewGroup(ctx) {
    // ---------- the moving cover ----------

    private val film = TextureView(ctx)
    private val films = MotionPlayer(film)
    private var filmShow = 0f
    private val round = Path()
    var motion = true

    init {
        setWillNotDraw(false)
        addView(film, LayoutParams(FILM, FILM))
    }

    override fun onMeasure(a: Int, b: Int) {
        super.onMeasure(a, b)
        film.measure(MeasureSpec.makeMeasureSpec(FILM, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(FILM, MeasureSpec.EXACTLY))
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = film.layout(0, 0, FILM, FILM)
    /** the film is drawn in its place in the picture, by [drawFilm] */
    override fun dispatchDraw(c: Canvas) {}

    /** The screen is not seen any more. */
    fun still() { films.show(null, false); filmShow = 0f }

    /** The film lies in [rect], on top of the still cover, and comes softly. */
    private fun drawFilm(c: Canvas, s: Scene?, radius: Float, a: Float, dt: Float) {
        if (!c.isHardwareAccelerated) return
        // when the music ends the film leaves together with its cover
        val want = if (!motion) null else if (s == null) films.file else s.track.motion
        // another song: the old film goes first, and softly
        if (want != films.file && filmShow > 0.01f) filmShow = near(filmShow, 0f, 8f, dt)
        else {
            films.show(want, service?.clock?.playing == true)
            filmShow = if (want == null) 0f else near(filmShow, if (films.alive && coverWas == null) 1f else 0f, 2.6f, dt)
        }
        val f = films.file
        if (f == null) return
        c.save()
        round.rewind()
        round.addRoundRect(rect, radius, radius, Path.Direction.CW)
        c.clipPath(round)
        c.translate(rect.left, rect.top)
        c.scale(rect.width() / FILM, rect.height() / FILM)
        // never quite nothing: a view that is not drawn never gets a surface
        film.alpha = (a * ease(filmShow)).coerceIn(0.004f, 1f)
        drawChild(c, film, drawingTime)
        c.restore()
    }


    var service: Source? = null
    /** general corrections: word-timed and line-timed lyrics are made differently */
    var offsetWord = 0L
    var offsetLine = 0L
    var deviceName = ""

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

    private fun asset(name: String): Bitmap? {
        @Suppress("DiscouragedApi")
        val id = resources.getIdentifier(name, "drawable", context.packageName)
        if (id == 0) return null
        val o = BitmapFactory.Options().apply { inScaled = false }
        return BitmapFactory.decodeResource(resources, id, o)
    }

    // The illustrator's pictures. A missing file is replaced by a simple drawing.
    private val artLogo by lazy { asset("logo_wide") }
    private val artOffline by lazy { asset("offline") }
    private val artVinyl by lazy { asset("vinyl") }
    private val artPause by lazy { asset("pause") }
    private val artSync by lazy { asset("sync") }

    // ---------- lyrics prepared for drawing ----------

    /** [base] is where the letters stand; [cuts] the letters and [edge] how far each begins from the start of the word. */
    private class Spot(val word: Word, val box: RectF, val row: Int, val rtl: Boolean, val base: Float, val cuts: IntArray, val edge: FloatArray,
                       /** 0 for a word that passes, up to 1 for one the singer stays on */
                       val held: Float) {
        /** a word in one piece, whose letters can move by themselves */
        val free get() = cuts.isNotEmpty()
        var whole: Pic? = null
        var letters: Array<Pic>? = null
        var halos: Array<Pic>? = null
        fun drop() { whole = null; letters = null; halos = null }
    }

    /** Letters drawn once into a picture. A picture can stand between two pixels, so it moves evenly where text would step. */
    private class Pic(val b: Bitmap, val x: Float, val y: Float)

    private class Item(val start: Long, val end: Long, val line: LyricLine?, val main: StaticLayout?, val spots: List<Spot>,
                       val back: StaticLayout?, val backSpots: List<Spot>, val rtl: Boolean, val size: Float) {
        var y = Float.NaN
        var glow = 0f
        var open = if (line == null) 0f else 1f
        var top = 0f
        var melt: Letters? = null
        var speed = 0f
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
    private var quietSince = Ticks.now()
    private var pauseShow = 0f
    private var note: String? = null
    private var noteUntil = 0L
    private var noteShow = 0f
    private var noteSync = false

    var hint: String? = null

    fun toast(text: String, sync: Boolean = false) {
        note = text
        noteSync = sync
        noteUntil = Ticks.now() + 1800
        invalidate()
    }

    override fun onSizeChanged(nw: Int, nh: Int, ow: Int, oh: Int) {
        w = nw.toFloat()
        h = nh.toFloat()
        lyricPaint.textSize = h * 0.056f
        backPaint.textSize = h * 0.034f
        scene?.built = null
        leaving = null
        entering = null
        over.size(w, h)
        prepareName()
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
            val row = l.getLineForOffset(it.from)
            val rtl = l.isRtlCharAt(it.from)
            val cuts = cuts(line.text, it)
            val edge = FloatArray(cuts.size) { i -> l.paint.getRunAdvance(line.text, it.from, it.to, l.getLineStart(row), l.getLineEnd(row), rtl, cuts[i]) }
            // a word broken over two rows, or mixed directions inside it: it stays where it is
            val whole = row == l.getLineForOffset(it.to - 1) && edge.isNotEmpty() && abs(edge.last() - r.width()) < 2.5f
            Spot(it, r, row, rtl, l.getLineBaseline(row).toFloat(), if (whole) cuts else IntArray(0), edge, Lyrics.held(it, usual))
        }
    }

    /** The places between the letters, an accent or a vowel sign together with its letter. */
    private fun cuts(text: String, w: Word): IntArray {
        if (w.to <= w.from) return IntArray(0)
        val b = java.text.BreakIterator.getCharacterInstance()
        b.setText(text)
        return (w.from..w.to).filter { it == w.from || it == w.to || b.isBoundary(it) }.toIntArray()
    }

    /** how long a word of this song usually takes */
    private var usual = 400L

    private fun build(lyrics: Lyrics): List<Item> {
        usual = Lyrics.usual(lyrics.lines)
        val out = mutableListOf<Item>()
        var heard = 0L
        val gap = h * 0.036f
        for (line in lyrics.lines) {
            val main = layout(line.text, lyricPaint, line.second)
            val right = (main.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT) != line.second
            if (line.start - heard >= 5000) out += Item(heard, line.start, null, null, emptyList(), null, emptyList(), right, h * 0.095f)
            val back = line.backing?.let { layout(it.text, backPaint, line.second) }
            val size = main.height + gap + (back?.let { it.height + gap * 0.3f } ?: 0f)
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
        val now = Ticks.frame(drawingTime)
        val dt = if (lastFrame == 0L) 0.016f else ((now - lastFrame) / 1000f).coerceIn(0.001f, 0.05f)
        lastFrame = now
        time += dt
        val s = service
        val track = s?.track
        if (track !== scene?.track) {
            scene?.let { leaving = it }
            // the new song takes over from where the old one stood, so nothing jumps
            val split = scene?.split ?: 0f
            val colours = scene?.cover
            val first = scene == null && idle > 0.6f && idleAge > 0.6f
            scene = track?.let { Scene(it) }?.also { it.split = split; it.oldCover = colours }
            // coming from the waiting screen: the logo's lines will turn into the lyrics
            entering = if (first) scene else null
            turn = 0f
            goals = emptyList()
            // after music the logo simply comes back; the opening belongs to opening the app
            if (scene == null) idleAge = OPENED
        }
        idleAge += dt
        idleOut = if (scene == null) 0f else idleOut + dt

        idle = near(idle, if (scene == null) 1f else 0f, 3.5f, dt)
        val glow = (idle > 0.002f || scene?.let { it.oldCover == null && (it.cover == null || it.coverMix < 1f || it.show < 0.99f) } != false)

        leaving?.let {
            it.show = near(it.show, 0f, 4.5f, dt)
            if (it.show < 0.01f) leaving = null
        }
        scene?.let { advance(it, dt) }
        ground(c, glow)

        val playing = s?.clock?.playing == true
        playScale = near(playScale, if (playing) 1f else 0.9f, 7f, dt)
        // hold the screen on during music and for three minutes after it; then let the screensaver rest the panel
        if (playing) quietSince = now
        val hold = now - quietSince < 180_000
        if (keepScreenOn != hold) post { keepScreenOn = hold }
        val paused = scene != null && !playing && (scene?.age ?: 0f) > 1.5f
        pauseShow = near(pauseShow, if (paused) 1f else 0f, 7f, dt)

        drawCover(c, dt)
        meltFrame++
        val pos = (s?.clock?.positionMs(now) ?: 0L) 
        leaving?.let { drawSong(c, it, pos + shift(it), dt, true) }
        scene?.let { drawSong(c, it, pos + shift(it), dt, false) }
        if (idle > 0.002f) drawIdle(c, idle)
        drawBars(c, pos, dt)
        drawToast(c, now, dt)
        scene?.cover?.let {
            // a grey cover gives silver
            over.lead = it.colours?.get(0) ?: 0xFFE2DDD8.toInt()
            over.second = it.colours?.get(1) ?: 0xFFA8A29E.toInt()
        }
        if (over.glassy) fog(glow, pos, dt) else fogAge = -1f
        over.draw(c, dt, now, w * (0.5f - 0.265f * ease(scene?.split ?: 0f)), playing, party) { g -> if (fogAge < 0) ground(g, glow) else behindGlass(g) }

        postInvalidateOnAnimation()
    }

    /** The player's buttons, the bubble and the settings. */
    val over = Overlay(ctx, bold)
    /** the lights of the room follow the music */
    var party = false

    // ---------- what is seen through glass ----------

    private val fogs = Array(2) { Bitmap.createBitmap(FOG_W, FOG_H, Bitmap.Config.ARGB_8888) }
    private val tiny by lazy { Bitmap.createBitmap(FOG_W * 2, FOG_H * 2, Bitmap.Config.ARGB_8888) }
    private var fogTop = 0
    private var fogAge = -1f
    private var fogReady: IntArray? = null
    private var fogBusy = false
    private val fogPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /**
     * The real screen, cover and words included, deep out of focus: a tiny copy is drawn five
     * times a second and blurred on another thread, and one copy melts into the next.
     */
    private fun fog(glow: Boolean, pos: Long, dt: Float) {
        fogReady?.let {
            fogReady = null
            fogTop = 1 - fogTop
            fogs[fogTop].setPixels(it, 0, FOG_W, 0, 0, FOG_W, FOG_H)
            if (fogAge < 0) fogs[1 - fogTop].setPixels(it, 0, FOG_W, 0, 0, FOG_W, FOG_H)
            fogAge = 0f
        }
        if (fogAge >= 0) fogAge += dt
        if (fogBusy || fogAge in 0f..FOG_EVERY) return
        fogBusy = true
        val s = scene
        val c = Canvas(tiny)
        c.scale(tiny.width / w, tiny.height / h)
        ground(c, glow)
        if (s != null && entering == null) {
            drawCover(c, 0f)
            drawSong(c, s, pos + shift(s), 0f, false)
        }
        if (idle > 0.002f) drawIdle(c, idle)
        work.execute {
            runCatching {
                val n = FOG_W * FOG_H
                val px = IntArray(n)
                Bitmap.createScaledBitmap(tiny, FOG_W, FOG_H, true).getPixels(px, 0, FOG_W, 0, 0, FOG_W, FOG_H)
                val rgb = Array(3) { k -> Melt.blur(FloatArray(n) { (px[it] shr (16 - 8 * k) and 255).toFloat() }, FOG_W, FOG_H, 4f) }
                for (i in 0 until n) {
                    val grey = (rgb[0][i] + rgb[1][i] + rgb[2][i]) / 3
                    // glass makes colours a little richer
                    fun v(k: Int) = (grey + (rgb[k][i] - grey) * 1.35f).toInt().coerceIn(0, 255)
                    px[i] = Color.rgb(v(0), v(1), v(2))
                }
                post { fogReady = px; fogBusy = false }
            }.onFailure { post { fogBusy = false } }
        }
    }

    private fun behindGlass(c: Canvas) {
        rect.set(0f, 0f, w, h)
        fogPaint.alpha = 255
        c.drawBitmap(fogs[1 - fogTop], null, rect, fogPaint)
        fogPaint.alpha = (255 * (fogAge / FOG_EVERY).coerceIn(0f, 1f)).toInt()
        c.drawBitmap(fogs[fogTop], null, rect, fogPaint)
    }

    /** the illustrator's pictures of the three rhythms, if they are in the app */
    val rhythms by lazy { listOf("party_slow", "party_beat", "party_wild").map { asset(it) } }

    /** Only the colours, which are soft already. */
    private fun ground(c: Canvas, glow: Boolean) {
        c.drawColor(Color.BLACK)
        if (glow) drawGlow(c)
        // colours of both songs melt into each other
        leaving?.let { backdrop(c, it, if (scene == null) it.show else 1f) }
        scene?.let { backdrop(c, it, if (leaving == null) it.show else 1f - (leaving?.show ?: 0f)) }
        c.drawColor(Color.argb(70, 0, 0, 0))
    }

    private fun shift(s: Scene) = s.track.offsetMs + if (s.built?.wordSync == true) offsetWord else offsetLine

    private fun advance(s: Scene, dt: Float) {
        s.age += dt
        s.show = near(s.show, 1f, 3.2f, dt)
        val cover = s.track.cover
        if (cover !== s.cover) {
            if (s.cover != null) s.oldCover = s.cover
            s.cover = cover
            s.coverMix = 0f
        }
        s.coverMix = near(s.coverMix, 1f, 4f, dt)
        if (s.coverMix == 1f && s.cover != null) s.oldCover = null
        val l = s.track.lyrics
        if (l != null && l !== s.built) {
            val upgrade = s.items.isNotEmpty()
            s.items = build(l)
            s.built = l
            if (!upgrade) s.lyricsShow = 0f
        }
        s.lyricsShow = near(s.lyricsShow, if (s.items.isEmpty()) 0f else 1f, 2.6f, dt)
        val waiting = s.items.isEmpty() && !s.track.searched && s.age < 2.5f
        val hopeful = s === entering && !s.track.searched
        if (!waiting || hopeful) s.split = near(s.split, if (s.items.isEmpty() && !hopeful) 0f else 1f, 3.4f, dt)
        if (s.track.searched && s.items.isEmpty()) s.searchedAge += dt
    }

    // ---------- background ----------

    private fun backdrop(c: Canvas, s: Scene, alpha: Float) {
        val a = ease(alpha)
        s.oldCover?.let { drawBackdrop(c, it.blur, a) }
        s.cover?.let { drawBackdrop(c, it.blur, a * s.coverMix) }
    }

    /** One soft spot of light; five of them in the sunset colours drift through each other. */
    private val spot: Bitmap by lazy {
        val n = 160
        val b = Bitmap.createBitmap(n, n, Bitmap.Config.ALPHA_8)
        val p = Paint().apply {
            val steps = FloatArray(9) { it / 8f }
            val cols = IntArray(9) { val d = 1 - it / 8f; Color.argb((255 * d * d * (3 - 2 * d)).toInt(), 0, 0, 0) }
            shader = android.graphics.RadialGradient(n / 2f, n / 2f, n / 2f, cols, steps, Shader.TileMode.CLAMP)
        }
        Canvas(b).drawRect(0f, 0f, n.toFloat(), n.toFloat(), p)
        b
    }
    private val spotPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val spotColours = intArrayOf(0xFFC8622F.toInt(), 0xFF8E1F3C.toInt(), 0xFF35406B.toInt(), 0xFF7A2A63.toInt(), 0xFFA8432F.toInt())

    private val spotHome = floatArrayOf(0.86f, 0.80f, 0.30f, 0.12f, 0.07f, 0.62f, 0.66f, 0.10f, 0.44f, 0.92f)

    private fun drawGlow(c: Canvas) {
        c.drawColor(0xFF2A1018.toInt())
        // every colour has its own place and only leans around it, almost unseen
        for (i in spotColours.indices) {
            val t = time * (0.16f + 0.028f * i) / 5
            val x = w * (spotHome[i * 2] + 0.13f * sin(t + i * 1.9f))
            val y = h * (spotHome[i * 2 + 1] + 0.13f * sin(t * 0.77f + i * 2.6f + 1f))
            val size = w * 0.5f
            spotPaint.color = spotColours[i]
            spotPaint.alpha = 214
            rect.set(x - size, y - size, x + size, y + size)
            c.drawBitmap(spot, null, rect, spotPaint)
        }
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
        drawTitles(c, s, cx, lift, if (s === entering) a * ease((s.age - 0.35f) / 0.5f) else a, out)
        if (s.items.isNotEmpty()) drawLyrics(c, s, pos, dt, a, out)
        else if (s.searchedAge > 0.4f && !out) {
            val k = ease((s.searchedAge - 0.4f) * 2) * ease((8f - s.searchedAge) / 1.2f) * a * (1 - over.controlsShow)
            if (k > 0.003f) {
                if (s.track.offline) artOffline?.let { drawArt(c, it, w / 2, h * 0.882f, h * 0.055f, 0f, k * 0.8f) }
                label(c, context.getString(if (s.track.offline) R.string.offline else R.string.no_lyrics), w / 2, h * 0.945f, h * 0.028f, 0.65f * k, false)
            }
        }
    }

    private var coverNow: Cover? = null
    private var coverWas: Cover? = null
    private var coverOf: Track? = null
    private var melt = 1f
    private var meltWarp = false
    private var coverShow = 0f
    private var vinylShow = 0f
    private var vinylTurn = 0f
    private var vinylSpeed = 0f
    private var coverX = 0f
    private val mesh = FloatArray((MESH + 1) * (MESH + 1) * 2)

    /**
     * One cover on one spot. When the song changes the picture itself turns into the next one:
     * it goes soft and flows like liquid, the colours cross over, and the new one sharpens.
     */
    private fun drawCover(c: Canvas, dt: Float) {
        val s = scene
        val cover = s?.cover
        if (s != null) coverX = w * (0.5f - 0.265f * ease(s.split))
        if (cover != null && cover !== coverNow) {
            coverWas = coverNow.takeIf { coverShow > 0.05f }
            // the next song of the same album: the cover simply stays where it is
            meltWarp = coverWas != null && coverOf !== s.track && !cover.looksLike(coverWas)
            coverNow = cover
            coverOf = s.track
            melt = 0f
        }
        melt = (melt + dt / if (meltWarp) 1.5f else 0.45f).coerceAtMost(1f)
        if (melt == 1f) coverWas = null
        // a song without a cover: the old one leaves after a moment and a record comes in
        val none = s != null && cover == null && s.age > 1.2f
        val early = s != null && s === entering && s.age < 0.26f
        coverShow = near(coverShow, if (s == null || none || early) 0f else if (coverNow != null) 1f else 0f, if (s === entering) 6.5f else 4.5f, dt)
        vinylShow = near(vinylShow, if (none) 1f else 0f, 4f, dt)
        if (coverShow == 0f && (s == null || none)) coverNow = null

        val cy = h * 0.385f
        val beat = service?.beat ?: 0f
        // the record stops when the music does
        vinylSpeed = near(vinylSpeed, if (service?.clock?.playing == true) 1f else 0f, 3f, dt)
        vinylTurn = (vinylTurn + vinylSpeed * 60 * dt) % 360
        if (vinylShow > 0.003f) {
            val size = h * 0.5f * playScale * (0.86f + 0.14f * vinylShow)
            val v = artVinyl
            if (v != null) drawArt(c, v, coverX, cy, size, vinylTurn, ease(vinylShow)) else drawVinyl(c, coverX, cy, size / 2, ease(vinylShow))
        }
        val now = coverNow
        if (now == null) { if (c.isHardwareAccelerated) still(); return }
        val was = coverWas
        val a = ease(coverShow)
        val bump = if (meltWarp) sin(melt * PI.toFloat()) else 0f
        val small = if (s != null && s === entering) 0.94f else 0.86f
        val size = h * 0.5f * playScale * (small + (1 - small) * a) * (1f + beat * 0.006f + 0.045f * bump)
        rect.set(coverX - size / 2, cy - size / 2, coverX + size / 2, cy + size / 2)
        shadow(c, rect, a)
        if (was == null) {
            paint(c, now.picture, a * if (meltWarp || melt == 1f) 1f else ease(melt), 0f)
        } else if (!meltWarp) {
            paint(c, was.picture, a, 0f)
            paint(c, now.picture, a * ease(melt), 0f)
        } else {
            // sharp old, soft old, soft new, sharp new - each fades in over the one before
            val flow = bump * bump * size * 0.055f
            if (melt < 0.36f) paint(c, was.picture, a, flow)
            if (melt < 0.72f) paint(c, was.soft, a * ease(melt / 0.34f), flow)
            paint(c, now.soft, a * ease((melt - 0.28f) / 0.4f), flow)
            paint(c, now.picture, a * ease((melt - 0.64f) / 0.36f), flow)
        }
        drawFilm(c, s, size * 0.035f, a, dt)
        if (pauseShow > 0.01f) {
            fill.color = Color.BLACK
            fill.alpha = (105 * pauseShow * a).toInt()
            c.drawRoundRect(rect, size * 0.035f, size * 0.035f, fill)
            fill.color = Color.WHITE
        }
        if (pauseShow > 0.01f) artPause?.let { drawArt(c, it, coverX, cy, h * 0.115f * (0.7f + 0.3f * pauseShow), 0f, pauseShow * a) }
    }

    /** Draws into [rect]; [flow] bends the inside like water while the outline stays put. */
    private fun paint(c: Canvas, b: Bitmap, a: Float, flow: Float) {
        if (a <= 0.003f) return
        picture.alpha = (255 * a).toInt().coerceIn(0, 255)
        if (flow < 0.5f) c.drawBitmap(b, null, rect, picture) else {
            var i = 0
            for (y in 0..MESH) for (x in 0..MESH) {
                val u = x / MESH.toFloat()
                val v = y / MESH.toFloat()
                val hold = sin(u * PI.toFloat()) * sin(v * PI.toFloat())
                mesh[i++] = rect.left + u * rect.width() + flow * hold * sin(v * 7f + time * 3.1f)
                mesh[i++] = rect.top + v * rect.height() + flow * hold * sin(u * 6f - time * 2.6f + 1f)
            }
            c.drawBitmapMesh(b, MESH, MESH, mesh, 0, null, 0, picture)
        }
        picture.alpha = 255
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
        val at = clock.positionMs(Ticks.now()).coerceAtMost(total)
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
        val x = (w * 0.475f).roundToInt().toFloat()
        var active = 0
        if (!out) {
            // the list starts moving a touch before the line is sung
            for (i in items.indices) if (items[i].start <= pos + 260) active = i else break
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
        val fresh = s === entering
        var rest = 0
        for (i in items.indices) {
            val it = items[i]
            if (!out) {
                // at rest on a whole pixel, so that letters are sharp
                val target = (anchor + it.top - base).roundToInt().toFloat()
                if (it.y.isNaN()) it.y = if (fresh) target else target + h * 0.12f + (i - active).coerceIn(0, 8) * h * 0.035f
                // lines further down follow a little later, like a wave
                val lag = (i - active).coerceIn(0, 7)
                if (abs(it.y - target) > h * 1.6f) { it.y = target; it.speed = 0f } else {
                    // a spring without a bounce: it starts as softly as it arrives
                    val k = 12.5f - lag * 0.95f
                    val e = it.y - target
                    val m = (it.speed + k * e) * dt
                    val q = exp(-k * dt)
                    it.speed = (it.speed - k * m) * q
                    it.y = target + (e + m) * q
                    if (abs(it.y - target) < 0.05f && abs(it.speed) < 2f) { it.y = target; it.speed = 0f }
                }
                val singing = if (it.line == null) it.open else {
                    val on = pos >= it.start - 60 && (i == active || pos < it.end)
                    if (on) 1f else 0f
                }
                it.glow = near(it.glow, singing, if (singing > it.glow) 11f else 5f, dt)
            }
            val y = it.y - if (out) (1 - a) * h * 0.08f else 0f
            // the pictures of the next words are made before they are needed, one in a frame
            if (!out && i in active..active + 1) prepare(it, i == active)
            else if (it.glow < 0.01f) { it.spots.forEach { sp -> sp.drop() }; it.backSpots.forEach { sp -> sp.drop() } }
            if (y > h || y + it.size < 0) continue
            val mid = y + it.size / 2
            val edge = ease(mid / (h * 0.24f)) * ease((h * 1.0f - mid) / (h * 0.3f))
            // the first rows are made out of the logo's lines, the others follow them
            val n = if (fresh) goals.indexOf(it) else -1
            val q = if (n >= 0) turn - MELT_AT - n * MELT_STEP else 0f
            val intro = when {
                !fresh -> ease(s.lyricsShow)
                n >= 0 -> if (q <= 0f) 0f else 1f
                else -> { rest++; ease((turn - MELT_AT - 0.45f - 0.12f * (rest - 1).coerceAtMost(4)) / 0.6f) }
            }
            val alpha = a * intro * edge
            if (alpha <= 0.004f) continue
            if (it.line == null) {
                if (it.open > 0.02f) drawSolo(c, it, if (it.rtl) x + (w * 0.46f).toInt() else x, y + it.size * it.open * 0.4f, pos, alpha * it.open)
                continue
            }
            val main = it.main ?: continue
            val g = it.glow
            c.save()
            c.translate(x, y)
            val k = 0.94f + 0.06f * g
            c.scale(k, k, if (it.rtl) main.width.toFloat() else 0f, main.height / 2f)
            val melt = it.melt
            if (n >= 0 && melt != null && q < 1f) {
                val fin = ease((q - 0.72f) / 0.28f)
                val level = 0.3f + (if (it.spots.isEmpty()) 0.7f else 0.1f) * g
                // two layers that together are exactly as bright as one
                val full = (level * alpha).coerceIn(0.01f, 1f)
                if (fin < 0.995f) startMelt(melt, bars[n], x, y, k, if (it.rtl) main.width.toFloat() else 0f, main.height / 2f,
                    q, level, alpha * ((1 - (1 - full) / (1 - full * fin)) / full).coerceIn(0f, 1f))
                if (fin > 0.003f) drawText(c, main, lyricPaint, it.spots, pos, alpha * fin, g)
            } else drawText(c, main, lyricPaint, it.spots, pos, alpha, g)
            it.back?.let { b ->
                c.translate(0f, (main.height + h * 0.011f).roundToInt().toFloat())
                drawText(c, b, backPaint, it.backSpots, pos, alpha * 0.8f * if (n >= 0) ease((q - 0.5f) / 0.5f) else 1f, g)
            }
            c.restore()
        }
        if (jobs.isNotEmpty()) finishMelt(c)
        lyricPaint.alpha = 255
    }

    private fun drawText(c: Canvas, l: StaticLayout, p: TextPaint, spots: List<Spot>, pos: Long, alpha: Float, g: Float) {
        p.shader = null
        if (spots.isEmpty()) {
            p.alpha = (255 * alpha * (0.3f + 0.7f * g)).toInt()
            l.draw(c)
            return
        }
        val rest = alpha * (0.3f + 0.1f * g)
        if (g <= 0.01f || spots.any { !it.free }) {
            p.alpha = (255 * rest).toInt()
            l.draw(c)
            if (alpha * g > 0.01f) drawSteady(c, l, p, spots, pos, alpha * g)
            return
        }
        // every word floats up a little as it is sung and stays there; only one that the singer stays on grows
        val sung = alpha * (0.3f + 0.7f * g)
        val over = ((sung - rest) / (1 - rest).coerceAtLeast(0.01f)).coerceIn(0f, 1f)
        val up = (p.textSize * 0.05f).roundToInt() * g
        for (sp in spots) {
            val since = (pos - sp.word.start).toFloat()
            val span = (sp.word.end - sp.word.start).coerceAtLeast(1).toFloat()
            if (sp.held > 0f && since > -100 && since < span + 2300) {
                drawHeld(c, l, p, sp, since, span, rest, sung, over, up, g)
                continue
            }
            val b = sp.whole ?: pic(l, p, sp, 0, sp.cuts.size - 1, 0f).also { sp.whole = it }
            val y = b.y - if (sp.held > 0f) (if (since > 0) up else 0f) else up * glide((since + 40) / max(span * 1.1f, 560f))
            val done = since >= span
            light.alpha = (255 * if (done) sung else rest).toInt()
            c.drawBitmap(b.b, b.x, y, light)
            if (!done && since > 0) {
                light.shader = sweepOver(p, sp, since / span)
                light.alpha = (255 * over).toInt()
                c.drawBitmap(b.b, b.x, y, light)
                light.shader = null
            }
        }
    }

    private val light = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    /** Letters [a] until [b] of a word as a picture, exactly where the text would be; [blur] makes it their glow. */
    private fun pic(l: StaticLayout, p: TextPaint, sp: Spot, a: Int, b: Int, blur: Float): Pic {
        val em = p.textSize
        val pad = em * 0.18f + blur * 2.2f
        val left = if (sp.rtl) sp.box.right - sp.edge[b] else sp.box.left + sp.edge[a]
        val x = floor(left - pad)
        val y = floor(sp.base - em * 1.1f - pad)
        val wide = (sp.edge[b] - sp.edge[a] + 2 * pad + 2).toInt().coerceAtLeast(1)
        val high = (em * 1.55f + 2 * pad).toInt().coerceAtLeast(1)
        val out = Bitmap.createBitmap(wide, high, Bitmap.Config.ALPHA_8)
        p.shader = null
        p.alpha = 255
        if (blur > 0) p.maskFilter = android.graphics.BlurMaskFilter(blur, android.graphics.BlurMaskFilter.Blur.NORMAL)
        Canvas(out).drawTextRun(l.text, sp.cuts[a], sp.cuts[b], l.getLineStart(sp.row), l.getLineEnd(sp.row), left - x, sp.base - y, sp.rtl, p)
        p.maskFilter = null
        return Pic(out, x, y)
    }

    private fun letters(l: StaticLayout, p: TextPaint, sp: Spot) = sp.letters ?: Array(sp.cuts.size - 1) { pic(l, p, sp, it, it + 1, 0f) }.also { sp.letters = it }
    private fun halos(l: StaticLayout, p: TextPaint, sp: Spot) = sp.halos ?: Array(sp.cuts.size - 1) { pic(l, p, sp, it, it + 1, p.textSize * 0.13f) }.also { sp.halos = it }

    private fun prepare(it: Item, now: Boolean) {
        for ((l, p, spots) in listOf(Triple(it.main, lyricPaint, it.spots), Triple(it.back, backPaint, it.backSpots))) {
            if (l == null || spots.any { sp -> !sp.free }) continue
            for (sp in spots) {
                if (sp.whole == null) { sp.whole = pic(l, p, sp, 0, sp.cuts.size - 1, 0f); if (!now) return }
                else if (sp.held > 0f && sp.letters == null) { letters(l, p, sp); return }
                else if (sp.held > 0f && sp.halos == null) { halos(l, p, sp); return }
            }
        }
    }

    /** The light that passes over a word. */
    private fun sweepOver(p: TextPaint, sp: Spot, f: Float): Shader {
        val soft = p.textSize * 0.55f
        val go = f.coerceIn(0f, 1f) * (sp.box.width() + soft)
        if (sp.rtl) {
            matrix.setScale(-soft, 1f)
            matrix.postTranslate(sp.box.right + soft - go, 0f)
        } else {
            matrix.setScale(soft, 1f)
            matrix.postTranslate(sp.box.left - soft + go, 0f)
        }
        sweep.setLocalMatrix(matrix)
        return sweep
    }

    private val lift = FloatArray(64)
    private val rise = FloatArray(64)

    /**
     * A word the singer stays on. As the voice reaches a letter it grows, rises and glows, the
     * others make room for it, and then it slowly comes to rest: one long wave through the word.
     */
    private fun drawHeld(c: Canvas, l: StaticLayout, p: TextPaint, sp: Spot, since: Float, span: Float, rest: Float, sung: Float, over: Float, up: Float, g: Float) {
        val one = letters(l, p, sp)
        val glow = halos(l, p, sp)
        val n = one.size.coerceAtMost(lift.size)
        val em = p.textSize
        val wide = sp.edge.last().coerceAtLeast(1f)
        val power = sp.held * g
        var extra = 0f
        for (i in 0 until n) {
            // since the voice came to this letter
            val t = since - span * 0.92f * sp.edge[i] / wide + 100
            lift[i] = power * glide(t / 900) * (1 - glide((t - 800) / 1500))
            rise[i] = up * glide(t / 750) + 0.035f * em * lift[i]
            extra += (sp.edge[i + 1] - sp.edge[i]) * GROW * lift[i]
        }
        val f = since / span
        // the light first, so that it never lies over a neighbour
        for (pass in 0..1) {
            // how much wider the word is before the letter that is drawn now
            var gone = 0f
            for (i in 0 until n) {
                val w = sp.edge[i + 1] - sp.edge[i]
                val k = 1 + GROW * lift[i]
                val own = w * (k - 1)
                val move = if (sp.rtl) extra / 2 - gone - own / 2 else -extra / 2 + gone + own / 2
                gone += own
                if (pass == 0 && lift[i] < 0.01f) continue
                val x = if (sp.rtl) sp.box.right - sp.edge[i + 1] else sp.box.left + sp.edge[i]
                c.save()
                c.translate(move, -rise[i])
                if (k != 1f) c.scale(k, k, x + w / 2, sp.base)
                if (pass == 0) {
                    val b = glow[i]
                    light.alpha = (125 * lift[i] * sung).toInt().coerceIn(0, 255)
                    c.drawBitmap(b.b, b.x, b.y, light)
                } else {
                    val b = one[i]
                    light.alpha = (255 * if (f < 1f) rest else sung).toInt()
                    c.drawBitmap(b.b, b.x, b.y, light)
                    if (f > 0f && f < 1f) {
                        light.shader = sweepOver(p, sp, f)
                        light.alpha = (255 * over).toInt()
                        c.drawBitmap(b.b, b.x, b.y, light)
                        light.shader = null
                    }
                }
                c.restore()
            }
        }
    }

    /** For the rare line whose words cannot be drawn one by one: only the light moves. */
    private fun drawSteady(c: Canvas, l: StaticLayout, p: TextPaint, spots: List<Spot>, pos: Long, bright: Float) {
        p.alpha = (255 * bright).toInt()
        for (sp in spots) {
            if (pos < sp.word.start) continue
            if (pos < sp.word.end) p.shader = sweepOver(p, sp, (pos - sp.word.start).toFloat() / (sp.word.end - sp.word.start).coerceAtLeast(1))
            c.save()
            c.clipRect(sp.box)
            l.draw(c)
            c.restore()
            p.shader = null
        }
    }

    // ---------- instrumental part ----------

    /**
     * Three quiet dots in the place of a line. They light up one after the other over the
     * length of the solo, breathe slowly, and swell once just before the singing returns.
     */
    private fun drawSolo(c: Canvas, it: Item, edge: Float, cy: Float, pos: Long, a: Float) {
        val left = (it.end - 350 - pos) / 1000f
        val finale = ease(1 - left / 0.9f)
        val swell = 1f + 0.05f * sin(time * 1.9f) + 0.22f * sin(finale * PI.toFloat())
        val fade = a * (1 - ease((finale - 0.55f) / 0.45f))
        val r = h * 0.0105f
        val step = h * 0.042f
        val side = if (it.rtl) -1 else 1
        val cx = edge + side * (r + step)
        val done = ((pos - it.start).toFloat() / (it.end - 1250 - it.start).coerceAtLeast(1)).coerceIn(0f, 1f) * 3
        for (i in 0..2) {
            val on = ease(done - i)
            fill.alpha = (255 * fade * (0.26f + 0.74f * on)).toInt().coerceIn(0, 255)
            c.drawCircle(cx + side * (i - 1) * step * swell, cy, r * (0.92f + 0.08f * on) * swell, fill)
        }
        fill.alpha = 255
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
        fill.color = 0xFF3A3A46.toInt()
        fill.alpha = (255 * a).toInt()
        c.drawCircle(x, y, r * 0.36f, fill)
        fill.color = Color.WHITE
        fill.color = 0xFF16161C.toInt()
        fill.alpha = (255 * a).toInt()
        c.drawCircle(x, y, r * 0.03f, fill)
        fill.color = Color.WHITE
        fill.alpha = 255
    }

    // ---------- waiting screen and messages ----------

    /** Right, top, bottom and left of the three lines inside the 1600x500 logo picture. */
    private val lines = arrayOf(floatArrayOf(1186f, 70f, 1546f, 141f), floatArrayOf(1072f, 190f, 1546f, 280f), floatArrayOf(1283f, 329f, 1546f, 400f))
    private val word = android.graphics.Rect(40, 50, 1020, 440)
    private var idleAge = 0f
    private var idleOut = 0f

    /** The app came to the screen: without music it opens with the three dots. */
    fun opened() {
        if (scene == null && service?.track == null) idleAge = 0f
    }

    /** Starts and stops without a push; for everything that moves in the opening. */
    private fun glide(x: Float): Float { val v = x.coerceIn(0f, 1f); return v * v * v * (v * (6 * v - 15) + 10) }

    /** The name from out of focus to sharp, prepared once: each picture is a little sharper. */
    @Volatile private var hazyName: List<Bitmap> = emptyList()
    private val hazePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        color = Color.WHITE
        xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.ADD)
    }

    private fun prepareName() {
        val logo = artLogo ?: return
        val height = h
        work.execute {
            runCatching {
                val k = height * 0.3f / 500f / 2
                val pad = HAZE_PAD
                val cw = ((word.width() + 2 * pad) * k).toInt()
                val ch = ((word.height() + 2 * pad) * k).toInt()
                val b = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
                val at = RectF(pad * k, pad * k, (pad + word.width()) * k, (pad + word.height()) * k)
                Canvas(b).drawBitmap(logo, word, at, Paint(Paint.FILTER_BITMAP_FLAG))
                val px = IntArray(cw * ch)
                b.getPixels(px, 0, cw, 0, 0, cw, ch)
                val ink = FloatArray(px.size) { (px[it] ushr 24).toFloat() }
                hazyName = floatArrayOf(6f, 4f, 2.4f, 1.2f).map { sigma ->
                    val soft = Melt.blur(ink, cw, ch, sigma * height / 720f / 2)
                    for (i in px.indices) { val v = (soft[i] + 0.5f).toInt().coerceIn(0, 255); px[i] = v shl 24 or 0xFFFFFF }
                    Bitmap.createBitmap(px, cw, ch, Bitmap.Config.ARGB_8888)
                }
            }
        }
    }

    /** [q] 0 = nothing, 1 = the sharp name. The whole word at once, never in parts. */
    private fun drawName(c: Canvas, x: Float, y: Float, k: Float, q: Float, a: Float) {
        val logo = artLogo ?: return
        if (q * a <= 0.003f) return
        rect.set(x + word.left * k, y + word.top * k, x + word.right * k, y + word.bottom * k)
        val soft = hazyName
        if (q >= 0.999f || soft.isEmpty()) {
            picture.alpha = (255 * q * a).toInt()
            c.drawBitmap(logo, word, rect, picture)
            picture.alpha = 255
            return
        }
        val at = q * soft.size
        val i = at.toInt().coerceAtMost(soft.size - 1)
        val f = at - i
        val pad = HAZE_PAD * k
        val wide = RectF(rect.left - pad, rect.top - pad, rect.right + pad, rect.bottom + pad)
        c.saveLayerAlpha(wide, (255 * q * a).toInt())
        hazePaint.alpha = (255 * (1 - f)).toInt()
        c.drawBitmap(soft[i], null, wide, hazePaint)
        hazePaint.alpha = 255 - hazePaint.alpha
        if (i + 1 < soft.size) c.drawBitmap(soft[i + 1], null, wide, hazePaint) else c.drawBitmap(logo, word, rect, hazePaint)
        c.restore()
    }

    /** The name and the hint stand still; only light moves beside them. */
    private fun drawIdle(c: Canvas, a: Float) {
        // they leave quickly when music starts, before the cover comes to their place
        val clear = if (scene != null) 1 - ease(idleOut / 0.3f) else ease(a)
        val k = h * 0.3f / 500f
        drawName(c, w / 2 - 800f * k, h * 0.4f - 245f * k, k, glide((idleAge - idleOut - 2.32f) / 0.6f), clear)
        val help = ease((idleAge - idleOut - 2.55f) / 0.7f) * clear
        howTo(c, h * 0.72f, help)
        label(c, "\u2068$deviceName\u2069", w / 2, h * 0.797f, h * 0.0408f, help, true)
        if (scene == null && idleAge < 0.3f) c.drawColor(Color.argb((255 * (1 - ease(idleAge / 0.3f))).toInt(), 0, 0, 0))
    }

    private class Bar {
        /** left, right, middle height, radius */
        val at = FloatArray(4)
        val speed = FloatArray(4)
        val goal = FloatArray(4)
        var a = 0f
        var lit = 0f
        var halo = 0f

        /** A spring that arrives without swinging past. */
        fun pull(rate: Float, dt: Float) {
            val e = exp(-rate * dt)
            for (i in 0..3) {
                val off = at[i] - goal[i]
                val j = speed[i] + rate * off
                at[i] = goal[i] + (off + j * dt) * e
                speed[i] = (speed[i] - rate * j * dt) * e
            }
        }
    }

    private val bars = Array(3) { Bar() }
    private var entering: Scene? = null
    private var goals: List<Item> = emptyList()
    /** seconds since the words are ready to take the place of the lines */
    private var turn = 0f

    /**
     * Dots that become lines that become words.
     * Opening: three dots pulse in turn, stand up, widen into the logo's lines and make room
     * for the name. Waiting: the lines keep their length and a slow light passes between them.
     * Music: they fly to the place of the lyrics and turn into the first three rows.
     */
    private fun drawBars(c: Canvas, pos: Long, dt: Float) {
        val s = entering
        if (s == null && scene != null) return
        val t = idleAge
        val light = 1f - 1.05f * sin((t - 3.6f).coerceAtLeast(0f) * 0.31f) * ease((t - 3.6f) / 3f)
        if (s == null) {
            for (i in 0..2) {
                place(bars[i], i, t, light)
                bars[i].speed.fill(0f)
                paintBar(c, bars[i], bars[i].a * if (t < OPENED) 1f else ease(idle))
            }
            return
        }
        val pane = (w * 0.46f).toInt().toFloat()
        val px = w * 0.475f
        val ready = s.items.isNotEmpty()
        val none = !ready && s.track.searched
        // better lyrics arrived in the middle: start over, or simply finish if the words are already forming
        if (goals.isNotEmpty() && goals[0] !in s.items) {
            if (turn > MELT_AT) { entering = null; goals = emptyList(); return }
            goals = emptyList()
            turn = 0f
        }
        if (ready && s.age > 0.6f && goals.isEmpty()) {
            goals = s.items.filter { it.main != null && it.end > pos + 500 }.take(3)
            goals.forEach { prepareMelt(it) }
        }
        // the words wait until their shapes are computed
        if (goals.isNotEmpty() && (turn < MELT_AT - 0.02f || goals.all { it.melt != null })) turn += dt
        for (i in 0..2) {
            val b = bars[i]
            val lit = exp(-(light - i) * (light - i) / 0.22f)
            val it = goals.getOrNull(i)
            val row = it?.main
            val rate = 9.2f - 0.8f * i
            if (row != null && !it.y.isNaN()) {
                val k = 0.94f + 0.06f * it.glow
                val pivot = if (it.rtl) row.width.toFloat() else 0f
                val top = it.y + row.height / 2f * (1 - k)
                b.goal[0] = px + pivot + (row.getLineLeft(0) - pivot) * k
                b.goal[1] = px + pivot + (row.getLineRight(0) - pivot) * k
                b.goal[2] = top + (row.getLineTop(0) + row.getLineBottom(0)) / 2f * k
                b.goal[3] = h * 0.0205f
                b.lit = near(b.lit, if (i == 0) 0.55f else 0f, 5f, dt)
                b.a = near(b.a, 1f, 6f, dt)
            } else {
                // waiting for the words, in their place
                val rtl = s.track.title.any { ch -> ch in '\u05D0'..'\u05EA' }
                val len = pane * floatArrayOf(0.66f, 0.84f, 0.48f)[i]
                b.goal[0] = if (rtl) px + pane - len else px
                b.goal[1] = if (rtl) px + pane else px + len
                b.goal[2] = h * (0.335f + 0.102f * i)
                b.goal[3] = h * 0.0185f
                b.lit = near(b.lit, lit, 5f, dt)
                b.a = near(b.a, if (none || goals.isNotEmpty()) 0f else 1f, 5f, dt)
            }
            b.halo = 0.17f * b.lit
            b.pull(rate, dt)
            // from here on the shape is drawn together with its words
            if (it == null || turn <= MELT_AT + i * MELT_STEP) paintBar(c, b, b.a)
        }
        if (turn > MELT_AT + 2 * MELT_STEP + 1.5f || none && bars.all { it.a < 0.01f }) {
            entering = null
            goals.forEach { it.melt = null }
            goals = emptyList()
            s.lyricsShow = 1f
        }
    }

    /** Where line [i] is, [t] seconds after the app opened. */
    private fun place(b: Bar, i: Int, t: Float, light: Float) {
        val u = h / 720f
        val k = h * 0.3f / 500f
        val x = w / 2 - 800f * k
        val y = h * 0.4f - 245f * k
        fun mid(n: Int) = y + (lines[n][1] + lines[n][3]) / 2 * k
        val l = x + lines[i][0] * k
        val r = x + lines[i][2] * k
        val rad = (lines[i][3] - lines[i][1]) / 2 * k
        if (t >= OPENED) {
            b.at[0] = l; b.at[1] = r; b.at[2] = mid(i); b.at[3] = rad
            b.a = 1f
            b.lit = exp(-(light - i) * (light - i) / 0.22f)
            b.halo = 0.17f * b.lit
            return
        }
        // one quarter turn: the right dot goes up, the left one down, the middle one stays
        val side = 1 - i
        val up = glide((t - 0.98f) / 0.72f)
        val grow = glide((t - 1.49f) / 0.72f)
        val slide = glide((t - 1.86f) / 0.82f)
        val far = if (i == 1) 0f else 46 * u + (abs(mid(i) - mid(1)) - 46 * u) * up
        val turn = -PI.toFloat() / 2 * up
        val cx = w / 2 + side * far * cos(turn)
        val beat = sin(PI.toFloat() * ((t - 0.34f - 0.17f * i) / 0.46f).coerceIn(0f, 1f)).let { it * it }
        val rd = 12.6f * u * (1 + 0.1f * beat) * (1 - up) + rad * (0.72f * up + 0.28f * grow)
        val half = rd + ((r - l) / 2 - rd) * grow
        val xc = cx + ((l + r) / 2 - cx) * slide
        b.at[0] = xc - half
        b.at[1] = xc + half
        b.at[2] = mid(1) + side * far * sin(turn)
        b.at[3] = rd
        val rise = if (i == 1) ease((t - 2.3f) / 0.65f) else 0f
        val calm = (0.62f + 0.38f * beat) * (1 - grow) + (if (i == 1) 0.6f else 0.34f) * grow
        b.a = ease((t - 0.12f - 0.07f * i) / 0.32f)
        b.lit = (calm + (1 - calm) * rise - 0.34f) / 0.66f
        b.halo = 0.1f * beat * (1 - grow) + 0.17f * rise
    }

    /** The light around a lit line: one round picture, its halves at the ends and its middle pulled between them. */
    private val haloPicture: Bitmap by lazy {
        val n = 128
        val px = IntArray(n * n) { i ->
            val dx = i % n - 63.5f
            val dy = i / n - 63.5f
            val d = (kotlin.math.sqrt(dx * dx + dy * dy) - 64 * 16f / 50f) / 64 * 50
            val g = if (d < 0) 1f else exp(-d / 8.5f) * ((34 - d) / 20).coerceIn(0f, 1f)
            (255 * g).toInt() shl 24 or 0xFFFFFF
        }
        Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888)
    }
    private val haloPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val haloLeft = android.graphics.Rect(0, 0, 64, 128)
    private val haloMiddle = android.graphics.Rect(63, 0, 65, 128)
    private val haloRight = android.graphics.Rect(64, 0, 128, 128)

    private fun paintBar(c: Canvas, b: Bar, a: Float) {
        if (a <= 0.003f) return
        val (l, r, y, rad) = b.at
        if (b.halo > 0.004f) {
            val reach = rad * 50 / 16
            val from = l + rad
            val to = max(from, r - rad)
            haloPaint.alpha = (255 * a * b.halo).toInt().coerceIn(0, 255)
            rect.set(from - reach, y - reach, from, y + reach)
            c.drawBitmap(haloPicture, haloLeft, rect, haloPaint)
            if (to > from) {
                rect.set(from, y - reach, to, y + reach)
                c.drawBitmap(haloPicture, haloMiddle, rect, haloPaint)
            }
            rect.set(to, y - reach, to + reach, y + reach)
            c.drawBitmap(haloPicture, haloRight, rect, haloPaint)
        }
        fill.alpha = (255 * a * (0.34f + 0.66f * b.lit)).toInt().coerceIn(0, 255)
        c.drawRoundRect(l, y - rad, r, y + rad, rad, rad, fill)
        fill.alpha = 255
    }

    // ---------- a line that turns into words ----------

    /** The shapes of one row of lyrics at half size, and the pictures they are drawn into. */
    private class Letters(val melt: Melt, val cols: Int, val rows: Int, val padX: Float, val padY: Float) {
        // two in turn, so a picture is never changed while the screen still shows it
        val pictures = Array(2) { Bitmap.createBitmap(cols, rows, Bitmap.Config.ALPHA_8) }
        val stride = pictures[0].rowBytes
        val bytes = ByteArray(stride * rows)
        val buffer: ByteBuffer = ByteBuffer.wrap(bytes)
    }

    private fun prepareMelt(item: Item) {
        val text = item.line?.text ?: return
        val second = item.line.second
        val paint = TextPaint(lyricPaint).apply { shader = null; alpha = 255; clearShadowLayer() }
        val unit = h / 720f
        work.execute {
            val made = runCatching {
                val l = layout(text, paint, second)
                val padX = 36 * unit
                val padY = 36 * unit
                val cols = ((l.width + 2 * padX) / 2).toInt() / 4 * 4
                val rows = ((l.height + 2 * padY) / 2).toInt()
                val b = Bitmap.createBitmap(cols, rows, Bitmap.Config.ARGB_8888)
                Canvas(b).apply { scale(0.5f, 0.5f); translate(padX, padY); l.draw(this) }
                val px = IntArray(cols * rows)
                b.getPixels(px, 0, cols, 0, 0, cols, rows)
                val left = (0 until l.lineCount).minOf { l.getLineLeft(it) }
                val right = (0 until l.lineCount).maxOf { l.getLineRight(it) }
                Letters(Melt(cols, rows, 0.5f, padX, padY, ByteArray(px.size) { (px[it] ushr 24).toByte() }, unit,
                    if (item.rtl) right else left, (right - left).coerceAtLeast(1f), item.rtl), cols, rows, padX, padY)
            }.getOrNull()
            post {
                if (made != null) item.melt = made
                // without the shapes the words simply fade in
                else { entering?.lyricsShow = 0f; entering = null; goals = emptyList() }
            }
        }
    }

    private val meltPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { color = Color.WHITE }
    private var meltFrame = 0

    private class Job(val m: Letters, val x: Float, val y: Float, val k: Float, val px: Float, val py: Float, val a: Float, val done: java.util.concurrent.Future<*>)
    private val jobs = ArrayList<Job>(3)

    /** Every row is computed on its own thread while this one goes on drawing; [finishMelt] puts them on the screen. */
    private fun startMelt(m: Letters, b: Bar, x: Float, y: Float, k: Float, px: Float, py: Float, q: Float, level: Float, a: Float) {
        // the line, moved into the coordinates of the row
        val l = (b.at[0] - x - px) / k + px
        val r = (b.at[1] - x - px) / k + px
        val at = (b.at[2] - y - py) / k + py
        val rad = b.at[3] / k
        val lit = b.lit
        jobs += Job(m, x, y, k, px, py, a, work.submit { m.melt.draw(m.bytes, m.stride, l, r, at, rad, q, lit, level) })
    }

    private fun finishMelt(c: Canvas) {
        for (j in jobs) {
            j.done.get()
            val p = j.m.pictures[meltFrame and 1]
            j.m.buffer.rewind()
            p.copyPixelsFromBuffer(j.m.buffer)
            meltPaint.alpha = (255 * j.a).toInt().coerceIn(0, 255)
            rect.set(-j.m.padX, -j.m.padY, j.m.cols * 2 - j.m.padX, j.m.rows * 2 - j.m.padY)
            c.save()
            c.translate(j.x, j.y)
            c.scale(j.k, j.k, j.px, j.py)
            c.drawBitmap(p, null, rect, meltPaint)
            c.restore()
        }
        jobs.clear()
    }

    /** The triangle, and the three arcs from the inner to the outer one. */
    private val airplay by lazy {
        intArrayOf(R.drawable.airplay_base, R.drawable.airplay_1, R.drawable.airplay_2, R.drawable.airplay_3).map {
            // pictures, so that growing them a little is perfectly even
            val n = (h * 0.0635f * 1.6f).toInt().coerceAtLeast(46)
            val b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
            context.getDrawable(it)!!.apply { setBounds(0, 0, n, n); draw(Canvas(b)) }
            b
        }
    }

    /** One right-to-left sentence with the symbol in the middle of it. */
    private fun howTo(c: Canvas, y: Float, a: Float) {
        if (a <= 0.003f) return
        val before = context.getString(R.string.how_before)
        val after = context.getString(R.string.how_after)
        textPaint.textSize = h * 0.0372f
        textPaint.typeface = Typeface.DEFAULT
        textPaint.alpha = (255 * a * 0.8f).toInt()
        val one = textPaint.measureText(before)
        val two = textPaint.measureText(after)
        val icon = h * 0.0635f
        val gap = h * 0.0168f
        var right = w / 2 + (one + two + icon + 2 * gap) / 2
        c.drawText(before, right - one / 2, y, textPaint)
        right -= one + gap
        val mid = y - h * 0.0126f
        val cx = right - icon / 2
        // the arcs go quiet, never below 40%, and come back one after the other, like a signal
        // leaving the triangle; the outer one opens a hair more at the end. Then three seconds of rest
        val p = if (idleAge > 4.7f) (idleAge - 4.7f) % 5.75f else 9f
        val quiet = ease(p / 0.84f)
        airplay.forEachIndexed { i, part ->
            val off = if (i == 0) 0f else quiet * (1 - ease((p - 0.72f - 0.384f * (i - 1)) / 0.9f))
            val last = if (i == 3) sin(PI.toFloat() * ((p - 1.85f) / 0.9f).coerceIn(0f, 1f)) else 0f
            val half = icon / 2 * (1 - 0.05f * off + 0.03f * last * last)
            picture.alpha = (255 * a * (1 - 0.6f * off)).toInt()
            rect.set(cx - half, mid - half, cx + half, mid + half)
            c.drawBitmap(part, null, rect, picture)
        }
        picture.alpha = 255
        right -= icon + gap
        c.drawText(after, right - two / 2, y, textPaint)
    }

    private fun drawToast(c: Canvas, now: Long, dt: Float) {
        // while the timing is being set its instructions stay, and every step says its value
        if (now >= noteUntil) hint?.let { note = it; noteSync = true }
        noteShow = near(noteShow, if (now < noteUntil || hint != null) 1f else 0f, 9f, dt)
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

    private companion object {
        const val MESH = 14
        /** how much a held letter grows */
        const val GROW = 0.1f
        /** the side of the moving cover */
        const val FILM = 540
        const val FOG_W = 96
        const val FOG_H = 54
        const val FOG_EVERY = 0.2f
        private val work = Executors.newFixedThreadPool(3) { r ->
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
                r.run()
            }, "shapes").apply { isDaemon = true }
        }
        /** the moment in which the opening is over and the waiting begins */
        const val OPENED = 3.3f
        const val MELT_AT = 0.34f
        const val MELT_STEP = 0.09f
        /** room for the blur around the name, in the logo's own pixels */
        const val HAZE_PAD = 90
    }
}
