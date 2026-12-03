# Flute v2.0 — direct InnerTube (RiMusic style)

Preview only, 2026-12-03. NOT pushed to GitHub. A new APK build + phone
test is still required — see "What still needs doing" at the end.

## How RiMusic does it, in plain terms

RiMusic does not ask a middleman server for the song. It talks straight
to YouTube Music's own private API, called InnerTube:

1. **Search** — it sends a message to
   `music.youtube.com/youtubei/v1/search` saying "I am the YouTube Music
   app, find me this song". YouTube answers with a list of songs.
2. **Play** — it sends the song's id to `.../youtubei/v1/player`.
   YouTube answers with a list of audio files for that song
   (`streamingData.adaptiveFormats`). RiMusic picks the best audio-only
   one and plays that file directly in its player (ExoPlayer on Android).
3. **Similar / radio** — it sends the song's id to `.../youtubei/v1/next`
   and YouTube answers with the "up next" / radio list.

No Piped server, no Invidious server, no API key of its own. The
"who am I" part of the message (`context.client`: clientName,
clientVersion, language, region) plus two headers
(`X-YouTube-Client-Name` / `X-YouTube-Client-Version`) is what
identifies the caller. The `?key=` parameter is optional — yt-dlp and
NewPipe currently send no key at all.

## What was built in v2

### APK (native, main path) — needs a new APK build
- **NEW `app/src/main/java/com/flute/music/InnerTubeClient.java`**
  (pure Java, `HttpURLConnection` + built-in `org.json`, no new Gradle
  dependency). Search / player / next, with these clients in order:
  - `/player`: v2.5 ladder ANDROID_VR first, then IOS, then ANDROID_MUSIC, then
    ANDROID, then IOS (WEB_REMIX removed — SABR-only most often).
    ANDROID_VR returns direct unencrypted itag 251/140 most reliably;
    a client returning only signatureCipher is reported ("cipher-only"),
    not served as a broken link.
  - `/search` and `/next`: WEB_REMIX first, then ANDROID_MUSIC.
  - `/next` is the RDAMVM Song Radio (v2.4): playlistId "RDAMVM"+videoId,
    playlistPanelRenderer.contents fill Up Next (current song skipped),
    and the continuation token is saved per song so the queue tops
    itself up forever via /next {continuation} when it runs low.
  - Picks the best audio-only format: opus itag 251 (~160 kbps) first,
    then aac itag 140 (~128 kbps), then 250 / 249 / 139 / 171.
  - Handles `signatureCipher` (reports "cipher-only", does not serve a
    broken URL — deciphering needs YouTube's player JavaScript, not
    done in v2) and `playabilityStatus` LOGIN_REQUIRED / UNPLAYABLE
    (reported per song, then the fallback runs).
  - No API key bundled (`INNER_TUBE_API_KEY = ""` — the key is
    optional, and no key was invented or copied from a redacted
    source). No poToken bundled either (Kreate ships a public poToken
    in its repo; copying it was not done — the field exists, empty,
    and a LOGIN_REQUIRED result is the signal that a poToken-refresh
    flow would be needed).
  - Tries hosts in order: `music.youtube.com`, `www.youtube.com`,
    `youtubei.googleapis.com` (all `/youtubei/v1/`).
- **`FluteBridge.java`** — new `innerTubeSearch`, `innerTubePlay`
  (resolves then plays natively in ExoPlayer), `innerTubeStreamUrl`,
  `innerTubeSetNext` (prefetch for auto-advance), `innerTubeSimilar`.
  Async with JS callbacks; on failure the web player falls back.
- **`web/flute-native-bridge.js`** — Promise wrappers
  `__fluteNativeInnerTube{Search,Play,StreamUrl,Similar}` (15 s
  timeout each), `__fluteBackendUsed` (shown in Diagnostics, e.g.
  "InnerTube/ANDROID_MUSIC · itag 251 · 160kbps"), prefetch via
  InnerTube first. Old APKs (no `innerTube*` methods) degrade to v1.2.
