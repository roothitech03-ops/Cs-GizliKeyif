package com.roothitech

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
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
            return emptySection(request.name)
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

        if (playerUrl != null) {
            Log.d(name, "Player embed: $playerUrl (mobilePlayerextract UA=$MOBILE_PLAYER_UA)")
            val embed = fetchEmbed(playerUrl, pageUrl)
            if (embed == null) {
                Log.e(name, "Embed page failed: $playerUrl")
            } else {
                val (embedUrl, embedHtml) = embed
                Log.d(name, "Embed final URL: $embedUrl")
                // The signed HLS token belongs to the user agent that opened the embed and
                // expires in about a minute, so emit the link at once, with no extra GET.
                val streams = HdPornFullExtractor.extractStreams(embedHtml)
                for (streamUrl in streams) {
                    Log.d(name, "Emitting stream $streamUrl")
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
                                "User-Agent" to MOBILE_PLAYER_UA,
                                "Referer" to embedUrl,
                                "Accept" to "*/*"
                            )
                        }
                    )
                    found = true
                }
                if (!found) {
                    Log.e(name, "No stream unpacked from $embedUrl, trying the extractors")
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
     * Opens the embed page with a plain OkHttp call that sends one fixed user agent on the
     * whole redirect chain. Returns the final URL and the HTML.
     */
    private suspend fun fetchEmbed(url: String, referer: String): Pair<String, String>? = try {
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
            Log.d(name, "Embed $url -> HTTP ${response.code}, final $finalUrl")
            if (body.isNullOrBlank()) null else finalUrl to body
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(name, "Embed request failed for $url: ${e.message}")
        null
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
     * Plain HTTP first. On a challenge the page is loaded in a real WebView (Chrome TLS and
     * JS), then plain HTTP is tried again with the cookies the WebView got.
     */
    private suspend fun fetchHtml(url: String): String? {
        directFetch(url)?.let { return it.html }

        val rendered = renderBlockedPage(url, READY_JS)
        if (rendered != null && !isChallengeHtml(rendered)) {
            sessionCookie = cookieFor(url)
            Log.d(name, "WebView solved $url (${rendered.length} chars)")
            return rendered
        }
        if (rendered != null) Log.e(name, "WebView still returned a challenge for $url")

        return directFetch(url)?.html
    }

    private suspend fun fetchDocument(url: String): Document? {
        val html = fetchHtml(url) ?: return null
        val document = Jsoup.parse(html, url)
        Log.d(name, "Parsed $url: ${document.select("article.loop-video").size} cards, title='${document.title()}'")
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
            if (blocked) null else HtmlResult(body, response.url)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(name, "HTTP request failed for $url: ${e.message}")
        null
    }

    private fun cookieFor(url: String): String? = runCatching {
        CookieManager.getInstance().getCookie(url)
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: sessionCookie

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
            head.contains("verify you are human") ||
            head.contains("attention required")
    }

    private fun appContext(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()

    /**
     * Loads [url] in a WebView and returns the rendered HTML. Hard limit [RENDER_TIMEOUT_MS].
     */
    private suspend fun renderBlockedPage(url: String, readyJs: String): String? {
        if (System.currentTimeMillis() < webViewBlockedUntil) {
            Log.e(name, "WebView skipped after recent failures: $url")
            return null
        }
        val context = appContext() ?: run {
            Log.e(name, "WebView: no application context available")
            return null
        }
        val acquired = withTimeoutOrNull(SLOT_WAIT_MS) {
            webViewSlots.acquire()
            true
        } ?: false
        if (!acquired) {
            Log.e(name, "WebView busy, giving up fast on $url")
            return null
        }
        return try {
            val html = renderWithWebView(context, url, readyJs, RENDER_TIMEOUT_MS)
            if (html == null) {
                webViewFailures += 1
                if (webViewFailures >= 2) {
                    webViewBlockedUntil = System.currentTimeMillis() + BLOCK_AFTER_FAILURE_MS
                    Log.e(name, "WebView disabled for ${BLOCK_AFTER_FAILURE_MS / 1000}s after failures")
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

                fun finish(html: String?) {
                    if (!done.compareAndSet(false, true)) return
                    destroyView()
                    if (cont.isActive) cont.resume(html)
                }

                val view = try {
                    WebView(context.applicationContext)
                } catch (e: Exception) {
                    Log.e(name, "WebView could not be created: ${e.message}")
                    finish(null)
                    return@post
                }
                viewRef = view
                view.settings.javaScriptEnabled = true
                view.settings.domStorageEnabled = true
                view.settings.loadsImagesAutomatically = false
                view.settings.blockNetworkImage = true
                view.settings.cacheMode = WebSettings.LOAD_DEFAULT
                // No user agent override: Cloudflare binds its clearance to this agent.
                runCatching { sessionUserAgent = view.settings.userAgentString }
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
                                    name,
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

    private companion object {
        /** One fixed user agent for the embed fetch and for playback: the token is bound to it. */
        const val MOBILE_PLAYER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        const val DIRECT_TIMEOUT_MS = 9_000L
        const val RENDER_TIMEOUT_MS = 20_000L
        const val SLOT_WAIT_MS = 3_000L
        const val BLOCK_AFTER_FAILURE_MS = 45_000L
        const val EMPTY_GRACE_MS = 5_000L
        const val POLL_MS = 1_200L

        /** At most three WebViews at the same time; every other request fails fast. */
        private val webViewSlots = Semaphore(3)

        /** Session shared by every provider instance, so it survives a new instance. */
        @Volatile private var sessionCookie: String? = null
        @Volatile private var sessionUserAgent: String? = null
        @Volatile private var webViewBlockedUntil = 0L
        @Volatile private var webViewFailures = 0

        /** Wait until the challenge is gone and the real content is in the DOM. */
        val READY_JS = """(function(){var t=(document.title||'').toLowerCase();
if(t.indexOf('just a moment')>=0||t.indexOf('attention required')>=0||t.indexOf('verifying')>=0)return 'wait';
if(document.querySelector('div.video-player')||document.querySelector('iframe[src]'))return 'ready';
if(document.querySelector('article.loop-video')||document.querySelector('h1.entry-title'))return 'ready';
var b=document.body?(document.body.innerText||'').toLowerCase():'';
if(b.indexOf('verify you are human')>=0||b.indexOf('checking your browser')>=0)return 'wait';
if(document.readyState==='complete'&&b.length>200)return 'empty';
return 'wait';})()"""
    }
}
