package com.flute.music;

import android.app.Notification;
import android.app.NotificationChannel;
import android.Manifest;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.media3.common.C;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.Player;
import androidx.media3.session.CommandButton;
import androidx.media3.session.DefaultMediaNotificationProvider;
import androidx.media3.session.MediaNotification;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaStyleNotificationHelper;

import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;

/**
 * v1.8.1 — custom notification provider: EXACTLY three actions, always.
 *
 * WHY the DefaultMediaNotificationProvider could never do this (verified
 * against Media3 1.4.1 sources, media3-session):
 *
 * 1. It ALWAYS prepends its own default buttons before the custom layout
 *    (DefaultMediaNotificationProvider.getMediaButtons, lines 445-505):
 *    default Prev whenever the player reports COMMAND_SEEK_TO_PREVIOUS
 *    (which Util.getAvailableCommands, media3-common Util.java:3458-3462,
 *    adds for ANY non-empty seekable timeline — so default Prev is
 *    effectively unconditional), default Play/Pause whenever
 *    COMMAND_PLAY_PAUSE is available, default Next whenever a next item
 *    is queued (Util.java:3463-3468). The custom layout is appended
 *    AFTER those defaults, so the action list is 5-6 long, never 3.
 *
 * 2. The expanded view shows at most 5 actions
 *    (MediaStyleNotificationHelper.MediaStyle.generateBigContentView:
 *    "actionCount = Math.min(mBuilder.mActions.size(), MAX_MEDIA_BUTTONS)",
 *    MAX_MEDIA_BUTTONS = 5, lines 111-112) — the FIRST five win. With
 *    all three defaults present the list is [defPrev, defPause, defNext,
 *    customPrev, customToggle, customNext] and the 6th action — the
 *    custom Next, last in the list — is silently cut off. That is the
 *    user's expanded screenshot: Prev, Pause, Next, Prev, Pause.
 *
 * 3. The compact view only shows buttons whose extras carry
 *    COMMAND_KEY_COMPACT_VIEW_INDEX
 *    (DefaultMediaNotificationProvider.addNotificationActions, lines
 *    560-565) — but createNotification first drops every custom button
 *    whose isEnabled is false (lines ~313-323), and isEnabled is forced
 *    false by CommandButton.copyWithUnavailableButtonsDisabled
 *    (CommandButton.java:707-724) whenever the button's session command
 *    is not in THAT controller's available session commands. The user's
 *    compact screenshot shows exactly two buttons (Prev + Pause), which
 *    the compact math can only produce if exactly two buttons claimed
 *    indices — i.e. the custom Next never reached the provider's list.
 *    (The provider's own Javadoc warns about this: MediaSession
 *    .ConnectionResult.AcceptedResultBuilder.setCustomLayout,
 *    MediaSession.java:1793-1796.)
 *
 * This provider removes all three failure modes at once: it builds the
 * notification itself and adds EXACTLY three actions — Prev, Play/Pause,
 * Next — in that order, from FlutePlaybackService.buildCustomLayout
 * (the session's own layout, never the controller-filtered copy passed
 * in here), with compact indices 0/1/2. Three actions can never hit the
 * 5-action cap, there are no defaults to duplicate anything, and no
 * availability filter runs on the buttons. Taps are handled here too
 * (handleCustomCommand returns true and routes straight to the service),
 * which also bypasses MediaNotificationManager
 * .sendCustomCommandIfCommandIsAvailable — the other place a custom
 * command can be silently dropped if it is not in the notification
 * controller's available commands.
 *
 * Everything else is copied from the default provider so the rest of
 * the notification is identical: same channel id/name/importance
 * (DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID /
 * DEFAULT_CHANNEL_NAME_RESOURCE_ID), same notification id (1001), same
 * group key, same small icon, same MediaStyle (album art, seek bar,
 * output switcher), same tap-to-open (session activity), same delete /
 * cancel behaviour, same elapsed-time chronometer, same async artwork
 * loading. Only the action list changes.
 */
public class FluteNotificationProvider implements MediaNotification.Provider {

    /**
     * Lock-screen fix (2026-12-16): the old channel was Media3's default
     * id at IMPORTANCE_LOW with no lockscreen visibility and the
     * notification carried no category. The shade card showed and its
     * buttons worked, but OEM builds (ColorOS & friends) hide LOW
     * "silent" media channels from the lock screen / media center, so
     * lock-screen controls never appeared. A channel's importance and
     * lockscreen visibility are frozen at creation (re-creating the
     * same id changes only name/description), so the fix needs a NEW
     * channel id: IMPORTANCE_DEFAULT with sound/vibration/badge off
     * (still silent in practice) + lockscreen VISIBILITY_PUBLIC, and
     * CATEGORY_TRANSPORT on the notification itself so the system
     * treats it as media transport everywhere. Design/buttons unchanged.
     */
    private static final String CHANNEL_ID = "flute_media_playback_v2";

    private final FlutePlaybackService service;
    private final Context context;
    private final NotificationManager notificationManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /** Rebuilt on every notification update (the last build wins). */
    @Nullable
    private OnBitmapLoadedFutureCallback pendingBitmapCallback;

