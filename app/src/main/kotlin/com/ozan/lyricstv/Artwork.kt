package com.ozan.lyricstv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import java.util.Locale
import org.json.JSONObject

/** A cover ready for drawing: rounded picture plus a tiny blurred copy for the background. */
class Cover(val picture: Bitmap, val blur: Bitmap, val soft: Bitmap,
            /** two to five colours, the leading one first; null for a grey cover */
            val colours: IntArray?) {
    private val print: IntArray by lazy {
        val small = Bitmap.createScaledBitmap(picture, 16, 16, true)
        IntArray(256).also { small.getPixels(it, 0, 16, 0, 0, 16, 16) }
    }

    /** The same artwork, even in another size or compression: songs of one album. */
    fun looksLike(o: Cover?, most: Float = 7f): Boolean {
        if (o == null) return false
        if (o === this) return true
        var sum = 0
        for (i in 0 until 256) for (sh in intArrayOf(0, 8, 16))
            sum += kotlin.math.abs((print[i] shr sh and 255) - (o.print[i] shr sh and 255))
        return sum / 768f < most
    }
}

object Artwork {
    private const val DIM = 0.42f

    fun decode(data: ByteArray): Bitmap? = BitmapFactory.decodeByteArray(data, 0, data.size)

    fun prepare(src: Bitmap, size: Int): Cover {
        val side = minOf(src.width, src.height)
        val crop = Rect((src.width - side) / 2, (src.height - side) / 2, (src.width + side) / 2, (src.height + side) / 2)
        val square = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val full = RectF(0f, 0f, size.toFloat(), size.toFloat())
        Canvas(square).drawBitmap(src, crop, full, Paint(Paint.FILTER_BITMAP_FLAG))
        val round = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = BitmapShader(square, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        Canvas(round).drawRoundRect(full, size * 0.035f, size * 0.035f, p)
        // an out-of-focus copy with the same rounded shape, for melting one cover into another
        val n = 100
        val small = Bitmap.createScaledBitmap(square, n, n, true)
        val px = IntArray(n * n)
        small.getPixels(px, 0, n, 0, 0, n, n)
        repeat(3) { boxBlur(px, n, 4) }
        val hazy = Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888)
        val big = Bitmap.createScaledBitmap(hazy, size / 2, size / 2, true)
        val soft = Bitmap.createBitmap(size / 2, size / 2, Bitmap.Config.ARGB_8888)
        p.shader = BitmapShader(big, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        Canvas(soft).drawRoundRect(0f, 0f, size / 2f, size / 2f, size * 0.0175f, size * 0.0175f, p)
        val dots = IntArray(48 * 48)
        Bitmap.createScaledBitmap(square, 48, 48, true).getPixels(dots, 0, 48, 0, 0, 48, 48)
        return Cover(round, blur(square), soft, CoverColours.palette(dots))
    }

    private fun blur(src: Bitmap): Bitmap {
        val n = 64
        val small = Bitmap.createScaledBitmap(src, n, n, true).copy(Bitmap.Config.ARGB_8888, true)
        val px = IntArray(n * n)
        small.getPixels(px, 0, n, 0, 0, n, n)
        val hsv = FloatArray(3)
        for (i in px.indices) {
            Color.colorToHSV(px[i], hsv)
            hsv[1] = (hsv[1] * 1.35f).coerceAtMost(1f)
            hsv[2] = (hsv[2] * 0.9f + 0.05f).coerceAtMost(0.88f)
            px[i] = Color.HSVToColor(hsv)
        }
        repeat(3) { boxBlur(px, n, 7) }
        // white words need a ground that is dark enough, also under a white or grey cover
        var light = 0f
        for (c in px) light += 0.299f * (c shr 16 and 255) + 0.587f * (c shr 8 and 255) + 0.114f * (c and 255)
        light /= px.size * 255f
        if (light > DIM) {
            val k = (DIM + (light - DIM) * 0.25f) / light
            for (i in px.indices) { val c = px[i]; px[i] = Color.rgb(((c shr 16 and 255) * k).toInt(), ((c shr 8 and 255) * k).toInt(), ((c and 255) * k).toInt()) }
        }
        small.setPixels(px, 0, n, 0, 0, n, n)
        return small
    }

    private fun boxBlur(px: IntArray, n: Int, r: Int) {
        val out = IntArray(px.size)
        fun pass(from: IntArray, to: IntArray, step: Int, row: Int) {
            for (y in 0 until n) for (x in 0 until n) {
                var a = 0; var b = 0; var c = 0
                for (k in -r..r) {
                    val v = from[y * row + (x + k).coerceIn(0, n - 1) * step]
                    a += v shr 16 and 255; b += v shr 8 and 255; c += v and 255
                }
                val m = 2 * r + 1
                to[y * row + x * step] = Color.rgb(a / m, b / m, c / m)
            }
        }
        pass(px, out, 1, n)
        pass(out, px, n, 1)
    }

    /** Sharper cover than the one AirPlay sends, only when the same song is certain. */
    fun sharper(title: String, artist: String, album: String): Bitmap? = runCatching {
        val body = Net.text(Net.url("https://itunes.apple.com/search", "term" to "${LyricsRepo.cleanTitle(title)} ${LyricsRepo.mainArtist(artist)}",
            "entity" to "song", "limit" to "10", "country" to "IL")) ?: return null
        val list = JSONObject(body).getJSONArray("results")
        fun norm(s: String) = s.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }
        val hit = (0 until list.length()).map { list.getJSONObject(it) }.firstOrNull {
            val al = norm(it.optString("collectionName"))
            norm(it.optString("trackName")) == norm(title) && album.isNotBlank() && al.isNotEmpty() && al == norm(album)
        } ?: return null
        Net.bytes(hit.getString("artworkUrl100").replace("100x100", "1200x1200"))?.let(::decode)
    }.getOrNull()
}
