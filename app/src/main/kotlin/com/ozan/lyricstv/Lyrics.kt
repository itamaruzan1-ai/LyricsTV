package com.ozan.lyricstv

import java.io.ByteArrayInputStream
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node

/** A timed piece of a line; [from] until [to] are character positions in the line's text. */
data class Word(val start: Long, val end: Long, val from: Int, val to: Int)

data class LyricLine(
    val start: Long,
    val end: Long,
    val text: String,
    val words: List<Word> = emptyList(),
    val backing: LyricLine? = null,
    /** second singer in a duet */
    val second: Boolean = false,
)

data class Lyrics(val lines: List<LyricLine>, val source: String, val rank: Int, val shiftMs: Long = 0) {
    val wordSync: Boolean get() = lines.any { it.words.size > 1 }

    companion object {
        /** How long a word of this song usually takes. */
        fun usual(lines: List<LyricLine>): Long {
            val all = lines.flatMap { l -> l.words.map { it.end - it.start } }.sorted()
            return if (all.isEmpty()) 400 else all[all.size / 2]
        }

        /**
         * Does the singer stay on this word? 0 for one that passes, up to 1. It has to be long by
         * itself, long for this song, and not only because it has many letters.
         */
        fun held(w: Word, usual: Long): Float {
            val span = w.end - w.start
            val least = maxOf(1000L, usual * 19 / 10, (w.to - w.from) * 150L)
            return if (span < least) 0f else (0.35f + (span - least) / 900f).coerceAtMost(1f)
        }
    }
}

/** One syllable as providers deliver it. */
data class Token(val start: Long, val end: Long, val text: String)

object LyricsParser {

    // ---------- LRC ----------

    private val lineTag = Regex("\\[(\\d+):(\\d+(?:[.:]\\d+)?)]")
    private val wordTag = Regex("<(\\d+):(\\d+(?:[.:]\\d+)?)>")
    private val offsetTag = Regex("\\[offset:\\s*([+-]?\\d+)]", RegexOption.IGNORE_CASE)

    private fun stamp(m: MatchResult): Long {
        val sec = m.groupValues[2].replace(':', '.').toDoubleOrNull() ?: 0.0
        return ((m.groupValues[1].toLongOrNull() ?: 0L) * 60_000 + sec * 1000).toLong()
    }

    fun lrc(src: String): List<LyricLine> {
        val shift = offsetTag.find(src)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        class Raw(val time: Long, val text: String, val tokens: List<Token>)
        val raw = mutableListOf<Raw>()
        for (row in src.lineSequence()) {
            val tags = lineTag.findAll(row).toList()
            if (tags.isEmpty()) continue
            val body = lineTag.replace(row, "")
            val marks = wordTag.findAll(body).toList()
            val text = wordTag.replace(body, "").trim().replace(Regex("\\s+"), " ")
            for (t in tags) {
                val tokens = if (tags.size == 1 && marks.size > 1) marks.mapIndexedNotNull { i, m ->
                    val piece = body.substring(m.range.last + 1, marks.getOrNull(i + 1)?.range?.first ?: body.length)
                    if (piece.isBlank()) null
                    else Token(stamp(m) - shift, (marks.getOrNull(i + 1)?.let(::stamp) ?: 0L) - shift, piece)
                } else emptyList()
                raw += Raw((stamp(t) - shift).coerceAtLeast(0), text, tokens)
            }
        }
        raw.sortBy { it.time }
        val out = mutableListOf<LyricLine>()
        raw.forEachIndexed { i, r ->
            if (r.text.isEmpty()) return@forEachIndexed
            val end = raw.drop(i + 1).firstOrNull { it.time > r.time }?.time ?: (r.time + 8000)
            out += if (r.tokens.isEmpty()) LyricLine(r.time, end, r.text) else build(r.time, end, r.tokens, r.text)
        }
        return out
    }

    // ---------- TTML ----------

    fun time(v: String?): Long? {
        val s = v?.trim()?.removeSuffix("s")?.takeIf { it.isNotEmpty() } ?: return null
        var total = 0.0
        for (p in s.split(":")) total = total * 60 + (p.toDoubleOrNull() ?: return null)
        return (total * 1000 + 0.5).toLong()
    }