    // Blink audit (2026-12-20 night): last artwork bitmap this
    // provider actually loaded, keyed by its exact URI. ON
    // when a bitmap future completes (inline or callback);
    // replaced only by a different URI's loaded bitmap; no
    // expiry (one notification-size bitmap). Reader:
    // createNotification — while the same URI reloads async,
    // the re-posted card keeps its art instead of dropping to
    // no-art and popping back when the callback lands, which
    // read as a blink on every pause/layout re-post whenever
    // the loader cache missed (optimistic vs real artwork URL,
    // web vs native URL, cache eviction). A different URI
    // never reuses it, so a new song never shows stale art.
    @Nullable
    private String cachedArtworkUri;
    @Nullable
    private Bitmap cachedArtwork;
    // Photo-gayab/blink fix (2026-12-22): the cache above was
    // keyed ONLY by exact artwork URI. The same song arrives
    // with different URIs (optimistic 544 vs queue 180 vs web
    // cover vs ytimg variant), so a re-post (pause hold, layout
    // refresh) missed the cache, posted with NO photo, then the
    // async load landed and photo popped back — blink, and if
    // that callback was discarded by the next re-post, photo
    // stayed gone. Key the bitmap by the song's videoId too:
    // same song = same photo, whatever URI variant asked.
    // A different videoId never reuses it (no stale art).
    @Nullable
    private String cachedArtworkVideoId;
    private String lastArtLogKey = "";

    // 3-bitmap LRU (20-audit native): prev/current/next artwork
    // retained, keyed by videoId (uri fallback), access-ordered.
    // ON: noteArtwork (card load or neighbour prefetch). Clear:
    // dropArtworkCache (memory pressure / destroy). Expiry: LRU
    // eviction past 3 — a different song never reuses another's
    // bitmap, so no stale-art blink. Reader: cachedArtworkFor.
    // Design/buttons/heart untouched; prefetch never re-posts.
    private final java.util.LinkedHashMap<String, Bitmap>
            artworkLru = new java.util.LinkedHashMap<String, Bitmap>(
                    4, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(
                java.util.Map.Entry<String, Bitmap> eldest) {
            return size() > 3;
        }
    };
    // Neighbour prefetch dedupe: ON add before load, clear on
    // success AND failure, expiry none (bounded by queue moves;
    // cleared with the cache), reader prefetchArtwork only.
    private final java.util.Set<String> artworkPrefetchInFlight =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    @Nullable
    private MediaSession lastMediaSession;

    private static String artworkKey(String uri, String videoId) {
        if (videoId != null && !videoId.isEmpty()) return "v:" + videoId;
        if (uri != null && !uri.isEmpty()) return "u:" + uri;
        return "";
    }

    private void noteArtwork(String uri, String videoId, Bitmap bmp) {
        noteArtwork(uri, videoId, bmp, true);
    }

    private void noteArtwork(String uri, String videoId, Bitmap bmp,
                             boolean updateCurrentSlot) {
        if (bmp == null) return;
        // 40-audit: neighbour prefetch used to overwrite the
        // single-slot current-song art (uri/videoId/bitmap) with
        // the NEXT song's — a pause re-post of the current song
        // then missed the slot and could post photo-less (blink /
        // photo gayab) whenever the LRU did not hold it. Prefetch
        // fills the LRU only; the slot belongs to the shown card.
        if (updateCurrentSlot) {
            if (uri != null) cachedArtworkUri = uri;
            if (videoId != null && !videoId.isEmpty()) {
                cachedArtworkVideoId = videoId;
            }
            cachedArtwork = bmp;
        }
        String key = artworkKey(uri, videoId);
        if (!key.isEmpty()) {
            synchronized (artworkLru) {
                artworkLru.put(key, bmp);
            }
        }
    }

    private Bitmap cachedArtworkFor(String uri, String videoId) {
        String key = artworkKey(uri, videoId);
        if (!key.isEmpty()) {
            synchronized (artworkLru) {
                Bitmap hit = artworkLru.get(key);
                if (hit != null) return hit;
            }
        }
        if (cachedArtwork == null) return null;
        if (uri != null && uri.equals(cachedArtworkUri)) {
            return cachedArtwork;
        }
        if (videoId != null && !videoId.isEmpty()
                && videoId.equals(cachedArtworkVideoId)) {
            return cachedArtwork;
        }
        return null;
    }

