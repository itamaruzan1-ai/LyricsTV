package com.ozan.lyricstv

import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Asks every source at once, shows the first good answer and upgrades it when a better one
 * (word by word) arrives.
 */
class LyricsRepo(cacheRoot: File) {
    private val dir = File(cacheRoot, "lyrics").apply { mkdirs() }

    suspend fun load(title: String, artist: String, album: String, durationMs: Long, show: suspend (Lyrics) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            val file = File(dir, key(title, artist, durationMs))
            val cached = read(file)
            if (cached != null) {
                show(cached)
                if (cached.wordSync || System.currentTimeMillis() - file.lastModified() < RECHECK_MS) return@withContext true
            }
            val found = mutableListOf<Lyrics>()
            val lock = Mutex()
            var shown: Lyrics? = cached
            var choice: Lyrics? = null
            val name = cleanTitle(title)
            val who = mainArtist(artist)
            val sec = (durationMs / 1000.0).roundToInt()
            coroutineScope {
                fun ask(f: () -> Lyrics?) = launch {
                    val r = runCatching { f() }.getOrNull() ?: return@launch
                    if (!LyricsParser.plausible(r.lines, title, artist, durationMs)) return@launch
                    lock.withLock {
                        found += r
                        val best = LyricsParser.best(found) ?: return@withLock
                        choice = best
                        val ready = LyricsParser.settle(best, found)
                        val old = shown
                        if (old == null || ready.rank > old.rank || (old !== cached && ready != old)) {
                            shown = ready
                            show(ready)
                        }
                    }
                }
                ask { lrclibExact(title, artist, album, sec) ?: lrclibExact(name, who, "", sec) }
                ask { lrclibSearch(name, who, durationMs) }
                ask { betterLyrics(name, artist, album, sec) }
                ask { appleTimed(title, artist, album, durationMs) }
                ask { lyricsPlus(name, artist, album, durationMs) }
                ask { unison(name, who, sec) }
            }
            val last = choice?.let { LyricsParser.settle(it, found) }
            if (last != null && (cached == null || last.rank >= cached.rank)) write(file, last)
            shown != null
        }

    // ---------- sources ----------

    private fun lrclibExact(title: String, artist: String, album: String, sec: Int): Lyrics? {
        val o = json(Net.url("https://lrclib.net/api/get", "track_name" to title, "artist_name" to artist,
            "album_name" to album, "duration" to if (sec > 0) "$sec" else "")) ?: return null
        return lrc(o.str("syncedLyrics"), "LRCLIB", LyricsParser.RANK_EXACT_LINES)
    }

    private fun lrclibSearch(title: String, artist: String, durationMs: Long): Lyrics? {
        val body = Net.text(Net.url("https://lrclib.net/api/search", "track_name" to title, "artist_name" to artist)) ?: return null
        val list = JSONArray(body)
        val hit = (0 until list.length()).map { list.getJSONObject(it) }
            .filter { it.str("syncedLyrics").isNotEmpty() }
            .map { it to if (durationMs > 0) abs(it.optDouble("duration", 0.0) * 1000 - durationMs) else 0.0 }
            .filter { it.second < 5000 }
            .minByOrNull { it.second }?.first ?: return null
        return lrc(hit.str("syncedLyrics"), "LRCLIB", 40)
    }

    private fun betterLyrics(title: String, artist: String, album: String, sec: Int): Lyrics? {
        val o = json(Net.url("https://api.betterlyrics.org/getLyrics", "s" to title, "a" to artist,
            "al" to album, "d" to if (sec > 0) "$sec" else "")) ?: return null
        return ranked(LyricsParser.ttml(o.str("ttml")), "Better Lyrics", 90, 45)
    }

    private fun unison(title: String, artist: String, sec: Int): Lyrics? {
        val o = json(Net.url("https://unison.betterlyrics.org/lyrics", "song" to title, "artist" to artist,
            "duration" to if (sec > 0) "$sec" else "")) ?: return null
        val d = o.optJSONObject("data") ?: return null
        val body = d.str("lyrics")
        val lines = if (body.trimStart().startsWith("<")) LyricsParser.ttml(body) else LyricsParser.lrc(body)
        return ranked(lines, "Unison", 80, 42)
    }

    /**
     * Apple times its lyrics against one exact recording. So first find which recording is
     * playing (same name, same album, same length), then ask for the timing made for it.
     */
    private fun appleTimed(title: String, artist: String, album: String, durationMs: Long): Lyrics? {
        if (durationMs <= 0) return null
        for (country in listOf("IL", "US")) {
            val o = json(Net.url("https://itunes.apple.com/search", "term" to "${cleanTitle(title)} ${mainArtist(artist)}",
                "entity" to "song", "limit" to "25", "country" to country)) ?: continue
            val list = o.optJSONArray("results") ?: continue
            val hit = (0 until list.length()).mapNotNull { list.optJSONObject(it) }.filter {
                LyricsParser.sameName(cleanTitle(it.str("trackName")), cleanTitle(title)) &&
                    abs(it.optLong("trackTimeMillis") - durationMs) < 1500
            }.minByOrNull {
                abs(it.optLong("trackTimeMillis") - durationMs) + if (LyricsParser.sameName(it.str("collectionName"), album)) 0 else 1000
            } ?: continue
            lyricsPlus(hit.str("trackName"), hit.str("artistName"), hit.str("collectionName"), hit.optLong("trackTimeMillis"),
                "apple", hit.optLong("trackId").toString())?.let { return it.copy(source = "Apple", rank = if (it.wordSync) RANK_APPLE else 55) }
        }
        return null
    }

