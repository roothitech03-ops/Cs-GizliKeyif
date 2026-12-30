package com.roothitech

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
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
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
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
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.evalJs
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class HdPornFull1 : MainAPI() {
    override var mainUrl = "https://www.hdpornfull.com"
    override var name = "HdPornFull1"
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
        val startedMs = System.currentTimeMillis()
        val document = fetchDocument(pageUrl)
        if (document == null) Log.e(name, "loadLinks: no HTML for $pageUrl")
        val found = AtomicBoolean(false)

        val anchors = document?.select("a[href]")
            ?.mapNotNull { fixUrlNull(it.attr("href")) }
            ?.distinct()
            .orEmpty()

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
        }?.let { luluEmbedUrl(it) }
        val luluMirror = anchors.firstOrNull { it.contains("lulustream.", true) }?.let { luluEmbedUrl(it) }
        val luluUrl = playerUrl ?: luluMirror
        val sendLinks = anchors.filter { it.contains("send.now/", true) }.distinct()
        // /d/ and /e/ point at the same DoodStream file: keep one embed link per file.
        val doodMirrors = anchors.filter { isDoodUrl(it) }.map { it.replace("/d/", "/e/") }.distinct()
        val tapeMirrors = anchors.filter { it.contains("streamtape.", true) }.distinct()

        var diagUrl = luluUrl ?: pageUrl
        var luluReason = if (luluUrl == null) "noIframe" else "pending"
        var doodReason = "none"
        var tapeReason = "none"
        var sendReason = "none"

        Log.d(
            name,
            "loadLinks $pageUrl: dood=${doodMirrors.size} streamtape=${tapeMirrors.size} " +
                "send=${sendLinks.size} lulu=${if (luluUrl != null) "yes" else "no"} " +
                "(${System.currentTimeMillis() - startedMs} ms)"
        )
        if (luluUrl != null) {
            Log.d(name, "LuluStream embed: $luluUrl (${if (playerUrl != null) "iframe" else "mirror link"})")
        }

        fun emit(links: List<ExtractorLink>) {
            if (links.isEmpty()) return
            found.set(true)
            for (link in links) callback.invoke(link)
        }

        coroutineScope {
            // Every group starts at the same time. Each source is emitted the moment its
            // own group is ready, in the order the user asked for:
            // DoodStream, StreamTape, Send, then LuluStream last.
            // LuluStream runs in parallel too, but its result is emitted last, so it can
            // never delay or hide the other three.
            val doodJob = async {
                resolveGroup(doodMirrors, "DoodStream", pageUrl, subtitleCallback, ::resolveDood)
            }
            val tapeJob = async {
                resolveGroup(tapeMirrors, "StreamTape", pageUrl, subtitleCallback, ::resolveStreamTape)
            }
            val sendJob = async {
                resolveGroup(sendLinks, "Send", pageUrl, subtitleCallback, ::resolveSendOne)
            }
            val luluPlainJob = async { resolveLuluPlain(luluUrl, pageUrl) }

            val doodLinks = doodJob.await()
            doodReason = if (doodLinks.isEmpty()) "fail" else "ok"
            emit(doodLinks)

            val tapeLinks = tapeJob.await()
            tapeReason = if (tapeLinks.isEmpty()) "fail" else "ok"
            emit(tapeLinks)

            val sendLinksOut = sendJob.await()
            sendReason = if (sendLinksOut.isEmpty()) "fail" else "ok"
            emit(sendLinksOut)

            var luluLinks = luluPlainJob.await()
            if (luluLinks.isEmpty() && luluUrl != null) {
                // Slow path, and only after the fast sources are on screen.
                Log.d(name, "LuluStream: plain path gave nothing, WebView fallback (last)")
                luluLinks = resolveLuluWebView(luluUrl, pageUrl)
            }
            luluReason = if (luluLinks.isEmpty()) "fail" else "ok"
            emit(luluLinks)
        }

        Log.d(
            name,
            "loadLinks done in ${System.currentTimeMillis() - startedMs} ms: " +
                "dood=$doodReason tape=$tapeReason send=$sendReason lulu=$luluReason"
        )

        // No stream at all: emit one diagnostic link so the reason is visible on screen.
        if (!found.get()) {
            val reason = "dood:$doodReason tape:$tapeReason send:$sendReason lulu:$luluReason"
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
            found.set(true)
        }

        return found.get()
    }

    /** One group of mirrors (DoodStream, StreamTape or Send) as a list of ready links. */
    private suspend fun resolveGroup(
        mirrors: List<String>,
        label: String,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        inPlugin: suspend (String, String) -> List<ExtractorLink>
    ): List<ExtractorLink> {
        if (mirrors.isEmpty()) {
            Log.d(name, "$label: no link of this kind on $pageUrl")
            return emptyList()
        }
        val started = System.currentTimeMillis()
        val out: List<ExtractorLink> = coroutineScope {
            mirrors.map { mirror ->
                async {
                    var links = emptyList<ExtractorLink>()
                    try {
                        links = inPlugin(mirror, pageUrl)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(name, "$label: plugin resolver failed for $mirror: ${e.javaClass.simpleName} ${e.message}")
                    }
                    if (links.isEmpty()) {
                        Log.d(name, "$label: plugin gave nothing for $mirror, running the shared extractor")
                        links = collectExtractor(mirror, pageUrl, subtitleCallback)
                    }
                    links
                }
            }.awaitAll().flatten()
        }
        val ms = System.currentTimeMillis() - started
        if (out.isEmpty()) {
            Log.e(name, "$label: no playable link for ${mirrors.size} mirror(s) on $pageUrl ($ms ms)")
        } else {
            Log.d(name, "$label: ${out.size} link(s) ready in $ms ms")
        }
        return out
    }

    /** Collects what the shared extractor gives for one mirror, with a hard time limit. */
    private suspend fun collectExtractor(
        mirror: String,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ): List<ExtractorLink> {
        val links = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
        try {
            withTimeoutOrNull(FALLBACK_TIMEOUT_MS) {
                loadExtractor(mirror, pageUrl, subtitleCallback) { link -> links.add(link) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(name, "Mirror extractor failed for $mirror: ${e.message}")
        }
        return links.toList()
    }

    /**
     * Send: one send.now link as a list, so it joins the ordered emit.
     * A Send file page is an XFS page behind Cloudflare, and the direct file URL is usually
     * NOT in its HTML: the page has to POST a form (op=download2&id=<code>) and answers with
     * a redirect to the file host, or it prepares a download button. v16 only searched the
     * HTML for .mp4 text, so a page that loaded fine still gave no link and Send
     * disappeared. v17 does the form POST and also catches the WebView download itself.
     */
    private suspend fun resolveSendOne(sendLink: String, pageUrl: String): List<ExtractorLink> {
        Log.d(name, "Send link: $sendLink")
        val fileCode = sendLink.substringAfterLast('/').substringBefore('?')
        if (fileCode.isBlank()) {
            Log.e(name, "Send: no file code in $sendLink")
            return emptyList()
        }
        val found = LinkedHashSet<String>()
        var referer = sendLink
        var ua = sendUserAgent ?: USER_AGENT

        // 1. Plain request with the agent and cookies of an earlier WebView solve.
        plainSendPage(sendLink)?.let { page ->
            ua = page.ua
            referer = page.finalUrl
            found.addAll(sendMediaUrls(page.html, page.hits))
            Log.d(name, "Send plain: final=${page.finalUrl} chars=${page.html.length} media=${found.size} ua=$ua")
            if (found.isEmpty()) sendFormPost(fileCode, sendLink, ua)?.let { found.add(it) }
        }

        // 2. WebView: solves Cloudflare, posts the page form, catches the download URL.
        if (found.isEmpty()) {
            val page = fetchSendPage(sendLink)
            if (page == null) {
                Log.e(name, "Send failed for $sendLink: WebView gave no HTML (challenge not solved or timeout)")
            } else {
                ua = page.ua.ifBlank { ua }
                referer = page.finalUrl
                found.addAll(sendMediaUrls(page.html, page.hits))
                Log.d(
                    name,
                    "Send page: final=${page.finalUrl} chars=${page.html.length} media=${found.size} " +
                        "hits=${page.hits.size} title='${page.title}' ua=$ua"
                )
                if (found.isEmpty()) sendFormPost(fileCode, sendLink, ua)?.let { found.add(it) }
                if (found.isEmpty()) found.addAll(sendPageLinks(page.html))
            }
        }
        if (found.isEmpty()) {
            Log.e(name, "Send failed for $sendLink: no direct file URL after page, form POST and download")
            return emptyList()
        }

        val candidates = found.toList()
        val cookie = webViewCookies(sendLink)
        val headers = buildMap {
            put("User-Agent", ua)
            if (cookie.isNotBlank()) put("Cookie", cookie)
            put("Accept", "*/*")
            put("Referer", sendLink)
        }
        val ordered = candidates.sortedByDescending { isSendHost(it) }
        val probes = coroutineScope {
            ordered.map { candidate ->
                async {
                    val isVideo = !candidate.contains(".m3u8", true)
                    candidate to probeMedia(candidate, referer, isVideo, headers)
                }
            }.awaitAll()
        }
        for ((candidate, probe) in probes) {
            if (!probe.ok) Log.e(name, "Send: probe failed $candidate (${probe.reason})")
        }
        val verified = probes.filter { it.second.ok }.map { it.first }.take(3)
        // An unchecked link goes out only when it is on a Send file host: any other .mp4 on
        // the page is an ad, and an ad is the black screen to avoid.
        val chosen = verified.ifEmpty { ordered.filter { isSendHost(it) }.take(1) }
        if (verified.isEmpty()) {
            Log.e(name, "Send: no probe passed, unchecked Send-host link(s): ${chosen.size} for $referer")
        } else {
            Log.d(name, "Send verified: ${verified.size} of ${candidates.size} candidate(s), referer=$referer")
        }
        if (chosen.isEmpty()) {
            Log.e(name, "Send failed for $sendLink: candidates found but none on a Send host or verified")
            return emptyList()
        }
        return chosen.map { streamUrl ->
            newExtractorLink(
                source = name,
                name = "$name - Send",
                url = streamUrl,
                type = if (streamUrl.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = referer
                this.headers = headers
                this.quality = Qualities.Unknown.value
            }.also { Log.d(name, "Send emitted $streamUrl") }
        }
    }

    /** A plain read of a Send page with the agent and cookies of an earlier solve. */
    private suspend fun plainSendPage(url: String): EmbedPage? {
        val ua = sendUserAgent ?: return null
        val cookie = webViewCookies(url)
        if (cookie.isBlank()) return null
        return try {
            val response = withTimeoutOrNull(MIRROR_TIMEOUT_MS) {
                app.get(
                    url,
                    headers = mapOf(
                        "User-Agent" to ua,
                        "Cookie" to cookie,
                        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                    ),
                    referer = "$mainUrl/",
                    allowRedirects = true,
                    timeout = MIRROR_TIMEOUT_MS
                )
            } ?: return null
            val body = response.text
            val challenge = body.isBlank() || isChallengeHtml(body)
            if (response.code !in 200..299 || challenge) {
                Log.d(name, "Send plain: HTTP ${response.code} challenge=$challenge for $url")
                null
            } else {
                EmbedPage(body, response.url, ua)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(name, "Send plain failed for $url: ${e.javaClass.simpleName} ${e.message}")
            null
        }
    }

    /**
     * The XFS form POST. A Send page answers it with a redirect to the file host, so the
     * Location header is the direct file URL.
     */
    private suspend fun sendFormPost(fileCode: String, referer: String, ua: String): String? {
        val cookie = webViewCookies(referer)
        val headers = buildMap {
            put("User-Agent", ua)
            put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            put("Referer", referer)
            put("Origin", "https://send.now")
            if (cookie.isNotBlank()) put("Cookie", cookie)
        }
        return try {
            val response = withTimeoutOrNull(MIRROR_TIMEOUT_MS) {
                app.post(
                    "https://send.now/",
                    headers = headers,
                    data = mapOf(
                        "op" to "download2",
                        "id" to fileCode,
                        "rand" to "",
                        "referer" to "",
                        "method_free" to "",
                        "method_premium" to "",
                        "download_a" to "CONTINUE"
                    ),
                    referer = referer,
                    allowRedirects = false,
                    timeout = MIRROR_TIMEOUT_MS
                )
            }
            val location = response?.headers?.get("location")
            Log.d(name, "Send form POST -> HTTP ${response?.code ?: -1} location=$location")
            location?.trim()?.takeIf { isPlayableMedia(it) || isSendHost(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(name, "Send form POST failed: ${e.javaClass.simpleName} ${e.message}")
            null
        }
    }

    /** Ready file links in a Send page: #direct_link a, a#downloadbtn and file-host anchors. */
    private fun sendPageLinks(html: String): List<String> {
        val doc = Jsoup.parse(html)
        return doc.select(
            "#direct_link a[href], a#downloadbtn[href], a[href*=sendcdn], a[href*=datatransfer], " +
                "a[href*=filescdn], a[href*=usercdn], a[href*=download-send]"
        ).mapNotNull { el -> fixUrlNull(el.attr("href")) }
            .filter { isPlayableMedia(it) || isSendHost(it) }
            .distinct()
    }

    private fun isSendHost(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return SEND_FILE_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    /** Builds and submits the Send form inside the page, so the page session does the POST. */
    private fun sendSubmitJs(action: String, fields: Map<String, String>): String {
        val inputs = fields.entries.joinToString("") { (key, value) ->
            "var i=document.createElement('input');i.type='hidden';i.name=" + JSONObject.quote(key) +
                ";i.value=" + JSONObject.quote(value) + ";f.appendChild(i);"
        }
        return "(function(){var f=document.createElement('form');f.method='POST';f.action=" +
            JSONObject.quote(action) + ";f.style.display='none';" + inputs +
            "document.body.appendChild(f);f.submit();return 'submitted';})()"
    }

    /** Every cookie the WebView holds for the Send page and its file host. */
    private fun webViewCookies(url: String): String {
        val host = runCatching { URI(url).host }.getOrNull() ?: return ""
        val bases = listOf("https://send.now/", "https://$host/")
        return bases
            .mapNotNull { base -> runCatching { CookieManager.getInstance().getCookie(base) }.getOrNull() }
            .filter { it.isNotBlank() }
            .flatMap { it.split(";") }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString("; ")
    }

    /**
     * LuluStream, fast path: plain HTTP embed with the fixed agent. No WebView here, so it
     * never touches the shared WebView lock and never delays Send.
     */
    private suspend fun resolveLuluPlain(luluUrl: String?, pageUrl: String): List<ExtractorLink> {
        if (luluUrl == null) return emptyList()
        var page: EmbedPage? = null
        var code = -1
        var error: String? = null
        try {
            val (result, httpCode) = fetchEmbedPlain(luluUrl, pageUrl)
            page = result
            code = httpCode
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.javaClass.simpleName
            Log.e(name, "Lulu plain fetch failed: $error ${e.message}")
        }
        val streams = streamsFrom(page?.html, emptyList())
        val chars = page?.html?.length ?: 0
        Log.d(
            name,
            "Lulu plain: HTTP $code chars=$chars streams=${streams.size} " +
                "final=${page?.finalUrl ?: "-"} err=${error ?: "-"}"
        )
        if (page == null || streams.isEmpty()) {
            Log.e(name, "LuluStream plain gave no stream (${page?.finalUrl ?: luluUrl})")
            return emptyList()
        }
        return luluLinks(streams, page.finalUrl)
    }

    /**
     * LuluStream, slow path: the WebView fallback. Runs only after DoodStream, StreamTape
     * and Send are already emitted, so it never slows the source list.
     */
    private suspend fun resolveLuluWebView(luluUrl: String, pageUrl: String): List<ExtractorLink> {
        var wvPage: EmbedPage? = null
        var wvError: String? = null
        try {
            wvPage = fetchEmbedInWebView(luluUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            wvError = e.javaClass.simpleName
            Log.e(name, "Lulu WebView failed: $wvError ${e.message}")
        }
        if (wvPage == null) {
            Log.e(name, "Lulu WebView: no HTML for $luluUrl (${wvError ?: "timeout or empty"})")
            return emptyList()
        }
        val streams = streamsFrom(wvPage.html, wvPage.hits)
        Log.d(
            name,
            "Lulu WebView: final=${wvPage.finalUrl} chars=${wvPage.html.length} " +
                "streams=${streams.size} hits=${wvPage.hits.size}"
        )
        if (streams.isEmpty()) return emptyList()
        return luluLinks(streams, wvPage.finalUrl)
    }

    /**
     * Builds the LuluStream links.
     * The CDN token is bound to the *exact* user agent that fetched the embed: any other
     * agent, even a newer Chrome, gets 403 on the master playlist, the child playlist and
     * the segments. So the whole chain (embed, playlist, emitted link) uses the app's own
     * agent, USER_AGENT, which is the agent the Cloudstream player sends. v15 used a fixed
     * Chrome/120 here while the player sent Chrome/149, so playback failed with 403.
     * Live check: embed 200, master 200, child 200, segment 206 with USER_AGENT.
     */
    private suspend fun luluLinks(streams: List<String>, referer: String): List<ExtractorLink> {
        val out = mutableListOf<ExtractorLink>()
        val origin = runCatching {
            val uri = URI(referer)
            "${uri.scheme}://${uri.host}"
        }.getOrDefault("https://lulustream.com")
        val linkName = "$name - LuluStream"
        for (streamUrl in streams) {
            val isHls = streamUrl.contains(".m3u8", true)
            val headers = mapOf(
                "User-Agent" to LULU_PLAYER_UA,
                "Referer" to referer,
                "Origin" to origin,
                "Accept" to "*/*"
            )
            var added = 0
            if (isHls) {
                val variants = try {
                    withTimeoutOrNull(LULU_HELPER_TIMEOUT_MS) {
                        M3u8Helper.generateM3u8(
                            source = name,
                            streamUrl = streamUrl,
                            referer = referer,
                            headers = headers
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(name, "LuluStream: playlist read failed: ${e.message}")
                    null
                }
                variants?.forEach { variant ->
                    out.add(
                        newExtractorLink(
                            source = name,
                            name = linkName,
                            url = variant.url,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = referer
                            this.headers = headers
                            this.quality = variant.quality
                        }
                    )
                    added += 1
                }
            }
            if (added == 0) {
                // The playlist could not be read here: still show the link with the agent.
                Log.d(name, "LuluStream: emitting raw ${if (isHls) "HLS" else "mp4"} $streamUrl")
                out.add(
                    newExtractorLink(
                        source = name,
                        name = linkName,
                        url = streamUrl,
                        type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.referer = referer
                        this.headers = headers
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
        }
        Log.d(name, "LuluStream: ${out.size} link(s), ua=LULU_PLAYER_UA, referer=$referer")
        // One read with the player's own headers, so a phone log shows whether the CDN
        // accepts the link that was just emitted.
        out.firstOrNull()?.let { first ->
            try {
                val check = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                    app.get(
                        first.url,
                        headers = mapOf("User-Agent" to LULU_PLAYER_UA, "Accept" to "*/*"),
                        referer = referer,
                        timeout = PROBE_TIMEOUT_MS
                    )
                }
                Log.d(
                    name,
                    "Lulu check ${first.url} -> HTTP ${check?.code ?: -1} " +
                        "type=${check?.headers?.get("content-type")}"
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(name, "Lulu check failed for ${first.url}: ${e.javaClass.simpleName} ${e.message}")
            }
        }
        return out
    }

    /**
     * StreamTape: the page hides three elements and builds the real file link with JS
     * concatenation (decoys carry a wrong id). Every candidate is read, the one whose id
     * matches the video is kept, a short Range check picks a working one, and the link goes
     * out with &stream=1 like the shared extractor does.
     */
    private suspend fun resolveStreamTape(url: String, pageUrl: String): List<ExtractorLink> {
        val response = app.get(
            url,
            headers = mapOf(
                "User-Agent" to LULU_UA,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
            ),
            referer = pageUrl,
            allowRedirects = true,
            timeout = MIRROR_TIMEOUT_MS
        )
        val html = response.text
        val embedUrl = response.url
        val candidates = streamTapeCandidates(html, embedUrl)
        if (candidates.isEmpty()) {
            Log.e(name, "StreamTape: no get_video link on $embedUrl (${html.length} chars)")
            return emptyList()
        }
        Log.d(name, "StreamTape: ${candidates.size} candidate(s) on $embedUrl")
        // A short check chooses the real candidate; a bad one is skipped.
        val verified = coroutineScope {
            candidates.map { candidate ->
                async { candidate to probeMedia(candidate, embedUrl, isVideo = true) }
            }.awaitAll()
        }
        val chosen = verified.firstOrNull { it.second.ok }?.first ?: candidates.first()
        if (verified.none { it.second.ok }) {
            Log.e(name, "StreamTape: no candidate answered as media, emitting the id-matched one")
        }
        Log.d(name, "StreamTape link: $chosen (referer=$embedUrl)")
        return listOf(
            newExtractorLink(
                source = name,
                name = "$name - StreamTape",
                url = chosen,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = embedUrl
                this.headers = mapOf("User-Agent" to LULU_UA)
                this.quality = Qualities.Unknown.value
            }
        )
    }

    /** Direct StreamTape URLs from the hidden elements and from the JS that builds them. */
    private suspend fun streamTapeCandidates(html: String, embedUrl: String): List<String> {
        val videoId = Regex("""/v/([A-Za-z0-9]+)""").find(embedUrl)?.groupValues?.get(1)
        val document = Jsoup.parse(html)
        val candidates = LinkedHashSet<String>()

        // JS-built values first: the page overwrites the elements on load.
        val scripts = document.select("script").map { it.data().ifBlank { it.html() } }
        for (elementId in listOf("norobotlink", "botlink", "ideoooolink")) {
            for (script in scripts) {
                val pattern = Regex(
                    """getElementById\(\s*['"]""" + Regex.escape(elementId) +
                        """['"]\s*\)\s*\.innerHTML\s*=\s*(.+?);"""
                )
                val expression = pattern.find(script)?.groupValues?.get(1) ?: continue
                val value = runCatching { evalJs("var url = $expression", "url")?.toString() }.getOrNull()
                if (!value.isNullOrBlank() && value.contains("get_video", true)) candidates.add(value)
            }
        }
        // Plain element text as it came in the HTML.
        for (elementId in listOf("botlink", "norobotlink")) {
            val text = document.selectFirst("#$elementId")?.text()?.trim().orEmpty()
            if (text.contains("get_video", true)) candidates.add(text)
        }

        val links = candidates.mapNotNull { normalizeStreamTape(it) }
        if (links.isEmpty()) return emptyList()
        // The id-matched link is the real one; the others are decoys.
        return links.sortedByDescending { link ->
            videoId != null && Regex("""[?&]id=""" + Regex.escape(videoId)).containsMatchIn(link)
        }
    }

    /** "https:" prefix and &stream=1, as the player and the shared extractor need. */
    private fun normalizeStreamTape(raw: String): String? {
        var link = raw.trim()
        if (link.isEmpty()) return null
        link = when {
            link.startsWith("http") -> link
            link.startsWith("//") -> "https:$link"
            else -> "https://" + link.trimStart('/')
        }
        if (!link.contains("get_video", true)) return null
        if (!link.contains("stream=1", true)) {
            link += if (link.contains("?")) "&stream=1" else "?stream=1"
        }
        return link
    }

    /** DoodStream: /pass_md5 body is the file base; token and expiry make the full link. */
    private suspend fun resolveDood(url: String, pageUrl: String): List<ExtractorLink> {
        val embedUrl = url.replace("/d/", "/e/")
        val response = app.get(
            embedUrl,
            headers = mapOf(
                "User-Agent" to LULU_UA,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
            ),
            referer = pageUrl,
            allowRedirects = true,
            timeout = MIRROR_TIMEOUT_MS
        )
        val html = response.text
        val match = Regex("""/pass_md5/([^/]*)/([^/']*)""").find(html)
        if (match == null) {
            Log.e(name, "DoodStream: no pass_md5 on ${response.url} (${html.length} chars, captcha?)")
            return emptyList()
        }
        val host = runCatching { URI(response.url).host }.getOrNull()
        if (host.isNullOrBlank()) {
            Log.e(name, "DoodStream: no host for ${response.url}")
            return emptyList()
        }
        val token = match.groupValues[2]
        val base = app.get(
            "https://$host${match.value}",
            headers = mapOf("User-Agent" to LULU_UA),
            referer = response.url,
            timeout = MIRROR_TIMEOUT_MS
        ).text.trim()
        if (!base.startsWith("http")) {
            Log.e(name, "DoodStream: pass_md5 gave no file URL for ${response.url}")
            return emptyList()
        }
        // The file path is the base plus ten random characters, then the token, exactly as
        // the shared extractor builds it. v16 added "?token=..&expiry=.." without the ten
        // characters, so the CDN answered with an error/ad clip instead of the film.
        val direct = base + doodRandom() + "?token=" + token
        val referer = "https://$host/"
        val headers = mapOf("User-Agent" to LULU_UA)
        val probe = probeMedia(direct, referer, isVideo = true, baseHeaders = headers)
        Log.d(name, "DoodStream link: $direct (probe=${probe.reason}, referer=$referer)")
        if (!probe.ok) {
            // A link that is not video bytes is an ad or an error page: let the shared
            // extractor try, and never show this one.
            Log.e(name, "DoodStream: link did not answer as video (${probe.reason}), shared extractor may retry")
            return emptyList()
        }
        return listOf(
            newExtractorLink(
                source = name,
                name = "$name - DoodStream",
                url = direct,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = referer
                this.headers = headers
                this.quality = Qualities.Unknown.value
            }
        )
    }

    /** Ten random letters and digits, the part DoodStream needs in the file path. */
    private fun doodRandom(): String = buildString {
        repeat(10) { append(DOOD_ALPHABET.random()) }
    }

    private fun isDoodUrl(url: String): Boolean =
        url.contains("doodstream.", true) || url.contains("dood.", true)

    /** One page as opened in the WebView: HTML, final URL, agent, media hits and title. */
    private data class EmbedPage(
        val html: String,
        val finalUrl: String,
        val ua: String,
        val hits: List<String> = emptyList(),
        val title: String = ""
    )

    /** Stream candidates: unpacked from the HTML plus every .m3u8 URL the WebView asked for. */
    private fun streamsFrom(html: String?, hits: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        if (!html.isNullOrBlank()) out.addAll(HdPornFull1Extractor.extractStreams(html))
        for (hit in hits) {
            if (hit.isNotBlank() && hit.contains(".m3u8", true)) out.add(hit)
        }
        return out.toList()
    }

    /** One media check result. */
    private data class Probe(val ok: Boolean, val reason: String)

    /**
     * Checks one media URL with the same default agent and referer the player will use,
     * no cookies. Video gets a short Range request, so only the first bytes are read.
     */
    private suspend fun probeMedia(
        url: String,
        referer: String,
        isVideo: Boolean,
        baseHeaders: Map<String, String> = emptyMap()
    ): Probe {
        val headers = baseHeaders.toMutableMap()
        headers["Accept"] = "*/*"
        if (isVideo) headers["Range"] = "bytes=0-1023"
        return try {
            val response = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                app.get(
                    url,
                    headers = headers,
                    referer = referer,
                    allowRedirects = true,
                    verify = false,
                    timeout = PROBE_TIMEOUT_MS
                )
            } ?: return Probe(false, "timeout")
            val code = response.code
            val type = response.headers["content-type"].orEmpty().lowercase()
            val bytes = runCatching {
                response.body.byteStream().use { stream ->
                    val buf = ByteArray(64)
                    val n = stream.read(buf)
                    if (n <= 0) ByteArray(0) else buf.copyOf(n)
                }
            }.getOrDefault(ByteArray(0))
            val head = String(bytes, Charsets.ISO_8859_1)
            val ok = code in 200..299 &&
                !type.contains("text/html") &&
                if (isVideo) {
                    head.contains("ftyp") || (type.contains("video/") && bytes.isNotEmpty())
                } else {
                    head.contains("#EXTM3U")
                }
            Log.d(name, "Probe $url -> HTTP $code, type='$type', ${bytes.size}B, ok=$ok")
            if (ok) {
                Probe(true, "ok")
            } else {
                Probe(false, "badHttp:$code" + if (type.contains("text/html")) "(html)" else "")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(name, "Probe failed for $url: ${e.javaClass.simpleName} ${e.message}")
            Probe(false, "err:" + e.javaClass.simpleName)
        }
    }

    /**
     * Opens the LuluStream embed in the WebView with the default agent, attached to the
     * Activity, one solve at a time. Used only when the plain fetch gives nothing.
     */
    private suspend fun fetchEmbedInWebView(url: String): EmbedPage? {
        val acquired = withTimeoutOrNull(WEBVIEW_LOCK_WAIT_MS) {
            solveMutex.lock()
            true
        } ?: false
        if (!acquired) {
            Log.e(name, "Lulu WebView: solve mutex busy for $url")
            return null
        }
        return try {
            val activity = topActivity()
            val context = activity ?: appContext()
            if (context == null) {
                Log.e(name, "Lulu WebView: no context available")
                null
            } else {
                openPageInWebView(
                    context = context,
                    activity = activity,
                    url = url,
                    timeoutMs = EMBED_WEBVIEW_TIMEOUT_MS,
                    visibleAfterMs = EMBED_WEBVIEW_TIMEOUT_MS,
                    settleMs = EMBED_JS_DELAY_MS,
                    allowedHosts = LULU_HOSTS,
                    logLabel = "Lulu",
                    // The token is bound to the agent that loads the embed, so this must be
                    // the same agent the player sends.
                    userAgentOverride = LULU_PLAYER_UA
                )
            }
        } finally {
            solveMutex.unlock()
        }
    }

    /**
     * Opens a send.now file link in the WebView. The page is behind a Cloudflare
     * challenge; after the challenge passes the HTML holds the direct video URL.
     */
    private suspend fun fetchSendPage(url: String): EmbedPage? {
        val acquired = withTimeoutOrNull(WEBVIEW_LOCK_WAIT_MS) {
            solveMutex.lock()
            true
        } ?: false
        if (!acquired) {
            Log.e(name, "Send WebView: solve mutex busy for $url")
            return null
        }
        return try {
            val activity = topActivity()
            val context = activity ?: appContext()
            if (context == null) {
                Log.e(name, "Send WebView: no context available")
                null
            } else {
                openPageInWebView(
                    context = context,
                    activity = activity,
                    url = url,
                    timeoutMs = SEND_WEBVIEW_TIMEOUT_MS,
                    visibleAfterMs = SEND_VISIBLE_AFTER_MS,
                    settleMs = SEND_JS_DELAY_MS,
                    allowedHosts = SEND_HOSTS,
                    logLabel = "Send",
                    harvestJs = SEND_HARVEST_JS
                )?.also { page -> if (page.ua.isNotBlank()) sendUserAgent = page.ua }
            }
        } finally {
            solveMutex.unlock()
        }
    }

    /**
     * Loads [url] in a WebView with the native user agent, attached 1x1 and nearly
     * invisible. Polls the page until it is not a Cloudflare challenge, records every
     * media request, and shows the view after [visibleAfterMs] so the user can tap a
     * Turnstile checkbox. Hard limit [timeoutMs].
     */
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun openPageInWebView(
        context: Context,
        activity: Activity?,
        url: String,
        timeoutMs: Long,
        visibleAfterMs: Long,
        settleMs: Long,
        allowedHosts: List<String>,
        logLabel: String,
        userAgentOverride: String? = null,
        harvestJs: String? = null
    ): EmbedPage? = withTimeoutOrNull(timeoutMs + HARVEST_EXTRA_MS + 3000L) {
        suspendCancellableCoroutine { cont ->
            Handler(Looper.getMainLooper()).post {
                val main = Handler(Looper.getMainLooper())
                val done = AtomicBoolean(false)
                var viewRef: WebView? = null
                var dialogRef: Dialog? = null
                var destroyed = false
                var poll: Runnable? = null
                val hits = java.util.Collections.synchronizedList(mutableListOf<String>())
                val start = System.currentTimeMillis()
                var madeVisible = false
                var lastTapAt = visibleAfterMs
                var tvTaps = 0
                var blankSince = 0L
                // A page with a harvest can post a form, and that costs extra time.

                val limitMs = timeoutMs + if (harvestJs != null) HARVEST_EXTRA_MS else 0L
                var harvests = 0
                var lastHtml = ""
                var lastTitle = ""

                fun destroyView() {
                    if (destroyed) return
                    destroyed = true
                    poll?.let { main.removeCallbacks(it) }
                    val popup = dialogRef
                    dialogRef = null
                    if (popup != null) {
                        Log.d(name, "$logLabel challenge popup closed")
                        runCatching { popup.dismiss() }
                    }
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

                val problem = webViewProblem(context)
                if (problem != null) {
                    Log.e(name, "$logLabel TV WebView not usable: $problem")
                    if (!tvWebViewBroken) {
                        tvWebViewBroken = true
                        reportTvMessage(activity, "TV WebView not usable", tvWebViewMessage(problem))
                    }
                    finish(null)
                    return@post
                }
                val view = try {
                    if (activity != null) WebView(activity) else WebView(context.applicationContext)
                } catch (e: Exception) {
                    Log.e(name, "$logLabel TV WebView could not be created: ${e.message}")
                    if (!tvWebViewBroken) {
                        tvWebViewBroken = true
                        reportTvMessage(activity, "TV WebView not usable", tvWebViewMessage("missing"))
                    }
                    finish(null)
                    return@post
                }
                viewRef = view
                // LuluStream needs the player agent; Send and site pages use the TV agent.
                prepareTvWebView(view, userAgentOverride?.takeIf { it.isNotBlank() } ?: TV_WEBVIEW_UA)
                runCatching { CookieManager.getInstance().setAcceptCookie(true) }
                runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(view, true) }
                // A Send file link starts a download. The URL in it is the direct file.
                view.setDownloadListener { dlUrl, _, _, _, _ ->
                    if (dlUrl.isNullOrBlank() || done.get()) return@setDownloadListener
                    if (!hits.contains(dlUrl)) hits.add(dlUrl)
                    Log.d(name, "$logLabel WebView download $dlUrl")
                    main.post {
                        finish(
                            EmbedPage(
                                lastHtml,
                                url,
                                runCatching { view.settings.userAgentString }.getOrNull().orEmpty(),
                                hits.toList(),
                                lastTitle
                            )
                        )
                    }
                }

                if (activity != null) {
                    try {
                        val parent = (activity.window?.decorView as? ViewGroup)
                            ?: activity.findViewById<ViewGroup>(android.R.id.content)
                        if (parent != null) {
                            view.alpha = 0.01f
                            parent.addView(view, ViewGroup.LayoutParams(1, 1))
                            Log.d(name, "$logLabel WebView attached")
                        } else {
                            Log.e(name, "$logLabel WebView: no parent view")
                        }
                    } catch (e: Exception) {
                        Log.e(name, "$logLabel WebView attach failed: ${e.message}")
                    }
                } else {
                    Log.e(name, "$logLabel WebView: no activity, detached")
                }

                fun showView() {
                    if (madeVisible) return
                    madeVisible = true
                    Log.d(name, "$logLabel WebView made visible for the challenge: $url")
                    runCatching { view.evaluateJavascript(VIEWPORT_JS, null) }
                    // Prefer a readable popup card over the app. Fall back to the old
                    // attached view when the popup cannot be created.
                    val popup = try {
                        if (activity != null) {
                            showChallengeDialog(activity, view) {
                                Log.d(name, "$logLabel challenge popup closed by user")
                                finish(null)
                            }
                        } else {
                            null
                        }
                    } catch (e: Exception) {
                        Log.e(name, "$logLabel challenge popup failed: ${e.message}")
                        null
                    }
                    if (popup != null) {
                        dialogRef = popup
                        Log.d(name, "$logLabel challenge popup shown for $url")
                        return
                    }
                    val parent = view.parent as? ViewGroup ?: return
                    runCatching {
                        val height = (view.resources.displayMetrics.heightPixels * 0.7f).toInt()
                        val params = view.layoutParams ?: ViewGroup.LayoutParams(1, 1)
                        params.width = ViewGroup.LayoutParams.MATCH_PARENT
                        params.height = height
                        parent.updateViewLayout(view, params)
                        view.alpha = 1f
                        view.bringToFront()
                    }
                }

                poll = Runnable {
                    if (done.get() || !cont.isActive) return@Runnable
                    runCatching { view.evaluateJavascript(VIEWPORT_JS, null) }
                    val elapsed = System.currentTimeMillis() - start
                    if (elapsed >= visibleAfterMs) showView()
                    if (madeVisible && tvTaps < MAX_TV_TAPS && elapsed - lastTapAt >= TV_TAP_EVERY_MS) {
                        lastTapAt = elapsed
                        tvTaps += 1
                        clickChallengeBox(view, "auto$tvTaps")
                    }
                    view.evaluateJavascript(PAGE_CHECK_JS) { raw ->
                        if (done.get() || !cont.isActive) return@evaluateJavascript
                        val inner = runCatching { JSONObject("{\"v\":$raw}").getString("v") }.getOrNull()
                        val obj = inner?.let { runCatching { JSONObject(it) }.getOrNull() }
                        val html = obj?.optString("h")?.takeIf { it.isNotEmpty() }
                        val pageTitle = obj?.optString("t").orEmpty()
                        val state = obj?.optString("r").orEmpty()
                        val finalUrl = obj?.optString("u")?.takeIf { it.startsWith("http") } ?: url
                        val ua = runCatching { view.settings.userAgentString }.getOrNull().orEmpty()
                        val challenge = html == null || isChallengeHtml(html)
                        val usedMs = System.currentTimeMillis() - start
                        val ready = state == "ready" && !challenge
                        if (usedMs >= TV_BLANK_CHECK_FROM_MS) {
                            if (html == null || html.length < 200) {
                                if (blankSince == 0L) blankSince = usedMs
                                if (usedMs - blankSince >= TV_BLANK_FAIL_MS) {
                                    Log.e(name, "$logLabel TV WebView stays blank for $url after $usedMs ms")
                                    if (!tvWebViewBroken) {
                                        tvWebViewBroken = true
                                        reportTvMessage(activity, "TV WebView cannot open the page", tvWebViewMessage("blank"))
                                    }
                                    finish(null)
                                    return@evaluateJavascript
                                }
                            } else {
                                blankSince = 0L
                            }
                        }
                        Log.d(
                            name,
                            "$logLabel WebView $finalUrl -> ${html?.length ?: 0} chars after $usedMs ms, " +
                                "title='$pageTitle', state=$state, challenge=$challenge, " +
                                "media=${hits.size}, ready=$ready, ua=$ua"
                        )
                        if (html != null) {
                            lastHtml = html
                            lastTitle = pageTitle
                        }
                        val page = html?.let { EmbedPage(it, finalUrl, ua, hits.toList(), pageTitle) }
                        if (ready && harvestJs != null && html != null && harvests < MAX_HARVESTS) {
                            harvests += 1
                            // Read the ready page: its file links and its form.
                            view.evaluateJavascript(harvestJs) { harvestRaw ->
                                if (done.get() || !cont.isActive) return@evaluateJavascript
                                val harvested = runCatching {
                                    val inner = JSONObject("{\"v\":$harvestRaw}").getString("v")
                                    JSONObject(inner)
                                }.getOrNull()
                                val media: JSONArray? = harvested?.optJSONArray("media")
                                var mediaCount = 0
                                if (media != null) {
                                    for (i in 0 until media.length()) {
                                        val u = media.optString(i)
                                        if (u.isBlank() || !isPlayableMedia(u)) continue
                                        mediaCount += 1
                                        if (!hits.contains(u)) {
                                            hits.add(u)
                                            Log.d(name, "$logLabel harvest media $u")
                                        }
                                    }
                                }
                                val submit = harvested?.optJSONObject("submit")
                                if (mediaCount > 0) {
                                    Log.d(name, "$logLabel harvest found $mediaCount file link(s)")
                                    finish(page)
                                } else if (submit != null) {
                                    val action = submit.optString("action").ifBlank { finalUrl }
                                    val fields = submit.optJSONObject("fields")
                                    val map = LinkedHashMap<String, String>()
                                    fields?.keys()?.forEach { key -> map[key] = fields.optString(key) }
                                    Log.d(name, "$logLabel posts its form to $action with ${map.keys}")
                                    view.evaluateJavascript(sendSubmitJs(action, map), null)
                                    poll?.let { main.postDelayed(it, POLL_MS) }
                                } else {
                                    Log.d(name, "$logLabel harvest: no file link and no form")
                                    finish(page)
                                }
                            }
                        } else if (ready || usedMs >= limitMs) {
                            if (!ready) {
                                Log.e(
                                    name,
                                    "$logLabel WebView timeout after $usedMs ms for $url " +
                                        "(state=$state, challenge=$challenge, chars=${html?.length ?: 0})"
                                )
                            }
                            finish(page)
                        } else {
                            poll?.let { main.postDelayed(it, POLL_MS) }
                        }
                    }
                }

                view.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val u = request?.url?.toString()
                        if (u != null && isInterestingMedia(u) && !hits.contains(u)) {
                            hits.add(u)
                            Log.d(name, "$logLabel WebView requested $u")
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView,
                        request: WebResourceRequest?
                    ): Boolean {
                        val u = request?.url?.toString() ?: return false
                        if (harvestJs != null && isPlayableMedia(u)) {
                            // The file host answered the form: keep the URL and stop here.
                            if (!hits.contains(u)) hits.add(u)
                            Log.d(name, "$logLabel WebView reached file $u")
                            main.post {
                                finish(
                                    EmbedPage(
                                        lastHtml,
                                        u,
                                        runCatching { view.settings.userAgentString }.getOrNull().orEmpty(),
                                        hits.toList(),
                                        lastTitle
                                    )
                                )
                            }
                            return true
                        }
                        if (isAllowedHost(u, allowedHosts)) return false
                        Log.d(name, "$logLabel WebView blocked navigation to $u")
                        return true
                    }

                    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
                    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                        if (url == null) return false
                        if (isAllowedHost(url, allowedHosts)) return false
                        Log.d(name, "$logLabel WebView blocked navigation to $url")
                        return true
                    }

                    override fun onPageFinished(view: WebView, pageUrl: String?) {
                        if (done.get()) return
                        Log.d(name, "$logLabel WebView finished $pageUrl, wait $settleMs ms")
                        main.removeCallbacks(poll)
                        main.postDelayed(poll, settleMs)
                    }

                    override fun onReceivedError(
                        view: WebView,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (request?.isForMainFrame != true) return
                        Log.e(name, "$logLabel WebView error ${error?.errorCode}: ${error?.description} for $url")
                    }

                    override fun onReceivedHttpError(
                        view: WebView,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?
                    ) {
                        if (request?.isForMainFrame != true) return
                        Log.e(name, "$logLabel WebView HTTP ${errorResponse?.statusCode} for ${request.url}")
                    }
                }

                view.loadUrl(url)
                main.postDelayed(poll, settleMs + 1500L)
                main.postDelayed({
                    if (!done.get()) {
                        Log.e(name, "$logLabel WebView hard timeout after $limitMs ms for $url")
                    }
                    finish(null)
                }, limitMs)

                cont.invokeOnCancellation {
                    main.post {
                        done.set(true)
                        destroyView()
                    }
                }
            }
        }
    }

    /**
     * Opens the LuluStream embed with a plain HTTP call that sends one fixed user agent on
     * the whole redirect chain. Returns the page (or null for a challenge/empty body) and
     * the HTTP code.
     */
    private suspend fun fetchEmbedPlain(url: String, referer: String): Pair<EmbedPage?, Int> {
        // LULU_PLAYER_UA (the app's own USER_AGENT) is sent here, in the WebView fallback
        // and in the emitted link. The m3u8 token is bound to the exact agent that fetched
        // the embed, and the player sends this same agent, so the two always match.
        val response = withTimeoutOrNull(EMBED_PLAIN_TIMEOUT_MS) {
            app.get(
                url,
                headers = mapOf(
                    "User-Agent" to LULU_PLAYER_UA,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Accept-Language" to "en-US,en;q=0.9"
                ),
                referer = referer,
                allowRedirects = true,
                timeout = EMBED_PLAIN_TIMEOUT_MS
            )
        }
        if (response == null) {
            Log.e(name, "Lulu plain: timeout for $url")
            return null to -1
        }
        val finalUrl = response.url
        val body = response.text
        val code = response.code
        val challenge = body.isNullOrBlank() || isChallengeHtml(body)
        Log.d(
            name,
            "Lulu plain $url -> HTTP $code, final $finalUrl (${body.length} chars, challenge=$challenge)"
        )
        val page = if (code in 200..299 && !challenge) {
            EmbedPage(body, finalUrl, LULU_PLAYER_UA)
        } else {
            null
        }
        return page to code
    }

    /** Direct media URLs from the Send page DOM and from the requests the WebView made. */
    private fun sendMediaUrls(html: String?, hits: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        for (hit in hits) if (isPlayableMedia(hit)) out.add(hit)
        if (!html.isNullOrBlank()) {
            val doc = Jsoup.parse(html)
            for (el in doc.select("video[src], video source[src], source[src]")) {
                val src = el.attr("src").trim()
                if (isPlayableMedia(src)) out.add(src)
            }
            MEDIA_URL_REGEX.findAll(html).forEach { match ->
                val u = match.value.replace("\\/", "/").replace("&amp;", "&").trim()
                if (isPlayableMedia(u)) out.add(u)
            }
        }
        return out.toList()
    }

    /**
     * A direct Send media URL. Must parse as a real URL on a Send file host, so glued
     * text such as the page's "data-forum" tag (URL + title + .mp4) is never accepted.
     */
    private fun isPlayableMedia(url: String): Boolean {
        val clean = url.trim()
        if (!clean.startsWith("http://") && !clean.startsWith("https://")) return false
        if (clean.any { it.isWhitespace() || it == ']' || it == '[' || it == '<' || it == '>' || it == '"' || it == '\'' || it == '\\' }) return false
        val uri = runCatching { URI(clean) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path?.lowercase().orEmpty()
        if (IMAGE_OR_TEXT_REGEX.containsMatchIn(path)) return false
        // Any host with a real media extension counts: Send moved its files to new CDNs
        // several times, and a fixed host list made the whole source disappear.
        if (path.endsWith(".mp4") || path.endsWith(".m3u8") || path.endsWith(".mkv")) return true
        // A file host link without an extension (Send and LuluStream style /dl/ links).
        return MEDIA_HOSTS.any { host == it || host.endsWith(".$it") } &&
            (path.contains("/d/") || path.contains("/dl/") || path.contains("/download"))
    }

    /** A request worth recording while a WebView page loads. */
    private fun isInterestingMedia(url: String): Boolean {
        val u = url.lowercase()
        if (u.contains(".m3u8")) return true
        if (u.contains(".mp4") || u.contains(".mkv")) return true
        if (u.contains("datatransfer.to/") || u.contains("sendcdn.com/")) {
            return !IMAGE_OR_TEXT_REGEX.containsMatchIn(u)
        }
        return false
    }

    private fun isAllowedHost(url: String, allowedHosts: List<String>): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return allowedHosts.any { host == it || host.endsWith(".$it") }
    }

    /** Canonical LuluStream embed URL from an iframe or a mirror link. */
    private fun luluEmbedUrl(url: String): String? {
        val clean = fixUrlNull(url) ?: return null
        val id = HdPornFull1Extractor.embedId(clean)
            ?: Regex("""lulustream\.com/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
                .find(clean)?.groupValues?.get(1)
            ?: return clean.takeIf { it.contains("lulustream.", true) }
        return "https://lulustream.com/e/$id"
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
        // load() and loadLinks() ask for the same page. Keep the HTML for a short time, so
        // the second request costs no network round trip and no Cloudflare challenge.
        val cached = synchronized(pageCache) { pageCache[url] }
        if (cached != null && System.currentTimeMillis() - cached.first < PAGE_CACHE_MS) {
            Log.d(name, "Page cache hit for $url")
            return Jsoup.parse(cached.second, url)
        }
        val html = fetchHtml(url) ?: return null
        synchronized(pageCache) {
            if (pageCache.size > 12) pageCache.clear()
            pageCache[url] = System.currentTimeMillis() to html
        }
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

    /**
     * TV popup: a big dark card over the app with a large page, a remote hint and a Close
     * button. A TV remote has no touch, so OK on the remote presses the Cloudflare checkbox
     * for the user. A mouse or air mouse still works on the page as usual.
     * [onClose] runs when the user dismisses the popup.
     */
    private fun showChallengeDialog(activity: Activity, web: WebView, onClose: () -> Unit): Dialog? {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val dialog = Dialog(activity)
        val card = LinearLayout(activity)
        card.orientation = LinearLayout.VERTICAL
        card.setPadding(dp(20), dp(16), dp(20), dp(16))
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
        val metrics = activity.resources.displayMetrics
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
            Log.d(name, "TV device check: uiMode=$uiMode touch=$touch")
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
        Log.d(name, "TV WebView ready: ua=${userAgent ?: nativeUa} (native=$nativeUa)")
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
                Log.d(name, "TV tap skipped ($source): no checkbox or turnstile frame on the page")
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
            Log.d(name, "TV tap on challenge box at ${vx.toInt()},${vy.toInt()} ($source, ${obj.optString("src")})")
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
        if (pkg != null) Log.d(name, "TV WebView package: ${pkg.packageName} version=$version")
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

    /** Shows one clear message on the TV when the WebView cannot do the Cloudflare check. */
    private fun reportTvMessage(activity: Activity?, title: String, body: String) {
        Log.d(name, "TV message: $title - $body")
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
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("$mainUrl/?filter=latest"))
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
        if (tvWebViewBroken) {
            Log.e(name, "TV WebView is broken, skip WebView for $url")
            dbg("wv=tvBroken")
            lastWebViewLine = "TV WebView not working; update Android System WebView"
            return null
        }
        if (System.currentTimeMillis() < webViewBlockedUntil) {
            Log.e(name, "WebView skipped after recent failure: $url")
            dbg("wv=backoff")
            lastWebViewLine = "backoff (recent failure)"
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
        val problem = webViewProblem(context)
        if (problem != null) {
            tvWebViewBroken = true
            Log.e(name, "TV WebView not usable: $problem")
            dbg("wv=$problem")
            lastWebViewLine = "TV WebView not usable ($problem)"
            reportTvMessage(activity, "Cloudflare check cannot open on TV", tvWebViewMessage(problem))
            return null
        }
        val html = renderWithWebView(context, activity, url, readyJs)
        if (html.isNullOrBlank() || isChallengeHtml(html)) {
            webViewFailures += 1
            // TV: one failed load is enough. Do not hold the app for 120 s.
            webViewBlockedUntil = System.currentTimeMillis() + BLOCK_AFTER_FAILURE_MS
            Log.e(name, "WebView failed for $url, next WebView try in ${BLOCK_AFTER_FAILURE_MS / 1000}s")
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
                var dialogRef: Dialog? = null
                var destroyed = false

                fun destroyView() {
                    if (destroyed) return
                    destroyed = true
                    val popup = dialogRef
                    dialogRef = null
                    if (popup != null) {
                        Log.d(name, "challenge popup closed")
                        runCatching { popup.dismiss() }
                    }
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
                    Log.e(name, "TV WebView could not be created: ${e.message}")
                    dbg("wv=noCreate")
                    tvWebViewBroken = true
                    reportTvMessage(activity, "TV WebView not usable", tvWebViewMessage("missing"))
                    finish(null)
                    return@post
                }
                viewRef = view
                // TV setup: software layer, DOM storage, TV user agent and a wide viewport.
                // The TV agent is reused in every later plain request with its cookie.
                prepareTvWebView(view, TV_WEBVIEW_UA)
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
                var lastTapAt = VISIBLE_AFTER_MS
                var tvTaps = 0
                var blankSince = 0L
                lateinit var poll: Runnable

                // The user can tap a Turnstile checkbox only on a visible page.
                fun showView() {
                    if (madeVisible) return
                    madeVisible = true
                    dbg("visible")
                    Log.d(name, "WebView made visible for the challenge: $url")
                    runCatching { view.evaluateJavascript(VIEWPORT_JS, null) }
                    // Prefer a readable popup card over the app. Fall back to the old
                    // attached view when the popup cannot be created.
                    val popup = try {
                        if (activity != null) {
                            showChallengeDialog(activity, view) {
                                Log.d(name, "challenge popup closed by user")
                                finish(null)
                            }
                        } else {
                            null
                        }
                    } catch (e: Exception) {
                        Log.e(name, "challenge popup failed: ${e.message}")
                        null
                    }
                    if (popup != null) {
                        dialogRef = popup
                        Log.d(name, "challenge popup shown for $url")
                        return
                    }
                    val parent = view.parent as? ViewGroup ?: return
                    runCatching {
                        val height = (view.resources.displayMetrics.heightPixels * 0.7f).toInt()
                        val params = view.layoutParams ?: ViewGroup.LayoutParams(1, 1)
                        params.width = ViewGroup.LayoutParams.MATCH_PARENT
                        params.height = height
                        parent.updateViewLayout(view, params)
                        view.alpha = 1f
                        view.bringToFront()
                    }
                }

                poll = Runnable {
                    if (done.get() || !cont.isActive) return@Runnable
                    runCatching { view.evaluateJavascript(VIEWPORT_JS, null) }
                    view.evaluateJavascript(readyJs) { state ->
                        if (done.get() || !cont.isActive) return@evaluateJavascript
                        val elapsed = System.currentTimeMillis() - start
                        val ready = state?.contains("ready") == true
                        if (!ready && elapsed >= VISIBLE_AFTER_MS) showView()
                        if (!ready && madeVisible && tvTaps < MAX_TV_TAPS && elapsed - lastTapAt >= TV_TAP_EVERY_MS) {
                            lastTapAt = elapsed
                            tvTaps += 1
                            clickChallengeBox(view, "auto$tvTaps")
                        }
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
                                        Log.e(name, "TV WebView stays blank for $url after $used ms")
                                        dbg("wv=blank")
                                        tvWebViewBroken = true
                                        reportTvMessage(activity, "TV WebView cannot open the page", tvWebViewMessage("blank"))
                                        finish(null)
                                    }
                                } else {
                                    blankSince = 0L
                                }
                            }
                        }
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
        /** Only this section gets the DEBUG card when it has no cards. */
        const val FIRST_SECTION = "Latest Videos"

        const val DIRECT_TIMEOUT_MS = 9_000L
        /**
         * TV limits. Cloudstream stops a page request at 120 s, so one WebView try must
         * finish well under that. A missing, old or blank WebView fails in a few seconds.
         */
        const val RENDER_TIMEOUT_MS = 35_000L
        const val SOLVE_WAIT_MS = 60_000L
        /** After this, the TV popup shows so the user can press OK on the remote. */
        const val VISIBLE_AFTER_MS = 6_000L
        const val WEBVIEW_RETRY_MS = 3_000L
        const val BLOCK_AFTER_FAILURE_MS = 60_000L
        const val POLL_MS = 1_200L
        const val MAX_WEBVIEW_LOADS = 1
        /** A WebView that stays blank for this long is a broken WebView. */
        const val TV_BLANK_CHECK_FROM_MS = 10_000L
        const val TV_BLANK_FAIL_MS = 6_000L
        /** Clear modern agent for the TV WebView: old TV WebView agents fail Cloudflare. */
        const val TV_WEBVIEW_UA =
            "Mozilla/5.0 (Linux; Android 12; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        /** TV remote OK and auto-tap on the Cloudflare checkbox. */
        const val TV_TAP_EVERY_MS = 2_500L
        const val MAX_TV_TAPS = 6

        /** Wait for the shared WebView lock before giving up on an embed. */
        const val WEBVIEW_LOCK_WAIT_MS = 20_000L
        /** Wait after onPageFinished before the embed HTML is read. */
        const val EMBED_JS_DELAY_MS = 2_500L
        const val EMBED_WEBVIEW_TIMEOUT_MS = 12_000L
        const val EMBED_PLAIN_TIMEOUT_MS = 6_000L
        /** One StreamTape or DoodStream embed request. */
        const val MIRROR_TIMEOUT_MS = 10_000L
        /** Max wait for the shared extractor on one mirror. */
        const val FALLBACK_TIMEOUT_MS = 12_000L
        /** Max wait while M3u8Helper reads the LuluStream master playlist. */
        const val LULU_HELPER_TIMEOUT_MS = 12_000L
        /** How long one fetched page HTML is kept for loadLinks. */
        const val PAGE_CACHE_MS = 180_000L

        /** Page HTML by URL, shared by load() and loadLinks(). */
        private val pageCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String>>()

        /**
         * Desktop agent for the StreamTape and DoodStream mirrors (unchanged since v15).
         */
        const val LULU_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        /**
         * The agent the Cloudstream player sends: the app's own constant. The LuluStream CDN
         * token is bound to the agent that fetched the embed, so every LuluStream request
         * here uses this value and the player then matches it without any header magic.
         */
        val LULU_PLAYER_UA = USER_AGENT
        /** Short check for one Send media URL. */
        const val PROBE_TIMEOUT_MS = 6_000L
        /** Send: the Cloudflare challenge can need a tap on the visible checkbox. */
        const val SEND_JS_DELAY_MS = 2_000L
        const val SEND_WEBVIEW_TIMEOUT_MS = 22_000L
        const val SEND_VISIBLE_AFTER_MS = 8_000L

        /** Hosts the embed WebView may navigate to; anything else is an ad. */
        val LULU_HOSTS = listOf(
            "lulustream.com", "lplaygo.com", "luplaylu.com", "luluvid.com", "luluvdo.com", "lulupvp.com",
            "cloudflare.com"
        )
        val SEND_HOSTS = listOf(
            "send.now", "sendcm.com", "datatransfer.to", "sendcdn.com", "filescdn.com",
            "filescdn.net", "download-send.com", "usercdn.com", "cloudflare.com"
        )

        /** Hosts Send uses for direct files; other .mp4 links on the page are ads or text. */
        val MEDIA_HOSTS = listOf(
            "datatransfer.to", "sendcdn.com", "filescdn.com", "filescdn.net", "download-send.com",
            "usercdn.com"
        )

        /** Send file hosts only: an unchecked link from here is still a file, not an ad. */
        val SEND_FILE_HOSTS = listOf(
            "datatransfer.to", "sendcdn.com", "filescdn.com", "filescdn.net", "download-send.com",
            "usercdn.com", "send.now"
        )

        /** Extra time for the Send page form post and the redirect after it. */
        const val HARVEST_EXTRA_MS = 15_000L
        /** Max page reads with the harvest script before the WebView gives up. */
        const val MAX_HARVESTS = 2

        /** DoodStream file path alphabet. */
        const val DOOD_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

        /** Agent of the last Send page that loaded, so a plain retry matches it. */
        @Volatile var sendUserAgent: String? = null

        /**
         * Runs in a ready Send page: returns its file links, or the form to post.
         * {"media":[..],"submit":{"action":..,"fields":{..}}}
         */
        val SEND_HARVEST_JS = """(function(){
function abs(h){try{return new URL(h,location.href).href}catch(e){return ''}}
function isFile(h){return /\.(mp4|mkv|m3u8)(\?|$)/i.test(h)||/sendcdn|datatransfer|filescdn|download-send|usercdn/i.test(h)}
var out={media:[],submit:null,title:document.title||'',url:location.href};
var seen={};
Array.prototype.forEach.call(document.querySelectorAll('a[href]'),function(a){
var h=abs(a.getAttribute('href'));if(h&&isFile(h)&&!seen[h]){seen[h]=1;out.media.push(h)}});
if(!out.media.length){
var code=location.pathname.split('/').filter(Boolean).pop()||'';
var cont=document.querySelector('input[name=download_a]');
var form=null;
Array.prototype.forEach.call(document.querySelectorAll('form'),function(f){if(!form&&f.querySelector('input[name=id]'))form=f});
var action=form?abs(form.getAttribute('action')):'';
var fields={};
if(cont){fields={'download_a':(cont.getAttribute('value')||'CONTINUE')};action=action||location.href}
else if(form){Array.prototype.forEach.call(form.querySelectorAll('input[name]'),function(i){fields[i.getAttribute('name')]=i.getAttribute('value')||''});
if(!fields['op'])fields['op']='download2';if(!fields['id'])fields['id']=code;
if(!fields['rand'])fields['rand']='';if(!fields['referer'])fields['referer']='';}
if(action&&Object.keys(fields).length){out.submit={action:action,fields:fields}}
}
return JSON.stringify(out);})()"""

        /** Finds the Cloudflare checkbox (or the Turnstile frame) and returns its center. */
        val CHALLENGE_RECT_JS = """(function(){try{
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
        val VIEWPORT_JS = """(function(){try{
var m=document.querySelector('meta[name=viewport]');
if(!m){m=document.createElement('meta');m.setAttribute('name','viewport');document.head.appendChild(m);}
if(!/width\s*=\s*device-width/i.test(m.getAttribute('content')||'')){
m.setAttribute('content','width=device-width, initial-scale=1');}
}catch(e){}})()"""

        /** One page read: JSON with ready/wait, title, URL and HTML. */
        val PAGE_CHECK_JS = """(function(){
var html=document.documentElement?document.documentElement.outerHTML:'';
var t=document.title||'';
var low=html.slice(0,4000).toLowerCase();
var wait=(t.toLowerCase().indexOf('just a moment')>=0||t.toLowerCase().indexOf('attention required')>=0||low.indexOf('challenge-platform')>=0||low.indexOf('cf_chl_opt')>=0||low.indexOf('cf-chl')>=0||low.indexOf('turnstile')>=0);
if(!html||html.length<200)wait=true;
return JSON.stringify({r:wait?'wait':'ready',t:t,u:location.href||'',h:html});})()"""

        val MEDIA_URL_REGEX = Regex("""https?://[^\s"'<>\\]+""", RegexOption.IGNORE_CASE)
        val IMAGE_OR_TEXT_REGEX = Regex("""\.(?:jpe?g|png|gif|webp|svg|vtt|srt|css|js)(?:\?|$)""", RegexOption.IGNORE_CASE)

        /** One challenge solve at a time. The others wait here and reuse the cookie. */
        private val solveMutex = Mutex()

        /** Session shared by every provider instance, so it survives a new instance. */
        @Volatile private var sessionCookie: String? = null
        @Volatile private var sessionUserAgent: String? = null
        @Volatile private var webViewBlockedUntil = 0L
        @Volatile private var webViewFailures = 0
        @Volatile private var solvedOnce = false

        /** Set when the TV WebView is missing, old or stays blank: never wait for it again. */
        @Volatile private var tvWebViewBroken = false
        private val tvMessageShown = AtomicBoolean(false)

        /** Last network results, kept in the log. */
        @Volatile private var debugLog: List<String> = emptyList()

        /** The final WebView line only: this is the DEBUG card text. */
        @Volatile private var lastWebViewLine: String = ""

        private fun debugSummary(): String = debugLog.joinToString(" | ")

        /** Adds one short line to the debug summary. Keeps the last eight lines. */
        private fun dbg(text: String) {
            debugLog = (debugLog + text).takeLast(8)
            Log.d("HdPornFull1", "DEBUG $text")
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
