package com.flute.music;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Mix Song — a SECOND song playing over the main one, native only.
 *
 * Self-contained and deletable: delete this file plus the mix*
 * block in FluteBridge (and the guard inside setVolumeNative) and
 * the feature is gone. Nothing else in the app knows it exists.
 *
 * Isolation contract (do not break):
 *  - Own ExoPlayer instance. NO MediaSession, NO notification, NO
 *    receiver, NO notification channel, NO manifest entry — the
 *    main player's card / lock screen / headset routing stay the
 *    only ones (MEDIA_BUTTON count stays 1).
 *  - Audio focus is NOT requested or abandoned here
 *    (handleAudioFocus=false): the main player owns focus, this
 *    player just rides along under it. A focus loss that pauses /
 *    ducks the main song therefore does not pause this one — the
 *    web side owns stopping the mix when the main song stops.
 *  - Queue / window / notification / session / headphone code is
 *    never touched. The only main-player interaction is the main
 *    gain, applied through the MainGainSetter the bridge supplies
 *    (MainActivity.setNativeVolume -> mediaController.setVolume),
 *    and restored to 1 on stop / error / natural end.
 *
 * Stream resolution mirrors the main urgent path in miniature:
 * fully-downloaded cache hit, then FluteStreamResolver.Cache.getForUrgent,
 * then FluteStreamResolver.extractAudio (urgent — a mix start is a user
 * tap), with the aged cached link as last resort if extraction
 * fails. The data source mirrors FlutePlaybackService.buildPlayer:
 * DefaultHttpDataSource stamped with the default (NewPipe) UA —
 * YouTube's CDN 403s a mismatched UA — wrapped in the shared
 * FluteAudioCache CacheDataSource, media item keyed by bare
 * videoId, so a downloaded / already-streamed second song plays
 * from disk and a streamed one is cached under its videoId.
 *
 * Threading: bridge calls arrive on a background thread. Flags the
 * web polls (active / playing / position / duration / error) are
 * volatile snapshots refreshed by a 100ms main-thread tick, so
 * mixStatus() never touches the player off its looper. Every
 * player operation is posted to the main looper. A generation
 * counter guards stale extraction callbacks: start/stop/error/end
 * bump it, and a callback from an older generation is discarded
 * (its URL is still cached — that part is harmless and useful).
 *
 * Volumes / crossfade / range persist across mixStart calls (they
 * are mix settings, settable before or after start); the web
 * clears a range with mixSetSecondRange(0, 0). Defaults: volumes
 * 1/1, balance 0.5 (both full), range full track.
 */
public final class MixSongPlayer {

    /** Applies a gain (0..1) to the MAIN player. Implemented by
     *  FluteBridge via MainActivity.setNativeVolume. Always called
     *  on the main thread. */
    public interface MainGainSetter {
        void setMainGain(float gain01);
    }

    // One instance for the process: the bridge is recreated with
    // the activity, and a second song started before a recreate
    // must stay stoppable from the new bridge instead of playing
    // on orphaned. Holds only the application context; the gain
    // setter is refreshed on every bridge mix* call.
    private static MixSongPlayer sInstance;

    public static synchronized MixSongPlayer get(Context ctx,
                                                 MainGainSetter setter) {
        if (sInstance == null) {
            sInstance = new MixSongPlayer(ctx.getApplicationContext());
        }
        if (setter != null) sInstance.mainGainSetter = setter;
        return sInstance;
    }

    /** Existing instance or null — for the setVolumeNative guard,
     *  which must not create the player just to check it. */
    public static synchronized MixSongPlayer peek() {
        return sInstance;
    }

    /** Night hunt 2026-12-20: exit-path stop. This player has no
     *  service/session/card of its own, so when the main playback
     *  service ends for good (task removed / hard stop / destroy)
     *  nothing else stopped the second song — it kept playing
     *  (range-looping, even) with no notification to stop it from
     *  while the process lingered. No-op when inactive, so the
     *  overlapping exit paths can all call it. */
    public static void stopIfActive(String reason) {
        MixSongPlayer mix = peek();
        if (mix != null && mix.isActive()) {
            DiagnosticsLog.log("MIX", "mixStop (" + reason + ")");
            mix.stop();
        }
    }

    private final Context appContext;
    private volatile MainGainSetter mainGainSetter;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger generation = new AtomicInteger(0);