    private fun lyricsPlus(title: String, artist: String, album: String, durationMs: Long,
                           from: String = "", id: String = ""): Lyrics? {
        val o = json(Net.url("https://lyricsplus.binimum.org/v2/lyrics/get", "title" to title, "artist" to artist,
            "album" to album, "duration" to if (durationMs > 0) "${durationMs / 1000.0}" else "",
            "source" to from, "platformId" to id)) ?: return null
        val rows = o.optJSONArray("lyrics") ?: return null
        var firstSinger: String? = null
        val lines = (0 until rows.length()).mapNotNull { i ->
            val r = rows.optJSONObject(i) ?: return@mapNotNull null
            val start = r.optLong("time", -1)
            if (start < 0) return@mapNotNull null
            val end = start + r.optLong("duration", 0).let { if (it > 0) it else 4000 }
            val full = r.str("text").trim()
            val singer = r.optJSONObject("element")?.str("singer")?.takeIf { it.isNotEmpty() }
            if (firstSinger == null) firstSinger = singer
            val main = mutableListOf<Token>()
            val back = mutableListOf<Token>()
            val parts = r.optJSONArray("syllabus")
            if (parts != null) for (k in 0 until parts.length()) {
                val s = parts.optJSONObject(k) ?: continue
                val at = s.optLong("time", -1)
                if (at < 0 || s.str("text").isEmpty()) continue
                (if (s.optBoolean("isBackground")) back else main) += Token(at, at + s.optLong("duration", 0), s.str("text"))
            }
            val line = if (main.isEmpty()) LyricLine(start, end, full)
            else LyricsParser.build(start, end, main, full.takeIf { it.isNotEmpty() && back.isEmpty() })
            if (line.text.isEmpty()) return@mapNotNull null
            line.copy(
                backing = back.takeIf { it.isNotEmpty() }?.let { LyricsParser.build(it.first().start, it.maxOf(Token::end), it, null) },
                second = singer != null && singer != firstSinger && singer != "v1000",
            )
        }.sortedBy { it.start }
        return ranked(lines, "LyricsPlus", 85, 44)
    }

    private fun lrc(src: String, source: String, rank: Int): Lyrics? =
        LyricsParser.lrc(src).takeIf { it.isNotEmpty() }?.let { Lyrics(it, source, rank) }

    private fun ranked(lines: List<LyricLine>, source: String, word: Int, line: Int): Lyrics? {
        if (lines.isEmpty()) return null
        val l = Lyrics(lines, source, line)
        return if (l.wordSync) l.copy(rank = word) else l
    }

    private fun json(url: String): JSONObject? = Net.text(url)?.let { runCatching { JSONObject(it) }.getOrNull() }
    private fun JSONObject.str(k: String) = if (isNull(k)) "" else optString(k, "")

    // ---------- cache ----------

    private fun key(t: String, a: String, d: Long) = MessageDigest.getInstance("SHA-1")
        .digest("$t|$a|${d / 3000}".toByteArray()).joinToString("") { "%02x".format(it) }

    private fun enc(l: LyricLine): JSONObject = JSONObject().put("s", l.start).put("e", l.end).put("t", l.text)
        .put("w", JSONArray().apply { l.words.forEach { put(it.start); put(it.end); put(it.from); put(it.to) } })
        .put("d", l.second).apply { l.backing?.let { put("b", enc(it)) } }

    private fun dec(o: JSONObject): LyricLine {
        val w = o.getJSONArray("w")
        return LyricLine(o.getLong("s"), o.getLong("e"), o.getString("t"),
            (0 until w.length() / 4).map { Word(w.getLong(it * 4), w.getLong(it * 4 + 1), w.getInt(it * 4 + 2), w.getInt(it * 4 + 3)) },
            o.optJSONObject("b")?.let(::dec), o.optBoolean("d"))
    }

    private fun read(f: File): Lyrics? = runCatching {
        if (!f.exists()) return null
        val o = JSONObject(f.readText())
        val a = o.getJSONArray("lines")
        Lyrics((0 until a.length()).map { dec(a.getJSONObject(it)) }, o.getString("source"), o.getInt("rank"), o.getLong("shift"))
    }.getOrNull()

    private fun write(f: File, l: Lyrics) {
        runCatching {
            f.writeText(JSONObject().put("shift", l.shiftMs).put("source", l.source).put("rank", l.rank)
                .put("lines", JSONArray().apply { l.lines.forEach { put(enc(it)) } }).toString())
            dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(400)?.forEach { it.delete() }
        }
    }

    companion object {
        private const val RANK_APPLE = LyricsParser.RANK_APPLE
        private const val RECHECK_MS = 3L * 24 * 3600 * 1000
        private val extras = Regex("\\s*[(\\[][^)\\]]*(feat|ft\\.|with |remaster|version|edit|mono|stereo|deluxe|bonus|prod)[^)\\]]*[)\\]]", RegexOption.IGNORE_CASE)
        private val tail = Regex("\\s+-\\s+.*(remaster|version|edit|mono|stereo|single|deluxe).*$", RegexOption.IGNORE_CASE)

        fun cleanTitle(s: String) = s.replace(extras, "").replace(tail, "").trim().ifEmpty { s }

        fun mainArtist(s: String): String {
            var t = s
            for (sep in listOf(" feat. ", " ft. ", " & ", ", ", " עם ")) t = t.substringBefore(sep)
            return t.trim().ifEmpty { s }
        }
    }
}