- `FlutePlaybackService.java` / `MainActivity.java` unchanged —
  ExoPlayer already plays any direct URL; the Chrome UA from v1.2 is kept.

### Web (`~/workspace/flute/index.html`, v2.0)
- The browser **attempts** the same InnerTube calls first
  (`innerTubeSearchWeb` / `innerTubePlayerWeb` / `innerTubeSimilarWeb`,
  8 s cap, all three hosts), then logs the exact result in Diagnostics.
  In practice a browser blocks this with CORS (YouTube sends no
  `Access-Control-Allow-Origin`), so the web player falls back to the
  v1.2 path — that is expected, logged, and not hidden.
- **Fallback kept, last resort only:** Piped + Invidious candidate-list
  playback, 3-minute cache expiry, auto-skip to next/similar, Similar +
  Radio (now InnerTube `/next` first, then Last.fm with the user's own
  key, then Piped/Invidious), Diagnostics sheet, safeLS, parallel race.
- Same black/white mobile-first design, same name/icon, same bottom
  nav/player. Version string updated to v2.0.

## Test results — what was actually run (2026-12-03, this VM)

### Live InnerTube: BLOCKED, not verified (read this first)
A `curl` POST to `music.youtube.com/youtubei/v1/search` from this VM
returned **HTTP 000, 0 bytes, after 20 s** — the connection never
established, and the approval for that network call timed out. The same
block was reported by the previous agent. Nothing about InnerTube is
verified live from this VM. **No per-song live result below is a pass —
every song is "not tested live".** Do not present v2 as working until
the phone test passes.

### Parser test: 13/13 PASS (canned fixtures, no network)
`tools/InnerTubeParserTest.js` — extracts the real InnerTube section
from `index.html` and runs it against canned InnerTube-shaped JSON.
Run: `node tools/InnerTubeParserTest.js`

| Song (fixture) | Search | Stream picked | Notes |
|---|---|---|---|
| Rick Astley — Never Gonna Give You Up (`dQw4w9WgXcQ`) | found, correct title/artist/id | opus **251 @ 160 kbps** (over aac 140) | parser only |
| Alan Walker — Faded (`60ItHLz5WEA`) | found | aac **140 @ 128 kbps** (no opus in fixture) | parser only |
| Despacito (`kJQP7kiw5Fk`) | — | opus **251 @ 160 kbps** | parser only |
| PSY — Gangnam Style (`9bZkp7q19f0`) | — | **no URL served** — SABR-only detected, throws | correct behaviour |
| Arijit Singh — Tum Hi Ho (fixture id) | found | opus **251** | parser only |
| Arijit Singh — Channa Mereya (fixture id) | — | aac **140** | parser only |
| Lofi (cipher fixture) | — | **no URL served** — cipher-only detected, throws | correct behaviour |
| Lofi (locked fixture) | — | **no URL served** — LOGIN_REQUIRED reported, throws | correct behaviour |
| Similar via `/next` | — | 2 tracks (Faded, Despacito) parsed | parser only |

Plus: `node --check` clean on the web script and on
`flute-native-bridge.js`; Java brace/paren balance 0 on all six files
(no JDK in this VM, so no `javac` — first compile is GitHub Actions).

### Per-song live InnerTube results (honest table)
| Song | Search live | Stream URL live | Format / client | Played |
|---|---|---|---|---|
| Never Gonna Give You Up | NOT TESTED — VM blocked (HTTP 000) | NOT TESTED | — | NO |
| Faded | NOT TESTED | NOT TESTED | — | NO |
| Despacito | NOT TESTED | NOT TESTED | — | NO |
| Gangnam Style | NOT TESTED | NOT TESTED | — | NO |
| Arijit Singh (Tum Hi Ho / Channa Mereya) | NOT TESTED | NOT TESTED | — | NO |
| Lofi | NOT TESTED | NOT TESTED | — | NO |