    // --- web-visible snapshot (volatile; status reads these) ---
    private volatile boolean active = false;
    private volatile boolean playingSnap = false;
    private volatile double positionSnapSec = 0;
    private volatile double durationSnapSec = 0;
    private volatile String errorSnap = "";

    // --- mix settings (persist across starts) ---
    private volatile float mainVolume01 = 1f;
    private volatile float secondVolume01 = 1f;
    private volatile float balance01 = 0.5f;
    private volatile float rangeStartSec = 0f;
    private volatile float rangeEndSec = 0f; // <= 0 = full track

    // --- main-thread-only player state ---
    private ExoPlayer player;
    private String currentVideoId = "";
    private int itemGeneration = -1;
    private boolean itemSet = false;
    private boolean paused = false;
    private float pendingSeekSec = -1f; // < 0 = none
    private long extractedDurationSec = 0;
    private String currentTitle = "";
    private String currentArtist = "";
    private String currentArtworkUrl = "";
    private String currentFormatClass = "";
    private int streamRetryAttempts = 0;
    private int tickCount = 0;

    private MixSongPlayer(Context appContext) {
        this.appContext = appContext;
    }

    // ------------------------------------------------------------------
    // Gain maths
    // ------------------------------------------------------------------

    private static float clamp01(float v, float nanFallback) {
        if (Float.isNaN(v)) return nanFallback;
        return Math.max(0f, Math.min(1f, v));
    }

    /**
     * Equal-power-ish crossfade, normalised so the centre is full
     * for BOTH songs (a mix, not a DJ fade): balance 0 = main
     * only, 0.5 = both full, 1 = second only. cos/sin law scaled
     * by 1/cos(pi/4) and capped at 1.
     */
    private float mainFactor() {
        double f = Math.cos(balance01 * Math.PI / 2.0) / Math.cos(Math.PI / 4.0);
        return (float) Math.min(1.0, f);
    }

    private float secondFactor() {
        double f = Math.sin(balance01 * Math.PI / 2.0) / Math.cos(Math.PI / 4.0);
        return (float) Math.min(1.0, f);
    }

    /** Gain the main player should be at right now. Read by the
     *  FluteBridge.setVolumeNative guard so a web repin of
     *  setVolumeNative(1) re-applies this instead of clobbering
     *  the mix duck. */
    public float effectiveMainGain() {
        return clamp01(mainVolume01 * mainFactor(), 1f);
    }

    private float effectiveSecondGain() {
        // Half Volume: second song halves too, else it shouts
        // over the halved main song.
        return clamp01(secondVolume01 * secondFactor()
                * FlutePlaybackService.halfGainFactor(appContext), 1f);
    }
    /** Half Volume toggled: reapply both gains live. */
    public void refreshGains() { postApplyGains(); }

    public boolean isActive() {
        return active;
    }

    // ------------------------------------------------------------------
    // Bridge entry points (any thread)
    // ------------------------------------------------------------------

    public void start(final String videoId, final String title,
                      final String artist, final String artworkUrl) {
        final int gen = generation.incrementAndGet();
        if (videoId == null || videoId.trim().isEmpty()) {
            boolean wasActive = active;
            active = false;
            playingSnap = false;
            errorSnap = "no video id";
            mainHandler.post(() -> {
                if (gen == generation.get()) teardownSecond(wasActive);
            });
            return;
        }
        active = true;
        playingSnap = false;
        positionSnapSec = 0;
        durationSnapSec = 0;
        errorSnap = "";
        DiagnosticsLog.log("MIX", "mixStart \"" + videoId + "\"");
        mainHandler.post(() -> {
            if (gen != generation.get() || !active) return;
            paused = false;
            pendingSeekSec = -1f;
            extractedDurationSec = 0;
            streamRetryAttempts = 0;
            currentFormatClass = "";
            currentTitle = title == null ? "" : title;
            currentArtist = artist == null ? "" : artist;
            currentArtworkUrl = artworkUrl == null ? "" : artworkUrl;
            currentVideoId = videoId;
            stopItemLocked();
            applyGainsLocked();
            startTickLocked();
            resolveAndPlayLocked(gen, videoId, title, artist, artworkUrl);
        });
    }

