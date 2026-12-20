package com.roothitech

import android.webkit.CookieManager
import com.lagradost.api.Log
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

class HdPornFull : MainAPI() {
    override var mainUrl = "https://www.hdpornfull.com"
    override var name = "HdPornFull"
    override val hasMainPage = true
    override var lang = "en"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)

    /** No User-Agent: CloudflareKiller sends the WebView agent itself. */
    private val pageHeaders = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    // Category archives: /<slug>/?filter=latest, paged by /<slug>/page/N/?filter=latest
    // (verified: 25 cards on /?filter=latest, 40 on category pages).
    override val mainPage = mainPageOf(
        "$mainUrl/?filter=latest" to "Latest Videos",
        "$mainUrl/0day/?filter=latest" to "0Day",
        "$mainUrl/amateur/?filter=latest" to "Amateur",
        "$mainUrl/anal/?filter=latest" to "Anal",
        "$mainUrl/big-tits/?filter=latest" to "Big Tits",
        "$mainUrl/blowjob/?filter=latest" to "Blowjob",
        "$mainUrl/full-movie/?filter=latest" to "Full Movie",
        "$mainUrl/milf/?filter=latest" to "MILF",
        "$mainUrl/hd-porn/?filter=latest" to "HD Porn",
        "$mainUrl/asian/?filter=latest" to "Asian",
        "$mainUrl/interracial/?filter=latest" to "Interracial",
        "$mainUrl/threesome/?filter=latest" to "Threesome"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = pagedUrl(request.data, page)
        val document = fetchDocument(url)
        if (document == null) {
            Log.e(name, "getMainPage: no HTML for $url")
            return newHomePageResponse(
                list = HomePageList(name = request.name, list = emptyList(), isHorizontalImages = true),
                hasNext = false
            )
        }
        val home = document.select("article.loop-video").mapNotNull { it.toSearchResult() }
        Log.d(name, "getMainPage ${request.name} page $page: ${home.size} cards from $url")
        return newHomePageResponse(
            list = HomePageList(name = request.name, list = home, isHorizontalImages = true),
            hasNext = hasNextPage(document, page)
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val encoded = URLEncoder.encode(query.trim(), Charsets.UTF_8.name())
        val url = if (page <= 1) "$mainUrl/?s=$encoded" else "$mainUrl/page/$page/?s=$encoded"
        val document = fetchDocument(url)
        if (document == null) {
            Log.e(name, "search('$query') page $page: no HTML for $url")
            return newSearchResponseList(emptyList(), false)
        }
        val results = document.select("article.loop-video").mapNotNull { it.toSearchResult() }
        Log.d(name, "search('$query') page $page: ${results.size} cards from $url")
        return newSearchResponseList(results, hasNextPage(document, page))
    }

    private fun pagedUrl(data: String, page: Int): String {
        if (page <= 1) return data
        return try {
            val uri = URI(data)
            val path = uri.path.orEmpty().trimEnd('/')
            val query = uri.query
            val base = if (path.isEmpty()) "$mainUrl/page/$page/" else "$mainUrl$path/page/$page/"
            if (query.isNullOrBlank()) base else "$base?$query"
        } catch (_: Exception) {
            data
        }
    }

    private fun hasNextPage(document: Document, page: Int): Boolean {
        val next = page + 1
        if (document.selectFirst("link[rel=next][href*='/page/$next/']") != null) return true
        if (document.selectFirst("a[rel=next]") != null) return true
        return document.select("article.loop-video").size >= 20
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val anchor = selectFirst("a[href][title]") ?: selectFirst("a[href]") ?: return null
        val href = fixUrlNull(anchor.attr("href")) ?: return null
        if (!href.startsWith("http")) return null

        val title = sequenceOf(
            anchor.attr("title"),
            selectFirst("header.entry-header")?.text(),
            selectFirst("img")?.attr("alt"),
            anchor.text()
        ).filterNotNull().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null

        val posterUrl = sequenceOf(
            attr("data-main-thumb"),
            selectFirst("img.video-main-thumb")?.attr("src"),
            selectFirst("img")?.attr("src")
        ).filterNotNull().map { it.trim() }.firstOrNull { it.startsWith("http") }

        return newMovieSearchResponse(title, "$href|${posterUrl.orEmpty()}", TvType.NSFW) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val parts = url.split("|", limit = 2)
        val pageUrl = fixUrl(parts[0])
        val storedPoster = parts.getOrNull(1)?.takeIf { it.startsWith("http") }
        val document = fetchDocument(pageUrl) ?: return null

        val rawTitle = sequenceOf(
            document.selectFirst("h1.entry-title")?.text(),
            document.selectFirst("meta[property=og:title]")?.attr("content"),
            document.title()
        ).filterNotNull().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        val title = cleanTitle(rawTitle)
        val poster = storedPoster
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")
            ?: document.select("article.loop-video img.video-main-thumb").firstOrNull()?.attr("src")
        val description = document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotEmpty() }

        val duration = parseDuration(document)
        val tags = document.select(".entry-tags a").map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
            .ifEmpty {
                document.selectFirst(".entry-tags")?.text()
                    ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
            }
        val actors = document.select("a[href*=/actor/]")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() && !it.equals("Actors", ignoreCase = true) }
            .distinct()
        val recommendations = document.select("article.loop-video")
            .mapNotNull { it.toSearchResult() }
            .take(20)

        return newMovieLoadResponse(title, pageUrl, TvType.NSFW, "$pageUrl|${poster.orEmpty()}") {
            this.posterUrl = poster
            this.posterHeaders = mapOf("Referer" to "$mainUrl/")
            this.plot = description
            this.tags = tags
            this.duration = duration
            this.recommendations = recommendations
            addActors(actors)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = fixUrl(data.substringBefore("|"))
        val document = fetchDocument(pageUrl)
        if (document == null) Log.e(name, "loadLinks: no HTML for $pageUrl")
        var found = false

        // Real player: div.video-player > div.responsive-player > iframe (LuluStream).
        // Other iframes on the page are ads (handskeeping, coinzilla, base64 data URLs).
        val playerUrl = document?.let { doc ->
            sequenceOf(
                doc.selectFirst("div.video-player iframe[src]")?.attr("src"),
                doc.selectFirst("div.responsive-player iframe[src]")?.attr("src"),
                doc.selectFirst("iframe[src*=lulustream]")?.attr("src"),
                doc.selectFirst("iframe[src*=luplaylu]")?.attr("src")
            ).mapNotNull { it?.trim()?.takeIf { s -> s.startsWith("http") } }
                .map { fixUrl(it) }
                .firstOrNull()
        }

        if (playerUrl != null) {
            Log.d(name, "Player embed: $playerUrl (embed UA=$USER_AGENT)")
            val embed = fetchEmbed(playerUrl, pageUrl)
            if (embed == null) {
                Log.e(name, "Embed page failed: $playerUrl")
            } else {
                val (embedUrl, embedHtml) = embed
                val origin = originOf(embedUrl)
                Log.d(name, "Embed final URL: $embedUrl")
                // The signed HLS token belongs to the user agent that opened the embed,
                // so it must also be the user agent the player uses.
                val streams = HdPornFullExtractor.extractStreams(embedHtml)
                for (streamUrl in streams) {
                    val code = verifyStream(streamUrl, embedUrl, origin)
                    Log.d(name, "Stream $streamUrl -> HTTP $code")
                    if (code != 200 && code != 206) continue
                    callback.invoke(
                        newExtractorLink(
                            source = name,
                            name = "$name - LuluStream",
                            url = streamUrl,
                            type = if (streamUrl.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = embedUrl
                            this.quality = Qualities.Unknown.value
                            this.headers = mapOf(
                                "User-Agent" to USER_AGENT,
                                "Referer" to embedUrl,
                                "Origin" to origin
                            )
                        }
                    )
                    found = true
                }
                if (!found) {
                    Log.e(name, "No verified stream for $embedUrl, trying the extractors")
                    loadExtractor(playerUrl, pageUrl, subtitleCallback, { link ->
                        found = true
                        callback.invoke(link)
                    })
                }
            }
        } else {
            Log.e(name, "No LuluStream iframe found on $pageUrl")
        }

        // Extra sources: the page also lists file-host mirrors (StreamTape, DoodStream).
        if (!found && document != null) {
            val mirrors = document.select("a[href]").mapNotNull { fixUrlNull(it.attr("href")) }
                .filter { mirror ->
                    listOf("streamtape.", "dood.", "doodstream.", "lulustream.").any { mirror.contains(it, true) }
                }
                .distinct()
            for (mirror in mirrors) {
                try {
                    loadExtractor(mirror, pageUrl, subtitleCallback, { link ->
                        found = true
                        callback.invoke(link)
                    })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(name, "Mirror extractor failed: ${e.message}")
                }
            }
        }

        return found
    }

    /**
     * Opens the embed page with a plain OkHttp call, so the exact [USER_AGENT] string is
     * sent on the whole redirect chain. Returns the final URL and the HTML.
     */
    private suspend fun fetchEmbed(url: String, referer: String): Pair<String, String>? =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .header("Referer", referer)
                    .build()
                app.baseClient.newCall(request).execute().use { response ->
                    val finalUrl = response.request.url.toString()
                    val body = response.body?.string()
                    Log.d(name, "Embed $url -> HTTP ${response.code}, final $finalUrl")
                    if (body.isNullOrBlank()) null else finalUrl to body
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(name, "Embed request failed for $url: ${e.message}")
                null
            }
        }

    /** GET with the same headers the player will send. 301/302 here means a wrong token. */
    private suspend fun verifyStream(streamUrl: String, referer: String, origin: String): Int =
        withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(streamUrl)
                    .header("User-Agent", USER_AGENT)
                    .header("Referer", referer)
                    .header("Origin", origin)
                    .header("Accept", "*/*")
                    .build()
                app.baseClient.newCall(request).execute().use { it.code }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(name, "Stream check failed: ${e.message}")
                -1
            }
        }

    private fun originOf(url: String): String = try {
        URI(url).let { "${it.scheme}://${it.rawAuthority}" }
    } catch (_: Exception) {
        mainUrl
    }

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("""\s*[-|]\s*HDPornfull\.com\s*$""", RegexOption.IGNORE_CASE), "")
        .trim()

    private fun fixUrlNull(url: String?): String? {
        val clean = url?.trim()?.replace("&amp;", "&") ?: return null
        if (clean.isEmpty()) return null
        return try {
            if (clean.startsWith("http")) clean else fixUrl(clean)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseDuration(document: Document): Int? {
        val iso = document.selectFirst("meta[itemprop=duration]")?.attr("content")
        if (!iso.isNullOrBlank()) {
            val m = Regex("""P(?:(\d+)D)?T(?:(\d+)H)?(?:(\d+)M)?""").find(iso)
            if (m != null) {
                val days = m.groupValues[1].toIntOrNull() ?: 0
                val hours = m.groupValues[2].toIntOrNull() ?: 0
                val minutes = m.groupValues[3].toIntOrNull() ?: 0
                val total = days * 24 * 60 + hours * 60 + minutes
                if (total > 0) return total
            }
        }
        val text = document.selectFirst("meta[property=og:description]")?.attr("content")
            ?: document.text()
        val clock = Regex("""Duration:\s*(\d{1,2}):(\d{2}):(\d{2})""").find(text)
        if (clock != null) {
            val hours = clock.groupValues[1].toIntOrNull() ?: 0
            val minutes = clock.groupValues[2].toIntOrNull() ?: 0
            val total = hours * 60 + minutes
            if (total > 0) return total
        }
        return null
    }

    // ---------------------------------------------------------------- fetching

    /**
     * Fast path: plain HTTP with the cookies and the user agent of the browser session
     * that already passed the challenge. Returns null when the session is gone.
     */
    private suspend fun plainFetch(url: String): String? {
        val ua = sessionUserAgent ?: return null
        val cookie = sessionCookie ?: return null
        val headers = pageHeaders + mapOf("User-Agent" to ua, "Cookie" to cookie)
        return try {
            val response = withTimeoutOrNull(PLAIN_TIMEOUT_MS) {
                app.get(url, headers = headers, timeout = PLAIN_TIMEOUT_MS)
            }
            if (response == null) {
                Log.e(name, "Plain GET timeout for $url")
                return null
            }
            val body = response.text
            if (response.code == 200 && !isChallengeHtml(body)) {
                Log.d(name, "Plain GET $url -> 200 (${body.length} chars)")
                body
            } else {
                Log.d(name, "Plain GET $url -> ${response.code}, session is stale")
                sessionCookie = null
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(name, "Plain GET failed for $url: ${e.message}")
            sessionCookie = null
            null
        }
    }

    /**
     * One request through CloudflareKiller. Returns the HTML and stores the session.
     */
    private suspend fun killerFetch(url: String, limitMs: Long): String? {
        val response = try {
            withTimeoutOrNull(limitMs) {
                cfMutex.withLock {
                    val started = System.currentTimeMillis()
                    val res = app.get(
                        url,
                        headers = pageHeaders,
                        interceptor = cfKiller,
                        timeout = limitMs
                    )
                    Log.d(
                        name,
                        "Killer GET $url -> ${res.code} (${res.text.length} chars, ${System.currentTimeMillis() - started} ms)"
                    )
                    res
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(name, "Killer GET failed for $url: ${e.message}")
            null
        }

        if (response == null) {
            Log.e(name, "Killer GET timeout for $url (${limitMs} ms)")
            return null
        }
        val body = response.text
        if (response.code != 200 || isChallengeHtml(body)) {
            Log.e(name, "Killer GET $url -> ${response.code}, still challenged")
            return null
        }
        // Keep the browser session so the next pages skip the challenge.
        // The user agent must be the one the killer's WebView used, never a mixed one.
        WebViewResolver.webViewUserAgent?.takeIf { it.isNotBlank() }?.let { sessionUserAgent = it }
        (currentCookie() ?: killerCookie())?.let { sessionCookie = it }
        challengeSolved = true
        Log.d(
            name,
            "Session saved (ua=${sessionUserAgent?.take(40)}..., cookie=${!sessionCookie.isNullOrBlank()})"
        )
        return body
    }

    private suspend fun fetchHtml(url: String): String? {
        plainFetch(url)?.let { return it }

        var limitMs = if (challengeSolved) LATER_ATTEMPT_MS else FIRST_ATTEMPT_MS
        for (attempt in 1..MAX_ATTEMPTS) {
            killerFetch(url, limitMs)?.let { return it }
            Log.e(name, "Attempt $attempt/$MAX_ATTEMPTS failed for $url")
            if (attempt < MAX_ATTEMPTS) delay(RETRY_DELAY_MS)
            limitMs = LATER_ATTEMPT_MS
        }
        Log.e(name, "Cloudflare not passed after $MAX_ATTEMPTS tries for $url (silent challenge only, no Turnstile)")
        return null
    }

    private suspend fun fetchDocument(url: String): Document? {
        val html = fetchHtml(url) ?: return null
        val document = Jsoup.parse(html, url)
        Log.d(name, "Parsed $url: ${document.select("article.loop-video").size} cards, title='${document.title()}'")
        return document
    }

    private fun currentCookie(): String? = runCatching {
        CookieManager.getInstance().getCookie(mainUrl)
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /** Backup: the cookies the killer saved for this host. */
    private fun killerCookie(): String? = runCatching {
        cfKiller.getCookieHeaders(mainUrl).values("Cookie").joinToString("; ")
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun isChallengeHtml(html: String): Boolean {
        val head = html.take(4000).lowercase()
        return head.contains("just a moment") ||
            head.contains("cf-mitigated") ||
            head.contains("challenge-platform") ||
            head.contains("cf_chl_opt") ||
            head.contains("verify you are human") ||
            head.contains("attention required")
    }

    private companion object {
        /**
         * One killer for the whole app run: its init clears all WebView cookies, so a new
         * instance per provider would throw away the clearance and solve it again.
         */
        private val cfKiller by lazy { CloudflareKiller() }

        /** One request passes the killer at a time to avoid the known parallel deadlock. */
        private val cfMutex = Mutex()

        @Volatile private var challengeSolved = false
        @Volatile private var sessionCookie: String? = null
        @Volatile private var sessionUserAgent: String? = null

        const val MAX_ATTEMPTS = 3
        const val FIRST_ATTEMPT_MS = 40_000L
        const val LATER_ATTEMPT_MS = 20_000L
        const val PLAIN_TIMEOUT_MS = 20_000L
        const val RETRY_DELAY_MS = 2_000L
    }
}
