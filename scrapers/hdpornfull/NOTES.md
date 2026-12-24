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

## Runtime for the plugin (verified 2026-12-20)
- Every non-browser client gets `HTTP 403` + header `cf-mitigated: challenge` (body "Just a moment...").
  Tested with curl + mobile Android UA on `/`, `/?filter=latest` and `/wp-json/wp/v2/posts`: all 403.
  So Cloudstream's OkHttp cannot read the site, with or without a VPN.
- A real browser with a mobile UA passes in 1-2 seconds and gets a `cf_clearance` cookie
  (`Domain=.hdpornfull.com`, HttpOnly, Secure, value ~1230 chars). Clearance is bound to
  IP + user agent, so a WebView must not use a desktop UA.
- After clearance, `fetch()` inside the page returns full HTML for **all** section URLs
  (25 cards on `/?filter=latest`, 40 on each category, search and `/page/N/` also fine).
  The REST API also answers 200 in page context, but HTML has the poster and duration already.
- Paging marker: `<link rel="next" href=".../page/2/">` in `<head>`.
- LuluStream itself is NOT behind Cloudflare, so the embed step uses normal HTTP.
- Cookie/session data was deleted. The scraper's earlier hook script is not kept (scope changed).

## v15 live checks (2026-12-24, VM, hdpornfull pages blocked by Cloudflare)
- LuluStream embed `https://lulustream.com/e/8mfgg12b5u21` -> 200 at `luplaylu.com`, packed script
  unpacks to `https://cdn1017.cdn-tnmr.org/hls2/.../master.m3u8?t=..&s=..`.
  With UA Chrome/120 + Referer/Origin: master 200 (`application/vnd.apple.mpegurl`),
  child playlist 200, segment 206 (200 kB). Without the UA header: 403 on all three.
- StreamTape `https://streamtape.to/v/Pvm2R4eLWqi0v2w/` -> 200. The page holds three hidden
  elements; the real file link is built by JS and `ideoooolink` is a decoy (wrong id).
  Real URL: `https://streamtape.to/get_video?id=Pvm2R4eLWqi0v2w&expires=..&ip=..&token=..&stream=1`
  -> 302 `video/mp4` -> CDN 206 `ftyp`/`isom` (verified). Without `&stream=1` or with the
  decoy token the server answers 500.
- DoodStream `https://doodstream.com/e/bc3egt06ubuq` -> 301 `my3cloud.com`, Turnstile captcha
  for this datacenter IP, so `pass_md5` could not be read here. A phone on mobile data should pass.
- Site pages still answer 403 from the VM, so mirror lists were taken from the sample page.