    /** Warm a neighbour's artwork into the LRU. No re-post, no
     *  design change — the bitmap is simply already there when
     *  Next builds that card, so it posts with photo at 0ms. */
    void prefetchArtwork(String videoId, String artworkUri) {
        try {
            if (videoId == null || videoId.isEmpty()
                    || artworkUri == null || artworkUri.isEmpty()) {
                return;
            }
            if (cachedArtworkFor(artworkUri, videoId) != null) return;
            MediaSession session = lastMediaSession;
            if (session == null || session.getBitmapLoader() == null) {
                return;
            }
            String key = artworkKey(artworkUri, videoId);
            if (!artworkPrefetchInFlight.add(key)) return;
            MediaMetadata meta = new MediaMetadata.Builder()
                    .setArtworkUri(android.net.Uri.parse(artworkUri))
                    .build();
            ListenableFuture<Bitmap> future = session.getBitmapLoader()
                    .loadBitmapFromMetadata(meta);
            if (future == null) {
                artworkPrefetchInFlight.remove(key);
                return;
            }
            Futures.addCallback(future, new FutureCallback<Bitmap>() {
                @Override
                public void onSuccess(Bitmap result) {
                    artworkPrefetchInFlight.remove(key);
                    if (result != null) {
                        // Data-usage: loader bytes bahar nahi
                        // milte, load ginti hi sachhi hai.
                        FluteDataUsage.noteArtworkLoad();
                        noteArtwork(artworkUri, videoId, result, false);
                        DiagnosticsLog.log("NOTIF",
                                "neighbour artwork prefetched \""
                                + videoId + "\" (LRU)");
                    }
                }

                @Override
                public void onFailure(Throwable t) {
                    artworkPrefetchInFlight.remove(key);
                }
            }, command -> mainHandler.post(command));
        } catch (Throwable ignored) {
            artworkPrefetchInFlight.remove(
                    artworkKey(artworkUri, videoId));
        }
    }

    /** Service destroy: drop the session reference so a stale
     *  prefetch can never load through a released session. */
    void clearSession() {
        lastMediaSession = null;
        artworkPrefetchInFlight.clear();
        // Hunt 2026-12-23: the 4s artwork-retry timer was never
        // cancelled — after service destroy it fired into the dead
        // service (forceCardRefreshForArtwork on a released
        // session) and kept the provider+service reachable.
        if (artRetryRunnable != null) {
            mainHandler.removeCallbacks(artRetryRunnable);
            artRetryRunnable = null;
        }
        artRetryArmedVideoId = "";
        lastFailedArtVideoId = "";
        // 40-audit: a pending artwork callback must not re-post
        // after service destroy (web-engine mode fell through the
        // IDLE guard and could resurrect the card).
        if (pendingBitmapCallback != null) {
            pendingBitmapCallback.discardIfPending();
            pendingBitmapCallback = null;
        }
    }

    // Artwork failure retry (40-audit): a transient load failure
    // (offline artwork, CDN hiccup) used to leave the card
    // photo-less until some unrelated re-post. One delayed retry
    // per song + one on network return; design/buttons untouched.
    private String lastFailedArtVideoId = "";
    private String artRetryArmedVideoId = "";
    private Runnable artRetryRunnable;

    void noteArtworkFailed(String videoId) {
        if (videoId == null || videoId.isEmpty()) return;
        lastFailedArtVideoId = videoId;
        if (videoId.equals(artRetryArmedVideoId)) return;
        artRetryArmedVideoId = videoId;
        if (artRetryRunnable != null) {
            mainHandler.removeCallbacks(artRetryRunnable);
        }
        artRetryRunnable = () -> {
            artRetryRunnable = null;
            if (videoId.equals(artRetryArmedVideoId)) {
                artRetryArmedVideoId = "";
            }
            retryArtworkIfMissing(videoId);
        };
        mainHandler.postDelayed(artRetryRunnable, 4000L);
    }

    void retryArtworkIfMissing() {
        retryArtworkIfMissing(lastFailedArtVideoId);
    }

    private void retryArtworkIfMissing(String videoId) {
        try {
            if (videoId == null || videoId.isEmpty()) return;
            if (!videoId.equals(service.currentCardVideoId())) return;
            if (cachedArtworkFor(null, videoId) != null) {
                lastFailedArtVideoId = "";
                return;
            }
            // Clear before refresh: the rebuild's own failure
            // re-arms via noteArtworkFailed, success clears there.
            lastFailedArtVideoId = "";
            DiagnosticsLog.log("NOTIF",
                    "artwork retry re-post for \"" + videoId + "\"");
            service.forceCardRefreshForArtwork();
        } catch (Throwable ignored) {
        }
    }

    private void logArtOnce(String key, String msg) {
        if (key.equals(lastArtLogKey)) return;
        lastArtLogKey = key;
        DiagnosticsLog.log("NOTIF", msg);
    }

    /** #35: memory pressure — drop the cached artwork bitmap
     *  (re-loads async on the next card build; the posted card
     *  keeps its already-rendered art). Design untouched. */
    /** Trim: neighbour bitmaps drop, current card cover bacha
     *  rahe (blink nahi). LRU clear, single-slot current art rakha. */
    void dropNeighbourArtwork() {
        synchronized (artworkLru) {
            artworkLru.clear();
        }
        artworkPrefetchInFlight.clear();
    }

    void dropArtworkCache() {
        cachedArtwork = null;
        cachedArtworkUri = null;
        cachedArtworkVideoId = null;
        synchronized (artworkLru) {
            artworkLru.clear();
        }
        artworkPrefetchInFlight.clear();
    }

