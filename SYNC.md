# Web-code sync record

The APK loads the hosted site, so the only web code *inside* this repo is
the offline fallback copy in `app/src/main/assets/www/` plus the reference
copy in `web/`. This file records what was synced, so the morning push can
tell at a glance whether the fallback is stale.

## Current sync — 2026-12-03 (v2.5, Up Next = radio + hi-res covers + locked player + playback priority — PREVIEW ONLY, NOT pushed)

- Source: Flute **v2.5** (on top of v2.4 playback + v2.3 Obsidian Vinyl UI, which is otherwise unchanged).
- `~/workspace/flute/index.html` — md5 `98f0820373299d370ffb57706d0f71c0` (147,078 bytes). Copied to both places below, with the one-line bridge `<script src="flute-native-bridge.js">` added before `</body>` in each:
  - `web/index.html` — md5 `f52b08f0ab80808a8157e5536e03f7eb`
  - `app/src/main/assets/www/index.html` — same content as `web/index.html` (byte-identical)
- `web/flute-native-bridge.js` — md5 `394fabe52f16fc43f844fbf5601dbbc7` (unchanged from v2.4), copied identical to `app/src/main/assets/www/flute-native-bridge.js`.
- Preview (single file, NOT in this repo): `~/workspace/flute-preview-v9.html` — md5 `37e42ec15c2a087df9d79da542ef7377` (144 KB; source minus manifest/icon links, service worker disabled, same method as v8).
- **What changed — Up Next & clean rows:** RDAMVM radio IS Up Next now — when a song starts, `renderSimilar()` fetches its radio tracks and `appendRadioToQueue()` replaces the Up Next queue tail (previous radio tracks flagged `radio:true` are dropped); the duplicate "Similar to..." section (`#similarTitle`/`#similarList`) is deleted from the HTML. `trackRow` no longer prints `· <src>` debug tags (no more "· InnerTube" in subtitles; `cleanSub()` also strips any such tag defensively), and unknown durations are hidden instead of printing `0:00` (`durText()` helper, used in track rows, queue rows, recents and the track menu; the player clock still shows 0:00). "· via ..." debug labels removed from Popular/Search headings.
- **What changed — hi-res covers:** new `hiResThumb()` (applied centrally in `thumbOf()`): lh3.googleusercontent.com URLs have their trailing size token rewritten to `=w544-h544-l90-rj`; i.ytimg.com URLs are rewritten to `hqdefault.jpg`. The disc gets `.p-disc img.ytimg { transform: scale(1.32) }` so 16:9 letterbox bars are cropped inside the circular mask (`syncDiscArt()` toggles the class from `#pArt`'s host in `playIndex`/`swapCurrentTo`).
- **What changed — locked Now Playing + sheet + toast:** `#player` is locked to `height:100dvh; overflow:hidden`; `.p-scroll` no longer scrolls (overflow:hidden, flex column) and the Disc/Info/Scrubber/Controls/Pills/tab bar are a fitted stack (disc shrinks to 200px below 700px viewport height). Up Next / Lyrics moved out of the scroll area into a slide-up sheet `#pSheet` (75dvh, own scroll, drag handle `#pSheetDrag` + close `#pSheetClose`); `setPlayerTab()` opens the sheet to that tab, tapping the same tab closes it. Error toast is now a tiny single-line pill pinned at the TOP (36px, 12px, nowrap+ellipsis, auto-hide 2s); `playFailedSkip()` just says "Skipping unavailable track…" (full reason stays in Diagnostics) and the misleading "Native player failed — trying in-app player…" toast is gone.
- **What changed — playback priority:** APK: `playIndex` tries native InnerTube, then alternate uploads, then goes straight to the failure path — the Piped/Invidious candidate list is SKIPPED in the APK (dead on Suryansh's network). Browser: `playIndex` defaults IMMEDIATELY to the hidden YouTube IFrame player (`ytPlayVideo` first, `ytTriedFor` marked so the failure path doesn't retry it); Piped/Invidious candidates are a silent last resort only if YouTube fails, with no error popups. Native player ladder re-ordered per the user's prompt: ANDROID_VR first, then IOS, then ANDROID_MUSIC, ANDROID (Java `PLAYER_CLIENTS` + web `innerTubePlayerWeb` ladder; WEB_REMIX still out of the player ladder).
- **Tests:** `tools/FluteStructureTest.js` **12/12 PASS** (103 JS-referenced ids, all present; div 98/98, main 3/3, button 81/81, span 56/56; APK copies byte-match source + bridge line). `tools/FluteRadioTest.js` (jsdom) **40/40 PASS** — all 24 v2.4 checks plus 16 new v2.5 checks (toast 36px/top-pinned, hi-res lh3/ytimg rewrites, row strips InnerTube + hides 0:00, no Similar section, sheet opens/closes at 75dvh, browser-first YT play with zero Piped candidates built, radio replaces Up Next in the queue, disc art is hqdefault + ytimg class). `node --check` clean on web script + bridge; Java braces/parens balanced (no JDK in this VM — first real compile is the Actions run). `tools/InnerTubeParserTest.js` still fails pre-existing (backendState not stubbed, v2.2 too) — not touched. 390px layout checked by code/CSS only (13 checks, all pass: disc 250px, transport fits 338px content width, sheet/tabs/stack order) — **no headless-browser screenshot render is available in this VM, so no screenshot was produced and a real 390px phone render is still unverified. Live InnerTube / live RDAMVM still NOT verified from this VM** — first real proof must be playing a song in the new APK.
- Native changes need a NEW APK build — a web-only push does NOT carry them.

## Previous sync — 2026-12-03 (v2.4, "no playable stream" fix + RDAMVM radio — PREVIEW ONLY, NOT pushed)

- Source: Flute **v2.4** (playback fix on top of v2.3 Obsidian Vinyl UI, which is unchanged).
- `~/workspace/flute/index.html` — md5 `b45e24d8777c3e756962a0e2727aad22` (140,032 bytes). Copied to both places below, with the one-line bridge `<script src="flute-native-bridge.js">` added before `</body>` in each:
  - `web/index.html` — md5 `2b3cd5a035c0ba45c62d952af7f121e2`
  - `app/src/main/assets/www/index.html` — same content as `web/index.html` (byte-identical)
- `web/flute-native-bridge.js` — md5 `394fabe52f16fc43f844fbf5601dbbc7` (v2.4: `__fluteNativeInnerTubeRadioNext` + `__fluteInnerTubeRadioNextResult`, play timeout 15s→30s so the 4-client ladder fits the native 25s PLAYER_DEADLINE), copied identical to `app/src/main/assets/www/flute-native-bridge.js`.
- Preview (single file, NOT in this repo): `~/workspace/flute-preview-v8.html` — md5 `45e0b3f04e846529226984267377d6e7` (138 KB; source minus manifest/icon links, service worker disabled, same method as v7).
- **What changed — stream extraction:** native + web InnerTube player ladder is now **ANDROID_VR → ANDROID_MUSIC → ANDROID → IOS** (WEB_REMIX removed from the player ladder — SABR-only most often); ANDROID_VR (header 54, v1.56.40) returns direct unencrypted itag 251/140 most reliably. Alternate-upload retry: if a videoId has no playable stream, search `"{cleanTitle} {artist} audio"` and try the 2nd/3rd matches (Topic/Official Audio); current/queue swap only after an alternate actually plays. Browser fallback: hidden YouTube IFrame player (YT.Player, 1×1 off-screen, loaded only when needed) when native InnerTube + every Piped/Invidious candidate fails; wired into play/pause/seek/progress/ended. Error toast is now a compact dark frosted pill (40px, rgba(20,22,26,.92), blur 14px) instead of the white pill.
- **What changed — similar songs = YouTube Music RDAMVM Song Radio (RiMusic method, NOT Last.fm):** when a song starts, `/youtubei/v1/next` is called with clientName WEB_REMIX, videoId AND playlistId `RDAMVM<videoId>`; `playlistPanelRenderer.contents` populates Up Next (current song skipped) and the continuation token is saved per videoId (`radioCont` in JS, `RadioResult.continuation` in Java). When the queue runs low (≤3 left), `fetchRadioMore()` spends the token on `/next {continuation}` and appends the next batch to Up Next + queue, for infinite playback. Only if the RDAMVM call fails do Piped relatedStreams / Invidious recommendedVideos fill the queue. Native: `InnerTubeClient.getRadio()` / `getRadioContinuation()` + `RadioResult`/`RadioCallback` + `FluteBridge.innerTubeRadioNext`; web: `innerTubeSimilarWeb` / `innerTubeNextContinuationWeb` / `radioContinuationInnerTubeAny`.
- **Last.fm — PRO-GATED, verified 2026-12-03 (parent's check, not mine):** Suryansh's key is valid (auth.getToken works) but track.getSimilar, artist.getSimilar and artist.getTopTracks all return HTTP 403 error 33 "Pro Required" — Last.fm policy change 1 Dec 2026, similar songs need a Pro subscription (~$5/mo). The Settings key field stays (saved in localStorage, tried LAST if a key is present, with title cleaning: strips (From "…"), (Official Video/Audio), [Lyrics], | …, feat.…), and a 403 sets `lastfmProBlocked` so Last.fm is never asked again that session. Last.fm NEVER blocks or empties the queue. No API key is bundled anywhere.
- **Tests:** `tools/FluteStructureTest.js` **12/12 PASS**. New `tools/FluteRadioTest.js` (jsdom, test-only dep: `npm install jsdom`) **24/24 PASS** on canned responses: RDAMVM returns radio tracks with current skipped + continuation saved; continuation appends the next batch to the queue; RDAMVM failure falls back to Piped related; Last.fm 403 disables Last.fm while radio still fills the queue; alternate-upload retry plays the 2nd match and swaps current to it; hidden YT player loads a video and ytActive toggles; toast is the dark frosted 40px pill; title cleaning works on Bollywood titles. `node --check` clean on web script + bridge. Java has no JDK in this VM — braces/parens balanced, first real compile is the Actions run. `tools/InnerTubeParserTest.js` still fails pre-existing (backendState not stubbed, v2.2 too) — not touched. **Live InnerTube / live RDAMVM still NOT verified from this VM** — first real proof must be the phone Diagnostics test + playing a song in the new APK.
- Native changes need a NEW APK build — a web-only push does NOT carry them.

## Previous sync — 2026-12-03 (v2.3, "Obsidian Vinyl" UI redesign — PREVIEW ONLY, NOT pushed)

- Source: Flute **v2.3** (UI-only redesign on top of v2.2 playback; no playback logic changed — InnerTube FIRST, Piped/Invidious fallback, candidate walking, radio/similar, Last.fm key, IndexedDB downloads, Media Session, Diagnostics all untouched).
- `~/workspace/flute/index.html` — md5 `cce941c23d8089a7bce983a8dca5cef6` (124,660 bytes). Copied to both places below, with the one-line bridge `<script src="flute-native-bridge.js">` added before `</body>` in each (verified by real tag search: line 1759 in both copies, not just a filename match):
  - `web/index.html` — md5 `b88d5923ed6f4f3925f77530dc77d8c5`
  - `app/src/main/assets/www/index.html` — same content as `web/index.html` (byte-identical)
- `web/flute-native-bridge.js` — md5 `ef3f84ce5567f06251bd687ba2dd0d6f` (unchanged), copied identical to `app/src/main/assets/www/flute-native-bridge.js`.
- Preview (single file, NOT in this repo): `~/workspace/flute-preview-v7.html` — md5 `18d06360110ca4d4a46a1392c3713d10` (124,550 bytes; source minus manifest/icon links, service worker disabled, same method as v6).
- **Bug fixed:** song title/artist/progress overlaid on the album art, player jammed with Lyrics + action pills + Up Next (queue sliced in half, "Mithoon" cut off), scrolling trapped, giant white pause + bright blue Lyrics box clashing with the brownish-black background.
- **What changed (UI only):** global `html,body,#app {height:100dvh; overflow:hidden; background:#0D0E11}` with every screen (Home/Search/Library/Now Playing) in its own scrollable inner container (`flex:1; overflow-y:auto; padding-bottom:100px`); obsidian #0D0E11 + frosted dark glass (`rgba(255,255,255,0.06)`, blur 14px, 16px radius), emerald accent #1ED760, white primary buttons; Now Playing is now a slow-rotating 250px vinyl disc (4 groove rings, conic sheen, 44px spindle hole, `spinDisc 18s linear infinite`, frozen when paused) with a subtle track-tinted ambient glow (opacity 0.22) and a strict vertical stack below it — title 20px/artist 14px + heart Like, 4px scrubber with 12px thumb and 11px tabular times, transport row (Shuffle/Prev/62px white Play/Next/Repeat, space-between), pill actions (Download / + Playlist / Share), and Lyrics + Up Next as bottom tabs (one panel at a time, queue no longer sliced); Search has a sticky frosted 48px pill + clear × + filter chips (All/Songs/Albums/Artists/Cached); Home has Recently Played carousel + Quick Picks; Library has Playlists / Downloads·Cached tabs with a green ✓ cached badge; mini player is a floating frosted bar with a spinning 40px disc, docked above a minimal 3-tab nav (Home/Search/Library — Create moved into Library, its function kept). Old v2.1/v2.2 CSS rules for the teal player gradient and blue Lyrics box remain in the file as dead rules, overridden later in the cascade by the v2.3 block (verified by rule order).
- **JS touched (UI only, 7 spots):** `setPlayerTint` now sets `--disc-glow` instead of an inline teal background; `setPlayIcons` toggles `.paused` on the disc + mini disc; `timeupdate` sets the scrubber fill var; `updateLikeBtn` sets ♥/♡ on the icon button; `navCreate` binding removed with its button; new layout-only helpers `setPlayerTab` / `setSearchFilter` / `setLibTab` / `renderHomeRecent` (+ `lastSearchItems` capture in `doSearch`, `renderRecent` refreshes the carousel, Downloads card jumps to the Cached tab). No network, stream, queue, radio, similar, download, Media Session or Diagnostics code changed — verified by diff against the v2.2 backup: removed/added playback-logic lines are only these UI spots plus version strings.
- Tests: `tools/FluteStructureTest.js` **12/12 PASS** (script parses, all 101 JS-referenced ids exist in HTML, tags balanced div 95/95, APK copies byte-match source + bridge line, bridge parses). `node --check` clean on the main script. Note: `tools/InnerTubeParserTest.js` errors with `HARNESS ERROR ReferenceError: backendState is not defined` — verified pre-existing by running it unchanged against the v2.2 backup, which fails identically; the harness stubs only `diag`+`fetch`, but the extracted InnerTube slice calls `backendState`/`classifyNetError` defined outside the slice (a v2.2 dependency the harness never stubbed). v2.3 did not touch that section. 390px layout checked by code/CSS only (25 checks, all pass: disc 250px, transport 302px of 338px content width, scroll containers, tab panels) — **no headless-browser screenshot render is available in this VM (no Chromium/Playwright), so no screenshot was produced and a real 390px phone render is still unverified.** Live InnerTube still NOT verified from this VM (same as v2.2) — first real proof must be the phone Diagnostics test.

## Previous sync — 2026-12-03 (v2.2, "server not connect" fix — PREVIEW ONLY, NOT pushed)

- Source: Flute **v2.2** (connection/diagnostics fix on top of v2.1 Spotify UI + v2 InnerTube playback).
- `~/workspace/flute/index.html` — md5 `903548f22b0287697c538c00255c0b5e` (109,310 bytes). Copied to both places below, with the one-line bridge `<script src="flute-native-bridge.js">` added before `</body>` in each:
  - `web/index.html` — md5 `7bd7a53c43c9ebd1f4d1fa32026acfa6`
  - `app/src/main/assets/www/index.html` — same content as `web/index.html` (byte-identical)
- `web/flute-native-bridge.js` — md5 `ef3f84ce5567f06251bd687ba2dd0d6f`, copied identical to `app/src/main/assets/www/flute-native-bridge.js`.
- Preview (single file, NOT in this repo): `~/workspace/flute-preview-v6.html` — md5 `470399616182b59a3c6af93f994cb491` (source minus manifest/icon links, service worker disabled).
- **Root causes found:** (1) InnerTube was tried FIRST, serially, with huge timeouts — web up to 48s search / 72s stream, native up to 162–243s — before Piped was even tried; on a phone where music.youtube.com is slow/blocked every search/play hung for a minute and looked like "server not connect". (2) Native InnerTubeClient used a single-thread executor; a call outliving the bridge's 15s timeout kept running and queued every later call behind it. (3) Header label only tracked Piped — stuck on "connecting…" while InnerTube hung, then "all down" when Piped failed even if Invidious/InnerTube was fine. (4) **Boot crash (found by the new test): the v2.1 Spotify redesign removed #homeSearch/#homeGo/#quickChips from the HTML but left the JS bindings — `$('#homeGo').addEventListener` on null threw at boot and killed the ENTIRE script, so Home never loaded and nothing played while the UI looked fine. This hit the v2.1 preview (v5) and the APK's bundled fallback copy (v2.1); the live site (v2) still had those ids so it was unaffected.**
- Web changes in v2.2: per-backend status table (innertube/piped/invidious, state/ms/detail), truthful header label (green + working backend name, red "no server" only if ALL down, yellow "checking…"), fetchJSON 20s timeout + 1 retry on timeout/network errors, InnerTube web calls race in parallel (Promise.any, 5s cap), search/trending race all 3 backends in parallel, stream candidates resolve InnerTube concurrently with Piped/Invidious, Diagnostics with VERDICT line + per-backend table + "Copy diagnostics", boot probe at 300ms (not awaited), truthful play-failure toasts (search-works-but-no-stream vs no-server vs offline). v2.1 Spotify UI and v2 InnerTube playback logic unchanged otherwise.
- Native changes in v2.2 (need a NEW APK build — web-only push does NOT carry them): `InnerTubeClient.java` (timeouts 5s connect / 8s read; overall deadlines SEARCH 20s / PLAYER 25s / SIMILAR 20s; `newCachedThreadPool()` instead of single-thread executor; new `probe()` returning {reachable, ms, detail}); `FluteBridge.java` (+ `innerTubeProbe`); `flute-native-bridge.js` (+ `__fluteNativeInnerTubeProbe`, 10s timeout). `MainActivity.java` unchanged — WebView settings already correct (JS, DOM storage, mixed content always allowed). `app/build.gradle` unchanged.
- Tests: jsdom smoke test `/tmp/flute-test-v22/test-v22.js` **13/13 PASS** (phone scenario: InnerTube hangs, Piped+Invidious OK — search returns in <2s, label names a working backend, Diagnostics shows InnerTube DOWN/Piped UP; all-down scenario — label "no server", verdict "No server reachable from this phone"). New structural test `tools/FluteStructureTest.js` **12/12 PASS** (script parses, all 91 JS-referenced ids exist in HTML, tags balanced, APK copies byte-match source + bridge line, bridge parses). **Live InnerTube still NOT verified from this VM** (music.youtube.com curl returned 000; network approval timed out) — first real proof must be the phone Diagnostics test.

## Previous sync — 2026-12-03 (v2.0, InnerTube — PREVIEW ONLY, NOT pushed)

- Source: Flute **v2.0** (direct InnerTube first, RiMusic style; Piped/Invidious kept as last-resort fallback).
- `~/workspace/flute/index.html` — md5 `2b5e868093efed8f3dfff3a307232644` (82,983 bytes). Copied to both places below, with the one-line bridge `<script src="flute-native-bridge.js">` added before `</body>` in each:
  - `web/index.html` — md5 `361c31a89a599bb5aa756369fbcf553b`
  - `app/src/main/assets/www/index.html` — same content as `web/index.html` (byte-identical)
- `web/flute-native-bridge.js` — md5 `72a3c97369218ba9cbea82293b44f5d4`, copied identical to `app/src/main/assets/www/flute-native-bridge.js`.
- Preview (single file, NOT in this repo): `~/workspace/flute-preview-v4.html` — md5 `2b5e868093efed8f3dfff3a307232644` (same as source index.html, no bridge line).
- Native changes in this sync (need a NEW APK build — web-only push does NOT carry them): NEW `app/src/main/java/com/flute/music/InnerTubeClient.java` (direct InnerTube search/player/next, ANDROID_MUSIC → ANDROID → WEB_REMIX, best audio-only format opus 251 / aac 140, no API key bundled, no poToken bundled); `FluteBridge.java` (+ `innerTubeSearch` / `innerTubePlay` / `innerTubeStreamUrl` / `innerTubeSetNext` / `innerTubeSimilar` / `innerTubeRefreshVisitorData`); `web/flute-native-bridge.js` (Promise wrappers `__fluteNativeInnerTube{Search,Play,StreamUrl,Similar}`, `__fluteBackendUsed`, prefetch via InnerTube first). `FlutePlaybackService.java` / `MainActivity.java` unchanged in v2 (ExoPlayer already takes any direct URL; Chrome UA kept). `app/build.gradle` unchanged (no new dependency — HttpURLConnection + org.json only).
- Bridge compatibility re-checked against v2.0: bridge uses `audio`, `current`, `queue`, `qi`, `togglePlay`, `nextTrack`, `prevTrack`, `playIndex`, `setPlayIcons`, `resolveStream`, `vidOf`, `thumbOf`, `fmtDur`, `toast` — all still exist. New bridge↔web contract: `window.__fluteNativeInnerTubeSearch/Play/StreamUrl/Similar/SetNext`, `window.__fluteHasNativeInnerTube`, `window.__fluteInnerTube{Search,Stream,Similar}Result`, `window.__fluteInnerTubeServed/Failed`, `window.__fluteBackendUsed`.
- Tests run in this VM (see `INNERTUBE-V2.md`): `node --check` clean on web script + bridge; `tools/InnerTubeParserTest.js` 13/13 PASS (canned fixtures only — search, format picking, SABR-only, cipher-only, LOGIN_REQUIRED, /next similar). **Live InnerTube NOT verified from this VM**: curl to music.youtube.com returned HTTP 000 (approval for that network call timed out). First real proof must be a phone test in the new APK. Do NOT claim InnerTube works live until that phone test passes.

## Previous sync — 2026-12-03 ~10:05 IST (v1.2)

- Source: Flute **v1.2** (candidate-list playback + native→WebView fallback + similar songs/radio + Last.fm key field).
- `~/workspace/flute/index.html` — md5 `2f257170ac442b4bdaef08844f9b6390`. Copied to both places below, with the one-line bridge `<script src="flute-native-bridge.js">` added before `</body>` in each:
  - `web/index.html` — md5 `f5e30d8c9cf41dc6730184ab23f3a307`
  - `app/src/main/assets/www/index.html` — same content as `web/index.html`
- `web/flute-native-bridge.js` — md5 `13fb555e25100357259632a9d11077a6`, copied identical to `app/src/main/assets/www/flute-native-bridge.js`.
- Preview (single file, NOT in this repo): `~/workspace/flute-preview-v3.html` — md5 `f09d3a515715df1acb3f36383f2292e1`.
- Native changes in this sync (need a NEW APK build — web-only push does NOT carry them): `FlutePlaybackService.java` (Chrome UA for ExoPlayer + direct onPlayerError listener reporting to web), `MainActivity.java` (real error detail in onPlayerError + mixed-content allow + WebChromeClient). `app/build.gradle` unchanged since the annotation fix (commit e49c128).
- Bridge compatibility re-checked against v1.2: bridge uses `audio`, `current`, `queue`, `qi`, `togglePlay`, `nextTrack`, `prevTrack`, `playIndex`, `setPlayIcons`, `resolveStream`, `vidOf`, `thumbOf`, `fmtDur`, `toast` — all still exist. New bridge↔web contract: `window.__fluteTryNextCandidate(reason)`, `window.__fluteRadioNext()`, `window.__fluteForceWebAudio`, `window.__fluteNativeActive`, `window.__fluteNativePlayingUrl`.

## Previous sync — 2026-12-02 ~22:56 IST

- Source: Flute **v1.1** (the search/play fix — safeLS wrapper, parallel
  Piped race, Invidious fallback, diagnostics sheet).
- `~/workspace/flute/index.html` — md5 `cd9451629f37085b014bf491fafee068`
  (53,060 bytes). Copied to both places below, with the one-line bridge
  `<script src="flute-native-bridge.js">` added before `</body>` in each,
  so both are push-ready (the plain source has no bridge line):
  - `web/index.html` (the web repo copy)
  - `app/src/main/assets/www/index.html` (the offline fallback copy)
- `web/flute-preview-v2.html` — the v1.1 single-file preview exists at
  `~/workspace/flute-preview-v2.html` (52,950 bytes on disk,
  md5 `885c3649c98bad806c755834bc9c0d03`). It is the same v1.1 code in
  single-file form; it is **not** copied into this repo (the web repo
  uses the multi-file layout in `web/`).
- Other synced files (`manifest.json`, `sw.js`, `icon.svg`,
  `icon-192.png`, `icon-512.png`) copied unchanged from
  `~/workspace/flute/` into both `web/` and `app/src/main/assets/www/`.
- Bridge compatibility re-checked against v1.1: all globals the bridge
  uses still exist (`audio`, `queue`, `qi`, `current`, `isSeeking`,
  `playIndex`, `togglePlay`, `nextTrack`, `prevTrack`, `setPlayIcons`,
  `resolveStream`, `vidOf`, `thumbOf`, `fmtDur`, `toast`). v1.1's new
  Invidious error-retry path calls `audio.play()`, which the bridge
  intercepts, so a retried stream still goes to native ExoPlayer.

## How to re-sync later

```sh
cp ~/workspace/flute/index.html ~/workspace/flute/manifest.json \
   ~/workspace/flute/sw.js ~/workspace/flute/icon.svg \
   ~/workspace/flute/icon-192.png ~/workspace/flute/icon-512.png \
   ~/workspace/flute-apk/web/
cp ~/workspace/flute/index.html ~/workspace/flute/manifest.json \
   ~/workspace/flute/sw.js ~/workspace/flute/icon.svg \
   ~/workspace/flute/icon-192.png ~/workspace/flute/icon-512.png \
   ~/workspace/flute-apk/app/src/main/assets/www/
cp ~/workspace/flute-apk/web/flute-native-bridge.js \
   ~/workspace/flute-apk/app/src/main/assets/www/
# then re-add the bridge line to app/src/main/assets/www/index.html:
#   <script src="flute-native-bridge.js"></script>  before </body>
```

Then update the md5 + date at the top of this file. The hosted site
itself needs no re-sync — the APK reads it live.

## v2.1 sync — 2026-12-03 (Spotify-style UI redesign, playback logic untouched)
- Source: ~/workspace/flute/index.html — md5 b66abf5ce1a7fef253d393ddcae38b91
- Preview: ~/workspace/flute-preview-v5.html — md5 1a0647f73bd218acbf48f1a4a4368d47 (single-file copy: manifest/icon links stripped, service worker disabled)
- APK copies: ~/workspace/flute-apk/web/index.html and app/src/main/assets/www/index.html — md5 02dfed604f69a277439c10b3a0e78023 (source + <script src="flute-native-bridge.js"> before </body>)
- Bridge compatibility: new UI adds shuffleOn/repeatMode/setPlayerTint/renderHomeSections/renderSearchRecents/openCreateSheet; all globals the bridge uses still exist (audio, queue, qi, current, playIndex, togglePlay, nextTrack, prevTrack, setPlayIcons, resolveStream, vidOf, thumbOf, fmtDur, toast, __fluteTryNextCandidate, __fluteRadioNext). nextTrack() now honours shuffleOn (random pick) and repeatMode 2 is handled in the audio 'ended' listener before nextTrack() — native auto-advance via __fluteNativeTrackChanged is unaffected.
- NOTE: when re-syncing, the bridge <script> tag must be re-added to BOTH APK copies — a check for the filename alone is not enough, it also appears in JS comments.
