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

## v16 live checks (2026-12-27, VM)
- LuluStream token is bound to the **exact** user agent of the embed request, not only to a
  browser family: embed fetched with Chrome/120 -> master 200 with Chrome/120, but 403 with
  Chrome/149, with the Android WebView agent, with `okhttp/4.12.0` and with no agent at all.
  Referer and Origin do not matter (hdpornfull, luplaylu, lulustream, none: all 200).
- The app's own constant `com.lagradost.cloudstream3.USER_AGENT` is Chrome/149.0.0.0 desktop.
  The player uses it (`CS3IPlayer.createOnlineSource`/`createVideoSource` fall back to it), so
  v16 fetches the embed, reads the playlist and emits the link all with `USER_AGENT`.
  v15 used Chrome/120 for the token and the player sent its own agent -> 403 on the CDN.
- With `USER_AGENT` (Chrome/149): 8mfgg12b5u21 and bdy1l1bwv03s both give embed 200 at
  luplaylu.com, master 200 (`application/vnd.apple.mpegurl`), child playlist 200 (37-44 kB,
  `#EXT-X-KEY` AES-128 key URL), first segment 206 (1 kB range).
- send.now answers 403 "Just a moment..." (Cloudflare) to plain HTTP from the VM for
  `https://send.now/pqlp6ibqusbp`, so Send still needs the phone WebView. The direct file
  link can be bound to the WebView agent and cookies, so v16 sends both in the probe and in
  the emitted link, and it emits the best candidate even when no probe passes.
- Old `MEDIA_HOSTS` list (datatransfer.to, sendcdn.com, ...) was too narrow: any host with a
  `.mp4`/`.m3u8`/`.mkv` path now counts, so a new Send CDN host no longer hides the source.

## v17 live checks (2026-12-27, VM)
- Send is an XFS page. The direct file URL is usually NOT in the HTML: the page must POST a
  form (`op=download2&id=<code>&rand=&referer=&method_free=&method_premium=`) and answers
  with a redirect to the file host (see Cyberdrop-DL `send_now.py`, ResolveURL `send.py`).
  v16 only searched the HTML for `.mp4` text, so a page that loaded fine still gave nothing.
  Live: `https://send.now/pqlp6ibqusbp` and `?download=1` -> 403 `cf-mitigated: challenge`
  from the VM, so the form flow itself can only be tested on the phone.
  The official `/api/file/direct_link` needs a paid key, so the plugin does not use it.
- DoodStream built link form (upstream `DoodExtractor.kt`): `pass_md5 body + 10 random
  letters/digits + "?token=" + token`, no `expiry`. v16 sent `body?token=..&expiry=..000`
  without the ten characters, which the CDN answers with an error/ad clip.
  Live: `doodstream.com/e/bc3egt06ubuq` -> 301 `my3cloud.com` + Turnstile for this IP, so
  the `pass_md5` step still cannot be checked here.
- StreamTape: `get_video?id=Pvm2R4eLWqi0v2w&...&stream=1` -> 302 -> `tapecontent.net` 206
  `video/mp4` (1024 B range read).
- LuluStream 8mfgg12b5u21: embed 200 at `luplaylu.com`, master 200
  (`application/vnd.apple.mpegurl`), child playlist 200 (44617 B, `#EXT-X-KEY` AES-128),
  first segment 206 `video/MP2T`, all with Chrome/149 `USER_AGENT` and the embed referer.
- The unpacked LuluStream page has one `sources` file only (the real `hls2` master); `vast`
  appears only as local variable names, so no ad playlist is picked up.

## v18 manual Cloudflare popup (2026-12-30)
- The old manual challenge view was the WebView moved from 1x1 to full-width, 70% height, only
  after a wait, on top of the app. On the phone it looked like a separate desktop page zoomed
  out, and the checkbox was hard to tap.
- v18 shows the challenge in a `Dialog`: dimmed backdrop, dark rounded card at 92% screen width,
  title "Cloudflare check", line "Tap the checkbox to continue", green progress bar, the WebView
  in a white box (62% screen height, max 430dp), and a Close button. Close or Back stops the
  load and returns null, so the short error shows.
- WebView layout is phone-like: `useWideViewPort`, `loadWithOverviewMode`, pinch zoom on, and
  `VIEWPORT_JS` adds/updates `<meta name=viewport content="width=device-width, initial-scale=1">`
  on every poll so the challenge is laid out at screen width.
- Same popup in both `renderWithWebView` (site pages) and `openPageInWebView` (Send/Lulu).
  The old 1x1 decor attach stays, and if the dialog cannot be created the old full-width view
  is used as fallback. The same WebView and cookies are reused after it closes.
- Log lines under `HdPornFull`: `challenge popup shown for ..`, `challenge popup closed`,
  `challenge popup closed by user`, `challenge popup failed: ..` (and `$logLabel challenge popup ..`
  for the Send/Lulu WebView).
- Not checked on a device here: popup visuals, checkbox tap and the layout after closing. Only
  `:HdPornFull:compileDebugKotlin` was run on the VM.
