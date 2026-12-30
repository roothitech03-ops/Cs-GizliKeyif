package com.kraptor

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import org.jsoup.Jsoup
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.nodes.Document
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class XTapes1 : MainAPI() {
    // Use each response's final URL below so any host redirect does not corrupt embed resolution.
    override var mainUrl = "https://xtapes.tw"
    override var name = "xtapes1"
    override val hasMainPage = true
    override var lang = "en"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.NSFW)
    override val vpnStatus = VPNStatus.MightBeNeeded

    // The site rejects requests without browser-like headers (HTTP 403).
    private val browserHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    // These are player hosts that CloudStream's extractor registry can resolve.
    // XTapes may expose them as links instead of iframe elements.
    private val playerHostHints = listOf(
        "74k.io", "88z.io", "sextapes.to", "38x.io", "65s.io", "my3cloud", "playmogo",
        "streamtape", "mixdrop", "dood", "bigwarp"
    )

    // Entries are kept only where the current route was verified to resolve to that listing.
    override val mainPage = mainPageOf(
        "$mainUrl/?filtre=date&cat=0" to "Latest Videos",
        "$mainUrl/?filtre=views" to "Most Popular",
        "$mainUrl/?filtre=rate" to "Top Rated",
        "$mainUrl/porn-movies-hd/?filtre=date" to "Full Movies",
        "$mainUrl/4k-porn-104363/" to "4K",
        "$mainUrl/796584/" to "Anal",
        "$mainUrl/761395/" to "Asian",
        "$mainUrl/692684/" to "Big Tits",
        "$mainUrl/blowjob-oral-cok-sucking-pussy-licking-45105/" to "Blowjob",
        "$mainUrl/creampie-cum-inside-352895/" to "Creampie",
        "$mainUrl/lesbian-porn-videos-047434/" to "Lesbian",
        "$mainUrl/0647848/" to "Brazzers",
        "$mainUrl/476126/" to "BangBros",
        "$mainUrl/716908/" to "Blacked",
        "$mainUrl/584379/" to "MYLF",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) {
            request.data
        } else {
            val baseUrl = request.data
            val queryIndex = baseUrl.indexOf('?')
            val path = if (queryIndex >= 0) baseUrl.substring(0, queryIndex) else baseUrl
            val query = if (queryIndex >= 0) baseUrl.substring(queryIndex) else ""
            "${path.trimEnd('/')}/page/$page/$query"
        }

        val page = fetchPage(url)
        if (page == null) {
            Log.e("XTapes1", "No HTML for listing $url; showing a Cloudflare message card")
            return messageSection(request.name, lastError.ifBlank { CHECK_FAILED_MESSAGE })
        }
        val finalPageUrl = page.url
        val document = page.document
        if (document.isSecurityChallenge()) {
            Log.e("XTapes1", "Cloudflare security challenge blocked video listing: $url")
            return messageSection(request.name, CHECK_FAILED_MESSAGE)
        }
        val home = document.select("ul.listing-tube li, ul.listing-videos li")
            .mapNotNull { it.toSearchResult(finalPageUrl) }
        Log.d("XTapes1", "Loaded ${home.size} video cards from $finalPageUrl")
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = home,
                isHorizontalImages = true
            ),
            hasNext = home.isNotEmpty() && document.hasNextPage()
        )
    }

    /** One clear message card instead of a silent empty row. */
    private fun messageSection(name: String, message: String): HomePageResponse {
        val card = newMovieSearchResponse(message, "$mainUrl/#cloudflare-message", TvType.NSFW)
        return newHomePageResponse(
            list = HomePageList(name = name, list = listOf(card), isHorizontalImages = true),
            hasNext = false
        )
    }

    private fun messageSearchCard(message: String): SearchResponse =
        newMovieSearchResponse(message, "$mainUrl/#cloudflare-message", TvType.NSFW)

    private fun Document.isSecurityChallenge(): Boolean =
        title().contains("just a moment", ignoreCase = true) ||
            text().contains("verify you are human", ignoreCase = true) ||
            selectFirst("iframe[src*='challenges.cloudflare.com'], #challenge-form, #cf-challenge-running") != null

    private fun Document.hasNextPage(): Boolean = select("a[href]").any { anchor ->
        val rel = anchor.attr("rel").split(Regex("\\s+")).any { it.equals("next", ignoreCase = true) }
        val classes = anchor.classNames().any { it.equals("next", ignoreCase = true) }
        rel || classes || anchor.text().contains("next videos", ignoreCase = true)
    }

    private fun Element.toSearchResult(baseUrl: String): SearchResponse? {
        val anchor = selectFirst("a[href][title]") ?: selectFirst("a[href]") ?: return null
        val image = selectFirst("img")
        val title = listOfNotNull(
            anchor.attr("title").takeIf { it.isNotBlank() },
            image?.attr("alt")?.takeIf { it.isNotBlank() },
            image?.attr("title")?.takeIf { it.isNotBlank() },
            selectFirst("h3")?.text()?.takeIf { it.isNotBlank() },
            anchor.text().takeIf { it.isNotBlank() }
        ).firstOrNull() ?: return null
        val href = resolveUrl(baseUrl, anchor.attr("href")) ?: return null
        val posterCandidate = image?.let { poster ->
            listOf("data-src", "data-original", "data-lazy-src", "data-original-src", "src", "data-srcset", "srcset")
                .asSequence()
                .map { poster.attr(it) }
                .firstOrNull { it.isNotBlank() && !it.startsWith("data:image", ignoreCase = true) }
                ?.substringBefore(",")
                ?.substringBefore(" ")
        }
        val posterUrl = posterCandidate?.let { resolveUrl(baseUrl, it) }?.let { fixPosterUrl(it) }
        return newMovieSearchResponse(title.trim(), href, TvType.NSFW) {
            this.posterUrl = posterUrl
        }
    }

    /**
     * XTapes hot-links every poster from 44x.io, which answers plain image requests
     * with a Cloudflare challenge (HTTP 403). WordPress Photon (i0.wp.com) fetches
     * the same file server-side and returns the image, so thumbnails load in the app.
     */
    private fun fixPosterUrl(url: String): String {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return url
        if (host == "44x.io" || host.endsWith(".44x.io")) {
            val path = runCatching { URI(url).rawPath }.getOrNull() ?: return url
            val query = runCatching { URI(url).rawQuery }.getOrNull()
            return "https://i0.wp.com/$host$path" + if (query.isNullOrBlank()) "" else "?$query"
        }
        return url
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encodedQuery = URLEncoder.encode(query, Charsets.UTF_8.name())
        val page = fetchPage("$mainUrl/?s=$encodedQuery")
        if (page == null) {
            Log.e("XTapes1", "No HTML for search results; showing a Cloudflare message card")
            return listOf(messageSearchCard(lastError.ifBlank { CHECK_FAILED_MESSAGE }))
        }
        if (page.document.isSecurityChallenge()) {
            Log.e("XTapes1", "Cloudflare security challenge blocked search results")
            return listOf(messageSearchCard(CHECK_FAILED_MESSAGE))
        }
        return page.document.select("ul.listing-tube li, ul.listing-videos li")
            .mapNotNull { it.toSearchResult(page.url) }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val requestedPageUrl = resolveUrl(mainUrl, url) ?: return null
        val page = fetchPage(requestedPageUrl) ?: return null
        val pageUrl = page.url
        val document = page.document
        val title = document.selectFirst("h1")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
                ?.takeIf { it.isNotBlank() }
            ?: return null

        // Listing and search pages also have h1 elements; do not expose them as playable movies.
        if (title.startsWith("All videos in category", ignoreCase = true) ||
            title.contains("Official Website", ignoreCase = true) ||
            title.startsWith("Search results for", ignoreCase = true)
        ) return null

        val hasDetailMarker = document.selectFirst(
            "video, iframe[src], iframe[data-src], iframe[data-lazy-src], iframe[data-embed], iframe[data-iframe], " +
                "iframe[data-url], iframe[data-player], [itemprop=contentUrl], [itemprop=thumbnailUrl], " +
                "meta[property=og:video], meta[property=og:video:url], meta[property=og:image], " +
                "meta[name=description], div.infotext, span[itemprop=description]"
        ) != null
        if (!hasDetailMarker) return null

        val poster = listOfNotNull(
            document.selectFirst("meta[itemprop=thumbnailUrl]")?.attr("content"),
            document.selectFirst("meta[property=og:image]")?.attr("content"),
            document.selectFirst("meta[name=twitter:image]")?.attr("content")
        ).firstNotNullOfOrNull { resolveUrl(pageUrl, it) }?.let { fixPosterUrl(it) }
        val description = document.selectFirst("meta[name=description]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() && !it.startsWith("Watch ", ignoreCase = true) }
            ?: document.selectFirst("div.infotext")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("span[itemprop=description]")?.attr("content")?.trim()
                ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
                ?.takeIf { it.isNotBlank() }

        val allTags = document.select("a[rel=tag]")
        val explicitActors = document.select("a[itemprop=actor], .actors a, .performers a, .performer a")
        val actors = (if (explicitActors.isNotEmpty()) explicitActors else {
            allTags.filter { it.attr("href").contains("hd-porn-", ignoreCase = true) }
        }).map { Actor(it.text().trim(), null) }
            .filter { it.name.isNotBlank() }
            .distinctBy { it.name }
        val tags = allTags
            .filterNot { it.attr("href").contains("hd-porn-", ignoreCase = true) }
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        return newMovieLoadResponse(title, pageUrl, TvType.NSFW, pageUrl) {
            this.posterUrl = poster
            this.plot = description
            this.tags = tags
            addActors(actors)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val requestedPageUrl = resolveUrl(mainUrl, data) ?: return false
        val page = fetchPage(requestedPageUrl)
        if (page == null) {
            Log.e("XTapes1", "Playback page unavailable (Cloudflare); using stream interception only")
            return extractViaWebView(requestedPageUrl, callback)
        }
        val pageUrl = page.url
        var document = page.document
        val pageHtml = document.html()
        var foundLink = false
        val reportLink: (ExtractorLink) -> Unit = { link ->
            if (link.url.isNotBlank()) {
                foundLink = true
                callback(link)
            }
        }

        // XMoviesForYou uses the site root as Referer; try that first, then the detail URL for hosts that require it.
        val siteRootReferer = runCatching {
            URI(pageUrl).let { "${it.scheme}://${it.rawAuthority}/" }
        }.getOrDefault(pageUrl)
        val extractorReferers = listOf(siteRootReferer, pageUrl).distinct()

        // Resolve each attribute before choosing it: src="about:blank" must not mask a real lazy URL.
        val iframeUrls = document.select(
            "iframe[src], iframe[data-src], iframe[data-lazy-src], iframe[data-embed], " +
                "iframe[data-iframe], iframe[data-url], iframe[data-player]"
        ).mapNotNull { iframe ->
            val iframeUrl = sequenceOf("src", "data-src", "data-lazy-src", "data-embed", "data-iframe", "data-url", "data-player")
                .map { iframe.attr(it).trim() }
                .filterNot { it.isBlank() || it.startsWith("javascript:", ignoreCase = true) }
                .mapNotNull { resolveUrl(pageUrl, it) }
                .firstOrNull()
            iframeUrl?.takeUnless {
                isIgnoredIframe(it) ||
                    // Never drop a known player host as an "ad": the video iframes on this
                    // site live inside ad-heavy containers and can carry ad-like attributes.
                    (!isKnownPlayerHost(it) && iframe.isAdvertisementFrame())
            }
        }.distinct()

        // Some versions expose the player as a provider anchor, not an iframe.
        // Restrict this fallback to known player hosts to avoid following page ads/social links.
        val playerUrls = (iframeUrls.filterNot { isIgnoredIframe(it) } + document.select("a[href]").mapNotNull { anchor ->
            val candidate = resolveUrl(pageUrl, anchor.attr("href")) ?: return@mapNotNull null
            candidate.takeIf { isKnownPlayerHost(it) && !isIgnoredIframe(it) }
        }).distinct()
        Log.d("XTapes1", "Found ${playerUrls.size} player URL candidates")

        // sextapes.to (StreamHG) serves the same packed-player page as 74k.io, so the
        // direct HTTP unpack below handles both — no slow WebView needed for the main player.
        val embed74k = playerUrls.firstOrNull { isHostOrSubdomain(it, "74k.io") || isHostOrSubdomain(it, "sextapes.to") }
        var embed74kBlockedByChallenge = false
        var got74kDirectLinks = false
        if (embed74k != null) {
            try {
                Log.d("XTapes1", "Found 74k.io player host: ${URI(embed74k).host}")
                val embedDocument = app.get(embed74k, referer = pageUrl, headers = directHeaders(embed74k)).document
                val embedBlockedByChallenge = embedDocument.isSecurityChallenge()
                if (embedBlockedByChallenge) {
                    embed74kBlockedByChallenge = true
                    Log.e("XTapes1", "74k.io returned a security challenge; trying WebView fallback")
                }
                val links = if (embedBlockedByChallenge) null else {
                    extract74kLinks(embedDocument.html(), embed74k)
                }
                if (links != null) {
                    links.hls4?.let { if (addHlsLink("XTapes - 74k HLS4", it, embed74k, reportLink)) got74kDirectLinks = true }
                    links.hls3?.let { if (addHlsLink("XTapes - 74k HLS3", it, embed74k, reportLink)) got74kDirectLinks = true }
                    links.hls2?.let { if (addHlsLink("XTapes - 74k HLS2", it, embed74k, reportLink)) got74kDirectLinks = true }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("XTapes1", "Error extracting from 74k.io: ${e.message}")
            }
            // Keep the fast 74k.io sources, but do NOT return early: the site
            // exposes a second player (88z.io) and the user wants sources from both.
            // The player loop below handles 88z.io; skip 74k.io there to avoid
            // re-extracting it.
            if (got74kDirectLinks) {
                Log.d("XTapes1", "74k.io direct extraction succeeded; continuing to other players")
            } else {
                Log.d("XTapes1", "Direct packed-player extraction produced no links")
            }
        }

        // Try every player so the user gets sources from all of them and can pick the fastest.
        val doodCandidates = mutableListOf<String>()
        for (playerUrl in playerUrls) {
            // 74k.io was already unpacked above; skip it here to avoid duplicate work.
            if (got74kDirectLinks && (isHostOrSubdomain(playerUrl, "74k.io") || isHostOrSubdomain(playerUrl, "sextapes.to"))) continue
            if (embed74kBlockedByChallenge && isHostOrSubdomain(playerUrl, "74k.io")) continue
            if (isHostOrSubdomain(playerUrl, "88z.io")) {
                try {
                    Log.d("XTapes1", "Found 88z.io player; extracting")
                    if (!extractSpaLinks(playerUrl, reportLink) && extractViaWebView(playerUrl, reportLink)) foundLink = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("XTapes1", "Error extracting from 88z.io: ${e.message}")
                }
                continue
            }

            if (isHostOrSubdomain(playerUrl, "sextapes.to")) {
                try {
                    loadExtractor(playerUrl, pageUrl, subtitleCallback, reportLink)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("XTapes1", "sextapes.to extractor failed: ${e.message}")
                }
                continue
            }

            // DoodStream clones (my3cloud.com, playmogo.com) hide the stream behind a
            // Cloudflare Turnstile captcha. A hidden WebView can only pass it when
            // Turnstile passes without interaction, so these are tried last.
            if (isDoodHost(playerUrl)) {
                Log.d("XTapes1", "Found DoodStream player (Turnstile captcha): $playerUrl")
                doodCandidates.add(playerUrl)
                continue
            }

            // 38x.io / 65s.io and new rotating hosts use one SPA player with an
            // encrypted /api/stream/tracking response.
            if (isSpaHost(playerUrl) || !isKnownPlayerHost(playerUrl)) {
                try {
                    Log.d("XTapes1", "Extracting SPA player: $playerUrl")
                    if (extractSpaLinks(playerUrl, reportLink)) foundLink = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("XTapes1", "SPA extraction failed for $playerUrl: ${e.message}")
                }
                continue
            }

            var playerFoundLink = false
            val playerReportLink: (ExtractorLink) -> Unit = { link ->
                if (link.url.isNotBlank()) {
                    playerFoundLink = true
                    reportLink(link)
                }
            }
            for (referer in extractorReferers) {
                if (playerFoundLink) break
                try {
                    loadExtractor(playerUrl, referer, subtitleCallback, playerReportLink)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val host = try { URI(playerUrl).host } catch (_: Exception) { "unknown" }
                    Log.e("XTapes1", "Error loading extractor for $host: ${e.message}")
                }
            }
        }

        if (!foundLink && doodCandidates.isNotEmpty()) {
            for (doodUrl in doodCandidates) {
                Log.d("XTapes1", "Trying DoodStream player in WebView: $doodUrl")
                try {
                    if (extractDoodViaWebView(doodUrl, reportLink)) foundLink = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("XTapes1", "DoodStream WebView failed for $doodUrl: ${e.message}")
                }
            }
            if (!foundLink) Log.e("XTapes1", "DoodStream player(s) skipped: Cloudflare Turnstile captcha was not solved")
        }

        // Last resort for pages that expose a direct source rather than an iframe.
        if (!foundLink) {
            val sourcePattern = Regex(
                """(?:video_url|source|file)\s*[:=]\s*['\"]([^'\"]+)['\"]""",
                RegexOption.IGNORE_CASE
            )
            val directUrl = sourcePattern.find(pageHtml)?.groupValues?.get(1)
                ?: Regex(
                    """(?:(?:https?:)?//|/)[^\s'\"<>;,]+?\.m3u8(?:\?[^\s'\"<>;,]*)?""",
                    RegexOption.IGNORE_CASE
                ).find(pageHtml)?.value
            val videoUrl = directUrl?.let { resolveUrl(pageUrl, it) }
            if (videoUrl != null && (videoUrl.contains(".mp4", ignoreCase = true) || videoUrl.contains(".m3u8", ignoreCase = true))) {
                val linkType = if (videoUrl.contains(".m3u8", ignoreCase = true)) {
                    ExtractorLinkType.M3U8
                } else {
                    ExtractorLinkType.VIDEO
                }
                reportLink(
                    newExtractorLink(this.name, this.name, videoUrl, linkType) {
                        this.referer = pageUrl
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
        }

        // Last resort: the HTML extraction found nothing (page layout changed or embeds moved).
        // Render in a real WebView and intercept the stream URL from network traffic.
        if (!foundLink) {
            Log.d("XTapes1", "No links via HTML extraction; trying WebView fallback for $pageUrl")
            foundLink = extractViaWebView(pageUrl, callback)
        }

        if (!foundLink) Log.e("XTapes1", "No playable links emitted from detail page; player candidates=${playerUrls.size}")

        return foundLink
    }

    /**
     * Renders [pageUrl] in a real Android WebView and captures the stream URL from network
     * traffic. A WebView uses Chrome's TLS fingerprint, so it passes Cloudflare's bot checks
     * that block OkHttp-based requests (HTTP 403). Same pattern as the 18EU provider.
     */
    private suspend fun getRenderedHtmlViaWebView(pageUrl: String): String? =
        renderBlockedPage(pageUrl, READY_JS)

    // ---------------------------------------------------------- network layer

    // Session state lives in the companion object, so it survives a new provider instance.

    private data class HtmlResult(val html: String, val finalUrl: String)

    private data class FetchedPage(val url: String, val document: Document)

    private fun isChallengeHtml(html: String): Boolean {
        val head = html.take(4000).lowercase()
        return head.contains("just a moment") ||
            head.contains("cf-mitigated") ||
            head.contains("challenge-platform") ||
            head.contains("cf_chl_opt") ||
            head.contains("verify you are human") ||
            head.contains("attention required")
    }

    /**
     * Plain HTTP succeeds only on networks where Cloudflare does not challenge it.
     * On a challenge one WebView is shown so the user can solve the check. After that
     * the same WebView and its cookies load every category, search and page request.
     */
    private suspend fun fetchHtml(url: String): HtmlResult? {
        if (sessionReady) {
            fetchViaSession(url)?.let { return it }
            directFetch(url)?.let { return it }
            return null
        }
        if (!directBlocked) {
            directFetch(url)?.let { return it }
        }
        ensureSession(url) ?: return null
        directFetch(url)?.let { return it }
        return fetchViaSession(url)
    }

    private suspend fun fetchPage(url: String): FetchedPage? {
        val result = fetchHtml(url) ?: return null
        return FetchedPage(result.finalUrl, Jsoup.parse(result.html, result.finalUrl))
    }

    private suspend fun directFetch(url: String, referer: String? = null): HtmlResult? {
        val headers = directHeaders(url)
        return try {
            val response = withTimeoutOrNull(DIRECT_TIMEOUT_MS) {
                app.get(url, headers = headers, referer = referer, allowRedirects = true)
            }
            if (response == null) {
                Log.e("XTapes1", "HTTP timeout for $url (${DIRECT_TIMEOUT_MS} ms)")
                return null
            }
            val body = response.text
            val blocked = response.code == 403 || isChallengeHtml(body)
            Log.d(
                "XTapes",
                "HTTP $url -> ${response.code} (${body.length} chars, challenge=$blocked, cookie=${!cachedCookie.isNullOrBlank()})"
            )
            if (blocked) {
                if (!sessionReady) directBlocked = true
                null
            } else HtmlResult(body, response.url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("XTapes1", "HTTP request failed for $url: ${e.message}")
            null
        }
    }

    private fun cookieFor(url: String): String? = runCatching {
        CookieManager.getInstance().getCookie(url)
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: cachedCookie

    /**
     * Cloudflare ties its clearance to the user agent and the IP, so later plain requests
     * carry the WebView's own user agent and its cookies.
     */
    private fun directHeaders(url: String): Map<String, String> {
        // TV: same user agent and cookies as the WebView that passed the check.
        val ua = webViewUserAgent?.takeIf { it.isNotBlank() } ?: TV_WEBVIEW_UA
        val base = browserHeaders + ("User-Agent" to ua)
        val cookie = cookieFor(url)
        return if (cookie.isNullOrBlank()) base else base + ("Cookie" to cookie)
    }

    private fun appContext(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()

    // ---------------------------------------------------- visible WebView session

    /** The Activity on top, by reflection. A WebView needs it to render like a visible browser. */
    private fun topActivity(): Activity? {
        return try {
            val atClass = Class.forName("android.app.ActivityThread")
            val thread = atClass.getMethod("currentActivityThread").invoke(null) ?: return null
            val direct = try {
                atClass.getMethod("getTopActivity").invoke(thread) as? Activity
            } catch (_: Exception) {
                null
            }
            if (direct != null) return direct

            val field = try {
                atClass.getDeclaredField("mActivities")
            } catch (_: Exception) {
                null
            } ?: return null
            field.isAccessible = true
            val activities = field.get(thread) as? Map<*, *> ?: return null
            for (record in activities.values) {
                if (record == null) continue
                val activity = try {
                    val recordClass = record.javaClass
                    val paused = recordClass.getDeclaredField("paused").apply { isAccessible = true }
                        .getBoolean(record)
                    if (paused) null
                    else recordClass.getDeclaredField("activity").apply { isAccessible = true }
                        .get(record) as? Activity
                } catch (_: Exception) {
                    null
                }
                if (activity != null) return activity
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /** Must run on the main thread: a WebView cannot be created from a worker thread. */
    @SuppressLint("SetJavaScriptEnabled")
    private fun createSessionWebView(context: Context, activity: Activity?): WebView? = try {
        val view = if (activity != null) WebView(activity) else WebView(context.applicationContext)
        Log.d("XTapes1", "Cloudflare check: WebView created (activity=${activity != null})")
        // TV setup: software layer, DOM storage, wide TV viewport and the TV user agent.
        // Cloudflare binds its cookie to this agent, so every later request reuses it.
        prepareTvWebView(view, TV_WEBVIEW_UA)
        runCatching {
            webViewUserAgent = view.settings.userAgentString?.takeIf { it.isNotBlank() } ?: TV_WEBVIEW_UA
        }
        runCatching { CookieManager.getInstance().setAcceptCookie(true) }
        runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(view, true) }
        if (activity != null) {
            val parent = (activity.window?.decorView as? ViewGroup)
                ?: activity.findViewById<ViewGroup>(android.R.id.content)
            if (parent != null) {
                view.alpha = 0.01f
                parent.addView(view, ViewGroup.LayoutParams(1, 1))
                Log.d("XTapes1", "Cloudflare check: WebView attached 1x1")
            } else {
                Log.e("XTapes1", "Cloudflare check: WebView not attached (no parent view)")
            }
        } else {
            Log.e("XTapes1", "Cloudflare check: WebView not attached (no activity)")
        }
        view
    } catch (e: Exception) {
        Log.e("XTapes1", "Cloudflare check: WebView could not be created: ${e.javaClass.simpleName} ${e.message}")
        null
    }

    private suspend fun destroySessionWebView() {
        sessionReady = false
        val view = sessionWebView
        sessionWebView = null
        if (view != null) {
            withContext(Dispatchers.Main) {
                runCatching { view.stopLoading() }
                runCatching { (view.parent as? ViewGroup)?.removeView(view) }
                runCatching { view.destroy() }
            }
        }
    }

    /**
     * Loads [url] in the shared WebView. If Cloudflare does not pass by itself, the
     * WebView becomes visible so the user can solve the check. Runs one time only.
     */
    private suspend fun ensureSession(url: String): WebView? {
        sessionWebView?.takeIf { sessionReady }?.let { return it }
        if (System.currentTimeMillis() < sessionFailedUntil) return null
        if (tvWebViewBroken) {
            Log.e("XTapes1", "Cloudflare check: TV WebView is broken ($tvBrokenReason), skip for $url")
            lastError = tvShortError(tvBrokenReason)
            return null
        }
        val acquired = withTimeoutOrNull(SOLVE_WAIT_MS) {
            solveMutex.lock()
            true
        } ?: false
        if (!acquired) {
            Log.e("XTapes1", "Cloudflare check is still open; giving up for $url")
            lastError = CHECK_BUSY_MESSAGE
            return null
        }
        return try {
            sessionWebView?.takeIf { sessionReady }?.let { return it }
            if (System.currentTimeMillis() < sessionFailedUntil) return null
            val activity = topActivity()
            val context = activity ?: appContext()
            if (context == null) {
                Log.e("XTapes1", "Cloudflare check: no context (activity=null, app=null) for $url")
                lastError = CHECK_NO_CONTEXT_MESSAGE
                sessionFailedUntil = System.currentTimeMillis() + SESSION_RETRY_MS
                return null
            }
            // Old or missing Android System WebView: stop at once with a clear message.
            val problem = webViewProblem(context)
            if (problem != null) {
                tvWebViewBroken = true
                tvBrokenReason = problem
                Log.e("XTapes1", "Cloudflare check: TV WebView not usable: $problem")
                lastError = tvShortError(problem)
                reportTvMessage(activity, "Cloudflare check cannot open on TV", tvWebViewMessage(problem))
                sessionFailedUntil = System.currentTimeMillis() + SESSION_RETRY_MS
                return null
            }
            Log.d("XTapes1", "Cloudflare check: open $url (activity=${activity != null})")
            // A WebView must be created and attached on the main thread.
            val view = sessionWebView ?: withContext(Dispatchers.Main) {
                createSessionWebView(context, activity)
            }?.also { sessionWebView = it }
            if (view == null) {
                Log.e("XTapes1", "Cloudflare check: could not create WebView for $url")
                tvWebViewBroken = true
                tvBrokenReason = "missing"
                lastError = tvShortError("missing")
                reportTvMessage(activity, "Cloudflare check cannot open on TV", tvWebViewMessage("missing"))
                sessionFailedUntil = System.currentTimeMillis() + SESSION_RETRY_MS
                return null
            }
            // A new check needs images again.
            withContext(Dispatchers.Main) {
                runCatching {
                    view.settings.loadsImagesAutomatically = true
                    view.settings.blockNetworkImage = false
                }
            }
            val solved = solveChallengeInView(view, url)
            if (solved) {
                sessionReady = true
                directBlocked = false
                lastError = ""
                cachedCookie = cookieFor(url)
                // Hide the page and stop image loading: the page stays alive for fetch().
                withContext(Dispatchers.Main) {
                    runCatching { view.settings.userAgentString }.getOrNull()
                        ?.takeIf { it.isNotBlank() }?.let { webViewUserAgent = it }
                    runCatching {
                        val parent = view.parent as? ViewGroup
                        val params = view.layoutParams
                        if (parent != null && params != null) {
                            params.width = 1
                            params.height = 1
                            parent.updateViewLayout(view, params)
                        }
                        view.alpha = 0.01f
                        view.settings.loadsImagesAutomatically = false
                        view.settings.blockNetworkImage = true
                    }
                }
                Log.d("XTapes1", "Cloudflare check: result=passed; session WebView is ready")
                view
            } else {
                Log.e("XTapes1", "Cloudflare check: result=timeout for $url")
                if (!tvWebViewBroken) lastError = CHECK_TIMEOUT_MESSAGE
                sessionFailedUntil = System.currentTimeMillis() + SESSION_RETRY_MS
                destroySessionWebView()
                null
            }
        } finally {
            solveMutex.unlock()
        }
    }

    /**
     * Loads [url] in [view] and waits until the real page is shown. After
     * [VISIBLE_AFTER_MS] the view is shown with a short message so the user can solve
     * the Cloudflare check. Hard limit [SOLVE_TIMEOUT_MS].
     */
    private suspend fun solveChallengeInView(view: WebView, url: String): Boolean =
        withTimeoutOrNull(SOLVE_TIMEOUT_MS + 3000L) {
            suspendCancellableCoroutine { cont ->
                Handler(Looper.getMainLooper()).post {
                    val main = Handler(Looper.getMainLooper())
                    val done = AtomicBoolean(false)
                    val start = System.currentTimeMillis()
                    var poll: Runnable? = null
                    val activity = topActivity()
                    var dialogRef: Dialog? = null
                    var madeVisible = false
                    var lastTapAt = 0L
                    var tvTaps = 0
                    var blankSince = 0L

                    fun finish(ok: Boolean) {
                        if (!done.compareAndSet(false, true)) return
                        poll?.let { main.removeCallbacks(it) }
                        val popup = dialogRef
                        dialogRef = null
                        if (popup != null) {
                            Log.d("XTapes1", "Cloudflare check: popup closed")
                            runCatching { popup.dismiss() }
                        }
                        // Move the WebView back to the activity at 1x1 so the shared
                        // session keeps running after the popup closes.
                        runCatching {
                            (view.parent as? ViewGroup)?.removeView(view)
                            val host = if (activity != null) {
                                (activity.window?.decorView as? ViewGroup)
                                    ?: activity.findViewById<ViewGroup>(android.R.id.content)
                            } else {
                                null
                            }
                            if (host != null) {
                                view.alpha = 0.01f
                                host.addView(view, ViewGroup.LayoutParams(1, 1))
                            }
                        }
                        if (cont.isActive) cont.resume(ok)
                    }

                    // The user can tap a Turnstile checkbox only on a visible page.
                    fun showView() {
                        if (madeVisible) return
                        madeVisible = true
                        lastTapAt = System.currentTimeMillis() - start
                        Log.d("XTapes1", "Cloudflare check: WebView made visible for $url")
                        runCatching { view.evaluateJavascript(VIEWPORT_JS, null) }
                        // Prefer a readable popup card over the app. Fall back to the old
                        // attached view when the popup cannot be created.
                        val popup = try {
                            if (activity != null) {
                                showChallengeDialog(activity, view) {
                                    Log.d("XTapes1", "Cloudflare check: popup closed by user")
                                    finish(false)
                                }
                            } else {
                                null
                            }
                        } catch (e: Exception) {
                            Log.e("XTapes1", "Cloudflare check: popup failed: ${e.javaClass.simpleName} ${e.message}")
                            null
                        }
                        if (popup != null) {
                            dialogRef = popup
                            Log.d("XTapes1", "Cloudflare check: popup shown for $url")
                            return
                        }
                        val parent = view.parent as? ViewGroup
                        if (parent == null) {
                            Log.e("XTapes1", "Cloudflare check: cannot show WebView (not attached) for $url")
                            return
                        }
                        runCatching {
                            val height = (view.resources.displayMetrics.heightPixels * 0.7f).toInt()
                            val params = view.layoutParams ?: ViewGroup.LayoutParams(1, 1)
                            params.width = ViewGroup.LayoutParams.MATCH_PARENT
                            params.height = height
                            parent.updateViewLayout(view, params)
                            view.alpha = 1f
                            view.bringToFront()
                            runCatching {
                                Toast.makeText(view.context, CHECK_VISIBLE_MESSAGE, Toast.LENGTH_LONG).show()
                            }
                        }.onFailure {
                            Log.e("XTapes1", "Cloudflare check: could not show WebView: ${it.message}")
                        }
                    }

                    val pollRunnable = object : Runnable {
                        override fun run() {
                            if (done.get() || !cont.isActive) return
                            runCatching { view.evaluateJavascript(VIEWPORT_JS, null) }
                            view.evaluateJavascript(READY_JS) { state ->
                                if (done.get() || !cont.isActive) return@evaluateJavascript
                                val elapsed = System.currentTimeMillis() - start
                                val ready = state?.contains("ready") == true
                                if (!ready && !madeVisible && elapsed >= VISIBLE_AFTER_MS) {
                                    showView()
                                }
                                // TV remote support: auto-tap the checkbox every 2.5 s (max 6 tries).
                                if (!ready && madeVisible && tvTaps < MAX_TV_TAPS &&
                                    elapsed - lastTapAt >= TV_TAP_EVERY_MS
                                ) {
                                    lastTapAt = elapsed
                                    tvTaps += 1
                                    clickChallengeBox(view, "auto$tvTaps")
                                }
                                // A WebView that stays blank is a broken WebView: fail fast.
                                if (!ready && elapsed >= TV_BLANK_CHECK_FROM_MS) {
                                    view.evaluateJavascript(
                                        "(function(){var h=document.documentElement?document.documentElement.outerHTML:'';return h.length;})()"
                                    ) { lenRaw ->
                                        if (done.get() || !cont.isActive) return@evaluateJavascript
                                        val len = lenRaw?.trim('"')?.toIntOrNull() ?: 0
                                        val nowMs = System.currentTimeMillis()
                                        if (len < 200) {
                                            if (blankSince == 0L) blankSince = nowMs
                                            if (nowMs - blankSince >= TV_BLANK_FAIL_MS) {
                                                val used = nowMs - start
                                                Log.e("XTapes1", "Cloudflare check: TV WebView stays blank for $url after $used ms")
                                                tvWebViewBroken = true
                                                tvBrokenReason = "blank"
                                                lastError = tvShortError("blank")
                                                reportTvMessage(activity, "TV WebView cannot open the page", tvWebViewMessage("blank"))
                                                finish(false)
                                            }
                                        } else {
                                            blankSince = 0L
                                        }
                                    }
                                }
                                if (ready) {
                                    view.evaluateJavascript(
                                        "document.querySelectorAll('video,audio').forEach(function(e){try{e.muted=true;e.volume=0;}catch(x){}});",
                                        null
                                    )
                                    Log.d("XTapes1", "Cloudflare check: result=passed after $elapsed ms")
                                    finish(true)
                                } else if (elapsed >= SOLVE_TIMEOUT_MS) {
                                    Log.e("XTapes1", "Cloudflare check: result=timeout after $elapsed ms")
                                    finish(false)
                                } else {
                                    main.postDelayed(this, POLL_MS)
                                }
                            }
                        }
                    }
                    poll = pollRunnable

                    view.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val target = request?.url?.toString() ?: return false
                            return !isSiteOrCloudflareHost(target)
                        }

                        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
                        override fun shouldOverrideUrlLoading(view: WebView?, target: String?): Boolean {
                            return target != null && !isSiteOrCloudflareHost(target)
                        }

                        override fun onPageStarted(view: WebView, pageUrl: String?, favicon: Bitmap?) {
                            Log.d("XTapes1", "Cloudflare check: page started $pageUrl")
                        }

                        override fun onPageFinished(view: WebView, pageUrl: String?) {
                            if (done.get()) return
                            Log.d("XTapes1", "Cloudflare check: page finished $pageUrl")
                            // Mute media while the user solves the check.
                            view.evaluateJavascript(
                                "document.querySelectorAll('video,audio').forEach(function(e){try{e.muted=true;e.volume=0;}catch(x){}});",
                                null
                            )
                        }

                        override fun onReceivedError(
                            view: WebView,
                            request: WebResourceRequest?,
                            error: WebResourceError?
                        ) {
                            if (request?.isForMainFrame != true) return
                            Log.e("XTapes1", "WebView error ${error?.errorCode}: ${error?.description} for $url")
                        }

                        override fun onReceivedHttpError(
                            view: WebView,
                            request: WebResourceRequest?,
                            errorResponse: WebResourceResponse?
                        ) {
                            if (request?.isForMainFrame != true) return
                            Log.e("XTapes1", "WebView HTTP ${errorResponse?.statusCode} for ${request.url}")
                        }
                    }

                    view.loadUrl(url)
                    main.postDelayed({ pollRunnable.run() }, 1500L)
                    main.postDelayed({ finish(false) }, SOLVE_TIMEOUT_MS)

                    cont.invokeOnCancellation {
                        main.post {
                            done.set(true)
                            poll?.let { main.removeCallbacks(it) }
                        }
                    }
                }
            }
        } ?: false

    private fun isSiteOrCloudflareHost(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "xtapes.tw" || host.endsWith(".xtapes.tw") ||
            host == "cloudflare.com" || host.endsWith(".cloudflare.com")
    }

    /**
     * Places the WebView in a dark rounded popup card over the app, with a title, a short
     * hint, a green progress bar and a Close button. The user taps the Cloudflare checkbox
     * in the card. [onClose] runs when the user dismisses the popup.
     */
    private fun showChallengeDialog(activity: Activity, web: WebView, onClose: () -> Unit): Dialog? {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val dialog = Dialog(activity)
        val card = LinearLayout(activity)
        card.orientation = LinearLayout.VERTICAL
        card.setPadding(dp(16), dp(16), dp(16), dp(16))
        card.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(18).toFloat()
            setColor(0xFF17171B.toInt())
        }

        val header = LinearLayout(activity)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        val title = TextView(activity).apply {
            text = "Cloudflare check"
            setTextColor(Color.WHITE)
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val close = TextView(activity).apply {
            text = "Close"
            setTextColor(Color.WHITE)
            textSize = 15f
            isFocusable = true
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(0xFF3A3A42.toInt())
            }
            setOnClickListener {
                runCatching { dialog.dismiss() }
                onClose()
            }
        }
        header.addView(close, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val hint = TextView(activity).apply {
            text = "Press OK on the remote to tick the box (or use a mouse)"
            setTextColor(0xFFB0B0B8.toInt())
            textSize = 15f
            setPadding(0, dp(6), 0, dp(10))
        }
        card.addView(hint, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            progressTintList = ColorStateList.valueOf(0xFF34C759.toInt())
        }
        card.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)))

        val holder = FrameLayout(activity).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(0, dp(8), 0, 0)
        }
        val metrics = activity.resources.displayMetrics
        card.addView(holder, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        dialog.setContentView(card)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnCancelListener {
            onClose()
        }
        // Remote OK: press the checkbox in the page when the page has the focus.
        dialog.setOnKeyListener { _, keyCode, event ->
            val ok = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                keyCode == KeyEvent.KEYCODE_ENTER ||
                keyCode == KeyEvent.KEYCODE_BUTTON_A ||
                keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (ok && event.action == KeyEvent.ACTION_UP &&
                (dialog.currentFocus === web || web.isFocused)
            ) {
                clickChallengeBox(web, "remote-ok")
                true
            } else {
                false
            }
        }
        dialog.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.setDimAmount(0.7f)
        }
        dialog.show()
        dialog.window?.let { w ->
            w.setGravity(Gravity.CENTER)
            w.setLayout((metrics.widthPixels * 0.92f).toInt(), (metrics.heightPixels * 0.9f).toInt())
        }

        // Move the WebView into the card only after the dialog is up, so a failure
        // leaves the old attached view untouched.
        (web.parent as? ViewGroup)?.removeView(web)
        web.alpha = 1f
        runCatching { web.setLayerType(View.LAYER_TYPE_SOFTWARE, null) }
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        web.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        holder.addView(web)
        web.requestFocus()
        return dialog
    }

    /**
     * TV WebView setup: software layer (many TV boxes draw a hardware WebView as a white
     * box), DOM storage, a wide TV viewport and the given user agent.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun prepareTvWebView(view: WebView, userAgent: String?) {
        val nativeUa = runCatching { view.settings.userAgentString }.getOrNull().orEmpty()
        runCatching {
            val uiMode = view.context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
            val touch = view.context.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
            Log.d("XTapes1", "TV device check: uiMode=$uiMode touch=$touch")
        }
        view.setBackgroundColor(Color.WHITE)
        runCatching { view.setLayerType(View.LAYER_TYPE_SOFTWARE, null) }
        runCatching {
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.databaseEnabled = true
            view.settings.loadsImagesAutomatically = true
            view.settings.blockNetworkImage = false
            view.settings.cacheMode = WebSettings.LOAD_DEFAULT
            view.settings.mediaPlaybackRequiresUserGesture = false
            useTvViewport(view)
            if (!userAgent.isNullOrBlank()) view.settings.userAgentString = userAgent
        }
        Log.d("XTapes1", "TV WebView ready: ua=${userAgent ?: nativeUa} (native=$nativeUa)")
    }

    /** TV WebView layout: page fits the screen width, no phone pinch zoom needed. */
    private fun useTvViewport(view: WebView) {
        runCatching {
            view.settings.useWideViewPort = true
            view.settings.loadWithOverviewMode = true
            view.settings.setSupportZoom(false)
            view.settings.builtInZoomControls = false
            view.settings.displayZoomControls = false
            view.settings.textZoom = 100
        }
    }

    /**
     * TV remote OK: taps the Cloudflare checkbox in the WebView with a touch event, because
     * the Turnstile box sits in a cross-origin frame that JavaScript cannot click.
     */
    private fun clickChallengeBox(web: WebView, source: String) {
        web.evaluateJavascript(CHALLENGE_RECT_JS) { raw ->
            val inner = runCatching { JSONObject("{\"v\":$raw}").getString("v") }.getOrNull()
            val obj = inner?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return@evaluateJavascript
            val x = obj.optDouble("x", -1.0)
            val y = obj.optDouble("y", -1.0)
            if (x <= 0.0 || y <= 0.0) {
                Log.d("XTapes1", "TV tap skipped ($source): no checkbox or turnstile frame on the page")
                return@evaluateJavascript
            }
            val scale = runCatching { web.scale }.getOrDefault(1f).takeIf { it > 0f } ?: 1f
            val vx = (x * scale).toFloat()
            val vy = (y * scale).toFloat()
            val now = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, vx, vy, 0)
            val up = MotionEvent.obtain(now, now + 90L, MotionEvent.ACTION_UP, vx, vy, 0)
            runCatching {
                web.dispatchTouchEvent(down)
                web.dispatchTouchEvent(up)
            }
            down.recycle()
            up.recycle()
            Log.d("XTapes1", "TV tap on challenge box at ${vx.toInt()},${vy.toInt()} ($source, ${obj.optString("src")})")
        }
    }

    /** Why the TV WebView cannot be used: null when it looks usable. */
    private fun webViewProblem(context: Context): String? {
        val pkg = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WebView.getCurrentWebViewPackage()
            } else {
                // Old Android TV: the provider list is incomplete, so let WebView creation decide.
                null
            }
        } catch (e: Exception) {
            null
        }
        val version = pkg?.versionName.orEmpty()
        if (pkg != null) Log.d("XTapes1", "TV WebView package: ${pkg.packageName} version=$version")
        if (pkg == null) {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) "missing" else null
        }
        val major = version.substringBefore('.').toIntOrNull() ?: 0
        if (major in 1..75) return "old:$version"
        return null
    }

    private fun tvWebViewMessage(problem: String): String = when {
        problem.startsWith("old:") ->
            "The Android System WebView on this TV is too old (${problem.removePrefix("old:")}). " +
                "Update it in the Play Store, or open the site in a TV browser."
        problem == "blank" ->
            "The Android System WebView loaded but stayed blank. " +
                "Update or reinstall Android System WebView in the Play Store, or open the site in a TV browser."
        else ->
            "Android System WebView is missing on this TV. " +
                "Install or update it in the Play Store, or open the site in a TV browser."
    }

    private fun tvShortError(problem: String): String = when {
        problem.startsWith("old:") -> "Update Android System WebView on this TV. Refresh."
        problem == "blank" -> "TV WebView stayed blank. Update Android System WebView. Refresh."
        else -> "Install or update Android System WebView on this TV. Refresh."
    }

    /** Shows one clear message on the TV when the WebView cannot do the Cloudflare check. */
    private fun reportTvMessage(activity: Activity?, title: String, body: String) {
        Log.d("XTapes1", "TV message: $title - $body")
        if (activity == null) return
        if (!tvMessageShown.compareAndSet(false, true)) return
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val density = activity.resources.displayMetrics.density
                fun dp(v: Int) = (v * density + 0.5f).toInt()
                val dialog = Dialog(activity)
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(24), dp(20), dp(24), dp(20))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(18).toFloat()
                        setColor(0xFF17171B.toInt())
                    }
                }
                card.addView(TextView(activity).apply {
                    text = title
                    setTextColor(Color.WHITE)
                    textSize = 20f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setPadding(0, 0, 0, dp(10))
                })
                card.addView(TextView(activity).apply {
                    text = body
                    setTextColor(0xFFE0E0E6.toInt())
                    textSize = 16f
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setPadding(0, 0, 0, dp(16))
                })
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                fun button(label: String, onClick: () -> Unit): TextView = TextView(activity).apply {
                    text = label
                    setTextColor(Color.WHITE)
                    textSize = 15f
                    isFocusable = true
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(12).toFloat()
                        setColor(0xFF3A3A42.toInt())
                    }
                    setOnClickListener { onClick() }
                }
                val browser = button("Open in browser") {
                    runCatching { dialog.dismiss() }
                    runCatching {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("$mainUrl/?filtre=date&cat=0"))
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        activity.startActivity(intent)
                    }
                }
                val close = button("Close") {
                    tvMessageShown.set(false)
                    runCatching { dialog.dismiss() }
                }
                row.addView(
                    browser,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { rightMargin = dp(10) }
                )
                row.addView(close, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                dialog.setContentView(card)
                dialog.setCancelable(true)
                dialog.setOnCancelListener { tvMessageShown.set(false) }
                dialog.window?.let { w ->
                    w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                    w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                    w.setDimAmount(0.7f)
                }
                dialog.show()
                val metrics = activity.resources.displayMetrics
                dialog.window?.let { w ->
                    w.setGravity(Gravity.CENTER)
                    w.setLayout((metrics.widthPixels * 0.6f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT)
                }
                browser.requestFocus()
            }
        }
    }

    private suspend fun evaluateJs(view: WebView, script: String, timeoutMs: Long): String? =
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                Handler(Looper.getMainLooper()).post {
                    if (!cont.isActive) return@post
                    runCatching {
                        view.evaluateJavascript(script) { raw ->
                            if (cont.isActive) cont.resume(raw)
                        }
                    }.onFailure {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        }

    /**
     * Fetches [url] from inside the cleared site page. The request carries the
     * WebView's Cloudflare cookie and browser fingerprint, so parallel calls all
     * succeed without new WebViews or new challenges.
     */
    private suspend fun fetchViaSession(url: String): HtmlResult? {
        val view = sessionWebView?.takeIf { sessionReady } ?: return null
        val id = "f" + System.nanoTime()
        val qid = JSONObject.quote(id)
        val qurl = JSONObject.quote(url)
        val startJs = """(function(){window.__xtF=window.__xtF||{};window.__xtF[$qid]=null;fetch($qurl,{credentials:'include',headers:{'Accept':'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8'}}).then(function(r){return r.text().then(function(t){window.__xtF[$qid]={status:r.status,url:r.url,text:t};});}).catch(function(e){window.__xtF[$qid]={error:String(e)};});return 'started';})()"""
        if (evaluateJs(view, startJs, 4000L) == null) return null
        val deadline = System.currentTimeMillis() + SESSION_FETCH_TIMEOUT_MS
        var outcome: JSONObject? = null
        while (System.currentTimeMillis() < deadline) {
            delay(300L)
            val raw = evaluateJs(view, "window.__xtF && window.__xtF[$qid] ? window.__xtF[$qid] : null", 3000L)
                ?: continue
            if (raw.isBlank() || raw == "null") continue
            outcome = runCatching { JSONObject(raw) }.getOrNull()
            if (outcome != null) break
        }
        evaluateJs(view, "(function(){try{delete window.__xtF[$qid];}catch(e){}return 'ok';})()", 2000L)
        if (outcome == null) {
            Log.e("XTapes1", "Session fetch timed out for $url")
            return null
        }
        if (outcome.has("error")) {
            Log.e("XTapes1", "Session fetch failed for $url: ${outcome.optString("error")}")
            return null
        }
        val status = outcome.optInt("status", 0)
        val text = outcome.optString("text")
        val finalUrl = outcome.optString("url").takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: url
        if (status !in 200..299 || text.isBlank() || isChallengeHtml(text)) {
            Log.e("XTapes1", "Session fetch got HTTP $status or a challenge for $url")
            if (status == 403 || isChallengeHtml(text)) {
                // Clearance may have expired: the next refresh solves the check again.
                sessionReady = false
                lastError = CHECK_FAILED_MESSAGE
            }
            return null
        }
        Log.d("XTapes1", "Session fetch $url -> HTTP $status (${text.length} chars)")
        return HtmlResult(text, finalUrl)
    }

    /**
     * Loads [url] itself in a WebView (no fetch() inside the page, no user agent override)
     * and returns the rendered HTML. Hard limit [RENDER_TIMEOUT_MS], then null.
     */
    private suspend fun renderBlockedPage(url: String, readyJs: String): String? {
        if (tvWebViewBroken) {
            Log.e("XTapes1", "TV WebView is broken ($tvBrokenReason), skip WebView for $url")
            lastError = tvShortError(tvBrokenReason)
            return null
        }
        if (System.currentTimeMillis() < webViewBlockedUntil) {
            Log.e("XTapes1", "WebView skipped after recent failures: $url")
            return null
        }
        val context = appContext() ?: run {
            Log.e("XTapes1", "WebView: no application context available")
            return null
        }
        val acquired = withTimeoutOrNull(SLOT_WAIT_MS) {
            webViewSlots.acquire()
            true
        } ?: false
        if (!acquired) {
            Log.e("XTapes1", "WebView busy, giving up fast on $url")
            return null
        }
        return try {
            val html = renderWithWebView(context, url, readyJs, RENDER_TIMEOUT_MS)
            if (html == null) {
                webViewFailures += 1
                // Two failures in a row: do not pay the timeout for every section.
                if (webViewFailures >= 2) {
                    webViewBlockedUntil = System.currentTimeMillis() + BLOCK_AFTER_FAILURE_MS
                    Log.e("XTapes1", "WebView disabled for ${BLOCK_AFTER_FAILURE_MS / 1000}s after failures")
                }
            } else {
                webViewFailures = 0
            }
            html
        } finally {
            webViewSlots.release()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun renderWithWebView(
        context: Context,
        url: String,
        readyJs: String,
        timeoutMs: Long
    ): String? = withTimeoutOrNull(timeoutMs + 3000L) {
        suspendCancellableCoroutine { cont ->
            Handler(Looper.getMainLooper()).post {
                val done = AtomicBoolean(false)
                var viewRef: WebView? = null
                var destroyed = false

                fun destroyView() {
                    if (destroyed) return
                    destroyed = true
                    val view = viewRef
                    viewRef = null
                    if (view != null) {
                        runCatching { view.stopLoading() }
                        runCatching { view.destroy() }
                    }
                }

                // Only one path may resume: the HTML callback, the timeout or a cancel.
                fun finish(html: String?) {
                    if (!done.compareAndSet(false, true)) return
                    destroyView()
                    if (cont.isActive) cont.resume(html)
                }

                val view = try {
                    WebView(context.applicationContext)
                } catch (e: Exception) {
                    Log.e("XTapes1", "WebView could not be created: ${e.message}")
                    finish(null)
                    return@post
                }
                viewRef = view
                // TV setup: software layer, DOM storage, wide TV viewport and the TV agent.
                prepareTvWebView(view, TV_WEBVIEW_UA)
                runCatching { view.settings.loadsImagesAutomatically = false }
                runCatching { view.settings.blockNetworkImage = true }
                runCatching { webViewUserAgent = TV_WEBVIEW_UA }
                runCatching { CookieManager.getInstance().setAcceptCookie(true) }
                runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(view, true) }

                val start = System.currentTimeMillis()
                lateinit var poll: Runnable

                poll = Runnable {
                    if (done.get() || !cont.isActive) return@Runnable
                    view.evaluateJavascript(readyJs) { state ->
                        if (done.get() || !cont.isActive) return@evaluateJavascript
                        val elapsed = System.currentTimeMillis() - start
                        val ready = state?.contains("ready") == true
                        val empty = state?.contains("empty") == true && elapsed >= EMPTY_GRACE_MS
                        if (ready || empty || elapsed >= timeoutMs) {
                            view.evaluateJavascript("document.documentElement.outerHTML") { raw ->
                                val html = runCatching {
                                    JSONObject("{\"v\":$raw}").getString("v")
                                }.getOrNull()
                                Log.d(
                                    "XTapes",
                                    "WebView $url -> ${html?.length ?: 0} chars after ${System.currentTimeMillis() - start} ms (ready=$ready)"
                                )
                                finish(html)
                            }
                        } else {
                            view.postDelayed(poll, POLL_MS)
                        }
                    }
                }

                view.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String?) {
                        if (done.get()) return
                        // Mute any media in the rendered page so no audio leaks.
                        view.evaluateJavascript(
                            "document.querySelectorAll('video,audio').forEach(function(e){try{e.muted=true;e.volume=0;}catch(x){}});",
                            null
                        )
                        view.postDelayed(poll, 1000L)
                    }
                }

                view.loadUrl(url)
                view.postDelayed(poll, 1500L)
                view.postDelayed({ finish(null) }, timeoutMs + 1000L)

                cont.invokeOnCancellation {
                    Handler(Looper.getMainLooper()).post {
                        done.set(true)
                        runCatching { view.removeCallbacks(poll) }
                        destroyView()
                    }
                }
            }
        }
    }

    /** Finds the Cloudflare checkbox (or the Turnstile frame) and returns its center. */
    private val CHALLENGE_RECT_JS = """(function(){try{
function center(el){var r=el.getBoundingClientRect();return {x:r.left+r.width/2,y:r.top+r.height/2,w:r.width,h:r.height};}
var cb=document.querySelector('input[type=checkbox]');
if(cb){var c=center(cb);if(c.w>8&&c.h>8){return JSON.stringify({x:c.x,y:c.y,src:'checkbox'});}}
var sels=['iframe[src*="challenges.cloudflare.com"]','iframe[src*="turnstile"]','iframe[title*="challenge"]','#cf-chl-widget iframe','iframe'];
for(var i=0;i<sels.length;i++){
var f=document.querySelector(sels[i]);
if(!f)continue;
var r=f.getBoundingClientRect();
if(r.width>20&&r.height>20){
var x=r.left+Math.min(34,r.width/2);
var y=r.top+r.height/2;
return JSON.stringify({x:x,y:y,src:'iframe'});
}}
}catch(e){}
return JSON.stringify({x:-1,y:-1,src:'none'});})()"""

    /** Forces a wide TV layout so the challenge text and checkbox are readable on TV. */
    private val VIEWPORT_JS = """(function(){try{
var m=document.querySelector('meta[name=viewport]');
if(!m){m=document.createElement('meta');m.setAttribute('name','viewport');document.head.appendChild(m);}
if(!/width\s*=\s*device-width/i.test(m.getAttribute('content')||'')){
m.setAttribute('content','width=device-width, initial-scale=1');}
}catch(e){}})()"""

    private val READY_JS = """(function(){var t=(document.title||'').toLowerCase();
if(t.indexOf('just a moment')>=0||t.indexOf('attention required')>=0||t.indexOf('verifying')>=0)return 'wait';
if(document.querySelector('ul.listing-tube li')||document.querySelector('ul.listing-videos li'))return 'ready';
if(document.querySelector('div.video-player')||document.querySelector('video'))return 'ready';
if(document.querySelector('iframe[src]')||document.querySelector('iframe[data-src]'))return 'ready';
var b=document.body?(document.body.innerText||'').toLowerCase():'';
if(b.indexOf('verify you are human')>=0||b.indexOf('checking your browser')>=0)return 'wait';
if(document.readyState==='complete'&&b.length>200)return 'empty';
return 'wait';})()"""

    /**
     * DoodStream clones (my3cloud.com, playmogo.com) show a Cloudflare Turnstile
     * captcha before the player loads. A hidden WebView can pass it only when
     * Turnstile accepts the browser without a user tap; if no stream request is
     * seen, nothing is emitted so the user never gets a broken link.
     */
    private suspend fun extractDoodViaWebView(
        embedUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val context = appContext() ?: run {
            Log.e("XTapes1", "DoodStream WebView: no application context available")
            return false
        }
        if (tvWebViewBroken) {
            Log.e("XTapes1", "DoodStream WebView: TV WebView is broken ($tvBrokenReason)")
            return false
        }
        val capturedUrl = suspendCancellableCoroutine { cont ->
            Handler(Looper.getMainLooper()).post {
                val done = AtomicBoolean(false)
                val webView = WebView(context).apply {
                    prepareTvWebView(this, TV_WEBVIEW_UA)
                    runCatching { webViewUserAgent = TV_WEBVIEW_UA }
                    runCatching { CookieManager.getInstance().setAcceptCookie(true) }
                    runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(this, true) }
                }
                val nudgeJs = """(function(){function muteAll(){document.querySelectorAll('video,audio').forEach(function(e){try{e.muted=true;e.volume=0;}catch(x){}});}muteAll();if(window.__xtDood){return;}window.__xtDood=1;var c=document.querySelector('.captcha_l');if(c){try{c.click();}catch(e){}}else{var b=document.querySelector('.vjs-big-play-button, .jw-display-icon-display, video');if(b){try{b.click();}catch(e){}}var v=document.querySelector('video');if(v&&v.play){try{v.play();}catch(e){}}}})()"""
                fun stopView() {
                    runCatching { webView.stopLoading() }
                    runCatching { webView.destroy() }
                }
                val poll = object : Runnable {
                    override fun run() {
                        if (done.get() || !cont.isActive) return
                        webView.evaluateJavascript(nudgeJs, null)
                        Handler(Looper.getMainLooper()).postDelayed(this, 2_000L)
                    }
                }
                webView.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        val url = request.url.toString()
                        val lower = url.lowercase()
                        val isStream = lower.contains(".m3u8") || lower.contains(".mp4")
                        val isAdNetwork = listOf(
                            "doubleclick", "googlesyndication", "googleads", "imasdk", "exoclick",
                            "adnxs", "pubmatic", "rubicon", "criteo", "outbrain", "taboola", "izerv"
                        ).any { lower.contains(it) }
                        if (isStream && !isAdNetwork && done.compareAndSet(false, true)) {
                            if (cont.isActive) cont.resume(url)
                            view.post { stopView() }
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onPageFinished(view: WebView, url: String?) {
                        if (done.get()) return
                        view.evaluateJavascript(nudgeJs, null)
                        view.postDelayed(poll, 1_500L)
                    }
                }
                webView.loadUrl(embedUrl)
                Handler(Looper.getMainLooper()).postDelayed({
                    if (done.compareAndSet(false, true)) {
                        if (cont.isActive) cont.resume(null)
                        stopView()
                    }
                }, 22_000L)
                cont.invokeOnCancellation {
                    Handler(Looper.getMainLooper()).post {
                        done.set(true)
                        stopView()
                    }
                }
            }
        }
        val streamUrl = capturedUrl ?: run {
            Log.e("XTapes1", "DoodStream WebView captured no stream for $embedUrl")
            return false
        }
        val isHls = streamUrl.contains(".m3u8", ignoreCase = true)
        callback(
            newExtractorLink(
                source = name,
                name = "XTapes - DoodStream",
                url = streamUrl,
                type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = embedUrl
                this.quality = Qualities.Unknown.value
                this.headers = mapOf(
                    "User-Agent" to (webViewUserAgent ?: browserHeaders.getValue("User-Agent")),
                    "Referer" to embedUrl
                )
            }
        )
        Log.d("XTapes1", "DoodStream WebView captured: $streamUrl")
        return true
    }

    private companion object {
        /** Cookies and user agent of the WebView that passed the challenge. */
        @Volatile private var cachedCookie: String? = null
        @Volatile private var webViewUserAgent: String? = null
        @Volatile private var webViewBlockedUntil = 0L
        @Volatile private var webViewFailures = 0
        @Volatile private var directBlocked = false

        /** Clear message shown in a row when the Cloudflare check is not passed. */
        @Volatile private var lastError: String = ""

        /** One Cloudflare check at a time. Other requests wait here and reuse the result. */
        private val solveMutex = Mutex()
        @Volatile private var sessionWebView: WebView? = null
        @Volatile private var sessionReady = false
        @Volatile private var sessionFailedUntil = 0L

        /** Set when the TV WebView is missing, old or stays blank: never wait for it again. */
        @Volatile private var tvWebViewBroken = false
        @Volatile private var tvBrokenReason = "missing"
        private val tvMessageShown = AtomicBoolean(false)

        /** At most four fallback WebViews at the same time; every other request fails fast. */
        private val webViewSlots = Semaphore(4)

        const val SPA_KEY_HEX = "1d54a1d53c1d56e1d6811d53c1d6831d"
        const val SPA_IV_SALT_HEX = "1f5101f5dd1f5111f6aa1f6e126a1"
        const val DIRECT_TIMEOUT_MS = 9_000L
        /**
         * TV limits. Cloudstream stops a page request at 120 s, so one WebView try must
         * finish well under that. A missing, old or blank WebView fails in a few seconds.
         */
        const val RENDER_TIMEOUT_MS = 35_000L
        const val SLOT_WAIT_MS = 10_000L
        /** Total WebView wait for the Cloudflare check on TV. */
        const val SOLVE_TIMEOUT_MS = 35_000L
        /** Other rows wait this long for the one Cloudflare check. */
        const val SOLVE_WAIT_MS = 40_000L
        /** After this, the TV popup shows so the user can press OK on the remote. */
        const val VISIBLE_AFTER_MS = 6_000L
        const val SESSION_FETCH_TIMEOUT_MS = 12_000L
        const val SESSION_RETRY_MS = 20_000L
        const val BLOCK_AFTER_FAILURE_MS = 60_000L
        const val EMPTY_GRACE_MS = 5_000L
        const val POLL_MS = 1_200L
        /** A WebView that stays blank for this long is a broken WebView. */
        const val TV_BLANK_CHECK_FROM_MS = 10_000L
        const val TV_BLANK_FAIL_MS = 6_000L
        /** Clear modern agent for the TV WebView: old TV WebView agents fail Cloudflare. */
        const val TV_WEBVIEW_UA =
            "Mozilla/5.0 (Linux; Android 12; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        /** TV remote OK and auto-tap on the Cloudflare checkbox. */
        const val TV_TAP_EVERY_MS = 2_500L
        const val MAX_TV_TAPS = 6
        const val CHECK_VISIBLE_MESSAGE =
            "XTapes1: press OK on the remote to tick the box, then wait."
        const val CHECK_FAILED_MESSAGE = "Cloudflare check needed. Refresh."
        const val CHECK_TIMEOUT_MESSAGE = "Cloudflare check timed out. Refresh."
        const val CHECK_BUSY_MESSAGE = "Cloudflare check is open. Solve it."
        const val CHECK_NO_CONTEXT_MESSAGE = "Cloudflare check could not open."
    }

    private suspend fun extractViaWebView(
        pageUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val context = runCatching {
            Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as? Context
        }.getOrNull() ?: run {
            Log.e("XTapes1", "WebView fallback: no application context available")
            return false
        }
        if (tvWebViewBroken) {
            Log.e("XTapes1", "WebView fallback: TV WebView is broken ($tvBrokenReason)")
            return false
        }

        val capturedUrl = suspendCancellableCoroutine { cont ->
            Handler(Looper.getMainLooper()).post {
                val done = AtomicBoolean(false)
                val webView = WebView(context).apply {
                    prepareTvWebView(this, TV_WEBVIEW_UA)
                    runCatching { webViewUserAgent = TV_WEBVIEW_UA }
                    runCatching { CookieManager.getInstance().setAcceptCookie(true) }
                    runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(this, true) }
                }
                webView.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest
                    ): WebResourceResponse? {
                        val url = request.url.toString()
                        val isStream = url.contains(".m3u8", ignoreCase = true) ||
                            url.contains(".mp4", ignoreCase = true)
                        // Reject only streams from clear ad networks; accept everything
                        // else (an earlier strict whitelist rejected real videos too).
                        val lowerUrl = url.lowercase()
                        val isAdNetwork = lowerUrl.contains("izerv") ||
                            lowerUrl.contains("doubleclick") ||
                            lowerUrl.contains("googlesyndication") ||
                            lowerUrl.contains("googleads") ||
                            lowerUrl.contains("imasdk") ||
                            lowerUrl.contains("redirectthisclick") ||
                            lowerUrl.contains("exoclick") ||
                            lowerUrl.contains("adnxs") ||
                            lowerUrl.contains("pubmatic") ||
                            lowerUrl.contains("rubicon") ||
                            lowerUrl.contains("criteo") ||
                            lowerUrl.contains("outbrain") ||
                            lowerUrl.contains("taboola")
                        val accept = !isAdNetwork
                        if (isStream && accept && done.compareAndSet(false, true)) {
                            cont.resume(url)
                            view.post { view.destroy() }
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onPageFinished(view: WebView, url: String?) {
                        // Mute all media (the WebView is hidden; its audio must never play
                        // in the background), keep muting dynamically added players, then
                        // nudge the player to start so the stream request fires.
                        view.evaluateJavascript(
                            "(function(){function muteAll(){document.querySelectorAll('video,audio').forEach(function(e){try{e.muted=true;e.volume=0;}catch(x){}});}muteAll();try{new MutationObserver(muteAll).observe(document.documentElement,{childList:true,subtree:true});}catch(x){}var v=document.querySelector('video');if(v&&v.play){try{v.play()}catch(e){}}var b=document.querySelector('.jw-display-icon-display');if(b){b.click();}})();",
                            null
                        )
                    }
                }
                webView.loadUrl(pageUrl)
                Handler(Looper.getMainLooper()).postDelayed({
                    if (done.compareAndSet(false, true)) {
                        if (cont.isActive) cont.resume(null)
                        runCatching { webView.destroy() }
                    }
                }, 25_000)
            }
        }

        val streamUrl = capturedUrl ?: run {
            Log.e("XTapes1", "WebView fallback: no stream URL captured for $pageUrl")
            return false
        }
        val isHls = streamUrl.contains(".m3u8", ignoreCase = true)
        callback(
            newExtractorLink(this.name, "XTapes - WebView", streamUrl, if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                this.referer = pageUrl
                this.quality = Qualities.Unknown.value
                this.headers = mapOf(
                    "User-Agent" to (webViewUserAgent ?: browserHeaders.getValue("User-Agent")),
                    "Referer" to pageUrl
                )
            }
        )
        Log.d("XTapes1", "WebView fallback captured: $streamUrl")
        return true
    }

    private fun Element.isAdvertisementFrame(): Boolean {
        val metadata = listOf(attr("title"), attr("aria-label"), attr("name"), attr("id"), attr("class")).joinToString(" ")
        return Regex(
            """(?:^|[\s_-])(?:ad|ads|advert|advertisement)(?:$|[\s_-])""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(metadata)
    }

    private fun isIgnoredIframe(url: String): Boolean = listOf(
        "recaptcha", "twitter", "izerv", "timbuk", "facebook.com/plugins", "platform.twitter.com"
    ).any { url.contains(it, ignoreCase = true) }

    private fun isHostOrSubdomain(url: String, host: String): Boolean {
        val actualHost = try {
            URI(url).host?.lowercase()
        } catch (_: Exception) {
            null
        } ?: return false
        return actualHost == host || actualHost.endsWith(".$host")
    }

    private fun isKnownPlayerHost(url: String): Boolean {
        val host = try {
            URI(url).host?.lowercase()
        } catch (_: Exception) {
            null
        } ?: return false
        return playerHostHints.any { host.contains(it) }
    }

    private fun resolveUrl(baseUrl: String, rawUrl: String): String? {
        val candidate = rawUrl.trim()
            .trim('"', '\'')
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .replace(" ", "%20")
        if (candidate.isBlank() || candidate.startsWith("javascript:", ignoreCase = true) ||
            candidate.startsWith("data:", ignoreCase = true)
        ) return null

        return try {
            val base = URI(baseUrl)
            val target = URI(candidate)
            val resolved = if (target.isAbsolute) target else base.resolve(target)
            if ((resolved.scheme == "http" || resolved.scheme == "https") && !resolved.host.isNullOrBlank()) {
                resolved.toASCIIString()
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun addHlsLink(
        label: String,
        rawUrl: String,
        embedUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val streamUrl = resolveUrl(embedUrl, rawUrl) ?: return false
        val origin = try {
            URI(embedUrl).let { "${it.scheme}://${it.rawAuthority}" }
        } catch (_: Exception) {
            "https://74k.io"
        }
        val linkHeaders = mapOf(
            "User-Agent" to browserHeaders.getValue("User-Agent"),
            "Origin" to origin,
            "Referer" to embedUrl
        )
        val playable = try {
            val check = app.get(streamUrl, headers = linkHeaders, referer = embedUrl)
            check.code in 200..299 && check.text.contains("#EXTM3U", ignoreCase = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("XTapes1", "Stream check failed for $label: ${e.message}")
            false
        }
        if (!playable) {
            Log.e("XTapes1", "Skipping $label stream (not playable): $streamUrl")
            return false
        }
        callback(
            newExtractorLink(
                source = name,
                name = label,
                url = streamUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = embedUrl
                this.quality = Qualities.Unknown.value
                this.headers = linkHeaders
            }
        )
        return true
    }

    private fun isSpaHost(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host == "38x.io" || host.endsWith(".38x.io") || host == "65s.io" || host.endsWith(".65s.io")
    }

    private fun isDoodHost(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host.contains("my3cloud") || host.contains("playmogo") || host.contains("dood")
    }

    private fun spaIvFor(host: String): String {
        val hostHex = bytesToHex(host.lowercase().toByteArray(Charsets.UTF_8))
        return (SPA_IV_SALT_HEX + hostHex).take(32).padEnd(32, '0')
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Invalid hex length" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun aesCbcEncryptHex(plain: String, keyHex: String, ivHex: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(hexToBytes(keyHex), "AES"),
            IvParameterSpec(hexToBytes(ivHex))
        )
        return bytesToHex(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)))
    }

    private fun aesCbcDecryptHex(cipherHex: String, keyHex: String, ivHex: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(hexToBytes(keyHex), "AES"),
            IvParameterSpec(hexToBytes(ivHex))
        )
        return String(cipher.doFinal(hexToBytes(cipherHex)), Charsets.UTF_8)
    }

    /**
     * 38x.io / 65s.io player flow:
     * 1. AES-CBC encrypt the embed slug with the fixed player key and a host-derived IV.
     * 2. GET /api/stream/tracking?c=<hex>&transport=body -> hex payload in the x-tracking header.
     * 3. Decrypt the payload with the same key/IV -> {"stream":{tiktok,tiktok_alt,hls,direct}}.
     * 4. Validate each manifest with the headers the app player will send.
     */
    private suspend fun extractSpaLinks(embedUrl: String, callback: (ExtractorLink) -> Unit): Boolean {
        val uri = runCatching { URI(embedUrl) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val slug = uri.path?.trim('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: return false
        val origin = "${uri.scheme}://${uri.rawAuthority}"
        val keyHex = SPA_KEY_HEX
        val ivHex = spaIvFor(host)
        val token = try {
            aesCbcEncryptHex(slug, keyHex, ivHex)
        } catch (e: Exception) {
            Log.e("XTapes1", "SPA token encrypt failed for $host: ${e.message}")
            return false
        }
        val apiHeaders = browserHeaders + mapOf(
            "Referer" to embedUrl,
            "Origin" to origin,
            "Accept" to "application/json, text/plain, */*"
        )
        val response = try {
            app.get("$origin/api/stream/tracking?c=$token&transport=body", headers = apiHeaders, referer = embedUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("XTapes1", "SPA API request failed for $host: ${e.message}")
            return false
        }
        var payload: String? = response.headers["x-tracking"]
        if (payload.isNullOrBlank()) {
            val body = response.text
            payload = Regex("\"tracking\"\\s*:\\s*\"([0-9a-fA-F]+)\"").find(body)?.groupValues?.get(1)
                ?: Regex("\"x-tracking\"\\s*:\\s*\"([0-9a-fA-F]+)\"").find(body)?.groupValues?.get(1)
        }
        val trackingHex = payload?.trim().orEmpty()
        if (trackingHex.isBlank()) {
            Log.e("XTapes1", "SPA API returned no tracking payload for $host (HTTP ${response.code})")
            return false
        }
        val stream = try {
            JSONObject(aesCbcDecryptHex(trackingHex, keyHex, ivHex)).optJSONObject("stream")
        } catch (e: Exception) {
            Log.e("XTapes1", "SPA payload decrypt failed for $host: ${e.message}")
            null
        }
        if (stream == null) {
            Log.e("XTapes1", "SPA payload has no stream object for $host")
            return false
        }
        var got = false
        val fields = listOf(
            "tiktok" to "CDN 1",
            "tiktok_alt" to "CDN 2",
            "hls" to "HLS",
            "direct" to "Direct"
        )
        for ((field, label) in fields) {
            val raw = stream.optString(field).trim()
            if (raw.isBlank() || raw == "null") continue
            val streamUrl = resolveUrl(embedUrl, raw) ?: continue
            val isHls = !streamUrl.contains(".mp4", ignoreCase = true)
            val linkHeaders = mapOf(
                "User-Agent" to browserHeaders.getValue("User-Agent"),
                "Referer" to embedUrl,
                "Origin" to origin
            )
            val playable = if (!isHls) true else try {
                val check = app.get(streamUrl, headers = linkHeaders, referer = embedUrl)
                check.code in 200..299 && check.text.contains("#EXTM3U", ignoreCase = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("XTapes1", "SPA stream check failed ($field) for $host: ${e.message}")
                false
            }
            if (!playable) {
                Log.e("XTapes1", "Skipping $field stream for $host: manifest is not playable")
                continue
            }
            callback(
                newExtractorLink(
                    source = name,
                    name = "XTapes - $host ($label)",
                    url = streamUrl,
                    type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = embedUrl
                    this.quality = Qualities.Unknown.value
                    this.headers = linkHeaders
                }
            )
            got = true
        }
        if (!got) Log.e("XTapes1", "SPA player $embedUrl returned no playable streams")
        return got
    }

    private data class HlsLinks(
        val hls2: String? = null,
        val hls3: String? = null,
        val hls4: String? = null
    )

    /**
     * Use CloudStream's maintained packer implementation (including non-decimal radices)
     * instead of a local base-62 decoder. Only scripts that contain the packer are tried.
     */
    private fun extract74kLinks(html: String, embedUrl: String): HlsLinks? {
        val packerSignature = Regex(
            """function\s*\(\s*p\s*,\s*a\s*,\s*c\s*,\s*k\s*,\s*e\s*,\s*d\s*\)""",
            RegexOption.IGNORE_CASE
        )
        val scripts = org.jsoup.Jsoup.parse(html).select("script")
            .map { it.data().ifBlank { it.html() } }
            .filter { packerSignature.containsMatchIn(it) }
            .ifEmpty { listOf(html) }

        for (script in scripts) {
            try {
                val unpacked = JsUnpacker(script).unpack()
                if (!unpacked.isNullOrBlank()) {
                    extractLinksFromUnpacked(unpacked, embedUrl)?.let { return it }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d("XTapes1", "JS unpacker failed: ${e.message}")
            }
        }

        return extractLinksFromUnpacked(html, embedUrl) ?: extractLinksFromPackedDict(html, embedUrl)
    }

    private fun extractLinksFromUnpacked(unpacked: String, embedUrl: String): HlsLinks? {
        val linksContent = Regex("""links\s*=\s*\{([^}]*)}""")
            .find(unpacked)?.groupValues?.get(1) ?: unpacked

        fun urlFor(key: String): String? {
            val raw = Regex("""[\"']?$key[\"']?\s*:\s*[\"']([^\"']+)[\"']""")
                .find(linksContent)?.groupValues?.get(1)
            return raw?.let { resolveUrl(embedUrl, it) }
        }

        var hls2 = urlFor("hls2")
        var hls3 = urlFor("hls3")
        var hls4 = urlFor("hls4")

        if (hls2 == null && hls3 == null && hls4 == null) {
            val urlRegex = Regex(
                """(?:(?:https?:)?//|/)[^\s'\"<>;,]+?\.m3u8(?:\?[^\s'\"<>;,]*)?""",
                RegexOption.IGNORE_CASE
            )
            for (match in urlRegex.findAll(unpacked)) {
                val url = resolveUrl(embedUrl, match.value) ?: continue
                if (hls4 == null && url.contains("/stream/", ignoreCase = true)) hls4 = url
                else if (hls2 == null) hls2 = url
                else if (hls3 == null) hls3 = url
            }
        }

        if (hls2 == null && hls3 == null && hls4 == null) {
            val fileUrl = Regex("""file\s*:\s*[\"']([^\"']+)[\"']""", RegexOption.IGNORE_CASE)
                .find(unpacked)?.groupValues?.get(1)?.let { resolveUrl(embedUrl, it) }
            if (fileUrl?.contains(".m3u8", ignoreCase = true) == true) hls2 = fileUrl
        }

        return if (hls2 != null || hls3 != null || hls4 != null) {
            HlsLinks(hls2 = hls2, hls3 = hls3, hls4 = hls4)
        } else {
            null
        }
    }

    private fun extractLinksFromPackedDict(html: String, embedUrl: String): HlsLinks? {
        val dictMatch = Regex("""'([^']+)'\s*\.split\('\|'\)""").find(html) ?: return null
        val candidate = dictMatch.groupValues[1].split('|')
            .firstOrNull { it.contains("m3u8", ignoreCase = true) } ?: return null
        val url = resolveUrl(embedUrl, candidate) ?: return null
        return HlsLinks(hls2 = url)
    }
}