    public FluteNotificationProvider(FlutePlaybackService service) {
        this.service = service;
        this.context = service.getApplicationContext();
        this.notificationManager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
    }

    // Outer guard (2026-12-24 audit): build me kahin bhi throw
    // ho to purana card bana rahe, update mare nahi. Aakhri
    // safal card yahan rakha hai; failure par WAHI object same
    // id 1001 par wapas jata hai (design/buttons/heart bilkul
    // same, Media3 use in-place re-post karta hai). Pehla hi
    // build fail ho (purana card hai hi nahi) to minimal
    // same-channel/id card — button-less placeholder, par
    // crash/gayab card se behtar, aur agla safal build use
    // turant badal deta hai. ON: har safal build + artwork
    // callback. Clear: kabhi nahi (ek notification object),
    // naya safal build overwrite karta hai.
    private Notification lastGoodNotification = null;
    private int cardBuildFailures = 0;

    @Override
    public MediaNotification createNotification(
            MediaSession mediaSession,
            com.google.common.collect.ImmutableList<CommandButton> customLayout,
            MediaNotification.ActionFactory actionFactory,
            MediaNotification.Provider.Callback onNotificationChangedCallback) {
        try {
            MediaNotification built = createNotificationInternal(
                    mediaSession, customLayout, actionFactory,
                    onNotificationChangedCallback);
            if (built != null && built.notification != null) {
                lastGoodNotification = built.notification;
                return built;
            }
            throw new IllegalStateException("card build returned null");
        } catch (Throwable t) {
            cardBuildFailures++;
            DiagnosticsLog.log("NOTIF",
                    "card build FAILED #" + cardBuildFailures + ": " + t
                    + " — purana card bana rahega, update mara nahi");
            if (lastGoodNotification != null) {
                return new MediaNotification(
                        DefaultMediaNotificationProvider
                                .DEFAULT_NOTIFICATION_ID,
                        lastGoodNotification);
            }
            try {
                return minimalFallbackNotification(mediaSession);
            } catch (Throwable t2) {
                // Audit hissa-1: fallback khud throw kare to
                // createNotification Media3 tak throw kar deta
                // tha (card gayab/crash raasta). Aakhri bare
                // card system icon se — ye resource hamesha hai.
                DiagnosticsLog.log("NOTIF",
                        "card fallback bhi fail: " + t2
                        + " — bare system-icon card");
                Notification bare = new NotificationCompat.Builder(
                        context, CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.ic_media_play)
                        .setContentTitle("Flute")
                        .setSilent(true)
                        .setOngoing(true)
                        .setOnlyAlertOnce(true)
                        .build();
                lastGoodNotification = bare;
                return new MediaNotification(
                        DefaultMediaNotificationProvider
                                .DEFAULT_NOTIFICATION_ID,
                        bare);
            }
        }
    }

    /** Sirf tab jab pehla build hi fail ho aur purana card ho
     *  hi na. Same channel/id/icon/placeholder, silent ongoing
     *  — design ka emergency roop, agla build asli card layega. */
    private MediaNotification minimalFallbackNotification(
            MediaSession mediaSession) {
        NotificationCompat.Builder builder =
                new NotificationCompat.Builder(context, CHANNEL_ID)
                        .setSmallIcon(FluteNotificationIcon.SMALL_ICON)
                        .setLargeIcon(
                                FluteNotificationIcon.coverPlaceholder())
                        .setContentTitle("Flute")
                        .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                        .setSilent(true)
                        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                        .setOngoing(true)
                        .setOnlyAlertOnce(true)
                        .setGroup(DefaultMediaNotificationProvider.GROUP_KEY);
        try {
            if (mediaSession != null
                    && mediaSession.getSessionActivity() != null) {
                builder.setContentIntent(mediaSession.getSessionActivity());
            }
        } catch (Throwable ignored) {
        }
        Notification notification = builder.build();
        lastGoodNotification = notification;
        try { service.noteMediaNotification(notification); }
        catch (Throwable ignored) {
        }
        return new MediaNotification(
                DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
                notification);
    }