No poToken conclusion can be drawn yet: no live player response was
ever received, so whether ordinary tracks need a poToken is **unknown**
until the phone test. If some tracks come back LOGIN_REQUIRED /
UNPLAYABLE on the phone, the workaround order is: (1) try the other
clients (already coded), (2) fetch a fresh `visitorData`, (3) a
poToken-refresh flow — not a hardcoded token — or (4) the
Piped/Invidious fallback, which already runs automatically.

## Files changed (md5s)
- `~/workspace/flute/index.html` — `2b5e868093efed8f3dfff3a307232644`
- `~/workspace/flute-preview-v4.html` — `2b5e868093efed8f3dfff3a307232644` (same, no bridge line)
- `~/workspace/flute-apk/web/index.html` + `app/src/main/assets/www/index.html` — `361c31a89a599bb5aa756369fbcf553b` (v2 + bridge line)
- `~/workspace/flute-apk/web/flute-native-bridge.js` + assets copy — `72a3c97369218ba9cbea82293b44f5d4`
- NEW `~/workspace/flute-apk/app/src/main/java/com/flute/music/InnerTubeClient.java`
- NEW `~/workspace/flute-apk/tools/InnerTubeParserTest.js`
- Updated: `FluteBridge.java`, `SYNC.md`, `INNERTUBE-V2.md` (this file)

## What still needs doing
1. **New APK build** (GitHub Actions — native code changed, a web push
   cannot carry it). First Actions run is also the first Java compile.
   Remember the debug-key rule: uninstall Flute from the phone first,
   then install the new APK fresh.
2. **Phone test (the real InnerTube test)** — on the phone, in the new
   APK, for at least these 8: Rick Astley, Faded, Despacito, Gangnam
   Style, 2× Arijit Singh, 2× lofi. For each: search finds it, it
   plays, and Diagnostics (tap the header label) shows
   "InnerTube/ANDROID_MUSIC · itag 251/140". Note any song that falls
   back to Piped/Invidious, any LOGIN_REQUIRED / SABR-only, and whether
   radio/similar works.
3. If InnerTube works on the phone, push the web v2 to GitHub Pages
   (preview-first rule still applies — this task was preview only).
4. If ANDROID_MUSIC returns SABR-only / LOGIN_REQUIRED for most songs
   on the phone, the next step is a poToken-refresh investigation —
   do not hardcode Kreate's token.


## v2.7 (2026-12-03) — native playback fix, from Diagnostics

Diagnostics proved search & RDAMVM radio work, but three things were
broken: (1) the plain ANDROID /player payload returns HTTP 400 /
LOGIN_REQUIRED (YouTube bot/PO-Token check) — ANDROID is out of the
player ladder; ANDROID_VR now uses the exact 1.60.19 Oculus Quest 3
payload (deviceMake Oculus, deviceModel Quest 3, osVersion 12L,
androidSdkVersion 32, X-YouTube-Client-Name 28, the vr.oculus UA),
with TVHTML5_SIMPLY_EMBEDDED_PLAYER 2.0 (+ thirdParty.embedUrl) as
the next fallback. (2) ExoPlayer code 2004: the CDN 403s streams
when the UA mismatches — ExoPlayer now sends the exact UA that
fetched the stream (volatile per-request UA in the DataSource
factory; `StreamResult.userAgent` flows through FluteBridge →
MainActivity → FlutePlaybackService). (3) Invidious raw googlevideo
URLs are IP-locked — proxied `/latest_version?...&local=true` URLs
are tried first. Also: Piped instances that 500 on /streams are
blacklisted for the session, Diagnostics' UP now requires a real
/streams probe (a search ping is labelled "streams untested"), and
alternate-upload retry queries strip `•` segments and timestamps.
Needs a new APK build (native Java) + web push. Live verification
still needs the phone.
