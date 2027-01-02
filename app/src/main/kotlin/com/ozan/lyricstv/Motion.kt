package com.ozan.lyricstv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.util.Log
import android.view.Surface
import android.view.TextureView
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import kotlin.math.abs
import org.json.JSONObject

/** Which of the offered qualities, and where its pieces are. Only text. */
object Playlist {
    class Choice(val url: String, val side: Int, val rate: Int)

    private fun at(base: String, s: String) = URI(base).resolve(s).toString()

    /** Everything a decoder of a small streamer is sure to play: H.264, and just large enough for the cover. */
    fun choose(text: String, base: String, want: Int): Choice? {
        val lines = text.lines().map { it.trim() }
        val all = lines.mapIndexedNotNull { i, l ->
            if (!l.startsWith("#EXT-X-STREAM-INF")) return@mapIndexedNotNull null
            val uri = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return@mapIndexedNotNull null
            val size = Regex("RESOLUTION=(\\d+)x(\\d+)").find(l)?.groupValues ?: return@mapIndexedNotNull null
            val codecs = Regex("CODECS=\"([^\"]*)\"").find(l)?.groupValues?.get(1).orEmpty()
            if (codecs.isNotEmpty() && "avc" !in codecs) return@mapIndexedNotNull null
            val w = size[1].toInt()
            val h = size[2].toInt()
            if (abs(w - h) > w / 20) return@mapIndexedNotNull null
            Choice(at(base, uri), w, Regex("[:,]BANDWIDTH=(\\d+)").find(l)?.groupValues?.get(1)?.toIntOrNull() ?: 0)
        }
        // a little smaller than wanted is better than much larger
        val enough = all.filter { it.side >= want * 0.88 }
        return enough.minWithOrNull(compareBy({ it.side }, { -it.rate })) ?: all.maxByOrNull { it.side }
    }

    /** The files that make up the film, in their order; parts of one file count once. */
    fun pieces(text: String, base: String): List<String> {
        val head = Regex("#EXT-X-MAP:.*?URI=\"([^\"]+)\"").find(text)?.groupValues?.get(1)
        return (listOfNotNull(head) + text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }).map { at(base, it) }.distinct()
    }
}

/**
 * Some albums have a moving cover. It is looked up once for an album, kept on the streamer,
 * and never stands in the way of the music: without it the still cover simply stays.
 */
