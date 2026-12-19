# Flute — Android app

A minimal Android app that opens the Flute music site full screen — with one
important difference from a plain WebView wrapper: **streamed songs play
through native ExoPlayer in a foreground service, so music keeps playing
with the phone locked and the lock screen shows real controls.**

- App name: **Flute**
- Package: `com.flute.music`
- Opens: https://suryansh9016-bot.github.io/flute/
- Version: 1.0 (versionCode 1)

## How it works

| Piece | What it does |
|---|---|
| `MainActivity` | WebView that loads the hosted Flute site. Same settings as the Chaturanga APK, plus `setMediaPlaybackRequiresUserGesture(false)`. |
| `FluteBridge` (`window.FluteNative`) | Javascript bridge the web app calls. Only exists inside the APK — in a browser the site is untouched and plays through `<audio>`. v2 adds `innerTube*` methods (direct YouTube Music). |
| `InnerTubeClient` (v2) | Direct InnerTube client (RiMusic style): search / player / next straight to `music.youtube.com/youtubei/v1/`, best audio-only format (opus 251 / aac 140) to ExoPlayer. No Piped/Invidious in the main path; no API key or poToken bundled. |
| `FlutePlaybackService` | Media3 ExoPlayer inside a `MediaSessionService`. This is the real player: background playback, lock-screen / notification controls, audio focus, headphone-unplug pause. |
| `KeepAliveService` | Plain foreground service for *downloaded* songs, which play in the WebView (ExoPlayer cannot read IndexedDB `blob:` URLs). Keeps the process alive with the screen off, with working notification buttons. |
| `web/flute-native-bridge.js` | The web-side hook (one `<script>` line in `index.html`). Routes stream URLs to native, pre-resolves the next track so native auto-advances, mirrors seek / play state both ways. See `web/PATCH-NOTES.md`. |
| `app/src/main/assets/www/` | Bundled copy of the web app, used only if the hosted site is unreachable (offline / GitHub Pages down). |

## Fast development (the important rule)

**The web app lives hosted, not in the APK.** Push a fix to the Flute web
repo and this app picks it up at once — no new APK needed. A new APK is
only needed when the native shell itself changes (name, icon, permissions,
playback code).

- Web repo (site): `suryansh9016-bot/flute` → https://suryansh9016-bot.github.io/flute/
- This repo (APK shell): `suryansh9016-bot/flute-apk`
- If the web repo is ever renamed, change the one `SITE_URL` line in
  `app/src/main/java/com/flute/music/MainActivity.java` (and the matching
  URL in `.github/workflows/build-apk.yml`).

### Updating the web app
1. Edit the web repo, push, wait for GitHub Pages.
2. Done — the app shows it. No APK rebuild.
3. Optional: refresh the bundled fallback copy in `app/src/main/assets/www/`
   (copy the web repo files in, add the `<script src="flute-native-bridge.js">`
   line to the copied `index.html` as described in `web/PATCH-NOTES.md`).
   Only needed so the offline fallback does not go stale.

### Updating the native shell
1. Edit this repo, push to `main` — GitHub Actions builds the APK.
2. Download it from Actions → Artifacts → `flute-apk` (see below).

## How to build the APK

Push to the `main` branch (or run the workflow by hand from the Actions
tab). GitHub Actions builds the debug APK and uploads it as the
**flute-apk** artifact (kept 30 days).

1. Open the repo on GitHub → **Actions** → **Build APK**.
2. Open the latest run → **Artifacts** → download **flute-apk**.
3. The download is a zip; unzip it to get `app-debug.apk`.

No local Android SDK is needed — the build runs on GitHub Actions with
JDK 17, Android SDK 34 and Gradle 8.7, the same toolchain as
chaturanga-apk. (A local build was not possible in the build VM: no JDK
or Android SDK is installed there, and its memory was too tight for
Gradle. The workflow is the build path.)

## How to install it on a phone

1. Send `app-debug.apk` to the phone (WhatsApp, USB, Drive, anything).
2. Tap the file. The phone will ask to allow installing from that
   source ("Install unknown apps") — allow it. This is normal for apps
   installed outside the Play Store.
3. Tap **Install**. The Flute icon (white note on black) appears on the
   home screen.

**Update warning (same as Chaturanga):** this is a *debug* APK. Every
fresh GitHub Actions run signs it with a new debug key, so a new build
cannot update the installed app in place — Android will refuse with
"App not installed". Uninstall Flute first, then install the new APK.
Cost: local app data is wiped (sign in again if Flute ever gains
accounts; playlists / downloads saved on the phone are lost). The
long-term fix is a fixed release keystore in the workflow — not done
yet, same as Chaturanga.

## Phone test checklist (must be done on a real phone)