    private MediaNotification createNotificationInternal(
            MediaSession mediaSession,
            com.google.common.collect.ImmutableList<CommandButton> customLayout,
            MediaNotification.ActionFactory actionFactory,
            MediaNotification.Provider.Callback onNotificationChangedCallback) {
        if (mediaSession == null) {
            throw new IllegalStateException("mediaSession null");
        }
        lastMediaSession = mediaSession;
        try { ensureNotificationChannel(); }
        catch (Throwable t) {
            DiagnosticsLog.log("NOTIF",
                    "channel ensure failed, card phir bhi banega: " + t);
        }
        // Audit (2026-12-16): discard any pending artwork callback
        // from the previous build up front. It was only discarded
        // when the new build also had a bitmap future — a track
        // with no artwork (or a stop) let the stale callback
        // re-post the OLD track's notification over the new one.
        try {
            if (pendingBitmapCallback != null) {
                pendingBitmapCallback.discardIfPending();
                pendingBitmapCallback = null;
            }
        } catch (Throwable ignored) {
            pendingBitmapCallback = null;
        }

        Player player = null;
        try { player = mediaSession.getPlayer(); }
        catch (Throwable t) {
            DiagnosticsLog.log("NOTIF",
                    "card build: player mila nahi, metadata bina card: " + t);
        }
        // Pause icon while BUFFERING-to-play too (tap pauses —
        // see FlutePlaybackService.showPauseIcon).
        boolean isPlaying = false;
        try { isPlaying = service.showPauseIcon(); }
        catch (Throwable ignored) {
        }

        // EXACTLY three actions, always — built from the session's own
        // layout, NOT the controller-filtered `customLayout` parameter
        // (that copy is where the custom Next was being dropped).
        // Order is fixed: Prev, Play/Pause, Next; compact 0/1/2.
        List<CommandButton> buttons = null;
        try { buttons = service.buildCustomLayout(isPlaying); }
        catch (Throwable t) {
            DiagnosticsLog.log("NOTIF",
                    "card build: buttons bane nahi, card phir bhi: " + t);
        }
        if (buttons == null) buttons = java.util.Collections.emptyList();

        NotificationCompat.Builder builder =
                new NotificationCompat.Builder(context, CHANNEL_ID);
        MediaStyleNotificationHelper.MediaStyle mediaStyle = null;
        try {
            mediaStyle =
                    new MediaStyleNotificationHelper.MediaStyle(mediaSession);
        } catch (Throwable t) {
            DiagnosticsLog.log("NOTIF",
                    "card build: MediaStyle bana nahi, saada card: " + t);
        }
        // Har button alag guard: ek action throw kare to baaki
        // buttons/order/heart bane rahen, poora card na mare.
        for (CommandButton button : buttons) {
            try {
                if (button == null || actionFactory == null) continue;
                builder.addAction(
                        actionFactory.createCustomActionFromCustomCommandButton(
                                mediaSession, button));
            } catch (Throwable t) {
                DiagnosticsLog.log("NOTIF",
                        "card build: ek button skip hua: " + t);
            }
        }
        // Compact = Prev/Toggle/Next. With the heart at index 0
        // that is 1/2/3; derive from the real count so a layout
        // change can never point past the action list.
        if (mediaStyle != null && buttons.size() >= 4) {
            mediaStyle.setShowActionsInCompactView(1, 2, 3);
        } else if (mediaStyle != null && buttons.size() == 3) {
            mediaStyle.setShowActionsInCompactView(0, 1, 2);
        }

        // Large icon default (2026-12-23, user: app logo must not
        // appear while the cover loads): plain dark music-note
        // placeholder, never the app logo, never null (null lets
        // Android show the app icon in the artwork slot). Every
        // artwork branch below overwrites it synchronously when
        // the photo is known, and the async callback overwrites
        // it when the photo lands — song photo always wins, this
        // is only the loading / no-cover face. Previous song's
        // cover is never shown: cachedArt is keyed by this song.
        builder.setLargeIcon(FluteNotificationIcon.coverPlaceholder());

        // Metadata (title / artist / album art), same as the default
        // provider. Artwork loads async; the callback re-posts the
        // notification with the art once it arrives.
        // Step guard: metadata/artwork me throw ho to title/photo
        // bina card bane (placeholder pehle se set hai), poora
        // update na mare. Safal path bilkul waisa hi hai.
        try {
        if (player != null && player.isCommandAvailable(Player.COMMAND_GET_METADATA)) {
            // Optimistic card (2026-12-20): while a Next/Prev
            // target resolves, show ITS title/artist/art at 0ms
            // instead of the old song's. Display-only; expires /
            // clears in the service (see optimisticCardMetadata).
            MediaMetadata metadata = service.optimisticCardMetadata();
            if (metadata == null) metadata = service.webEngineMetadata();
            if (metadata == null) metadata = player.getMediaMetadata();
            if (metadata == null) metadata = MediaMetadata.EMPTY;
            builder
                    .setContentTitle(metadata.title)
                    .setContentText(metadata.artist);
            String artworkUri = metadata.artworkUri != null
                    ? metadata.artworkUri.toString() : null;
            String cardVideoId = service.currentCardVideoId();
            Bitmap cachedArt = cachedArtworkFor(artworkUri, cardVideoId);
            @Nullable
            ListenableFuture<Bitmap> bitmapFuture =
                    mediaSession.getBitmapLoader() != null
                            ? mediaSession.getBitmapLoader()
                                    .loadBitmapFromMetadata(metadata)
                            : null;
            if (bitmapFuture != null) {
                if (bitmapFuture.isDone()) {
                    try {
                        Bitmap bitmap = Futures.getDone(bitmapFuture);
                        if (bitmap != null) {
                            builder.setLargeIcon(bitmap);
                            // Sirf pehli baar gino: cachedArt
                            // maujood ho to ye wahi purani photo
                            // hai, har card build par dobara
                            // ginna jhooth hoga.
                            if (cachedArt == null) {
                                FluteDataUsage.noteArtworkLoad();
                            }
                            noteArtwork(artworkUri, cardVideoId, bitmap);
                        } else if (cachedArt != null) {
                            builder.setLargeIcon(cachedArt);
                        } else {
                            noteArtworkFailed(cardVideoId);
                            logArtOnce("noart:" + cardVideoId,
                                    "artwork missing for \"" + cardVideoId
                                    + "\" (loader null, uri="
                                    + (artworkUri == null ? "none" : "set")
                                    + ") — card bina photo");
                        }
                    } catch (CancellationException | ExecutionException e) {
                        DiagnosticsLog.log("NOTIF", "artwork load failed: " + e.getMessage());
                        if (cachedArt != null) {
                            builder.setLargeIcon(cachedArt);
                        } else {
                            noteArtworkFailed(cardVideoId);
                        }
                    }
                } else if (cachedArt != null && artworkUri != null
                        && artworkUri.equals(cachedArtworkUri)) {
                    // 40-audit blink: the exact same URI is already
                    // on the card — the async reload can only
                    // re-post the identical photo. Skip the callback
                    // re-post entirely (loader still caches it).
                    builder.setLargeIcon(cachedArt);
                } else {
                    // Same-song photo immediately, async load
                    // only refreshes it — no no-photo blink.
                    if (cachedArt != null) {
                        builder.setLargeIcon(cachedArt);
                    } else {
                        logArtOnce("loading:" + cardVideoId,
                                "artwork loading async for \""
                                + cardVideoId + "\" — pehla card bina "
                                + "photo, load par photo aayegi");
                    }
                    pendingBitmapCallback = new OnBitmapLoadedFutureCallback(
                            DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
                            builder,
                            onNotificationChangedCallback,
                            mediaSession,
                            service,
                            this,
                            artworkUri,
                            metadata.title != null
                                    ? metadata.title.toString() : "",
                            service.currentCardVideoId());
                    Futures.addCallback(bitmapFuture, pendingBitmapCallback,
                            command -> mainHandler.post(command));
                }
            } else if (cachedArt != null) {
                // No loader / no artworkUri this build, but the
                // same song's photo is already known — show it
                // instead of a photo-less card.
                builder.setLargeIcon(cachedArt);
            } else {
                logArtOnce("nouri:" + cardVideoId,
                        "artwork missing for \"" + cardVideoId
                        + "\" (no artworkUri/loader) — card bina photo");
            }
        }
        } catch (Throwable t) {
            DiagnosticsLog.log("NOTIF",
                    "card build: metadata/artwork step fail, card phir bhi: "
                    + t);
        }

        try {
            if (mediaStyle != null && player != null
                    && actionFactory != null
                    && (player.isCommandAvailable(Player.COMMAND_STOP)
                            || Build.VERSION.SDK_INT < 21)) {
                mediaStyle.setCancelButtonIntent(
                        actionFactory.createMediaActionPendingIntent(
                                mediaSession, Player.COMMAND_STOP));
            }
        } catch (Throwable t) {
            DiagnosticsLog.log("NOTIF",
                    "card build: cancel intent skip: " + t);
        }

        try {
            long playbackStartTimeMs = service.cardPlaybackStartTimeMs();
            if (playbackStartTimeMs == C.TIME_UNSET) {
                playbackStartTimeMs = getPlaybackStartTimeEpochMs(player);
            }
            boolean showElapsedTime = playbackStartTimeMs != C.TIME_UNSET;
            builder
                    .setWhen(showElapsedTime ? playbackStartTimeMs : 0L)
                    .setShowWhen(showElapsedTime)
                    .setUsesChronometer(showElapsedTime);
        } catch (Throwable t) {
            DiagnosticsLog.log("NOTIF",
                    "card build: chronometer skip: " + t);
        }

        try {
            if (Build.VERSION.SDK_INT >= 31) {
                Api31.setForegroundServiceBehavior(builder);
            }
        } catch (Throwable ignored) {
        }

        try {
            if (mediaSession.getSessionActivity() != null) {
                builder.setContentIntent(mediaSession.getSessionActivity());
            }
        } catch (Throwable t) {
            DiagnosticsLog.log("NOTIF",
                    "card build: content intent skip: " + t);
        }
        try {
            if (actionFactory != null) {
                builder.setDeleteIntent(
                        actionFactory.createMediaActionPendingIntent(
                                mediaSession, Player.COMMAND_STOP));
            }
        } catch (Throwable t) {
            DiagnosticsLog.log("NOTIF",
                    "card build: delete intent skip: " + t);
        }
        if (mediaStyle != null) builder.setStyle(mediaStyle);
        Notification notification =
                builder
                        .setOnlyAlertOnce(true)
                        // Flute icon, Aura-style (2026-12-22) — was
                        // Media3's generic play glyph. Buttons/order/
                        // heart/style untouched.
                        .setSmallIcon(FluteNotificationIcon.SMALL_ICON)
                        .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                        .setSilent(true)
                        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                        .setOngoing(true) // never-off: card is not swipe-dismissible while app runs
                        .setGroup(DefaultMediaNotificationProvider.GROUP_KEY)
                        .build();
        // Disconnect audit: hand the service the exact notification
        // Media3 is about to post, so it can re-promote itself to
        // foreground with THIS card (same design/buttons) after
        // Media3 demotes it on pause — see
        // FlutePlaybackService.schedulePausedForegroundHold.
        try { service.noteMediaNotification(notification); }
        catch (Throwable t) {
            DiagnosticsLog.log("NOTIF",
                    "card build: noteMediaNotification fail, card phir bhi: "
                    + t);
        }
        return new MediaNotification(
                DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
                notification);
    }