    fun ttml(src: String): List<LyricLine> {
        if (src.contains("<!DOCTYPE", ignoreCase = true)) return emptyList()
        val doc = runCatching {
            DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(src.toByteArray()))
        }.getOrNull() ?: return emptyList()
        val rows = doc.getElementsByTagName("p")
        val first = (0 until rows.length).firstNotNullOfOrNull { (rows.item(it) as Element).agent() }
        val out = mutableListOf<LyricLine>()
        for (i in 0 until rows.length) {
            val p = rows.item(i) as Element
            val main = mutableListOf<Token>()
            val back = mutableListOf<Token>()
            val plain = StringBuilder()
            walk(p, main, back, plain, false)
            val start = time(p.getAttribute("begin")) ?: main.firstOrNull()?.start ?: continue
            val end = time(p.getAttribute("end")) ?: main.lastOrNull()?.end ?: (start + 4000)
            val agent = p.agent()
            val second = agent != null && first != null && agent != first && agent != "v1000"
            val backing = back.takeIf { it.isNotEmpty() }?.let {
                build(it.first().start, it.maxOf(Token::end), it, null)
            }?.takeIf { it.text.isNotEmpty() }
            val line = if (main.isNotEmpty()) build(start, end, main, null)
            else LyricLine(start, end, plain.toString().trim().replace(Regex("\\s+"), " "))
            if (line.text.isNotEmpty()) out += line.copy(backing = backing, second = second)
        }
        return out.sortedBy { it.start }
    }

    private fun Element.agent() = getAttribute("ttm:agent").takeIf { it.isNotEmpty() }

    private fun walk(node: Node, main: MutableList<Token>, back: MutableList<Token>, plain: StringBuilder, inBack: Boolean) {
        var n = node.firstChild
        while (n != null) {
            if (n.nodeType == Node.TEXT_NODE) {
                val list = if (inBack) back else main
                val t = n.nodeValue
                if (t.isBlank()) {
                    // white space between spans separates words
                    if (t.isNotEmpty() && list.isNotEmpty()) list[list.size - 1] = list.last().let { it.copy(text = it.text + " ") }
                } else if (!inBack) plain.append(t)
            } else if (n is Element) {
                when (n.getAttribute("ttm:role")) {
                    "x-translation", "x-roman" -> {}
                    "x-bg" -> walk(n, main, back, plain, true)
                    else -> {
                        val b = time(n.getAttribute("begin"))
                        val e = time(n.getAttribute("end"))
                        val nested = n.getElementsByTagName("span").length > 0
                        if (b != null && e != null && !nested) (if (inBack) back else main) += Token(b, e, n.textContent)
                        else walk(n, main, back, plain, inBack)
                    }
                }
            }
            n = n.nextSibling
        }
    }

    // ---------- shared ----------

    /**
     * Joins syllables into a line. When the provider also gives the full line, the syllables
     * are located inside it, because that text has the right spaces and punctuation.
     */
    fun build(start: Long, end: Long, tokens: List<Token>, full: String?): LyricLine {
        val spots = full?.let { locate(it, tokens) }
        val text: String
        val ranges: List<IntRange>
        if (spots != null) {
            text = full
            ranges = spots
        } else {
            val sb = StringBuilder()
            ranges = tokens.map { t ->
                var piece = t.text.replace(Regex("\\s+"), " ")
                if (piece.startsWith(" ") && (sb.isEmpty() || sb.endsWith(" "))) piece = piece.drop(1)
                val from = sb.length + (piece.length - piece.trimStart().length)
                sb.append(piece)
                val to = sb.length - (piece.length - piece.trimEnd().length)
                from until maxOf(from, to)
            }
            text = sb.toString().trimEnd()
        }
        val words = tokens.mapIndexedNotNull { i, t ->
            val r = ranges[i]
            if (r.isEmpty()) return@mapIndexedNotNull null
            val next = tokens.getOrNull(i + 1)?.start ?: end
            val e = if (t.end > t.start) t.end else maxOf(next, t.start + 80)
            Word(t.start, e, r.first, r.last + 1)
        }
        return LyricLine(start, maxOf(end, start + 200), text, words)
    }

    private fun locate(full: String, tokens: List<Token>): List<IntRange>? {
        var at = 0
        return tokens.map { t ->
            val s = t.text.trim()
            if (s.isEmpty()) return@map IntRange.EMPTY
            val i = full.indexOf(s, at)
            if (i < 0) return null
            at = i + s.length
            i until at
        }
    }

    // ---------- choosing between sources ----------

    private fun hebrew(s: String) = s.count { it in '\u05D0'..'\u05EA' }

    /** Rejects lyrics that clearly belong to another song. */
    fun plausible(lines: List<LyricLine>, title: String, artist: String, durationMs: Long): Boolean {
        if (lines.size < 3) return false
        if (lines.last().start <= 0L) return false
        if (durationMs > 0 && lines.last().start > durationMs + 4000) return false
        if (hebrew(title) > 1 && hebrew(artist) > 1 && lines.none { hebrew(it.text) > 1 }) return false
        return true
    }

    private fun bag(l: Lyrics) = l.lines.flatMap {
        it.text.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+"))
    }.filter { it.length > 1 }.toSet()

    fun agreement(a: Lyrics, b: Lyrics): Double {
        val x = bag(a)
        val y = bag(b)
        if (x.isEmpty() || y.isEmpty()) return 1.0
        return x.count { it in y }.toDouble() / minOf(x.size, y.size)
    }

    /** Best result so far. An exact line-timed match vetoes a word-timed one with other words. */
    fun best(found: List<Lyrics>): Lyrics? {
        val exact = found.firstOrNull { it.rank == RANK_EXACT_LINES }
        return found.filter { exact == null || it === exact || agreement(it, exact) >= 0.3 }.maxByOrNull { it.rank }
    }

    private fun plain(s: String) = s.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    /** How much later [b] places the same lines than [a]; null when they cannot be compared. */
    fun delay(a: Lyrics, b: Lyrics): Long? {
        val gaps = mutableListOf<Long>()
        var at = 0
        for (line in a.lines) {
            val key = plain(line.text)
            if (key.length < 4) continue
            for (j in at until minOf(at + 6, b.lines.size)) if (plain(b.lines[j].text) == key) {
                gaps += b.lines[j].start - line.start
                at = j + 1
                break
            }
        }
        if (gaps.size < 5) return null
        gaps.sort()
        val mid = gaps[gaps.size / 2]
        // the distance must be steady along the song, otherwise these are different recordings
        val steady = gaps.count { kotlin.math.abs(it - mid) < 350 }
        return if (steady * 4 >= gaps.size * 3) mid else null
    }

    private fun LyricLine.moved(ms: Long): LyricLine = copy(
        start = (start + ms).coerceAtLeast(0), end = (end + ms).coerceAtLeast(0),
        words = words.map { it.copy(start = it.start + ms, end = it.end + ms) }, backing = backing?.moved(ms))

    /** Moves the chosen lyrics to where most sources agree. Needs two others that say the same. */
    fun settle(chosen: Lyrics, found: List<Lyrics>): Lyrics {
        if (chosen.rank >= RANK_APPLE) return chosen
        val others = found.filter { it !== chosen }.mapNotNull { delay(chosen, it) }.sorted()
        for (d in others) {
            val near = others.filter { kotlin.math.abs(it - d) <= 150 }
            if (near.size >= 2 && near.size * 2 > others.size) {
                val shift = near[near.size / 2]
                return if (kotlin.math.abs(shift) < 120) chosen
                else chosen.copy(lines = chosen.lines.map { it.moved(shift) }, shiftMs = shift)
            }
        }
        return chosen
    }

    fun sameName(a: String, b: String) = plain(a).isNotEmpty() && plain(a) == plain(b)

    const val RANK_EXACT_LINES = 50
    /** timed by Apple for the very recording that is playing */
    const val RANK_APPLE = 100
}
