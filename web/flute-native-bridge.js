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
 *
 * v2 (2026-12-03): InnerTube. The bridge now exposes Promise wrappers
 * around the native InnerTube client (FluteBridge.innerTube*):
 *   window.__fluteNativeInnerTubeSearch(query)  -> {tracks, clientUsed}
 *   window.__fluteNativeInnerTubePlay(track)    -> served {backend, itag, ...}
 *   window.__fluteNativeInnerTubeStreamUrl(id)  -> {url, itag, clientUsed}
 *   window.__fluteNativeInnerTubeSimilar(id)    -> {tracks, continuation, clientUsed}
 *   window.__fluteNativeInnerTubeRadioNext(cont) -> {tracks, continuation, clientUsed} (v2.4)
 * Each call has a 15s timeout and rejects on failure, so the web player
 * can fall back to its Piped/Invidious candidate list. The native side
 * reports which backend served each song; the web side stores it in
 * window.__fluteBackendUsed and shows it in Diagnostics. If the APK is
 * old (no innerTube* methods on FluteNative) every wrapper rejects
 * immediately and the v1.2 path runs unchanged.
 *
 * v2.6: window.__fluteStopNative() lets the web player stop ExoPlayer
 * explicitly when it switches to the YouTube IFrame player, so the two
 * engines never sound at once. A native error hands off to the web
 * player's no-skip retry chain (it parks on the track with Retry — it
 * never auto-advances on its own).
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
    window.__fluteBackendUsed = window.__fluteBackendUsed || '';

    /* ---------- v2: native InnerTube (Promise wrappers) -------------- */
    var itPending = {};            // requestId -> {resolve, reject, timer, kind}
    var itSeq = 0;
    function itHas(method) {
      try { return !!(window.FluteNative && typeof window.FluteNative[method] === 'function'); } catch (e) { return false; }
    }
    function itCall(method, args, kind) {
      return new Promise(function (resolve, reject) {
        if (!itHas(method)) { reject(new Error('native InnerTube not available (old APK)')); return; }
        var id = 'it' + (++itSeq) + '_' + Date.now();
        var timer = setTimeout(function () {
          if (itPending[id]) { delete itPending[id]; reject(new Error('InnerTube timeout 15s (' + kind + ')')); }
        }, 15000);
        itPending[id] = { resolve: resolve, reject: reject, timer: timer, kind: kind };
        try {
          /* Explicit calls, not .apply(): JavascriptInterface methods
             are not guaranteed to support Function.prototype.apply in
             every WebView. */
          if (method === 'innerTubeSearch') window.FluteNative.innerTubeSearch(args[0], id);
          else if (method === 'innerTubeStreamUrl') window.FluteNative.innerTubeStreamUrl(args[0], id);
          else if (method === 'innerTubeSimilar') window.FluteNative.innerTubeSimilar(args[0], id);
          else if (method === 'innerTubeRadioNext') window.FluteNative.innerTubeRadioNext(args[0], id);
          else throw new Error('unknown native method ' + method);
        }
        catch (e) { clearTimeout(timer); delete itPending[id]; reject(e); }
      });
    }
    function itSettle(id, err, value) {
      var p = itPending[id]; if (!p) return;
      clearTimeout(p.timer); delete itPending[id];
      if (err) p.reject(new Error(err)); else p.resolve(value);
    }
    function itParse(jsonStr) {
      try { return JSON.parse(jsonStr); } catch (e) { return null; }
    }
    window.__fluteNativeInnerTubeSearch = function (query) {
      return itCall('innerTubeSearch', [String(query || '')], 'search').then(function (o) {
        if (o && o.error) throw new Error(o.error);
        return o;
      });
    };
    window.__fluteNativeInnerTubeStreamUrl = function (videoId) {
      return itCall('innerTubeStreamUrl', [String(videoId || '')], 'stream').then(function (o) {
        if (!o || !o.url) throw new Error((o && o.error) || 'InnerTube: no stream URL');
        return o;
      });
    };
    window.__fluteNativeInnerTubeSimilar = function (videoId) {
      return itCall('innerTubeSimilar', [String(videoId || '')], 'similar').then(function (o) {
        if (o && o.error) throw new Error(o.error);
        return o;
      });
    };
    /* v2.2: native connection probe for Diagnostics. The native client
       answers directly (no WebView fetch), so a working probe while the
       web fetch is blocked proves the phone's WebView/network is the
       problem, not YouTube. */
    window.__fluteNativeInnerTubeProbe = function () {
      return new Promise(function (resolve, reject) {
        if (!itHas('innerTubeProbe')) { reject(new Error('native probe not available (old APK)')); return; }
        var id = 'it' + (++itSeq) + '_' + Date.now();
        var timer = setTimeout(function () {
          if (itPending[id]) { delete itPending[id]; reject(new Error('InnerTube probe timeout 10s')); }
        }, 10000);
        itPending[id] = { resolve: resolve, reject: reject, timer: timer, kind: 'probe' };
        try { window.FluteNative.innerTubeProbe(id); }
        catch (e) { clearTimeout(timer); delete itPending[id]; reject(e); }
      });
    };
    /* Play via native InnerTube: resolves the stream natively, hands it
       straight to ExoPlayer, and reports the backend. Rejects on any
       failure so the web player can fall back to Piped/Invidious. */
    window.__fluteNativeInnerTubePlay = function (track) {
      if (!track || !track.videoId) return Promise.reject(new Error('no videoId'));
      return new Promise(function (resolve, reject) {
        if (!itHas('innerTubePlay')) { reject(new Error('native InnerTube not available (old APK)')); return; }
        var id = 'it' + (++itSeq) + '_' + Date.now();
        /* v2.4: 30s, not 15s — the player ladder now has 4 clients and the
           native PLAYER_DEADLINE is 25s; a 15s bridge timeout would cut
           the ladder short (ANDROID_VR usually answers first anyway). */
        var timer = setTimeout(function () {
          if (itPending[id]) { delete itPending[id]; reject(new Error('InnerTube timeout 30s (play)')); }
        }, 30000);
        itPending[id] = { resolve: resolve, reject: reject, timer: timer, kind: 'play' };
        try {
          window.FluteNative.innerTubePlay(track.videoId, track.title || '', track.uploader || '',
            track.thumbnail || '', Math.round((track.duration || 0) * 1000), id);
        } catch (e) { clearTimeout(timer); delete itPending[id]; reject(e); }
      });
    };
    window.__fluteNativeInnerTubeSetNext = function (track) {
      try {
        if (itHas('innerTubeSetNext') && track && track.videoId) {
          window.FluteNative.innerTubeSetNext(track.videoId, track.title || '', track.uploader || '',
            track.thumbnail || '', Math.round((track.duration || 0) * 1000));
          return true;
        }
      } catch (e) { /* fall through to Piped prefetch */ }
      return false;
    };
    /* Callbacks FROM native (called via evaluateJavascript). */
    window.__fluteInnerTubeSearchResult = function (jsonStr) {
      var o = itParse(jsonStr); if (o) itSettle(o.requestId, null, o);
    };
    window.__fluteInnerTubeStreamResult = function (jsonStr) {
      var o = itParse(jsonStr); if (o) itSettle(o.requestId, null, o);
    };
    window.__fluteInnerTubeSimilarResult = function (jsonStr) {
      var o = itParse(jsonStr); if (o) itSettle(o.requestId, null, o);
    };
    /* v2.4 RDAMVM radio: spend a saved continuation token for the next
       batch. Rejects on timeout so the web player falls back to
       Piped/Invidious related videos. */
    window.__fluteNativeInnerTubeRadioNext = function (continuation) {
      return itCall('innerTubeRadioNext', [String(continuation || '')], 'radio-next');
    };
    window.__fluteInnerTubeRadioNextResult = function (jsonStr) {
      var o = itParse(jsonStr); if (o) itSettle(o.requestId, null, o);
    };
    window.__fluteInnerTubeProbeResult = function (jsonStr) {
      var o = itParse(jsonStr); if (o) itSettle(o.requestId, null, o);
    };
    window.__fluteInnerTubeServed = function (jsonStr) {
      var o = itParse(jsonStr);
      if (o) {
        window.__fluteBackendUsed = 'InnerTube/' + (o.clientUsed || o.backend || '?')
          + ' · itag ' + (o.itag || '?') + (o.bitrate ? ' · ' + Math.round(o.bitrate / 1000) + 'kbps' : '');
        nativeActive = true; nativeState = 'playing';
        setNativeFlags(true, '');
        try { if (typeof setPlayIcons === 'function') setPlayIcons(true); } catch (e) {}
        itSettle(o.requestId, null, o);
      }
    };
    window.__fluteInnerTubeFailed = function (requestId, reason) {
      window.__fluteBackendUsed = '';
      itSettle(requestId, reason || 'InnerTube failed');
    };
    window.__fluteHasNativeInnerTube = function () { return itHas('innerTubePlay'); };

    /* v1.2: expose native state to the web player so it can tell a real
       native failure apart from a harmless WebView metadata-load error.
       The web audio-error handler ignores errors while native is playing
       this exact URL. __fluteForceWebAudio is a one-shot flag the web
       player sets when it wants a candidate played by the plain WebView
       <audio> instead of ExoPlayer (after native failed on every shape). */
    function setNativeFlags(active, url) {
      window.__fluteNativeActive = active;
      window.__fluteNativePlayingUrl = active ? url : '';
    }

    /* v2.6: stop ExoPlayer explicitly when the web player switches to the
       YouTube IFrame player, so the two engines never overlap. */
    window.__fluteStopNative = function () {
      try { if (window.FluteNative) window.FluteNative.stop(); } catch (e) {}
      nativeActive = false;
      nativeState = 'idle';
      nativeActiveUrl = '';
      setNativeFlags(false, '');
    };

    function track() { return (typeof current !== 'undefined') ? current : null; }

    /* ---------- hand the next track to native so it can auto-advance ---- */
    function prefetchNext() {
      try {
        if (!window.FluteNative || !nativeActive || !queue || !queue.length) return;
        var n = queue[(qi + 1) % queue.length];
        if (!n || (track() && vidOf(n) === vidOf(track()))) return;
        var id = vidOf(n);
        // v2: prefetch the next track via native InnerTube first; if that
        // fails, fall back to the v1.2 Piped/Invidious resolver.
        if (window.__fluteNativeInnerTubeSetNext && window.__fluteNativeInnerTubeSetNext(n)) return;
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
      /* v1.2 one-shot WebView fallback: the web player sets this when it
         wants this candidate played by the plain <audio> element (native
         already failed on every shape). Clear it and go straight to origPlay. */
      if (window.__fluteForceWebAudio) {
        window.__fluteForceWebAudio = false;
        if (nativeActive) {
          try { window.FluteNative.stop(); } catch (e) {}
          nativeActive = false;
          nativeState = 'idle';
          nativeActiveUrl = '';
          setNativeFlags(false, '');
        }
        return origPlay();
      }
      if (window.FluteNative && url && url.indexOf('blob:') !== 0) {
        if (nativeState === 'playing' && url === nativeActiveUrl) {
          return Promise.resolve(); // already playing this one natively
        }
        if (nativeState === 'paused' && url === nativeActiveUrl) {
          window.FluteNative.resume();
          nativeState = 'playing';
          setPlayIcons(true);
          setNativeFlags(true, url);
          return Promise.resolve();
        }
        nativeActive = true;
        nativeActiveUrl = url;
        nativeState = 'playing';
        setNativeFlags(true, url);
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
          setNativeFlags(false, '');
        }
        window.FluteNative.keepAliveStart(t ? t.title : 'Flute', t ? t.uploader : '');
      }
      nativeActive = false;
      nativeState = 'idle';
      setNativeFlags(false, '');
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
      setNativeFlags(!!playing, playing ? nativeActiveUrl : '');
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
          setNativeFlags(true, audio.src || '');
          prefetchNext();
        }
      } catch (e) { /* ignore */ }
    };

    // Native playlist ran out (no next track was queued) — radio keeps
    // playing with similar songs if it is on.
    window.__fluteNativeEnded = function () {
      nativeActive = false;
      nativeState = 'idle';
      setNativeFlags(false, '');
      setPlayIcons(false);
      if (typeof window.__fluteRadioNext === 'function') window.__fluteRadioNext();
    };

    /* v1.2: a native error used to be a dead end ("Stream failed — try
       another song"). Now it hands the real error detail to the web player,
       which walks the candidate list (next shape/backend, then the plain
       WebView player) and parks on the track with Retry if nothing works
       (v2.6 no-skip: it never auto-advances on its own). */
    window.__fluteNativeError = function (detail) {
      nativeActive = false;
      nativeState = 'idle';
      setNativeFlags(false, '');
      setPlayIcons(false);
      if (typeof window.__fluteTryNextCandidate === 'function') {
        window.__fluteTryNextCandidate('native: ' + (detail || 'ExoPlayer error'));
      } else if (typeof toast === 'function') {
        toast('Stream failed — try another song');
      }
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