- [ ] **v2 InnerTube (new APK only):** search Rick Astley / Faded / Despacito / Gangnam Style / 2× Arijit Singh / 2× lofi — each plays, and Diagnostics (tap the header label) shows "InnerTube/ANDROID_MUSIC · itag 251/140". Note any song that falls back to Piped/Invidious, any LOGIN_REQUIRED / SABR-only. See `INNERTUBE-V2.md`.
- [ ] Search a song, tap it — it plays.
- [ ] Lock the phone while a streamed song plays — music keeps playing.
- [ ] Lock screen shows the song title, artist, art, and working
      Play/Pause / Previous / Next / seek.
- [ ] Next from the lock screen advances to the next song; the app UI
      shows the new song when unlocked.
- [ ] Pause from the lock screen, then Play — resumes the same song.
- [ ] Download a song, play the download, lock the phone — it keeps
      playing; notification buttons pause / skip it.
- [ ] Unplug headphones mid-song — it pauses.
- [ ] Airplane mode / site down — app opens the bundled copy instead of
      a dead error page.
- [ ] Kill the app from recents while playing — playback stops (expected:
      the queue lives in the web app).

## Known gaps / not yet verified

- **No APK has been built yet.** The code is written and checked as far
  as possible without an Android SDK (see "Verification" below), but the
  first real compile happens in GitHub Actions after the morning push.
  Treat the first Actions run as the compile test.
- Background auto-advance depends on the bridge pre-resolving the next
  track. If the WebView is fully suspended, the *next* track still plays
  natively (it was handed over in advance), but the web UI only syncs
  when the app is opened again.
- Downloaded songs play in the WebView, not ExoPlayer, so their
  lock-screen controls are the keep-alive notification, not the full
  Media3 notification.
- Piped/Invidious stream reliability is a web-app concern, not an APK
  one: if the stream URL is bad, native playback fails the same way the
  PWA would. The v1.1 web fallback (Invidious) is wired through the
  bridge's `audio.play()` interception.
- Release signing is not set up (see "Update warning" above).

## Why native Media3, not Capacitor

Two routes were considered. Capacitor + `@capgo/native-audio` (free,
maintained, Media3 ExoPlayer on Android) would also work, but it adds a
Node/npm dependency chain and a generated Android project that could not
be verified without an SDK, plus a third-party plugin to trust for the
foreground service. The native route keeps everything in the shape
Chaturanga already proves: one small Android project, the same AGP /
Gradle / SDK versions, the same Actions workflow — plus Google's own
Media3 (`media3-exoplayer` + `media3-session` 1.4.1, the last version
that builds with compileSdk 34) and a ~200-line Javascript bridge.
Fewer moving parts, every file written here and reviewable.

## Verification done locally (2026-12-02, no Android SDK in this VM)

- `node --check` clean on `web/flute-native-bridge.js`.
- All XML files parse (`AndroidManifest.xml`, layouts, themes, drawables).
- Gradle files are the Chaturanga-proven ones with only deliberate diffs
  (package, names, Media3 dependencies, artifact name).
- Launcher icons generated from `flute/icon-512.png` at all densities
  (48/72/96/144/192 + round + 432 adaptive foreground).
- Java was reviewed line by line against the Media3 1.4.1 API
  (MediaSessionService, ExoPlayer.Builder, MediaSession.Builder,
  MediaController.Builder, Player.Listener). It has **not** been
  compiled — the first compile is the GitHub Actions run.
- Web copy in `web/` and `app/src/main/assets/www/` is byte-identical
  to Flute v1.1 as of the sync (see `SYNC.md`).

## Repo layout

```
flute-apk/
  README.md                  this file
  SYNC.md                    what web code is bundled, and when it was synced
  build.gradle / settings.gradle / gradle.properties
  gradlew / gradlew.bat / gradle/wrapper/   (Gradle 8.7, as in chaturanga-apk)
  .github/workflows/build-apk.yml
  app/
    build.gradle             (Media3 deps, com.flute.music, SDK 34)
    src/main/AndroidManifest.xml
    src/main/java/com/flute/music/
      MainActivity.java      WebView + MediaController + JS callbacks
      FluteBridge.java       window.FluteNative
      FlutePlaybackService.java   ExoPlayer + MediaSessionService
      KeepAliveService.java  foreground service for downloads
      FluteActionReceiver.java    keep-alive notification buttons
    src/main/res/            layout, black theme, launcher icons, note icon
    src/main/assets/www/     bundled fallback copy of the web app
  web/
    index.html / manifest.json / sw.js / icons   (synced copy of the site)
    flute-native-bridge.js   the one-file web hook
    PATCH-NOTES.md           how to apply the hook to the hosted site
```

<!-- build retry 1.8.48 code66 after Maven Central 429 (run 117) -->