    public void stop() {
        final int gen = generation.incrementAndGet();
        boolean wasActive = active;
        active = false;
        playingSnap = false;
        positionSnapSec = 0;
        if (wasActive) DiagnosticsLog.log("MIX", "mixStop");
        mainHandler.post(() -> {
            if (gen != generation.get()) return;
            // Restore the main gain only if the mix actually owned
            // it — a stray mixStop must not clobber a main gain the
            // web set for its own reasons.
            teardownSecond(wasActive);
        });
    }

    public void setVolumes(float main01, float second01) {
        mainVolume01 = clamp01(main01, 1f);
        secondVolume01 = clamp01(second01, 1f);
        postApplyGains();
    }

    public void setCrossfade(float balance) {
        balance01 = clamp01(balance, 0.5f);
        postApplyGains();
    }

    public void seekSecond(final float sec) {
        if (Float.isNaN(sec)) return;
        final float target = Math.max(0f, sec);
        mainHandler.post(() -> {
            if (!active) return;
            if (itemSet && player != null) {
                try { player.seekTo((long) (target * 1000f)); }
                catch (Throwable ignored) {}
                positionSnapSec = target;
            } else {
                // Still extracting: applied when the item lands.
                pendingSeekSec = target;
            }
        });
    }

    /**
     * Loop segment startSec..endSec. endSec <= 0 (or <= startSec)
     * = full track from startSec. If the playhead is outside the
     * segment when this is set, it jumps to startSec so the loop
     * is what plays; before the item lands, startSec becomes the
     * entry point.
     */
    public void setSecondRange(float startSec, float endSec) {
        if (Float.isNaN(startSec) || Float.isNaN(endSec)) return;
        rangeStartSec = Math.max(0f, startSec);
        rangeEndSec = endSec;
        mainHandler.post(() -> {
            if (!active || !itemSet || player == null) return;
            try {
                long posMs = player.getCurrentPosition();
                long startMs = (long) (rangeStartSec * 1000f);
                long endMs = (long) (rangeEndSec * 1000f);
                boolean bounded = endMs > startMs;
                if (posMs < startMs || (bounded && posMs >= endMs)) {
                    player.seekTo(startMs);
                    positionSnapSec = rangeStartSec;
                }
            } catch (Throwable ignored) {}
        });
    }

    public void pauseSecond() {
        mainHandler.post(() -> {
            paused = true;
            if (player != null && itemSet) {
                try { player.setPlayWhenReady(false); }
                catch (Throwable ignored) {}
            }
            playingSnap = false;
        });
    }

    public void resumeSecond() {
        mainHandler.post(() -> {
            paused = false;
            if (active && player != null && itemSet) {
                try { player.setPlayWhenReady(true); }
                catch (Throwable ignored) {}
            }
        });
    }

