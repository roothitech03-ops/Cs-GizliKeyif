package com.roothitech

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
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.network.CloudflareKiller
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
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

    /**
     * The site answers every non-browser client with HTTP 403 and the header
     * `cf-mitigated: challenge` (Cloudflare managed challenge). Cloudstream's own
     * [CloudflareKiller] solves it with the app's WebView and then reuses the
     * `cf_clearance` cookie and the WebView user agent for this host.
     */
    private val cfKiller by lazy { CloudflareKiller() }

    /**
     * The home page asks for many sections at the same time. Older Cloudstream builds
     * deadlock when [cfKiller] runs in parallel, so only one request passes the killer
     * at a time. The first one solves the challenge; the rest reuse its cookie.
     */
    private val cfMutex = Mutex()

    /** No User-Agent: the killer sets the WebView agent itself. */
    private val pageHeaders = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    /** LuluStream is not behind this challenge, so it gets a normal browser agent. */
    private val desktopUserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val playerHeaders = mapOf(
        "User-Agent" to desktopUserAgent,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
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
            Log.d(name, "Player embed: $playerUrl")
            try {
                // No killer here: the player hosts have no Cloudflare challenge.
                val embed = app.get(playerUrl, referer = pageUrl, headers = playerHeaders, allowRedirects = true)
                val embedFinalUrl = embed.url
                val streams = HdPornFullExtractor.extractStreams(embed.text)
                streams.forEach { streamUrl ->
                    callback.invoke(
                        newExtractorLink(
                            source = name,
                            name = "$name - LuluStream",
                            url = streamUrl,
                            type = if (streamUrl.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = embedFinalUrl
                            this.quality = Qualities.Unknown.value
                            this.headers = mapOf(
                                "User-Agent" to desktopUserAgent,
                                "Referer" to embedFinalUrl,
                                "Origin" to originOf(embedFinalUrl)
                            )
                        }
                    )
                    found = true
                }
                if (!found) {
                    // Fallback: let the registered extractors try the embed host.
                    loadExtractor(playerUrl, pageUrl, subtitleCallback, { link ->
                        found = true
                        callback.invoke(link)
                    })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(name, "LuluStream extraction failed: ${e.message}")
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
     * Fetches a site page through [cfKiller] and returns its HTML.
     * Returns null fast (never near 120 s) when the request fails or stays challenged.
     */
    private suspend fun fetchHtml(url: String): String? {
        val response = try {
            // The whole step has a hard limit, so a stuck challenge can never hang a section.
            withTimeoutOrNull(PAGE_TIMEOUT_MS) {
                cfMutex.withLock {
                    val started = System.currentTimeMillis()
                    val res = app.get(
                        url,
                        headers = pageHeaders,
                        interceptor = cfKiller,
                        timeout = PAGE_TIMEOUT_MS
                    )
                    Log.d(
                        name,
                        "GET $url -> ${res.code} (${res.text.length} chars, ${System.currentTimeMillis() - started} ms)"
                    )
                    res
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(name, "Request failed for $url: ${e.message}")
            null
        }

        if (response == null) {
            Log.e(name, "Timeout or failure for $url (${PAGE_TIMEOUT_MS} ms)")
            return null
        }
        val body = response.text
        if (response.code != 200) {
            Log.e(name, "HTTP ${response.code} for $url")
            return null
        }
        if (isChallengeHtml(body)) {
            Log.e(name, "Cloudflare challenge still present for $url")
            return null
        }
        return body
    }

    private suspend fun fetchDocument(url: String): Document? {
        val html = fetchHtml(url) ?: return null
        val document = Jsoup.parse(html, url)
        Log.d(name, "Parsed $url: ${document.select("article.loop-video").size} cards, title='${document.title()}'")
        return document
    }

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
        /** Long enough to solve the challenge, short enough to keep the home page quick. */
        const val PAGE_TIMEOUT_MS = 45_000L
    }
}
