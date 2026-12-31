package com.ozan.lyricstv

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object Net {
    fun url(base: String, vararg q: Pair<String, String>): String =
        base + q.filter { it.second.isNotEmpty() }
            .joinToString("&", "?") { it.first + "=" + URLEncoder.encode(it.second, "UTF-8") }

    fun bytes(url: String, timeout: Int = 7000): ByteArray? = runCatching {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = timeout
            c.readTimeout = timeout
            c.setRequestProperty("User-Agent", "LyricsTV/1.0 (https://github.com/itamaruzan1-ai/LyricsTV)")
            if (c.responseCode == 200) c.inputStream.use { it.readBytes() } else null
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    fun text(url: String, timeout: Int = 7000): String? = bytes(url, timeout)?.toString(Charsets.UTF_8)
}
