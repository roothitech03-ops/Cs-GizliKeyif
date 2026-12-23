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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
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
        val sendLink = anchors.firstOrNull { it.contains("send.now/", true) }

        var diagUrl = pageUrl
        var luluReason = "noIframe"
        var sendReason: String? = null

        coroutineScope {
            // 3) Extra sources: the page also lists file-host mirrors (StreamTape, DoodStream).
            // They are resolved by this plugin first, so their user agent matches the
            // player and they always appear. The shared extractor is the fallback.
            // LuluStream and Send have their own paths; RapidGator is skipped.
            if (document != null) {
                launch {
                    resolveMirrors(anchors, pageUrl, subtitleCallback) { link ->
                        found.set(true)
                        callback.invoke(link)
                    }
                }
            }

            // 1) LuluStream: plain fetch first, then the WebView fallback. The link is
            // emitted at once, without a verify GET, so it always shows in the list.
            if (luluUrl != null) {
                diagUrl = luluUrl
                Log.d(name, "LuluStream embed: $luluUrl (${if (playerUrl != null) "iframe" else "mirror link"})")
                val (ok, reason) = resolveLulu(luluUrl, pageUrl, callback)
                if (ok) {
                    found.set(true)
                    luluReason = "ok"
                } else {
                    luluReason = reason
                }
            } else {
                Log.e(name, "LuluStream: no player iframe and no mirror link on $pageUrl")
            }

            // 2) Send (send.now): starts after LuluStream so a Lulu WebView fallback gets
            // the shared WebView lock first.
            if (sendLink != null) {
                launch {
                    Log.d(name, "Send link: $sendLink")
                    val reason = resolveSend(sendLink, callback)
                    sendReason = reason
                    if (reason == null) found.set(true)
                }
            } else {
                Log.d(name, "Send: no send.now link on $pageUrl")
            }
        }

        // No stream at all: emit one diagnostic link so the reason is visible on screen.
        if (!found.get()) {
            val reason = listOfNotNull(luluReason, sendReason).joinToString(" ")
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

    /**
     * Resolves one send.now link: WebView HTML, media URLs, short probe, emit.
     * Returns an error reason, or null when at least one link was emitted.
     */
    private suspend fun resolveSend(sendLink: String, callback: (ExtractorLink) -> Unit): String? {
        val sendPage = fetchSendPage(sendLink)
        if (sendPage == null) {
            Log.e(name, "Send: WebView gave no HTML for $sendLink")
            return "send:noEmbed"
        }
        val media = sendMediaUrls(sendPage.html, sendPage.hits)
        Log.d(
            name,
            "Send page: final=${sendPage.finalUrl} chars=${sendPage.html.length} " +
                "media=${media.size} hits=${sendPage.hits.size} title='${sendPage.title}'"
        )
        if (media.isEmpty()) {
            Log.e(name, "Send: no playable media URL on ${sendPage.finalUrl} (download page or challenge)")
            return "send:noMedia"
        }
        val referer = sendPage.finalUrl
        // Probe all candidates at the same time with a short ranged GET.
        val probes = coroutineScope {
            media.map { candidate ->
                async {
                    val isVideo = !candidate.contains(".m3u8", true)
                    candidate to probeMedia(candidate, referer, isVideo)
                }
            }.awaitAll()
        }
        val verified = mutableListOf<String>()
        var lastFail = "send:notPlayable"
        for ((candidate, probe) in probes) {
            if (probe.ok) {
                verified.add(candidate)
            } else {
                lastFail = "send:${probe.reason}"
                Log.e(name, "Send: skip unplayable media $candidate (${probe.reason})")
            }
        }
        if (verified.isEmpty()) {
            Log.e(name, "Send: no playable media URL on $referer")
            return lastFail
        }
        Log.d(name, "Send verified: ${verified.size} media, default ua, referer=$referer")
        for (verifiedUrl in verified) emitSend(verifiedUrl, referer, callback)
        return null
    }

    /**
     * Resolves a LuluStream embed. The m3u8 token is bound to the exact user agent that
     * fetched the embed, so the plain fetch and the player must use the same default
     * agent. The WebView fallback also uses the default agent for the same reason.
     * Links are emitted at once, without a verify GET: a slow check must never hide the
     * LuluStream source.
     */
    private suspend fun resolveLulu(
        embedUrl: String,
        pageUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Pair<Boolean, String> {
        // 1) Plain fetch with Cloudstream's default agent (no custom User-Agent header).
        var page: EmbedPage? = null
        var code = -1
        var error: String? = null
        try {
            val (result, httpCode) = fetchEmbedPlain(embedUrl, pageUrl)
            page = result
            code = httpCode
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.javaClass.simpleName
            Log.e(name, "Lulu plain fetch failed: $error ${e.message}")
        }
        var streams = streamsFrom(page?.html, emptyList())
        var chars = page?.html?.length ?: 0
        var packed = page?.html?.let { HdPornFullExtractor.hasPackedScript(it) } ?: false
        Log.d(
            name,
            "Lulu plain: HTTP $code chars=$chars packed=$packed " +
                "streams=${streams.size} final=${page?.finalUrl ?: "-"} err=${error ?: "-"}"
        )

        // 2) WebView fallback, also with the default agent so the token matches the player.
        if (streams.isEmpty()) {
            Log.d(name, "LuluStream: plain fetch gave no stream, starting WebView fallback")
            var wvPage: EmbedPage? = null
            var wvError: String? = null
            try {
                wvPage = fetchEmbedInWebView(embedUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                wvError = e.javaClass.simpleName
                Log.e(name, "Lulu WebView failed: $wvError ${e.message}")
            }
            val wvStreams = streamsFrom(wvPage?.html, wvPage?.hits.orEmpty())
            val wvChars = wvPage?.html?.length ?: 0
            val wvPacked = wvPage?.html?.let { HdPornFullExtractor.hasPackedScript(it) } ?: false
            if (wvPage == null) {
                Log.e(name, "Lulu WebView: no HTML for $embedUrl (${wvError ?: "timeout or empty"})")
            } else {
                Log.d(
                    name,
                    "Lulu WebView: final=${wvPage.finalUrl} chars=$wvChars packed=$wvPacked " +
                        "streams=${wvStreams.size} hits=${wvPage.hits.size} title='${wvPage.title}'"
                )
            }
            if (wvPage != null && wvStreams.isNotEmpty()) {
                page = wvPage
                streams = wvStreams
                chars = wvChars
                packed = wvPacked
            }
        }

        val resolved = page
        if (resolved == null || streams.isEmpty()) {
            val reason = when {
                resolved == null && error != null -> "embedErr:$error"
                resolved == null -> "noEmbed:$code"
                chars > 0 && !packed -> "noPacked:${chars}ch"
                else -> "noStream:${chars}ch"
            }
            Log.e(name, "LuluStream gave no stream: $reason ($embedUrl)")
            return false to reason
        }

        val linkName = "$name - LuluStream"
        for (streamUrl in streams) {
            val isHls = streamUrl.contains(".m3u8", true)
            Log.d(
                name,
                "LuluStream link: ${if (isHls) "HLS" else "mp4"} $streamUrl " +
                    "(default ua, referer=${resolved.finalUrl})"
            )
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = linkName,
                    url = streamUrl,
                    type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = resolved.finalUrl
                    // The m3u8 token is bound to the exact agent that fetched the embed.
                    // The player gets that same agent here, so child playlists and
                    // segments answer 200/206 instead of 403.
                    this.headers = mapOf("User-Agent" to LULU_UA)
                    this.quality = Qualities.Unknown.value
                }
            )
        }
        Log.d(name, "LuluStream emitted ${streams.size} link(s) at once, ua=LULU_UA, referer=${resolved.finalUrl}")
        return true to "ok"
    }

    /**
     * StreamTape and DoodStream. The plugin resolves them itself, with the same user agent
     * on the embed and on the player, so the sources always appear. When a resolver gives
     * nothing, the shared extractor (the v12 path) is tried last.
     */
    private suspend fun resolveMirrors(
        anchors: List<String>,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        emit: (ExtractorLink) -> Unit
    ) {
        val streamTape = anchors.filter { it.contains("streamtape.", true) }.distinct()
        // /d/ and /e/ point at the same file: keep one embed link per file.
        val dood = anchors.filter { isDoodUrl(it) }.map { it.replace("/d/", "/e/") }.distinct()

        for (mirror in streamTape) {
            var ok = false
            try {
                ok = resolveStreamTape(mirror, pageUrl, emit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(name, "StreamTape failed for $mirror: ${e.javaClass.simpleName} ${e.message}")
            }
            if (!ok) loadMirrorExtractor(mirror, pageUrl, subtitleCallback, emit)
        }

        for (mirror in dood) {
            var ok = false
            try {
                ok = resolveDood(mirror, pageUrl, emit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(name, "DoodStream failed for $mirror: ${e.javaClass.simpleName} ${e.message}")
            }
            if (!ok) loadMirrorExtractor(mirror, pageUrl, subtitleCallback, emit)
        }
    }

    /** The shared extractor list, used only when this plugin finds no stream for a mirror. */
    private suspend fun loadMirrorExtractor(
        mirror: String,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        emit: (ExtractorLink) -> Unit
    ) {
        try {
            loadExtractor(mirror, pageUrl, subtitleCallback, emit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(name, "Mirror extractor failed for $mirror: ${e.message}")
        }
    }

    /**
     * StreamTape: the video page holds the direct file link in the hidden #botlink element
     * (or builds it from two JS parts). The link is emitted at once with the agent used to
     * read the page, so it plays.
     */
    private suspend fun resolveStreamTape(
        url: String,
        pageUrl: String,
        emit: (ExtractorLink) -> Unit
    ): Boolean {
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
        var link = Regex("""id=["']botlink["'][^>]*>\s*([^<]+)""")
            .find(html)?.groupValues?.get(1)?.trim().orEmpty()
        if (!link.contains("get_video", true)) {
            // Variant: '//streamtape.to/get_video?i' + ('xcdd=...').substring(1).substring(2)
            val js = Regex(
                """innerHTML\s*=\s*'//([^']+)'\s*\+\s*\('([^']+)'\)\.substring\(1\)\.substring\(2\)"""
            ).find(html)
            if (js != null) {
                link = "https://" + js.groupValues[1] + js.groupValues[2].drop(3)
            }
        }
        if (!link.contains("get_video", true)) {
            Log.e(name, "StreamTape: no botlink on ${response.url} (${html.length} chars)")
            return false
        }
        val direct = if (link.startsWith("http")) link else "https://" + link.trimStart('/')
        Log.d(name, "StreamTape link: $direct (referer=$pageUrl, ua=LULU_UA)")
        emit(
            newExtractorLink(
                source = name,
                name = "$name - StreamTape",
                url = direct,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = pageUrl
                this.headers = mapOf("User-Agent" to LULU_UA)
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }

    /**
     * DoodStream: the embed page holds /pass_md5/<expiry>/<token> on the host it redirected
     * to. The pass_md5 body is the file base; the token and expiry make the full link.
     */
    private suspend fun resolveDood(
        url: String,
        pageUrl: String,
        emit: (ExtractorLink) -> Unit
    ): Boolean {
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
            return false
        }
        val host = runCatching { URI(response.url).host }.getOrNull()
        if (host.isNullOrBlank()) {
            Log.e(name, "DoodStream: no host for ${response.url}")
            return false
        }
        val expiry = match.groupValues[1]
        val token = match.groupValues[2]
        val base = app.get(
            "https://$host${match.value}",
            headers = mapOf("User-Agent" to LULU_UA),
            referer = response.url,
            timeout = MIRROR_TIMEOUT_MS
        ).text.trim()
        if (!base.startsWith("http")) {
            Log.e(name, "DoodStream: pass_md5 gave no file URL for ${response.url}")
            return false
        }
        val direct = if (token.isNotEmpty() && expiry.isNotEmpty()) {
            "$base?token=$token&expiry=${expiry}000"
        } else {
            base
        }
        Log.d(name, "DoodStream link: $direct (referer=https://$host/)")
        emit(
            newExtractorLink(
                source = name,
                name = "$name - DoodStream",
                url = direct,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = "https://$host/"
                this.headers = mapOf("User-Agent" to LULU_UA)
                this.quality = Qualities.Unknown.value
            }
        )
        return true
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
        if (!html.isNullOrBlank()) out.addAll(HdPornFullExtractor.extractStreams(html))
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
    private suspend fun probeMedia(url: String, referer: String, isVideo: Boolean): Probe {
        val headers = mutableMapOf("Accept" to "*/*")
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

    /** Emits one verified Send link: referer only, default agent, no duplicate headers. */
    private suspend fun emitSend(streamUrl: String, embedUrl: String, callback: (ExtractorLink) -> Unit) {
        Log.d(name, "Emitting Send stream $streamUrl (name=$name - Send, referer=$embedUrl)")
        callback.invoke(
            newExtractorLink(
                source = name,
                name = "$name - Send",
                url = streamUrl,
                type = if (streamUrl.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = embedUrl
                this.quality = Qualities.Unknown.value
            }
        )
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
                    userAgentOverride = LULU_UA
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
                    logLabel = "Send"
                )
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
        userAgentOverride: String? = null
    ): EmbedPage? = withTimeoutOrNull(timeoutMs + 3000L) {
        suspendCancellableCoroutine { cont ->
            Handler(Looper.getMainLooper()).post {
                val main = Handler(Looper.getMainLooper())
                val done = AtomicBoolean(false)
                var viewRef: WebView? = null
                var destroyed = false
                var poll: Runnable? = null
                val hits = java.util.Collections.synchronizedList(mutableListOf<String>())
                val start = System.currentTimeMillis()
                var madeVisible = false

                fun destroyView() {
                    if (destroyed) return
                    destroyed = true
                    poll?.let { main.removeCallbacks(it) }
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
                    Log.e(name, "$logLabel WebView could not be created: ${e.message}")
                    finish(null)
                    return@post
                }
                viewRef = view
                view.settings.javaScriptEnabled = true
                view.settings.domStorageEnabled = true
                view.settings.loadsImagesAutomatically = true
                view.settings.blockNetworkImage = false
                view.settings.cacheMode = WebSettings.LOAD_DEFAULT
                // Native agent by default (its client hints match). A fallback can ask for
                // the default player agent so the stream token matches the player.
                if (!userAgentOverride.isNullOrBlank()) {
                    runCatching { view.settings.userAgentString = userAgentOverride }
                }
                runCatching { CookieManager.getInstance().setAcceptCookie(true) }
                runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(view, true) }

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
                    val parent = view.parent as? ViewGroup ?: return
                    runCatching {
                        val height = (view.resources.displayMetrics.heightPixels * 0.7f).toInt()
                        val params = view.layoutParams ?: ViewGroup.LayoutParams(1, 1)
                        params.width = ViewGroup.LayoutParams.MATCH_PARENT
                        params.height = height
                        parent.updateViewLayout(view, params)
                        view.alpha = 1f
                        view.bringToFront()
                        Log.d(name, "$logLabel WebView made visible for the challenge: $url")
                    }
                }

                poll = Runnable {
                    if (done.get() || !cont.isActive) return@Runnable
                    val elapsed = System.currentTimeMillis() - start
                    if (elapsed >= visibleAfterMs) showView()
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
                        Log.d(
                            name,
                            "$logLabel WebView $finalUrl -> ${html?.length ?: 0} chars after $usedMs ms, " +
                                "title='$pageTitle', state=$state, challenge=$challenge, " +
                                "media=${hits.size}, ready=$ready, ua=$ua"
                        )
                        if (ready || usedMs >= timeoutMs) {
                            if (!ready) {
                                Log.e(
                                    name,
                                    "$logLabel WebView timeout after $usedMs ms for $url " +
                                        "(state=$state, challenge=$challenge, chars=${html?.length ?: 0})"
                                )
                            }
                            finish(html?.let { EmbedPage(it, finalUrl, ua, hits.toList(), pageTitle) })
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
                        Log.e(name, "$logLabel WebView hard timeout after $timeoutMs ms for $url")
                    }
                    finish(null)
                }, timeoutMs)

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
        // LULU_UA is sent here, in the WebView fallback and in the emitted link. The m3u8
        // token is bound to the exact agent that fetched the embed; Cloudstream's default
        // agent (Chrome/149) gets HTTP 403 from the CDN on every playlist and segment.
        val response = withTimeoutOrNull(EMBED_PLAIN_TIMEOUT_MS) {
            app.get(
                url,
                headers = mapOf(
                    "User-Agent" to LULU_UA,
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
            EmbedPage(body, finalUrl, LULU_UA)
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
        if (MEDIA_HOSTS.none { host == it || host.endsWith(".$it") }) return false
        val path = uri.path?.lowercase().orEmpty()
        if (IMAGE_OR_TEXT_REGEX.containsMatchIn(path)) return false
        return path.endsWith(".mp4") || path.endsWith(".m3u8") || path.endsWith(".mkv") ||
            (host.endsWith("datatransfer.to") && path.contains("/d/"))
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
        val id = HdPornFullExtractor.embedId(clean)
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

        /** Wait for the shared WebView lock before giving up on an embed. */
        const val WEBVIEW_LOCK_WAIT_MS = 30_000L
        /** Wait after onPageFinished before the embed HTML is read. */
        const val EMBED_JS_DELAY_MS = 2_500L
        const val EMBED_WEBVIEW_TIMEOUT_MS = 12_000L
        const val EMBED_PLAIN_TIMEOUT_MS = 6_000L
        /** One StreamTape or DoodStream embed request. */
        const val MIRROR_TIMEOUT_MS = 12_000L

        /**
         * Fixed desktop agent for LuluStream (and the file-host mirrors). The m3u8 token is
         * bound to it, so the embed request, the WebView and the player must all use it.
         * Verified: this agent gets 200 on the master m3u8, the child playlist and a segment;
         * Chrome/149 and mobile agents get 403.
         */
        const val LULU_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        /** Short check for one Send media URL. */
        const val PROBE_TIMEOUT_MS = 6_000L
        /** Send: the Cloudflare challenge can need a tap on the visible checkbox. */
        const val SEND_JS_DELAY_MS = 2_000L
        const val SEND_WEBVIEW_TIMEOUT_MS = 35_000L
        const val SEND_VISIBLE_AFTER_MS = 12_000L

        /** Hosts the embed WebView may navigate to; anything else is an ad. */
        val LULU_HOSTS = listOf(
            "lulustream.com", "lplaygo.com", "luplaylu.com", "luluvid.com", "luluvdo.com", "lulupvp.com",
            "cloudflare.com"
        )
        val SEND_HOSTS = listOf("send.now", "datatransfer.to", "sendcdn.com", "cloudflare.com")

        /** Hosts Send uses for direct files; other .mp4 links on the page are ads or text. */
        val MEDIA_HOSTS = listOf(
            "datatransfer.to", "sendcdn.com", "filescdn.com", "filescdn.net", "download-send.com"
        )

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
