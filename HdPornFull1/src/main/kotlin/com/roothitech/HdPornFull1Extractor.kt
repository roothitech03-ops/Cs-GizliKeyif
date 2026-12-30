package com.roothitech

import com.lagradost.cloudstream3.utils.JsUnpacker
import org.jsoup.Jsoup

/**
 * LuluStream (lulustream.com -> luplaylu.com) embed resolver for the TV clone.
 *
 * The embed page hides the stream inside a packed JS block:
 *   eval(function(p,a,c,k,e,d){ ... }('...',62,NNN,'...'.split('|')))
 * Unpacking it reveals a jwplayer setup with a signed HLS URL
 * (https://cdnXXXX.cdn-tnmr.org/hls2/.../master.m3u8?t=...&s=...).
 * The URL is time limited, so callers must request it per playback.
 */
object HdPornFull1Extractor {
    private val packerSignature = Regex(
        """function\s*\(\s*p\s*,\s*a\s*,\s*c\s*,\s*k\s*,\s*e\s*,\s*d\s*\)""",
        RegexOption.IGNORE_CASE
    )
    private val streamRegex = Regex(
        """https?://[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE
    )

    /** True when the page still has the packed eval script that hides the stream URL. */
    fun hasPackedScript(html: String): Boolean =
        Jsoup.parse(html).select("script").any { packerSignature.containsMatchIn(it.data().ifBlank { it.html() }) }

    /** Returns HLS (and mp4) URLs found in the embed page, m3u8 first and de-duplicated. */
    fun extractStreams(html: String): List<String> {
        val found = LinkedHashSet<String>()
        val scripts = Jsoup.parse(html).select("script")
            .map { it.data().ifBlank { it.html() } }
            .filter { packerSignature.containsMatchIn(it) }

        for (script in scripts) {
            val unpacked = runCatching { JsUnpacker(script).unpack() }.getOrNull() ?: continue
            streamRegex.findAll(unpacked).forEach { found.add(it.value.replace("\\/", "/")) }
        }
        if (found.isEmpty()) {
            streamRegex.findAll(html).forEach { found.add(it.value.replace("\\/", "/")) }
        }
        return found.distinct()
            .sortedByDescending { it.contains(".m3u8", ignoreCase = true) }
    }

    /** Extracts the LuluStream video id from an embed URL, e.g. .../e/8mfgg12b5u21 -> 8mfgg12b5u21. */
    fun embedId(embedUrl: String): String? =
        Regex("""/(?:e|v)/([A-Za-z0-9]+)""").find(embedUrl)?.groupValues?.get(1)
}
