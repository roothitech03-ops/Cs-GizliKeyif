package com.roothitech

import android.annotation.SuppressLint
import android.content.Context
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import kotlin.coroutines.resume

class HdPornFull : MainAPI() {
    override var mainUrl = "https://www.hdpornfull.com"
    override var name = "HdPornFull"
    override val hasMainPage = true
    override var lang = "en"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)

    /**
     * The site answers every non-browser client with HTTP 403 and the header
     * `cf-mitigated: challenge` (Cloudflare managed challenge). Browser-like headers
     * are not enough, so the pages are fetched inside a real WebView (see [fetchViaWebView]).
     */
    private val browserHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13; SM-G991B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Upgrade-Insecure-Requests" to "1"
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
            this.posterHeaders = mapOf(
                "User-Agent" to browserHeaders.getValue("User-Agent"),
                "Referer" to "$mainUrl/"
            )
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
                val embed = app.get(playerUrl, referer = pageUrl, headers = browserHeaders, allowRedirects = true)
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
                                "User-Agent" to browserHeaders.getValue("User-Agent"),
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
     * Direct HTTP first (fast when the IP is not challenged), then the WebView session,
     * then a direct retry that now carries the cf_clearance cookie from the WebView.
     * Returns null only when every way failed, so an empty result is never mistaken
     * for "no videos".
     */
    private suspend fun fetchHtml(url: String): String? {
        directFetch(url)?.let { return it }

        val rendered = fetchViaWebView(url)
        if (rendered != null && !isChallengeHtml(rendered)) return rendered
        if (rendered != null) Log.e(name, "WebView still returned a challenge page for $url")

        return directFetch(url)
    }

    private suspend fun directFetch(url: String): String? {
        return try {
            val headers = if (cachedCookie.isNullOrBlank()) {
                browserHeaders
            } else {
                browserHeaders + ("Cookie" to cachedCookie!!)
            }
            val response = app.get(url, headers = headers, allowRedirects = true)
            val body = response.text
            val blocked = response.code == 403 || isChallengeHtml(body)
            Log.d(
                name,
                "HTTP $url -> ${response.code} ${response.url} (${body.length} chars, challenge=$blocked, cookie=${!cachedCookie.isNullOrBlank()})"
            )
            if (blocked) null else body
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(name, "HTTP request failed for $url: ${e.message}")
            null
        }
    }

    private suspend fun fetchDocument(url: String): Document? {
        val html = fetchHtml(url) ?: run {
            Log.e(name, "No HTML for $url (Cloudflare challenge not passed)")
            return null
        }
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

    // ------------------------------------------------------- WebView session

    /** One WebView kept alive per provider, so the challenge is solved once. */
    private var sessionWebView: WebView? = null
    private var sessionReady = false
    private var cachedCookie: String? = null
    private val webViewMutex = Mutex()

    private fun appContext(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()

    /** Loads [url] inside the cleared WebView session and returns the page HTML. */
    private suspend fun fetchViaWebView(url: String): String? {
        val context = appContext() ?: run {
            Log.e(name, "WebView fallback: no application context")
            return null
        }
        return webViewMutex.withLock {
            withContext(Dispatchers.Main) {
                val webView = sessionWebView ?: createWebView(context).also { sessionWebView = it }
                if (!sessionReady) {
                    if (!warmUpSession(webView)) {
                        Log.e(name, "WebView: Cloudflare challenge did not clear for $url")
                        return@withContext null
                    }
                }
                val body = jsFetch(webView, url)
                if (body == null) sessionReady = false
                body
            }
        }
    }

    /**
     * Loading the site root first solves the challenge once for the whole session.
     * The user agent is NOT overridden: Cloudflare ties its clearance to the UA that
     * solved it, and a mismatch keeps the challenge open.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context): WebView = WebView(context.applicationContext).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.loadsImagesAutomatically = false
        settings.blockNetworkImage = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        runCatching { CookieManager.getInstance().setAcceptCookie(true) }
        runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(this, true) }
    }

    private suspend fun warmUpSession(webView: WebView): Boolean {
        val ready = loadAndWaitForChallenge(webView, "$mainUrl/")
        if (!ready) return false
        val cookie = runCatching { CookieManager.getInstance().getCookie(mainUrl) }.getOrNull()
        if (!cookie.isNullOrBlank()) cachedCookie = cookie
        sessionReady = true
        Log.d(name, "WebView session ready (cookie=${!cookie.isNullOrBlank()})")
        return true
    }

    private suspend fun loadAndWaitForChallenge(webView: WebView, url: String): Boolean =
        suspendCancellableCoroutine { cont ->
            val start = System.currentTimeMillis()
            var done = false
            fun finish(value: Boolean) {
                if (done) return
                done = true
                if (cont.isActive) cont.resume(value)
            }
            fun poll() {
                if (!cont.isActive || done) return
                webView.evaluateJavascript(READY_JS) { state ->
                    if (!cont.isActive || done) return@evaluateJavascript
                    if (state?.contains("ready") == true) {
                        finish(true)
                    } else if (System.currentTimeMillis() - start >= WARMUP_TIMEOUT_MS) {
                        Log.e(name, "WebView: challenge timeout after ${System.currentTimeMillis() - start} ms on $url")
                        finish(false)
                    } else {
                        webView.postDelayed({ poll() }, 1200)
                    }
                }
            }
            webView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, finishedUrl: String?) {
                    view.postDelayed({ poll() }, 1500)
                }
            }
            webView.loadUrl(url)
            webView.postDelayed({ poll() }, 2500)
            webView.postDelayed({ finish(false) }, WARMUP_TIMEOUT_MS + 5000)
        }

    /**
     * Runs fetch() inside the cleared page, so the request carries the browser cookies
     * and timing of a real browser. Returns the HTML body, or null on failure.
     */
    private suspend fun jsFetch(webView: WebView, url: String): String? =
        suspendCancellableCoroutine { cont ->
            val start = System.currentTimeMillis()
            var done = false
            val js = """(function(){window.__hdpFetch=null;fetch(${JSONObject.quote(url)},{credentials:'include',headers:{'Accept':'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8'}}).then(function(r){return r.text().then(function(t){window.__hdpFetch=JSON.stringify({status:r.status,url:r.url,body:t});});}).catch(function(e){window.__hdpFetch=JSON.stringify({error:String(e)});});return 1;})()"""
            webView.evaluateJavascript(js, null)
            fun poll() {
                if (!cont.isActive || done) return
                webView.evaluateJavascript("window.__hdpFetch||''") { raw ->
                    if (!cont.isActive || done) return@evaluateJavascript
                    val payload = decodeJsString(raw)
                    if (payload != null) {
                        done = true
                        val obj = runCatching { JSONObject(payload) }.getOrNull()
                        val status = obj?.optInt("status", 0) ?: 0
                        val body = obj?.optString("body").orEmpty()
                        val error = obj?.optString("error").orEmpty()
                        Log.d(name, "WebView fetch $url -> $status (${body.length} chars)${if (error.isNotEmpty()) " error=$error" else ""}")
                        cont.resume(body.ifBlank { null })
                    } else if (System.currentTimeMillis() - start >= FETCH_TIMEOUT_MS) {
                        done = true
                        Log.e(name, "WebView fetch timed out for $url")
                        cont.resume(null)
                    } else {
                        webView.postDelayed({ poll() }, 400)
                    }
                }
            }
            webView.postDelayed({ poll() }, 400)
            webView.postDelayed({
                if (!done) {
                    done = true
                    if (cont.isActive) cont.resume(null)
                }
            }, FETCH_TIMEOUT_MS + 3000)
        }

    private fun decodeJsString(raw: String?): String? {
        val value = raw?.trim() ?: return null
        if (value.isEmpty() || value == "null" || value == "\"\"") return null
        return runCatching {
            JSONObject("{\"v\":$value}").optString("v").takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private companion object {
        const val WARMUP_TIMEOUT_MS = 30_000L
        const val FETCH_TIMEOUT_MS = 25_000L

        /** 'ready' only when the challenge is gone and real site markup is present. */
        const val READY_JS = """(function(){var t=(document.title||'').toLowerCase();
if(t.indexOf('just a moment')>=0||t.indexOf('attention required')>=0||t.indexOf('verifying')>=0)return 'wait';
if(document.querySelector('article.loop-video')||document.querySelector('div.video-player')||document.querySelector('h1.entry-title')||document.querySelector('#video-tabs'))return 'ready';
var b=document.body?(document.body.innerText||'').toLowerCase():'';
if(b.indexOf('verify you are human')>=0||b.indexOf('checking your browser')>=0)return 'wait';
return 'wait';})()"""
    }
}
