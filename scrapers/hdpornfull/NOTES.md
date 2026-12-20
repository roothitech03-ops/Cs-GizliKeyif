# HDPornfull site notes (sample only)

Small sample kept for plugin work. No full crawl, no thumbnail bulk download.

Files:
- `sample/home.html` - latest listing (30 cards)
- `sample/categories.html` - categories page shell (category links come from listing cards)
- `sample/search.html` - search results for "anal"
- `sample/video.html` - one video page with player and ads
- `sample/sample_videos.json` - 5 listing cards + 1 parsed video record

## Site
- WordPress + Retrotube theme. Main host: `https://www.hdpornfull.com` (non-www redirects to www).
- robots.txt allows `/`. Cloudflare managed challenge blocks plain curl/requests (403, "Just a moment...").
  A real browser passes in a few seconds. WP REST API works from a browser page context after the challenge.
- Total public posts (WP REST `X-WP-Total`): **657,302** (2026-12-20). So a full crawl is not practical.

## Listings
- Card markup: `article.loop-video` with `data-post-id`, `data-main-thumb`, classes `category-<slug> tag-<slug>`.
  Inside: `a[href][title]`, `img.video-main-thumb` (pixhost `t3.pixhost.cc/thumbs/...`), `span.duration`, `span.views`, `span.hd-video`.
- Latest: `/?filter=latest` (25 cards/page). Paging: `/page/N/?filter=latest`.
- Categories: `/<slug>/?filter=latest` (40 cards/page). Paging: `/<slug>/page/N/?filter=latest`.
  Slugs seen: 0day, amateur, anal, asian, bbc, bbw, big-ass, big-cock, big-tits, blonde, blowjob,
  brunette, creampie, deep-throats, doggystyle, double-penetration, ebony, facial, fetish, full-movie,
  gangbang, group-sex, hardcore, hd-porn, interracial, latina, milf, threesome.
- Search: `/?s=<query>` (25 cards/page). Paging: `/page/N/?s=<query>`.
- Tags: `/tag/<slug>/`. Actors: `/actor/<slug>/`.

## Video page
- Player: `div.video-player > div.responsive-player > iframe[src="https://lulustream.com/e/<id>"]`.
  Other iframes are ads: handskeeping.com, coinzilla, `data:text/html;base64,...`.
- Meta: `og:title`, `og:image` (pixhost), `og:description` (size, duration, resolution, "Download:"),
  `<meta itemprop="duration" content="P0DT0H41M12S">`, `#video-views`.
- Tags: `.entry-tags a` -> `/tag/<slug>/`. Actors: `a[href*=/actor/]`.
- Page also lists file-host mirrors (RapidGator, Send.now, StreamTape, DoodStream) inside a hidden
  "Download / Stream Links" block.

## Player extraction (verified)
1. GET the LuluStream embed `https://lulustream.com/e/<id>` (redirects to `https://luplaylu.com/e/<id>`, HTTP 200).
2. The page contains a packed script: `eval(function(p,a,c,k,e,d){...})`.
3. Unpack it (Cloudstream `JsUnpacker`) -> jwplayer setup with a signed HLS URL:
   `https://cdn1017.cdn-tnmr.org/hls2/.../master.m3u8?t=...&s=...` (HTTP 200, `application/vnd.apple.mpegurl`).
4. The URL is time limited, so extract per playback. Referer: embed URL.

## Runtime for the plugin
- Cloudflare blocks plain OkHttp app.get from this VM and likely from the app too (403 challenge).
  Plugin: try `app.get` with browser headers; on 403/challenge render the page in a WebView, then parse.
- LuluStream itself is NOT behind Cloudflare, so the embed step uses normal HTTP.
- Cookie/session data was deleted. The scraper's earlier hook script is not kept (scope changed).
