/* Flute native bridge — loaded AFTER Flute's main script, ONLY in the app.
 *
 * What it does: when this file runs inside the Flute APK, window.FluteNative
 * exists (the Android JavascriptInterface). The bridge then routes streamed
 * songs to the native ExoPlayer (background playback + lock-screen controls)
 * instead of the WebView's <audio> element. In a normal browser FluteNative
 * does not exist and this file does nothing at all — the site plays through
 * <audio> exactly as before.
 *
 * How it hooks in (no Flute code is edited): Flute's player functions and
 * state (audio, current, queue, qi, togglePlay, nextTrack, playIndex,
 * setPlayIcons, resolveStream, vidOf, thumbOf, fmtDur, isSeeking) are
 * top-level in a classic <script>, so this later script can see them and
 * wrap audio.play / audio.pause / togglePlay.
 *
 * Install: add ONE line to index.html, right after the main <script> block,
 * before </body>:
 *   <script src="flute-native-bridge.js"></script>
 * and ship this file next to index.html. See PATCH-NOTES.md.
 */
(function () {
  'use strict';
  try {
    if (typeof window === 'undefined' || !window.FluteNative) return; // browser/PWA: do nothing
    if (typeof audio === 'undefined' || !audio) return; // wrong load order: bail out safely

    var nativeState = 'idle';      // 'idle' | 'playing' | 'paused'
    var nativeActive = false;      // true while ExoPlayer owns the sound
    var nativeActiveUrl = '';      // stream URL last handed to native
    var lastNativePos = 0;         // last position reported by native (ms)

    function track() { return (typeof current !== 'undefined') ? current : null; }

    /* ---------- hand the next track to native so it can auto-advance ---- */
    function prefetchNext() {
      try {
        if (!window.FluteNative || !nativeActive || !queue || !queue.length) return;
        var n = queue[(qi + 1) % queue.length];
        if (!n || (track() && vidOf(n) === vidOf(track()))) return;
        var id = vidOf(n);
        resolveStream(id).then(function (s) {
          if (!nativeActive || !window.FluteNative) return;
          window.FluteNative.setNext(s.url, n.title, n.uploader, thumbOf(n),
            Math.round((n.duration || 0) * 1000), id);
        }).catch(function () { /* no next URL: native just ends the track */ });
      } catch (e) { /* never break the web player */ }
    }

    /* ---------- intercept audio.play / audio.pause ---------------------- */
    var origPlay = audio.play.bind(audio);
    var origPause = audio.pause.bind(audio);

    audio.play = function () {
      var url = audio.src || audio.currentSrc || '';
      var t = track();
      if (window.FluteNative && url && url.indexOf('blob:') !== 0) {
        if (nativeState === 'playing' && url === nativeActiveUrl) {
          return Promise.resolve(); // already playing this one natively
        }
        if (nativeState === 'paused' && url === nativeActiveUrl) {
          window.FluteNative.resume();
          nativeState = 'playing';
          setPlayIcons(true);
          return Promise.resolve();
        }
        nativeActive = true;
        nativeActiveUrl = url;
        nativeState = 'playing';
        window.FluteNative.play(url, t ? t.title : '', t ? t.uploader : '',
          t ? thumbOf(t) : '', Math.round(((t && t.duration) || 0) * 1000),
          t ? vidOf(t) : '');
        setPlayIcons(true);
        prefetchNext();
        return Promise.resolve();
      }
      // Offline download (blob:) or no bridge: normal WebView audio.
      // Stop any native track first so two sounds never overlap, then hold
      // a foreground service open so the download survives the lock screen.
      if (window.FluteNative && url && url.indexOf('blob:') === 0) {
        if (nativeActive) {
          window.FluteNative.stop();
          nativeActive = false;
          nativeState = 'idle';
          nativeActiveUrl = '';
        }
        window.FluteNative.keepAliveStart(t ? t.title : 'Flute', t ? t.uploader : '');
      }
      nativeActive = false;
      nativeState = 'idle';
      return origPlay();
    };

    audio.pause = function () {
      if (window.FluteNative && nativeActive) {
        if (nativeState === 'playing') {
          window.FluteNative.pause();
          nativeState = 'paused';
          setPlayIcons(false);
        }
        return;
      }
      if (window.FluteNative) window.FluteNative.keepAliveStop();
      return origPause();
    };

    /* ---------- togglePlay must talk to native, not to a paused <audio> - */
    var origTogglePlay = window.togglePlay;
    window.togglePlay = function () {
      if (window.FluteNative && nativeActive) {
        if (nativeState === 'playing') {
          window.FluteNative.pause();
          nativeState = 'paused';
          setPlayIcons(false);
        } else if (nativeState === 'paused') {
          window.FluteNative.resume();
          nativeState = 'playing';
          setPlayIcons(true);
        }
        return;
      }
      return origTogglePlay();
    };

    /* ---------- seek: the web seek bar drives the native player --------
       Compare against the last position NATIVE reported, not the last
       forwarded seek: otherwise seeking back to a position you already
       sought to once would be swallowed. */
    audio.addEventListener('seeked', function () {
      try {
        if (!window.FluteNative || !nativeActive || nativeState === 'idle') return;
        var pos = Math.round(audio.currentTime * 1000);
        if (Math.abs(pos - lastNativePos) > 1000) {
          lastNativePos = pos;
          window.FluteNative.seekTo(pos);
        }
      } catch (e) { /* ignore */ }
    });

    /* ---------- callbacks FROM native (called via evaluateJavascript) --- */
    window.__fluteNativeProgress = function (posMs, durMs) {
      try {
        lastNativePos = posMs || 0;
        if (typeof isSeeking !== 'undefined' && isSeeking) return;
        var dur = durMs || 0;
        var p = dur > 0 ? (posMs / dur) * 100 : 0;
        var seek = document.getElementById('seek');
        if (seek) seek.value = p;
        var mini = document.getElementById('miniProg');
        if (mini) mini.style.width = p + '%';
        var cur = document.getElementById('tCur');
        if (cur) cur.textContent = fmtDur(posMs / 1000);
        if (dur > 0) {
          var tot = document.getElementById('tTot');
          if (tot) tot.textContent = fmtDur(dur / 1000);
        }
      } catch (e) { /* ignore */ }
    };

    window.__fluteNativePlaying = function (playing) {
      nativeState = playing ? 'playing' : 'paused';
      setPlayIcons(!!playing);
    };

    // Native auto-advanced to the next item: make the web UI show it,
    // without starting WebView audio (autostart=false).
    window.__fluteNativeTrackChanged = function (videoId) {
      try {
        var t = track();
        if (t && vidOf(t) === videoId) {
          nativeState = 'playing';
          setPlayIcons(true);
          return;
        }
        var idx = -1;
        for (var i = 0; i < queue.length; i++) {
          if (vidOf(queue[i]) === videoId) { idx = i; break; }
        }
        if (idx >= 0) {
          nativeActive = true;
          nativeState = 'playing';
          playIndex(idx, false);
          setPlayIcons(true);
          prefetchNext();
        }
      } catch (e) { /* ignore */ }
    };

    // Native playlist ran out (no next track was queued).
    window.__fluteNativeEnded = function () {
      nativeActive = false;
      nativeState = 'idle';
      setPlayIcons(false);
    };

    window.__fluteNativeError = function () {
      nativeActive = false;
      nativeState = 'idle';
      setPlayIcons(false);
      if (typeof toast === 'function') toast('Stream failed — try another song');
    };

    // Notification buttons while a downloaded song plays in the WebView.
    window.__fluteNativeCommand = function (cmd) {
      if (cmd === 'toggle') window.togglePlay();
      else if (cmd === 'next') nextTrack();
      else if (cmd === 'prev') prevTrack();
    };
  } catch (e) {
    /* The bridge must never break the web player. */
  }
})();
