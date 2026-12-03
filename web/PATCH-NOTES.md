# Flute web patch — native playback bridge (APK only)

The APK plays streamed songs through native ExoPlayer instead of the
WebView's `<audio>` element. That is what keeps music playing with the
screen off and puts real controls on the lock screen. The web app itself
needs exactly **one line** added — nothing else in Flute's code changes.

## The one-line patch (hosted site)

In `index.html`, right after Flute's main `<script>...</script>` block,
just before `</body>`, add:

```html
<script src="flute-native-bridge.js"></script>
```

And copy `flute-native-bridge.js` (in this folder) next to `index.html`
in the web repo. That is the whole patch.

## What the bridge does

- Does nothing at all in a browser / PWA: `window.FluteNative` only
  exists inside the APK, so the site keeps playing through `<audio>`.
- Inside the APK it wraps `audio.play()` / `audio.pause()` /
  `togglePlay()`: a streamed URL is handed to `FluteNative.play(...)`
  (native ExoPlayer + foreground service) and the WebView audio never
  starts, so there is no double sound.
- It pre-resolves the *next* track and hands it to native with
  `FluteNative.setNext(...)`, so ExoPlayer auto-advances natively even
  if the WebView is throttled in the background. When native advances,
  it calls back into the page (`__fluteNativeTrackChanged`) and the web
  UI is synced by calling Flute's own `playIndex(idx, false)`.
- Seek bar, play/pause state and errors are mirrored both ways
  (`__fluteNativeProgress`, `__fluteNativePlaying`, `__fluteNativeError`,
  `__fluteNativeEnded`).
- Downloaded songs (IndexedDB `blob:` URLs) cannot be handed to
  ExoPlayer, so they keep playing in the WebView — but the bridge calls
  `FluteNative.keepAliveStart(...)`, which holds a foreground service
  open so the download keeps playing with the screen off, with working
  notification buttons.

## The bundled fallback copy

`app/src/main/assets/www/` in this repo holds a copy of the web app used
only when the hosted site is unreachable. It is the same synced copy as
`web/` here, with the `<script src="flute-native-bridge.js">` line
already added and the bridge file next to it. Re-sync it whenever the
web app changes (see README.md, "Updating the web app").

## If the bridge ever breaks

Delete the one `<script>` line and the APK degrades gracefully to a
plain WebView wrapper: music plays while the app is open, exactly like
the PWA. Nothing in Flute depends on the bridge.
