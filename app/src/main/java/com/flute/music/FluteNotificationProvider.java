package com.flute.music;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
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

    /** #35: memory pressure — drop the cached artwork bitmap
     *  (re-loads async on the next card build; the posted card
     *  keeps its already-rendered art). Design untouched. */
    void dropArtworkCache() {
        cachedArtwork = null;
        cachedArtworkUri = null;
    }

    public FluteNotificationProvider(FlutePlaybackService service) {
        this.service = service;
        this.context = service.getApplicationContext();
        this.notificationManager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
    }

    @Override
    public MediaNotification createNotification(
            MediaSession mediaSession,
            com.google.common.collect.ImmutableList<CommandButton> customLayout,
            MediaNotification.ActionFactory actionFactory,
            MediaNotification.Provider.Callback onNotificationChangedCallback) {
        ensureNotificationChannel();
        // Audit (2026-12-16): discard any pending artwork callback
        // from the previous build up front. It was only discarded
        // when the new build also had a bitmap future — a track
        // with no artwork (or a stop) let the stale callback
        // re-post the OLD track's notification over the new one.
        if (pendingBitmapCallback != null) {
            pendingBitmapCallback.discardIfPending();
            pendingBitmapCallback = null;
        }

        Player player = mediaSession.getPlayer();
        // Pause icon while BUFFERING-to-play too (tap pauses —
        // see FlutePlaybackService.showPauseIcon).
        boolean isPlaying = service.showPauseIcon();

        // EXACTLY three actions, always — built from the session's own
        // layout, NOT the controller-filtered `customLayout` parameter
        // (that copy is where the custom Next was being dropped).
        // Order is fixed: Prev, Play/Pause, Next; compact 0/1/2.
        List<CommandButton> buttons = service.buildCustomLayout(isPlaying);

        NotificationCompat.Builder builder =
                new NotificationCompat.Builder(context, CHANNEL_ID);
        MediaStyleNotificationHelper.MediaStyle mediaStyle =
                new MediaStyleNotificationHelper.MediaStyle(mediaSession);
        for (CommandButton button : buttons) {
            builder.addAction(
                    actionFactory.createCustomActionFromCustomCommandButton(
                            mediaSession, button));
        }
        // Compact = Prev/Toggle/Next. With the heart at index 0
        // that is 1/2/3; derive from the real count so a layout
        // change can never point past the action list.
        if (buttons.size() >= 4) {
            mediaStyle.setShowActionsInCompactView(1, 2, 3);
        } else if (buttons.size() == 3) {
            mediaStyle.setShowActionsInCompactView(0, 1, 2);
        }

        // Metadata (title / artist / album art), same as the default
        // provider. Artwork loads async; the callback re-posts the
        // notification with the art once it arrives.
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
                        builder.setLargeIcon(bitmap);
                        if (bitmap != null && artworkUri != null) {
                            cachedArtworkUri = artworkUri;
                            cachedArtwork = bitmap;
                        }
                    } catch (CancellationException | ExecutionException e) {
                        DiagnosticsLog.log("NOTIF", "artwork load failed: " + e.getMessage());
                        if (artworkUri != null
                                && artworkUri.equals(cachedArtworkUri)
                                && cachedArtwork != null) {
                            builder.setLargeIcon(cachedArtwork);
                        }
                    }
                } else {
                    if (artworkUri != null
                            && artworkUri.equals(cachedArtworkUri)
                            && cachedArtwork != null) {
                        builder.setLargeIcon(cachedArtwork);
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
            }
        }

        if (player != null
                && (player.isCommandAvailable(Player.COMMAND_STOP)
                        || Build.VERSION.SDK_INT < 21)) {
            mediaStyle.setCancelButtonIntent(
                    actionFactory.createMediaActionPendingIntent(
                            mediaSession, Player.COMMAND_STOP));
        }

        long playbackStartTimeMs = service.cardPlaybackStartTimeMs();
        if (playbackStartTimeMs == C.TIME_UNSET) {
            playbackStartTimeMs = getPlaybackStartTimeEpochMs(player);
        }
        boolean showElapsedTime = playbackStartTimeMs != C.TIME_UNSET;
        builder
                .setWhen(showElapsedTime ? playbackStartTimeMs : 0L)
                .setShowWhen(showElapsedTime)
                .setUsesChronometer(showElapsedTime);

        if (Build.VERSION.SDK_INT >= 31) {
            Api31.setForegroundServiceBehavior(builder);
        }

        Notification notification =
                builder
                        .setContentIntent(mediaSession.getSessionActivity())
                        .setDeleteIntent(actionFactory.createMediaActionPendingIntent(
                                mediaSession, Player.COMMAND_STOP))
                        .setOnlyAlertOnce(true)
                        .setSmallIcon(
                                androidx.media3.session.R.drawable
                                        .media3_notification_small_icon)
                        .setStyle(mediaStyle)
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
        service.noteMediaNotification(notification);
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

    private boolean channelStateLogged;

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < 26) {
            return;
        }
        if (notificationManager == null) return;
        if (notificationManager.getNotificationChannel(CHANNEL_ID) == null) {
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
        if (!channelStateLogged) {
            channelStateLogged = true;
            try {
                NotificationChannel ch =
                        notificationManager.getNotificationChannel(CHANNEL_ID);
                DiagnosticsLog.log("NOTIF", "media channel " + CHANNEL_ID
                        + " importance=" + (ch != null ? ch.getImportance() : -1)
                        + " lockscreenVisibility="
                        + (ch != null ? ch.getLockscreenVisibility() : -999)
                        + " notificationsEnabled="
                        + notificationManager.areNotificationsEnabled());
            } catch (Throwable ignored) {
            }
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
                    if (!expectedVideoId.equals(currentVideoId)) return;
                } else if (!expectedTitle.isEmpty()
                        && !expectedTitle.equals(service.currentCardTitle())) {
                    return;
                }
            }
            if (!discarded) {
                if (result != null && artworkUri != null
                        && provider != null) {
                    provider.cachedArtworkUri = artworkUri;
                    provider.cachedArtwork = result;
                }
                builder.setLargeIcon(result);
                Notification withArt = builder.build();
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