    /** {active, playing, positionSec, durationSec, error} from the
     *  volatile snapshot — safe on the bridge thread, never touches
     *  the player. Position/duration refresh on the 100ms tick. */
    public String statusJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("active", active);
            o.put("playing", active && playingSnap);
            o.put("positionSec", round3(positionSnapSec));
            o.put("durationSec", round3(durationSnapSec));
            o.put("error", errorSnap == null ? "" : errorSnap);
            return o.toString();
        } catch (Throwable ignored) {
            return inactiveStatusJson();
        }
    }

    public static String inactiveStatusJson() {
        return "{\"active\":false,\"playing\":false,"
                + "\"positionSec\":0,\"durationSec\":0,\"error\":\"\"}";
    }

    private static double round3(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v) || v < 0) return 0;
        return Math.round(v * 1000.0) / 1000.0;
    }

    // ------------------------------------------------------------------
    // Main-thread internals ("Locked" = main looper only)
    // ------------------------------------------------------------------

    private void postApplyGains() {
        // Settings stored before a start apply on that start; while
        // inactive the main gain belongs to the web repin, not us.
        mainHandler.post(() -> {
            if (active) applyGainsLocked();
        });
    }

    private void applyGainsLocked() {
        if (player != null) {
            try { player.setVolume(effectiveSecondGain()); }
            catch (Throwable ignored) {}
        }
        MainGainSetter setter = mainGainSetter;
        if (setter != null) {
            try { setter.setMainGain(effectiveMainGain()); }
            catch (Throwable ignored) {}
        }
    }

    private void restoreMainGainLocked() {
        MainGainSetter setter = mainGainSetter;
        if (setter != null) {
            try { setter.setMainGain(1f); }
            catch (Throwable ignored) {}
        }
    }

    /** Stop the second song only. The main song, its session and
     *  its queue are never touched; only its gain is restored. */
    private void teardownSecond(boolean restoreMainGain) {
        stopTickLocked();
        stopItemLocked();
        playingSnap = false;
        if (restoreMainGain) restoreMainGainLocked();
    }

    private void stopItemLocked() {
        itemSet = false;
        itemGeneration = -1;
        if (player != null) {
            try {
                player.setPlayWhenReady(false);
                player.stop();
                player.clearMediaItems();
            } catch (Throwable ignored) {}
            // Leak hunt 2026-12-24: the singleton kept its idle
            // ExoPlayer (decoder, loader threads, wake mode)
            // forever after the first mix. Release it; the next
            // mixStart rebuilds via ensurePlayerLocked. All
            // player readers already null-check (tick/seek/status),
            // and a racing new start skips this teardown via the
            // generation guard in stop().
            try { player.release(); } catch (Throwable ignored) {}
            player = null;
        }
    }

    private void failLocked(int gen, String message) {
        if (gen != generation.get()) return;
        generation.incrementAndGet();
        active = false;
        playingSnap = false;
        errorSnap = message == null || message.isEmpty()
                ? "mix playback failed" : message;
        DiagnosticsLog.log("MIX", "mix error for \"" + currentVideoId
                + "\": " + errorSnap);
        teardownSecond(true);
    }

    // --- stream resolution (mirrors the main urgent path) ---

    private void resolveAndPlayLocked(final int gen, final String videoId,
                                      final String title, final String artist,
                                      final String artworkUrl) {
        // Fully downloaded: stored URL + videoId cache key plays
        // from disk even though the signed URL has expired.
        try {
            FluteAudioCache.DownloadEntry dl =
                    FluteAudioCache.getDownload(appContext, videoId);
            if (dl != null && dl.url != null && !dl.url.isEmpty()
                    && FluteAudioCache.isFullyCached(appContext, videoId, dl.bytes)) {
                DiagnosticsLog.log("MIX", "download cache hit for \""
                        + videoId + "\" — no extraction");
                playUrlLocked(gen, videoId, dl.url, title, artist, artworkUrl, 0, "", null);
                return;
            }
        } catch (Throwable ignored) {
        }
        // Urgent cache read: an aged opus/m4a link is the one that
        // 403s, so past the urgent age we extract fresh and keep
        // the aged entry only as a last resort (same rule as a
        // main-song tap).
        FluteStreamResolver.Cache.Entry cached = FluteStreamResolver.Cache.getForUrgent(videoId);
        if (cached != null) {
            DiagnosticsLog.log("MIX", "stream URL cache hit for \"" + videoId + "\"");
            playUrlLocked(gen, videoId, cached.url, title, artist,
                    artworkUrl, cached.durationSec, cached.formatClass,
                    cached.userAgent);
            return;
        }
        final FluteStreamResolver.Cache.Entry agedFallback = FluteStreamResolver.Cache.peek(videoId);
        FluteStreamResolver.extractAudioProtected(videoId, result -> {
            // Cache a good URL even if this mix was stopped or
            // replaced meanwhile — the main queue may use it. Only
            // playback is generation-guarded.
            if (result != null && result.url != null && !result.url.isEmpty()) {
                FluteStreamResolver.Cache.putResult(videoId, result);
                if (gen != generation.get() || !active) return;
                playUrlLocked(gen, videoId, result.url, title, artist,
                        artworkUrl, result.durationSec, result.formatClass,
                        result.userAgent);
                return;
            }
            if (gen != generation.get() || !active) return;
            // Cancellation is not failure (recheck hissa-C
            // 2026-12-24, same rule as bridge/service): a
            // superseded/destroyed extraction must not resurrect
            // the aged link; failLocked below is the terminal.
            String mixErr = result != null && result.error != null
                    ? result.error : "";
            if (agedFallback != null
                    && !mixErr.contains("superseded")
                    && !mixErr.contains("promoted to urgent")
                    && !mixErr.contains("service destroyed")
                    && !agedFallback.isExpired(System.currentTimeMillis())
                    && !FluteStreamResolver.isFormatDead(videoId,
                            agedFallback.formatClass)) {
                DiagnosticsLog.log("MIX", "fresh extraction failed for \""
                        + videoId + "\" — aged cached link as last resort");
                playUrlLocked(gen, videoId, agedFallback.url, title, artist,
                        artworkUrl, agedFallback.durationSec, agedFallback.formatClass,
                        agedFallback.userAgent);
                return;
            }
            String err = result != null && result.error != null
                    && !result.error.isEmpty()
                    ? result.error : "could not extract stream";
            failLocked(gen, err);
        });
    }

    /** UA the current second-song URL was fetched with; read by
     *  the data-source factory at request time (InnerTube fast
     *  path URLs 403 under the default Chrome UA). */
    private volatile String currentUserAgent =
            FlutePlaybackService.getDefaultUserAgent();

    private void playUrlLocked(int gen, String videoId, String url,
                               String title, String artist,
                               String artworkUrl, long durationSec,
                               String formatClass, String userAgent) {
        if (gen != generation.get() || !active) return;
        if (url == null || url.isEmpty()) {
            failLocked(gen, "empty stream url");
            return;
        }
        try {
            ExoPlayer p = ensurePlayerLocked();
            extractedDurationSec = durationSec;
            currentFormatClass = formatClass == null ? "" : formatClass;
            if (durationSec > 0) durationSnapSec = durationSec;
            MediaMetadata.Builder meta = new MediaMetadata.Builder()
                    .setTitle(title == null ? "" : title)
                    .setArtist(artist == null ? "" : artist);
            if (artworkUrl != null && !artworkUrl.isEmpty()) {
                meta.setArtworkUri(Uri.parse(artworkUrl));
            }
            // Format-mix guard + range param (20-audit native):
            // same bare-videoId key as the main player, so the
            // same head guard applies; range= was missing here.
            FlutePlaybackService.cancelPrecacheFor(videoId,
                    "mix playback open");
            FluteAudioCache.guardPlaybackFormat(appContext, videoId,
                    url, formatClass);
            MediaItem item = new MediaItem.Builder()
                    .setMediaId("mix:" + videoId)
                    .setUri(Uri.parse(
                            FluteStreamResolver.withRangeParam(url)))
                    // Same bare-videoId cache key as the main player:
                    // downloaded bytes are found, streamed bytes are
                    // shared. (Mixing the SAME song as the main one
                    // means two readers/writers on one cache key —
                    // CacheDataSource degrades to upstream reads on
                    // a locked span; phone-test that case.)
                    .setCustomCacheKey(videoId)
                    .setMediaMetadata(meta.build())
                    .build();
            currentUserAgent = userAgent != null && !userAgent.isEmpty()
                    ? userAgent
                    : FlutePlaybackService.getDefaultUserAgent();
            itemGeneration = gen;
            itemSet = true;
            p.setVolume(effectiveSecondGain());
            p.setMediaItem(item);
            p.prepare();
            float entrySec = pendingSeekSec >= 0
                    ? pendingSeekSec : rangeStartSec;
            pendingSeekSec = -1f;
            if (entrySec > 0) p.seekTo((long) (entrySec * 1000f));
            positionSnapSec = entrySec;
            p.setPlayWhenReady(!paused);
            DiagnosticsLog.log("MIX", "second song playing \"" + videoId
                    + "\" from " + entrySec + "s");
        } catch (Throwable t) {
            failLocked(gen, "mix player failed: " + t.getMessage());
        }
    }


    /** Source error (2000/2004, e.g. opus 403 at 0:05): the mix
     *  used to die here while the main engine swapped format.
     *  Retry up to twice: instant stashed alternate first, else
     *  fresh extraction (failed format marked per-video so the
     *  extractor picks the other class). Resume at error pos. */
    private boolean retryStreamLocked(PlaybackException error) {
        if (streamRetryAttempts >= 2 || currentVideoId.isEmpty()) return false;
        if (error.errorCode != 2000 && error.errorCode != 2004) return false;
        streamRetryAttempts++;
        final int gen = generation.get();
        final String videoId = currentVideoId;
        final float resumeSec = (float) Math.max(0, positionSnapSec);
        String failedClass = currentFormatClass;
        if (failedClass.isEmpty()) {
            // Infer from cache entry format if known via URL class
            failedClass = "";
        }
        // Hunt 2026-12-23: only a real HTTP 403/410 dead-marks
        // the format (30m) + evicts the cached link, exactly like
        // the main engine. A network/parser 2000/2004 used to
        // poison a healthy format and throw away a good link.
        int httpCode = 0;
        for (Throwable t = error.getCause(); t != null; t = t.getCause()) {
            if (t instanceof HttpDataSource.InvalidResponseCodeException) {
                httpCode = ((HttpDataSource.InvalidResponseCodeException) t)
                        .responseCode;
                break;
            }
        }
        boolean deadLink = httpCode == 403 || httpCode == 410;
        String marked = deadLink
                ? FluteStreamResolver.markStreamFailed(videoId, failedClass)
                : failedClass;
        if (deadLink) FluteStreamResolver.Cache.invalidate(videoId);
        DiagnosticsLog.log("MIX", "second song stream error " + error.errorCode
                + " at " + resumeSec + "s — retry " + streamRetryAttempts
                + "/2 alternate format (failed=" + marked + ")");
        pendingSeekSec = resumeSec;
        FluteStreamResolver.AudioResult alt =
                FluteStreamResolver.takeFreshAlternate(videoId, marked);
        if (alt != null && alt.url != null && !alt.url.isEmpty()) {
            FluteStreamResolver.Cache.putResult(videoId, alt);
            FluteStreamResolver.noteChosenFormat(videoId, alt.formatClass);
            playUrlLocked(gen, videoId, alt.url, currentTitle, currentArtist,
                    currentArtworkUrl, alt.durationSec, alt.formatClass,
                    alt.userAgent);
            return true;
        }
        stopItemLocked();
        FluteStreamResolver.extractAudioProtected(videoId, result -> {
            if (gen != generation.get() || !active) return;
            if (result != null && result.url != null && !result.url.isEmpty()) {
                FluteStreamResolver.Cache.putResult(videoId, result);
                pendingSeekSec = resumeSec;
                playUrlLocked(gen, videoId, result.url, currentTitle,
                        currentArtist, currentArtworkUrl,
                        result.durationSec, result.formatClass,
                        result.userAgent);
                return;
            }
            failLocked(gen, "mix stream error " + error.errorCode
                    + ": retry extraction failed");
        });
        return true;
    }

    private ExoPlayer ensurePlayerLocked() {
        if (player != null) return player;
        // Mirror FlutePlaybackService.buildPlayer's data source:
        // fresh DefaultHttpDataSource per request stamped with the
        // UA the URL was fetched with (currentUserAgent, set in
        // playUrlLocked before prepare), cross-protocol redirects
        // allowed, wrapped in the shared audio cache.
        DataSource.Factory httpFactory =
                () -> new DefaultHttpDataSource.Factory()
                        .setUserAgent(currentUserAgent)
                        .setAllowCrossProtocolRedirects(true)
                        .setConnectTimeoutMs(8000)
                        .setReadTimeoutMs(8000)
                        .createDataSource();
        DataSource.Factory cacheFactory =
                FluteAudioCache.newCacheDataSourceFactory(appContext, httpFactory);
        DefaultMediaSourceFactory mediaSourceFactory =
                new DefaultMediaSourceFactory(cacheFactory);
        // Fail-fast on a dead stream URL, same as the main player:
        // a 403/404/410/416 googlevideo URL never heals by
        // retrying it, so surface the error (and restore the main
        // gain) at once instead of burning seconds of retries.
        mediaSourceFactory.setLoadErrorHandlingPolicy(
                new DefaultLoadErrorHandlingPolicy() {
                    @Override
                    public long getRetryDelayMsFor(
                            LoadErrorHandlingPolicy.LoadErrorInfo info) {
                        Throwable t = info.exception;
                        while (t != null) {
                            if (t instanceof HttpDataSource
                                    .InvalidResponseCodeException) {
                                int code = ((HttpDataSource
                                        .InvalidResponseCodeException) t)
                                        .responseCode;
                                if (code == 403 || code == 404
                                        || code == 410 || code == 416) {
                                    return C.TIME_UNSET;
                                }
                                break;
                            }
                            t = t.getCause();
                        }
                        return super.getRetryDelayMsFor(info);
                    }
                });
        player = new ExoPlayer.Builder(appContext)
                .setMediaSourceFactory(mediaSourceFactory)
                // Same music tuning as the main player; the back
                // buffer is what makes a range-loop seek back to
                // the segment start instant.
                .setLoadControl(new DefaultLoadControl.Builder()
                        .setBufferDurationsMs(20_000, 30_000, 500, 2_500)
                        .setBackBuffer(30_000, true)
                        .build())
                .setAudioAttributes(
                        new AudioAttributes.Builder()
                                .setUsage(C.USAGE_MEDIA)
                                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                                .build(),
                        // Main player owns audio focus. Never
                        // request/abandon it from here.
                        /* handleAudioFocus= */ false)
                // Headphones unplug: pause with the main song
                // instead of blasting the second song from the
                // speaker. (Resume is the web's call.)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build();
        player.addListener(new Player.Listener() {
            @Override
            public void onPlayerError(PlaybackException error) {
                // A late error from an item already stopped /
                // replaced must not kill the current mix.
                if (itemGeneration != generation.get() || !active) return;
                // The URL that just failed must not be handed out
                // again from the cache on the next mixStart. Only
                // this video's entry — no global format-health
                // marks, those belong to the main engine.
                try {
                    if (player != null && player.getCurrentPosition() > 0) {
                        positionSnapSec = player.getCurrentPosition() / 1000.0;
                    }
                } catch (Throwable ignored) {}
                if (retryStreamLocked(error)) return;
                if (!currentVideoId.isEmpty()) {
                    FluteStreamResolver.Cache.invalidate(currentVideoId);
                }
                failLocked(generation.get(),
                        "mix stream error " + error.errorCode
                                + ": " + error.getMessage());
            }

            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (playbackState != Player.STATE_ENDED) return;
                if (itemGeneration != generation.get() || !active) return;
                long startMs = (long) (rangeStartSec * 1000f);
                long endMs = (long) (rangeEndSec * 1000f);
                long durMs = player != null ? player.getDuration()
                        : C.TIME_UNSET;
                if (durMs != C.TIME_UNSET
                        && startMs < durMs) {
                    // A loop segment whose end sits past the track
                    // end: the segment is the intent, loop it.
                    try {
                        player.seekTo(startMs);
                        player.setPlayWhenReady(!paused);
                    } catch (Throwable ignored) {}
                    positionSnapSec = rangeStartSec;
                    return;
                }
                // Full track ended: stop the second song only,
                // restore the main gain, main song plays on.
                generation.incrementAndGet();
                active = false;
                playingSnap = false;
                if (durMs != C.TIME_UNSET && durMs > 0) {
                    positionSnapSec = durMs / 1000.0;
                    durationSnapSec = durMs / 1000.0;
                }
                DiagnosticsLog.log("MIX", "second song ended \""
                        + currentVideoId + "\"");
                teardownSecond(true);
            }
        });
        return player;
    }

    // --- 100ms tick: status snapshot + range loop + gain backstop ---

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!active) return;
            tickLocked();
            if (active) mainHandler.postDelayed(this, 100);
        }
    };

    private void startTickLocked() {
        mainHandler.removeCallbacks(tick);
        tickCount = 0;
        mainHandler.postDelayed(tick, 100);
    }

    private void stopTickLocked() {
        mainHandler.removeCallbacks(tick);
    }

    private void tickLocked() {
        tickCount++;
        // Gain backstop (~1s): if the main MediaController was not
        // connected when the mix started, or the main player was
        // rebuilt mid-mix (volume resets to 1), the duck is
        // re-applied. Idempotent — same value, no audible step.
        if (tickCount % 10 == 0) applyGainsLocked();
        if (player == null || !itemSet) {
            playingSnap = false;
            return;
        }
        try {
            playingSnap = player.isPlaying();
            long posMs = player.getCurrentPosition();
            if (posMs >= 0) positionSnapSec = posMs / 1000.0;
            long durMs = player.getDuration();
            if (durMs != C.TIME_UNSET && durMs > 0) {
                durationSnapSec = durMs / 1000.0;
            } else if (extractedDurationSec > 0) {
                durationSnapSec = extractedDurationSec;
            }
            // Range loop: jump back to the segment start just
            // before the segment end (30ms early covers tick +
            // seek latency; the back buffer makes the seek fast
            // once the segment has played through once).
            long startMs = (long) (rangeStartSec * 1000f);
            long endMs = (long) (rangeEndSec * 1000f);
            if (endMs > startMs && posMs >= endMs - 30 && posMs > startMs) {
                player.seekTo(startMs);
                positionSnapSec = rangeStartSec;
            }
        } catch (Throwable ignored) {
        }
    }
}
