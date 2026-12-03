# Web-code sync record

The APK loads the hosted site, so the only web code *inside* this repo is
the offline fallback copy in `app/src/main/assets/www/` plus the reference
copy in `web/`. This file records what was synced, so the morning push can
tell at a glance whether the fallback is stale.

## Current sync — 2026-12-03 (v2.2, "server not connect" fix — PREVIEW ONLY, NOT pushed)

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