class MotionCovers(context: Context) {
    private val dir = File(context.cacheDir, "motion").apply { mkdirs() }

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    /** May take long. [still] is the cover on the screen, so that only its own film is taken. */
    fun find(t: Track, still: Cover?): File? = runCatching {
        val name = MessageDigest.getInstance("SHA-1").digest("${norm(t.artist)}|${norm(t.album.ifBlank { t.title })}".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val film = File(dir, "$name.mp4")
        val none = File(dir, "$name.none")
        if (film.length() > 0) { film.setLastModified(System.currentTimeMillis()); return film }
        if (none.exists() && System.currentTimeMillis() - none.lastModified() < 4 * DAY) return null
        val body = Net.text(Net.url(SERVICE, "s" to t.title, "a" to LyricsRepo.mainArtist(t.artist), "al" to t.album,
            "d" to (t.metaDurationMs / 1000).let { if (it > 0) "$it" else "" }), 15_000) ?: return null
        val o = JSONObject(body)
        fun link(k: String) = if (o.isNull(k)) null else o.optString(k).takeIf { it.isNotEmpty() && known(it) }
        val master = link("animated")
        if (master == null) { none.createNewFile(); none.setLastModified(System.currentTimeMillis()); return null }
        // the same picture as on the screen? otherwise it is another edition of the album
        val print = link("static")?.let { Net.bytes(it.replace("1200x1200", "300x300")) }?.let(Artwork::decode)
        if (still != null && print != null && !still.looksLike(Artwork.prepare(print, 200), 14f)) {
            Log.i(TAG, "motion: another cover")
            none.createNewFile()
            return null
        }
        val pick = Playlist.choose(Net.text(master) ?: return null, master, 540) ?: return null
        val parts = Playlist.pieces(Net.text(pick.url) ?: return null, pick.url).filter(::known)
        if (parts.isEmpty() || parts.size > 200) return null
        val part = File(dir, "$name.part")
        var all = 0L
        part.outputStream().use { out -> for (p in parts) all += fetch(p, MOST - all) { b, n -> out.write(b, 0, n) } }
        if (!part.renameTo(film)) return null
        Log.i(TAG, "motion: ${pick.side}, ${all / 1024} KB")
        tidy()
        film
    }.onFailure { Log.i(TAG, "motion: $it") }.getOrNull()

    /** only Apple's own servers are asked for pictures */
    private fun known(u: String) = runCatching { URI(u).let { it.scheme == "https" && (it.host.endsWith(".apple.com") || it.host.endsWith(".mzstatic.com")) } }.getOrDefault(false)

    /** Slowly, so that the Wi-Fi stays free for the music. */
    private fun fetch(url: String, most: Long, sink: (ByteArray, Int) -> Unit): Long {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 7000
            c.readTimeout = 7000
            check(c.responseCode == 200) { "answer ${c.responseCode}" }
            val buf = ByteArray(32 * 1024)
            var n = 0L
            c.inputStream.use { s ->
                while (true) {
                    val k = s.read(buf)
                    if (k < 0) break
                    n += k
                    check(n <= most) { "too large" }
                    sink(buf, k)
                    Thread.sleep(k * 1000L / SPEED)
                }
            }
            return n
        } finally {
            c.disconnect()
        }
    }

    private fun tidy() {
        val l = dir.listFiles { f -> f.name.endsWith(".mp4") }?.sortedByDescending { it.lastModified() } ?: return
        var sum = 0L
        l.forEachIndexed { i, f -> sum += f.length(); if (i > 0 && sum > 120L * 1024 * 1024) f.delete() }
    }

    companion object {
        private const val TAG = "LyricsTV"
        private const val SERVICE = "https://artwork.boidu.dev/"
        private const val DAY = 86_400_000L
        private const val MOST = 40L * 1024 * 1024
        private const val SPEED = 1_200_000L
    }
}

/** Plays one silent film again and again into [view]. Whatever goes wrong, the still cover stays. */
class MotionPlayer(val view: TextureView) : TextureView.SurfaceTextureListener {
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    var file: File? = null
        private set
    private var failed: File? = null
    private var ready = false
    private var running = false
    /** pictures have arrived */
    var alive = false
        private set

    init { view.surfaceTextureListener = this }

    /** Called with every frame of the screen. */
    fun show(f: File?, play: Boolean) {
        if (f != file) { stop(); file = f }
        if (f == null || f == failed) return
        if (player == null && surface != null) begin(f)
        if (ready && play != running) runCatching { if (play) player?.start() else player?.pause(); running = play }
    }

    private fun begin(f: File) {
        val p = MediaPlayer()
        player = p
        runCatching {
            p.setDataSource(f.path)
            p.setSurface(surface)
            p.isLooping = true
            p.setVolume(0f, 0f)
            p.setOnPreparedListener { if (it === player) ready = true }
            p.setOnErrorListener { it, a, b ->
                if (it === player) { Log.i("LyricsTV", "motion: cannot play $a $b"); stop(); failed = f; f.delete() }
                true
            }
            p.prepareAsync()
        }.onFailure { stop(); failed = f }
    }

    fun stop() {
        ready = false
        running = false
        alive = false
        player?.let { p -> player = null; runCatching { p.release() } }
    }

    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) { surface = Surface(t) }
    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean { stop(); surface?.release(); surface = null; return true }
    override fun onSurfaceTextureUpdated(t: SurfaceTexture) { if (running) alive = true }
}
