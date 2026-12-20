package com.roothitech

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class HdPornFull : MainAPI() {
    override var mainUrl = "https://www.hdpornfull.com"
    override var name = "HdPornFull"
    override val hasMainPage = true
    override var lang = "en"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)

    // Category archives: /<slug>/?filter=latest, paged by /<slug>/page/N/?filter=latest
    // (verified: 25 cards on /?filter=latest, 40 on category pages).
    // Five sections only: Cloudstream asks all sections at the same time and every new
    // section means more challenge requests.
    override val mainPage = mainPageOf(
        "$mainUrl/?filter=latest" to "Latest Videos",
        "$mainUrl/0day/?filter=latest" to "0Day",
        "$mainUrl/amateur/?filter=latest" to "Amateur",
        "$mainUrl/milf/?filter=latest" to "MILF",
        "$mainUrl/hd-porn/?filter=latest" to "HD Porn"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = pagedUrl(request.data, page)
        dbg("main ${request.name} p$page")
        val document = fetchDocument(url)
        if (document == null) {
            Log.e(name, "getMainPage: no HTML for $url")
            if (request.name == FIRST_SECTION) return debugRow(request.name, url)
            return emptySection(request.name)
        }
        val home = document.select("article.loop-video").mapNotNull { it.toSearchResult() }
        Log.d(name, "getMainPage ${request.name} page $page: ${home.size} cards from $url")
        if (home.isEmpty() && request.name == FIRST_SECTION) return debugRow(request.name, url)
        return newHomePageResponse(
            list = HomePageList(name = request.name, list = home, isHorizontalImages = true),
            hasNext = hasNextPage(document, page)
        )
    }

    /** One card with the final WebView result on it, short enough to read on the phone. */
    private fun debugRow(sectionName: String, url: String): HomePageResponse {
        val line = lastWebViewLine.ifBlank { debugSummary() }
        // A short line goes on the screen as it is; a long one keeps the DEBUG prefix.
        val text = if (line.length <= 90) line else "DEBUG: " + line.takeLast(120)
        val card = newMovieSearchResponse(text.ifBlank { "DEBUG: no result" }, "$url|", TvType.NSFW)
        return newHomePageResponse(
            list = HomePageList(name = sectionName, list = listOf(card), isHorizontalImages = true),
            hasNext = false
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

    private fun emptySection(sectionName: String): HomePageResponse = newHomePageResponse(
        list = HomePageList(name = sectionName, list = emptyList(), isHorizontalImages = true),
        hasNext = false
    )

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

        var diagUrl = pageUrl
        var reason = "noIframe"

        if (playerUrl != null) {
            diagUrl = playerUrl
            Log.d(name, "Player embed: $playerUrl")

            // 1) The embed in the WebView: the same path the home page uses, native agent.
            var wvPage: EmbedPage? = null
            var wvError: String? = null
            try {
                wvPage = fetchEmbedInWebView(playerUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                wvError = e.javaClass.simpleName
                Log.e(name, "Embed WebView failed: $wvError ${e.message}")
            }
            val wvStreams = streamsFrom(wvPage?.html, wvPage?.hits.orEmpty())
            if (wvPage != null && wvStreams.isNotEmpty()) {
                // The link headers must carry the agent that opened the embed: the WebView's.
                val ua = wvPage.ua.takeIf { it.isNotBlank() } ?: sessionUserAgent ?: MOBILE_PLAYER_UA
                sessionUserAgent = ua
                Log.d(name, "Embed via WebView: ${wvPage.finalUrl}, ${wvStreams.size} streams, ua=$ua")
                emitStreams(wvStreams, wvPage.finalUrl, ua, callback)
                found = true
            } else {
                // 2) Plain fetch with the fixed player user agent.
                var plain: EmbedPage? = null
                var plainCode = -1
                var plainError: String? = null
                try {
                    val (page, code) = fetchEmbedPlain(playerUrl, pageUrl)
                    plain = page
                    plainCode = code
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    plainError = e.javaClass.simpleName
                    Log.e(name, "Embed request failed: $plainError ${e.message}")
                }
                val plainStreams = streamsFrom(plain?.html, emptyList())
                if (plain != null && plainStreams.isNotEmpty()) {
                    Log.d(name, "Embed via plain fetch: ${plain.finalUrl}, ${plainStreams.size} streams")
                    emitStreams(plainStreams, plain.finalUrl, MOBILE_PLAYER_UA, callback)
                    found = true
                } else {
                    val chars = listOfNotNull(wvPage?.html?.length, plain?.html?.length).maxOrNull() ?: 0
                    reason = when {
                        plain == null && wvPage == null && (plainError != null || wvError != null) ->
                            "embedErr:" + (plainError ?: wvError ?: "unknown")
                        plain == null -> "noEmbed:$plainCode(wv=${wvPage?.html?.length ?: 0}ch)"
                        else -> "noStream:${chars}ch"
                    }
                    Log.e(name, "Embed gave no stream: $reason ($playerUrl)")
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

        // No stream at all: emit one diagnostic link so the reason is visible on screen.
        if (!found) {
            val diagName = "DEBUG: $reason"
            Log.e(name, "loadLinks diagnostic: $diagName -> $diagUrl")
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = diagName,
                    url = diagUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = pageUrl
                    this.quality = Qualities.Unknown.value
                }
            )
            found = true
        }

        return found
    }

    /** One embed page as opened: the HTML, the URL it ended on, the agent and .m3u8 hits. */
    private data class EmbedPage(
        val html: String,
        val finalUrl: String,
        val ua: String,
        val hits: List<String> = emptyList()
    )

    /** Stream candidates: unpacked from the HTML plus every .m3u8 URL the WebView asked for. */
    private fun streamsFrom(html: String?, hits: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        if (!html.isNullOrBlank()) out.addAll(HdPornFullExtractor.extractStreams(html))
        for (hit in hits) {
            if (hit.isNotBlank() && hit.contains(".m3u8", true)) out.add(hit)
        }
        return out.toList()
    }

    /** Emits the links at once: the signed token expires fast, so there is no verify GET. */
    private suspend fun emitStreams(
        streams: List<String>,
        embedUrl: String,
        ua: String,
        callback: (ExtractorLink) -> Unit
    ) {
        for (streamUrl in streams) {
            Log.d(name, "Emitting stream $streamUrl (ua=$ua, referer=$embedUrl)")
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
                        "User-Agent" to ua,
                        "Referer" to embedUrl,
                        "Accept" to "*/*"
                    )
                }
            )
        }
    }

    /**
     * Opens the embed page in the WebView path the home page uses: native user agent,
     * attached to the Activity, images on, one solve at a time. Waits for onPageFinished
     * plus three seconds, then returns the HTML and every .m3u8 URL the page requested.
     */
    private suspend fun fetchEmbedInWebView(url: String): EmbedPage? {
        val acquired = withTimeoutOrNull(SOLVE_WAIT_MS) {
            solveMutex.lock()
            true
        } ?: false
        if (!acquired) {
            Log.e(name, "Embed WebView: solve mutex busy for $url")
            return null
        }
        return try {
            val activity = topActivity()
            val context = activity ?: appContext()
            if (context == null) {
                Log.e(name, "Embed WebView: no context available")
                null
            } else {
                embedWithWebView(context, activity, url)
            }
        } finally {
            solveMutex.unlock()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun embedWithWebView(context: Context, activity: Activity?, url: String): EmbedPage? =
        withTimeoutOrNull(EMBED_WEBVIEW_TIMEOUT_MS + 3000L) {
            suspendCancellableCoroutine { cont ->
                Handler(Looper.getMainLooper()).post {
                    val done = AtomicBoolean(false)
                    var viewRef: WebView? = null
                    var destroyed = false
                    val hits = java.util.Collections.synchronizedList(mutableListOf<String>())

                    fun destroyView() {
                        if (destroyed) return
                        destroyed = true
                        val view = viewRef
                        viewRef = null
                        if (view != null) {
                            runCatching { view.stopLoading() }
                            runCatching { (view.parent as? ViewGroup)?.removeView(view) }
                            runCatching { view.destroy() }
                        }
                    }

                    fun finish(page: EmbedPage?) {
                        if (!done.compareAndSet(false, true)) return
                        destroyView()
                        if (cont.isActive) cont.resume(page)
                    }

                    val view = try {
                        if (activity != null) WebView(activity) else WebView(context.applicationContext)
                    } catch (e: Exception) {
                        Log.e(name, "Embed WebView could not be created: ${e.message}")
                        finish(null)
                        return@post
                    }
                    viewRef = view
                    view.settings.javaScriptEnabled = true
                    view.settings.domStorageEnabled = true
                    view.settings.loadsImagesAutomatically = true
                    view.settings.blockNetworkImage = false
                    view.settings.cacheMode = WebSettings.LOAD_DEFAULT
                    // No userAgentString line: the native agent has the matching hints.
                    runCatching { CookieManager.getInstance().setAcceptCookie(true) }
                    runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(view, true) }

                    if (activity != null) {
                        try {
                            val parent = (activity.window?.decorView as? ViewGroup)
                                ?: activity.findViewById<ViewGroup>(android.R.id.content)
                            if (parent != null) {
                                view.alpha = 0.01f
                                parent.addView(view, ViewGroup.LayoutParams(1, 1))
                            }
                        } catch (e: Exception) {
                            Log.e(name, "Embed WebView attach failed: ${e.message}")
                        }
                    }

                    view.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            val u = request?.url?.toString()
                            if (u != null && u.contains(".m3u8", true)) {
                                if (!hits.contains(u)) {
                                    hits.add(u)
                                    Log.d(name, "Embed WebView requested $u")
                                }
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onPageFinished(view: WebView, pageUrl: String?) {
                            if (done.get()) return
                            // Three seconds for the player script to build the stream URL.
                            view.postDelayed({
                                if (done.get() || !cont.isActive) return@postDelayed
                                view.evaluateJavascript(
                                    "(function(){return JSON.stringify({t:document.title||'',u:location.href||'',h:document.documentElement.outerHTML});})()"
                                ) { raw ->
                                    val inner = runCatching { JSONObject("{\"v\":$raw}").getString("v") }.getOrNull()
                                    val obj = inner?.let { runCatching { JSONObject(it) }.getOrNull() }
                                    val html = obj?.optString("h")?.takeIf { it.isNotEmpty() }
                                    val title = obj?.optString("t").orEmpty()
                                    val finalUrl = obj?.optString("u")?.takeIf { it.startsWith("http") }
                                        ?: pageUrl ?: url
                                    val ua = runCatching { view.settings.userAgentString }.getOrNull().orEmpty()
                                    Log.d(
                                        name,
                                        "Embed WebView $finalUrl -> ${html?.length ?: 0} chars, " +
                                            "title='$title', m3u8=${hits.size}, ua=$ua"
                                    )
                                    finish(html?.let { EmbedPage(it, finalUrl, ua, hits.toList()) })
                                }
                            }, EMBED_JS_DELAY_MS)
                        }
                    }

                    view.loadUrl(url)
                    view.postDelayed({ finish(null) }, EMBED_WEBVIEW_TIMEOUT_MS)

                    cont.invokeOnCancellation {
                        Handler(Looper.getMainLooper()).post {
                            done.set(true)
                            destroyView()
                        }
                    }
                }
            }
        }

    /**
     * Opens the embed page with a plain OkHttp call that sends one fixed user agent on the
     * whole redirect chain. Returns the last EmbedPage (or null when the body is empty) and
     * the HTTP code.
     */
    private suspend fun fetchEmbedPlain(url: String, referer: String): Pair<EmbedPage?, Int> {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", MOBILE_PLAYER_UA)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Referer", referer)
            .build()
        app.baseClient.newCall(request).execute().use { response ->
            val finalUrl = response.request.url.toString()
            val body = response.body.string()
            val code = response.code
            Log.d(name, "Embed $url -> HTTP $code, final $finalUrl (${body.length} chars)")
            val page = if (body.isNullOrBlank()) null else EmbedPage(body, finalUrl, MOBILE_PLAYER_UA)
            return page to code
        }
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

    // ---------------------------------------------------------- network layer

    /** What the site needs from every request. The user agent is added by [directHeaders]. */
    private val browserHeaders = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    private data class HtmlResult(val html: String, val finalUrl: String)

    /**
     * Plain HTTP first. On a challenge one WebView solve runs at a time; every other request
     * waits for it, then reuses the cookie and user agent it saved.
     */
    private suspend fun fetchHtml(url: String): String? {
        dbg("fetch")
        directFetch(url)?.let { return it.html }

        val acquired = withTimeoutOrNull(SOLVE_WAIT_MS) {
            solveMutex.lock()
            true
        } ?: false
        if (!acquired) {
            Log.e(name, "WebView solve still busy after ${SOLVE_WAIT_MS / 1000}s for $url")
            dbg("mutex=busy")
            return retryPlainFetch(url)
        }
        return try {
            solve(url)
        } finally {
            solveMutex.unlock()
        }
    }

    /** Runs with [solveMutex] held: max two WebView loads, three seconds apart. */
    private suspend fun solve(url: String): String? {
        // Another request may have solved the challenge while this one waited for the lock.
        directFetch(url)?.let { return it.html }

        for (load in 1..MAX_WEBVIEW_LOADS) {
            val rendered = renderBlockedPage(url, READY_JS)
            if (rendered != null && !isChallengeHtml(rendered)) {
                sessionCookie = cookieFor(url)
                solvedOnce = true
                webViewFailures = 0
                Log.d(name, "WebView solved $url (${rendered.length} chars)")
                dbg("solved")
                return retryPlainFetch(url) ?: rendered
            }
            if (load < MAX_WEBVIEW_LOADS) {
                Log.d(name, "WebView load $load gave a challenge for $url, retrying in ${WEBVIEW_RETRY_MS / 1000}s")
                delay(WEBVIEW_RETRY_MS)
            }
        }
        return retryPlainFetch(url)
    }

    /**
     * Second plain request right after the WebView: it sends every cookie the WebView has for
     * both host forms and the exact WebView user agent.
     */
    private suspend fun retryPlainFetch(url: String): String? = try {
        val cookie = cookieFor(url)
        val ua = sessionUserAgent
        if (cookie.isNullOrBlank() && ua.isNullOrBlank()) {
            Log.d(name, "Plain retry skipped for $url: no cookie and no user agent yet")
            dbg("retry=skip")
            null
        } else {
            val headers = browserHeaders.toMutableMap()
            if (!ua.isNullOrBlank()) headers["User-Agent"] = ua
            if (!cookie.isNullOrBlank()) headers["Cookie"] = cookie
            val response = withTimeoutOrNull(DIRECT_TIMEOUT_MS) {
                app.get(url, headers = headers, allowRedirects = true, timeout = DIRECT_TIMEOUT_MS)
            }
            val body = response?.text
            val ok = response != null && response.code in 200..299 &&
                !body.isNullOrBlank() && !isChallengeHtml(body.orEmpty())
            Log.d(name, "Plain retry $url -> ${response?.code ?: -1} (${body?.length ?: 0} chars, ok=$ok)")
            dbg("retry=${response?.code ?: -1} ${body?.length ?: 0}ch ok=$ok ck=${cookie?.length ?: 0}")
            if (ok) body else null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(name, "Plain retry failed for $url: ${e.message}")
        dbg("retry=err")
        null
    }

    private suspend fun fetchDocument(url: String): Document? {
        val html = fetchHtml(url) ?: return null
        val document = Jsoup.parse(html, url)
        Log.d(name, "Parsed $url: ${document.select("article.loop-video").size} cards, title='${document.title()}'")
        dbg("parsed=${document.select("article.loop-video").size}")
        return document
    }

    private suspend fun directFetch(url: String): HtmlResult? = try {
        val response = withTimeoutOrNull(DIRECT_TIMEOUT_MS) {
            app.get(url, headers = directHeaders(url), allowRedirects = true, timeout = DIRECT_TIMEOUT_MS)
        }
        if (response == null) {
            Log.e(name, "HTTP timeout for $url (${DIRECT_TIMEOUT_MS} ms)")
            null
        } else {
            val body = response.text
            val blocked = response.code == 403 || response.code == 503 || isChallengeHtml(body)
            Log.d(
                name,
                "HTTP $url -> ${response.code} (${body.length} chars, challenge=$blocked, cookie=${!sessionCookie.isNullOrBlank()})"
            )
            dbg("http=${response.code} ${body.length}ch chal=$blocked ck=${cookieFor(url)?.length ?: 0}")
            if (blocked) null else HtmlResult(body, response.url)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(name, "HTTP request failed for $url: ${e.message}")
        null
    }

    /** Every cookie the WebView holds, for both host forms. */
    private fun cookieFor(url: String): String? {
        val bases = listOf("$mainUrl/", "https://hdpornfull.com/")
        val merged = bases
            .mapNotNull { base -> runCatching { CookieManager.getInstance().getCookie(base) }.getOrNull() }
            .filter { it.isNotBlank() }
            .flatMap { it.split(";") }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString("; ")
            .takeIf { it.isNotBlank() }
        return merged ?: sessionCookie
    }

    /** Cloudflare ties the clearance to the user agent, so later requests reuse the WebView's. */
    private fun directHeaders(url: String): Map<String, String> {
        val ua = sessionUserAgent
        val base = if (ua.isNullOrBlank()) browserHeaders else browserHeaders + ("User-Agent" to ua)
        val cookie = cookieFor(url)
        return if (cookie.isNullOrBlank()) base else base + ("Cookie" to cookie)
    }

    private fun isChallengeHtml(html: String): Boolean {
        val head = html.take(4000).lowercase()
        return head.contains("just a moment") ||
            head.contains("cf-mitigated") ||
            head.contains("challenge-platform") ||
            head.contains("cf_chl_opt") ||
            head.contains("cf-chl") ||
            head.contains("turnstile") ||
            head.contains("verify you are human") ||
            head.contains("checking your browser") ||
            head.contains("performing security verification") ||
            head.contains("attention required")
    }

    private fun appContext(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()

    /**
     * The Activity on top, by reflection. A WebView needs it to render like a visible browser.
     */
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

    /**
     * Loads [url] in a WebView and returns the rendered HTML. Hard limit [RENDER_TIMEOUT_MS].
     * The backoff only starts after one solve has worked, so the first challenge is always tried.
     */
    private suspend fun renderBlockedPage(url: String, readyJs: String): String? {
        if (solvedOnce && System.currentTimeMillis() < webViewBlockedUntil) {
            Log.e(name, "WebView skipped after recent failures: $url")
            dbg("wv=backoff")
            lastWebViewLine = "backoff (recent failures)"
            return null
        }
        val activity = topActivity()
        val context = activity ?: appContext()
        if (context == null) {
            Log.e(name, "WebView: no application context available")
            dbg("ctx=no")
            lastWebViewLine = "ctx=no (no activity)"
            return null
        }
        dbg("ctx=${if (activity != null) "act" else "app"}")
        val html = renderWithWebView(context, activity, url, readyJs)
        if (html.isNullOrBlank() || isChallengeHtml(html)) {
            webViewFailures += 1
            if (solvedOnce && webViewFailures >= 2) {
                webViewBlockedUntil = System.currentTimeMillis() + BLOCK_AFTER_FAILURE_MS
                Log.e(name, "WebView paused for ${BLOCK_AFTER_FAILURE_MS / 1000}s after failures")
            }
        } else {
            webViewFailures = 0
            solvedOnce = true
        }
        return html
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun renderWithWebView(
        context: Context,
        activity: Activity?,
        url: String,
        readyJs: String
    ): String? = withTimeoutOrNull(RENDER_TIMEOUT_MS + 3000L) {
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
                        runCatching { (view.parent as? ViewGroup)?.removeView(view) }
                        runCatching { view.destroy() }
                    }
                }

                fun finish(html: String?) {
                    if (!done.compareAndSet(false, true)) return
                    destroyView()
                    if (cont.isActive) cont.resume(html)
                }

                val view = try {
                    if (activity != null) WebView(activity) else WebView(context.applicationContext)
                } catch (e: Exception) {
                    Log.e(name, "WebView could not be created: ${e.message}")
                    dbg("wv=noCreate")
                    finish(null)
                    return@post
                }
                viewRef = view
                view.settings.javaScriptEnabled = true
                view.settings.domStorageEnabled = true
                // Images must load: Cloudflare and Turnstile check a normal rendering.
                view.settings.loadsImagesAutomatically = true
                view.settings.blockNetworkImage = false
                view.settings.cacheMode = WebSettings.LOAD_DEFAULT
                // No user agent is set: the native one has the matching client hints,
                // and Cloudflare compares those with the agent string.
                runCatching { CookieManager.getInstance().setAcceptCookie(true) }
                runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(view, true) }

                // Attach to the window, 1x1 and almost invisible, so the page renders normally.
                if (activity == null) {
                    dbg("wv=detached")
                } else {
                    try {
                        val parent = (activity.window?.decorView as? ViewGroup)
                            ?: activity.findViewById<ViewGroup>(android.R.id.content)
                        if (parent == null) {
                            dbg("wv=noParent")
                        } else {
                            view.alpha = 0.01f
                            parent.addView(view, ViewGroup.LayoutParams(1, 1))
                            dbg("wv=attached")
                        }
                    } catch (e: Exception) {
                        dbg("wv=attachErr ${e.javaClass.simpleName}")
                    }
                }

                val start = System.currentTimeMillis()
                var madeVisible = false
                lateinit var poll: Runnable

                // The user can tap a Turnstile checkbox only on a visible page.
                fun showView() {
                    if (madeVisible) return
                    madeVisible = true
                    val parent = view.parent as? ViewGroup ?: return
                    runCatching {
                        val height = (view.resources.displayMetrics.heightPixels * 0.7f).toInt()
                        val params = view.layoutParams ?: ViewGroup.LayoutParams(1, 1)
                        params.width = ViewGroup.LayoutParams.MATCH_PARENT
                        params.height = height
                        parent.updateViewLayout(view, params)
                        view.alpha = 1f
                        view.bringToFront()
                        dbg("visible")
                        Log.d(name, "WebView made visible for the challenge: $url")
                    }
                }

                poll = Runnable {
                    if (done.get() || !cont.isActive) return@Runnable
                    view.evaluateJavascript(readyJs) { state ->
                        if (done.get() || !cont.isActive) return@evaluateJavascript
                        val elapsed = System.currentTimeMillis() - start
                        val ready = state?.contains("ready") == true
                        if (!ready && elapsed >= VISIBLE_AFTER_MS) showView()
                        if (ready || elapsed >= RENDER_TIMEOUT_MS) {
                            view.evaluateJavascript(
                                "(function(){return JSON.stringify({t:document.title||'',h:document.documentElement.outerHTML});})()"
                            ) { raw ->
                                val inner = runCatching { JSONObject("{\"v\":$raw}").getString("v") }.getOrNull()
                                val obj = inner?.let { runCatching { JSONObject(it) }.getOrNull() }
                                val html = obj?.optString("h")?.takeIf { it.isNotEmpty() }
                                val title = obj?.optString("t").orEmpty()
                                val challenge = html == null || isChallengeHtml(html)
                                val usedMs = System.currentTimeMillis() - start
                                Log.d(
                                    name,
                                    "WebView $url -> ${html?.length ?: 0} chars after $usedMs ms, " +
                                        "title='$title', challenge=$challenge, ready=$ready"
                                )
                                if (!challenge) {
                                    // Save the native agent only after a good load: it goes
                                    // with the cookie in every later plain request.
                                    sessionUserAgent = runCatching { view.settings.userAgentString }
                                        .getOrNull()?.takeIf { it.isNotBlank() }
                                }
                                val line = "t='${title.take(16)}' ch=${html?.length ?: 0} " +
                                    "chal=$challenge ms=$usedMs rdy=$ready"
                                lastWebViewLine = line
                                dbg(line)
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
                        view.evaluateJavascript(
                            "document.querySelectorAll('video,audio').forEach(function(e){try{e.muted=true;e.volume=0;}catch(x){}});",
                            null
                        )
                        view.postDelayed(poll, 1000L)
                    }

                    override fun onReceivedError(
                        view: WebView,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (request?.isForMainFrame != true) return
                        val code = runCatching { error?.errorCode ?: 0 }.getOrDefault(0)
                        val desc = runCatching { error?.description?.toString().orEmpty() }.getOrDefault("")
                        dbg("wvErr=$code ${desc.take(24)}")
                    }

                    override fun onReceivedHttpError(
                        view: WebView,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?
                    ) {
                        if (request?.isForMainFrame != true) return
                        dbg("wvHttp=${errorResponse?.statusCode ?: 0}")
                    }
                }

                view.loadUrl(url)
                view.postDelayed(poll, 1500L)
                view.postDelayed({ finish(null) }, RENDER_TIMEOUT_MS + 1000L)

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

    private companion object {
        /** One fixed user agent for the embed fetch and for playback: the token is bound to it. */
        const val MOBILE_PLAYER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        /** Only this section gets the DEBUG card when it has no cards. */
        const val FIRST_SECTION = "Latest Videos"

        const val DIRECT_TIMEOUT_MS = 9_000L
        /** Total WebView wait: a Turnstile tap can take a while. */
        const val RENDER_TIMEOUT_MS = 90_000L
        const val SOLVE_WAIT_MS = 100_000L
        /** After this, the WebView becomes visible so the user can tap the checkbox. */
        const val VISIBLE_AFTER_MS = 20_000L
        const val WEBVIEW_RETRY_MS = 3_000L
        const val BLOCK_AFTER_FAILURE_MS = 45_000L
        const val POLL_MS = 1_200L
        const val MAX_WEBVIEW_LOADS = 2
        /** Wait after onPageFinished before the embed HTML is read. */
        const val EMBED_JS_DELAY_MS = 3_000L
        const val EMBED_WEBVIEW_TIMEOUT_MS = 25_000L

        /** One challenge solve at a time. The others wait here and reuse the cookie. */
        private val solveMutex = Mutex()

        /** Session shared by every provider instance, so it survives a new instance. */
        @Volatile private var sessionCookie: String? = null
        @Volatile private var sessionUserAgent: String? = null
        @Volatile private var webViewBlockedUntil = 0L
        @Volatile private var webViewFailures = 0
        @Volatile private var solvedOnce = false

        /** Last network results, kept in the log. */
        @Volatile private var debugLog: List<String> = emptyList()

        /** The final WebView line only: this is the DEBUG card text. */
        @Volatile private var lastWebViewLine: String = ""

        private fun debugSummary(): String = debugLog.joinToString(" | ")

        /** Adds one short line to the debug summary. Keeps the last eight lines. */
        private fun dbg(text: String) {
            debugLog = (debugLog + text).takeLast(8)
            Log.d("HdPornFull", "DEBUG $text")
        }

        /** Wait until the real content is in the DOM. A challenge page always means 'wait'. */
        val READY_JS = """(function(){var t=(document.title||'').toLowerCase();
var b=document.body?(document.body.innerText||'').toLowerCase():'';
if(document.querySelector('article.loop-video'))return 'ready';
if(document.querySelector('h1.entry-title')&&document.querySelector('div.video-player'))return 'ready';
if(t.indexOf('just a moment')>=0||t.indexOf('attention required')>=0||t.indexOf('verify you are human')>=0)return 'wait';
if(b.indexOf('performing security verification')>=0||b.indexOf('checking your browser')>=0||b.indexOf('verify you are human')>=0)return 'wait';
if(document.querySelector('#challenge-form')||document.querySelector('.cf-chl-widget')||document.querySelector('iframe[src*=turnstile]'))return 'wait';
return 'wait';})()"""
    }
}