    @Override
    public boolean handleCustomCommand(MediaSession session, String action, Bundle extras) {
        // Handled here, directly on the service — returning true stops
        // MediaNotificationManager from re-routing the command through
        // the notification controller (sendCustomCommandIfCommandIsAvailable
        // silently drops it if the command is not in that controller's
        // available session commands — the same availability trap that
        // ate the Next button's display).
        return service.handleNotificationAction(action);
    }

    private String lastChannelVerdict = "";
    private long lastChannelCheckMs = 0L;

    private void ensureNotificationChannel() {
        if (notificationManager == null) return;
        // 40-audit: createNotification runs on every card build;
        // the channel binder query does not need to. Re-check at
        // most once a minute (a deleted channel is recreated then).
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastChannelCheckMs < 60_000L) return;
        lastChannelCheckMs = nowMs;
        if (Build.VERSION.SDK_INT >= 26
                && notificationManager.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    context.getString(
                            DefaultMediaNotificationProvider
                                    .DEFAULT_CHANNEL_NAME_RESOURCE_ID),
                    // DEFAULT (not LOW) so OEM lock screens/media
                    // centers do not file it as a hidden silent
                    // notification; sound/vibration/badge stay off and
                    // the notification itself is setSilent, so nothing
                    // audible or heads-up changes.
                    NotificationManager.IMPORTANCE_DEFAULT);
            channel.setSound(null, null);
            channel.enableVibration(false);
            channel.setShowBadge(false);
            channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            notificationManager.createNotificationChannel(channel);
            // Retire the old LOW channel so Settings does not show a
            // dead duplicate the user might toggle by mistake.
            try {
                notificationManager.deleteNotificationChannel(
                        DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID);
            } catch (Throwable ignored) {
            }
        }
        // Channel/permission verdict (2026-12-24 audit): pehle
        // sirf ek baar importance/enabled log hota tha — user
        // baad me channel band kar de ya permission deny ho to
        // diagnostics jhoothi "theek hai" tasveer deta tha.
        // Ab har 60s check par saaf verdict, par log sirf
        // badlav par (spam nahi). User ki setting BILKUL nahi
        // badli jati: channel maujood ho to create dobara nahi
        // (importance user ki hi rehti hai), sirf sach dikhta
        // hai taaki "card gayab" ka asal kaaran log me mile.
        try {
            NotificationChannel ch = Build.VERSION.SDK_INT >= 26
                    ? notificationManager.getNotificationChannel(CHANNEL_ID)
                    : null;
            int importance = ch != null ? ch.getImportance() : -1;
            boolean enabled = notificationManager.areNotificationsEnabled();
            boolean permissionDenied = Build.VERSION.SDK_INT >= 33
                    && context.checkSelfPermission(
                            Manifest.permission.POST_NOTIFICATIONS)
                            != PackageManager.PERMISSION_GRANTED;
            String verdict;
            if (permissionDenied) {
                verdict = "card nahi dikhega: permission denied"
                        + " (POST_NOTIFICATIONS) — Settings > Apps >"
                        + " Flute > Notifications me on karo";
            } else if (!enabled) {
                verdict = "card nahi dikhega: app notifications band"
                        + " hain — Settings > Apps > Flute >"
                        + " Notifications me on karo";
            } else if (Build.VERSION.SDK_INT >= 26 && ch == null) {
                verdict = "card nahi dikhega: channel " + CHANNEL_ID
                        + " bana hi nahi (agla check banayega)";
            } else if (importance == NotificationManager.IMPORTANCE_NONE) {
                verdict = "card nahi dikhega: channel band hai"
                        + " (importance=NONE, user ne band kiya) —"
                        + " Settings > Apps > Flute > Notifications >"
                        + " Flute playback on karo";
            } else if (importance > 0
                    && importance < NotificationManager.IMPORTANCE_DEFAULT) {
                verdict = "card dikhega par lockscreen/media-center"
                        + " me chhup sakta hai: channel importance="
                        + importance + " (LOW/MIN, user setting)";
            } else {
                verdict = Build.VERSION.SDK_INT >= 26
                        ? "card dikhna chahiye: channel importance="
                                + importance
                                + " notificationsEnabled=true"
                                + " permission theek"
                        : "card dikhna chahiye: notificationsEnabled=true"
                                + " (channel wala Android nahi)";
            }
            if (!verdict.equals(lastChannelVerdict)) {
                lastChannelVerdict = verdict;
                DiagnosticsLog.log("NOTIF", "media channel " + CHANNEL_ID
                        + " importance=" + importance
                        + " lockscreenVisibility="
                        + (ch != null ? ch.getLockscreenVisibility() : -999)
                        + " notificationsEnabled=" + enabled
                        + " — " + verdict);
            }
        } catch (Throwable ignored) {
        }
    }

    // Same rule as DefaultMediaNotificationProvider.getPlaybackStartTimeEpochMs.
    private static long getPlaybackStartTimeEpochMs(@Nullable Player player) {
        if (player != null
                && Build.VERSION.SDK_INT >= 21
                && player.isPlaying()
                && !player.isPlayingAd()
                && !player.isCurrentMediaItemDynamic()
                && player.getPlaybackParameters().speed == 1f) {
            return System.currentTimeMillis() - player.getContentPosition();
        } else {
            return C.TIME_UNSET;
        }
    }

    /** Same as the default provider's callback: re-posts with artwork. */
    private static class OnBitmapLoadedFutureCallback implements FutureCallback<Bitmap> {
        private final int notificationId;
        private final NotificationCompat.Builder builder;
        private final MediaNotification.Provider.Callback onNotificationChangedCallback;
        private final MediaSession mediaSession;
        private final FlutePlaybackService service;
        private final FluteNotificationProvider provider;
        @Nullable
        private final String artworkUri;
        private final String expectedTitle;
        private final String expectedVideoId;

        private boolean discarded;

        OnBitmapLoadedFutureCallback(
                int notificationId,
                NotificationCompat.Builder builder,
                MediaNotification.Provider.Callback onNotificationChangedCallback,
                MediaSession mediaSession,
                FlutePlaybackService service,
                FluteNotificationProvider provider,
                @Nullable String artworkUri,
                String expectedTitle,
                String expectedVideoId) {
            this.notificationId = notificationId;
            this.builder = builder;
            this.onNotificationChangedCallback = onNotificationChangedCallback;
            this.mediaSession = mediaSession;
            this.service = service;
            this.provider = provider;
            this.artworkUri = artworkUri;
            this.expectedTitle = expectedTitle == null ? "" : expectedTitle;
            this.expectedVideoId = expectedVideoId == null ? "" : expectedVideoId;
        }

        void discardIfPending() {
            discarded = true;
        }

        @Override
        public void onSuccess(Bitmap result) {
            // Audit: artwork that lands after a hard stop (player
            // IDLE / queue cleared) must not resurrect the card —
            // no new createNotification runs on stop to discard
            // this callback. Paused/ended cards still get their art.
            try {
                Player p = mediaSession != null ? mediaSession.getPlayer() : null;
                // Unified web mode: underlying ExoPlayer is
                // paused/placeholder IDLE by design, but the
                // same card still needs its artwork.
                if (service != null && service.isWebEngineActive()) {
                    // fall through to title guard + re-post
                } else if (p == null
                        || p.getPlaybackState() == Player.STATE_IDLE
                        || p.getCurrentMediaItem() == null) {
                    return;
                }
            } catch (Throwable ignored) {
                return;
            }
            // O2: artwork for a discarded/expired optimistic
            // card must not re-post its stale builder over the
            // real song's card.
            if (service != null) {
                String currentVideoId = service.currentCardVideoId();
                if (!expectedVideoId.isEmpty()) {
                    if (!expectedVideoId.equals(currentVideoId)) {
                        DiagnosticsLog.log("NOTIF",
                                "artwork discarded (song badal gaya: "
                                + expectedVideoId + " -> "
                                + currentVideoId + ")");
                        return;
                    }
                } else if (!expectedTitle.isEmpty()
                        && !expectedTitle.equals(service.currentCardTitle())) {
                    return;
                }
            }
            if (!discarded) {
                if (result != null && provider != null) {
                    provider.lastFailedArtVideoId = "";
                    provider.noteArtwork(artworkUri,
                            expectedVideoId, result);
                }
                // Null result = cover truly missing: keep the dark
                // placeholder. setLargeIcon(null) would clear the
                // slot and Android would show the app logo there.
                builder.setLargeIcon(result != null ? result
                        : FluteNotificationIcon.coverPlaceholder());
                Notification withArt = builder.build();
                if (provider != null) {
                    provider.lastGoodNotification = withArt;
                }
                // Keep the service's foreground-hold copy current
                // (artwork included), same as createNotification.
                if (service != null) service.noteMediaNotification(withArt);
                onNotificationChangedCallback.onNotificationChanged(
                        new MediaNotification(notificationId, withArt));
            }
        }

        @Override
        public void onFailure(Throwable t) {
            if (!discarded) {
                DiagnosticsLog.log("NOTIF", "artwork load failed: " + t.getMessage());
                if (provider != null) {
                    provider.noteArtworkFailed(expectedVideoId);
                }
            }
        }
    }

    /** Same as DefaultMediaNotificationProvider.Api31 (verified in source). */
    private static class Api31 {
        static void setForegroundServiceBehavior(NotificationCompat.Builder builder) {
            builder.setForegroundServiceBehavior(
                    Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
    }
}
