package com.flute.music;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Stage 2 of the ExoPlayer single-queue-owner migration.
 *
 * Stage 1 (FluteQueueOwner) established the ownership protocol:
 * web syncs carry session+revision, native rejects stale syncs,
 * every native queue mutation bumps a persisted revision, and the
 * [prev, current, next, next2] window is shadow-checked.
 *
 * Stage 2 makes the ExoPlayer timeline itself the full queue:
 * every queue entry becomes one MediaItem whose URI is a
 * flute-queue:// resolver URI (see {@link #resolverUri}); a
 * ResolvingDataSource turns that URI into a real stream URL
 * just-in-time on the loader thread (download cache, then
 * StreamUrlCache, then extraction — the same resolveQueueStream
 * path the window advance uses today). No neighbour extraction,
 * no window refill, no SET_NEXT/PREV/NEXT2 slot writes: queue
 * edits diff the timeline, Next/Prev/auto-advance are timeline
 * seeks, and repeat-all is ExoPlayer REPEAT_MODE_ALL.
 *
 * This class is the pure planner for that cutover: resolver URI
 * encode/decode, timeline mediaIds (including placeholders),
 * the diff plan between the live timeline and the target queue,
 * playable-index scans that skip placeholders, and the repeat
 * mapping. It is deliberately pure Java (no Android / org.json)
 * so it can be compiled and tested on a plain JVM, exactly like
 * FluteQueueOwner.
 *
 * The service only uses this planner when the Stage 2 flag is
 * ON (persisted pref, default OFF) AND the player was built
 * with the resolver data-source factory. Flag OFF = the proven
 * Stage 1 window path, byte-for-byte the same behaviour.
 */
public final class FluteQueueTimeline {

    public static final int STAGE = 2;

    /** Resolver URI scheme. A MediaItem with this URI carries no
     *  stream URL at all; the URL is resolved per open, so it can
     *  never go stale sitting in the timeline (the Wanting You
     *  aged-slot 403 class of bug is structurally impossible). */
    public static final String SCHEME = "flute-queue";
    private static final String URI_PREFIX = SCHEME + "://entry/";

    /** Placeholder mediaId prefix. Empty-videoId entries (unresolved
     *  imported / Spotify tracks) stay in the queue AND in the
     *  timeline so indices never shift; they are skipped at play
     *  time, never removed. The instanceId keeps stacked
     *  placeholders distinct. */
    public static final String PLACEHOLDER_PREFIX = "placeholder#";

    private FluteQueueTimeline() {
    }

    // ---- Resolver URI ----

    /**
     * flute-queue://entry/<videoId>?instance=<instanceId>
     * Both parts are percent-encoded so any instanceId the web
     * mints round-trips exactly.
     */
    public static String resolverUri(String videoId, String instanceId) {
        StringBuilder uri = new StringBuilder(URI_PREFIX);
        uri.append(encode(videoId == null ? "" : videoId));
        if (instanceId != null && !instanceId.isEmpty()) {
            uri.append("?instance=").append(encode(instanceId));
        }
        return uri.toString();
    }

    public static boolean isResolverUri(String uri) {
        return uri != null && uri.startsWith(URI_PREFIX);
    }

    /**
     * Parse a resolver URI back to {videoId, instanceId}, or null
     * when the URI is not a resolver URI. instanceId is "" when
     * the URI carries none. A placeholder URI (empty videoId)
     * parses to {"", instanceId} — the resolver rejects it.
     */
    public static String[] parseResolverUri(String uri) {
        if (!isResolverUri(uri)) return null;
        String rest = uri.substring(URI_PREFIX.length());
        String videoId = rest;
        String instanceId = "";
        int q = rest.indexOf('?');
        if (q >= 0) {
            videoId = rest.substring(0, q);
            String query = rest.substring(q + 1);
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0 && "instance".equals(pair.substring(0, eq))) {
                    instanceId = decode(pair.substring(eq + 1));
                }
            }
        }
        return new String[]{decode(videoId), instanceId};
    }

    private static String encode(String value) {
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            boolean unreserved = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~';
            if (unreserved) {
                out.append((char) c);
            } else {
                out.append('%');
                out.append(Character.toUpperCase(
                        Character.forDigit((c >> 4) & 0xf, 16)));
                out.append(Character.toUpperCase(
                        Character.forDigit(c & 0xf, 16)));
            }
        }
        return out.toString();
    }

    private static String decode(String value) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%' && i + 2 < value.length()) {
                int hi = Character.digit(value.charAt(i + 1), 16);
                int lo = Character.digit(value.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    bytes.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            byte[] utf8 = String.valueOf(c)
                    .getBytes(StandardCharsets.UTF_8);
            bytes.write(utf8, 0, utf8.length);
        }
        return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    }

    // ---- Timeline mediaIds ----

    /**
     * The MediaItem.mediaId for one queue entry. Playable entries
     * keep the Stage 1 identity "videoId#instanceId" (bare videoId
     * when the entry has no instanceId) so TrackChanged, heart,
     * pointer alignment and diagnostics read exactly as today.
     * Placeholders get "placeholder#<instanceId>", or
     * "placeholder#idx<index>" when even the instanceId is missing
     * (index keeps them distinct within one timeline build).
     */
    public static String mediaId(String videoId, String instanceId,
                                 int queueIndex) {
        String vid = videoId == null ? "" : videoId;
        String inst = instanceId == null ? "" : instanceId;
        if (vid.isEmpty()) {
            return PLACEHOLDER_PREFIX
                    + (inst.isEmpty() ? "idx" + queueIndex : inst);
        }
        return inst.isEmpty() ? vid : vid + "#" + inst;
    }

    public static boolean isPlaceholderMediaId(String mediaId) {
        return mediaId == null || mediaId.isEmpty()
                || mediaId.startsWith(PLACEHOLDER_PREFIX);
    }

    public static boolean isPlayableMediaId(String mediaId) {
        return !isPlaceholderMediaId(mediaId);
    }

    // ---- Playable scans (placeholder skip) ----

    /**
     * First playable index at-or-after start, stepping by step
     * (+1 / -1). With repeatAll the scan wraps once around the
     * whole queue. -1 when nothing playable exists in that
     * direction (or the queue is all placeholders). Mirrors the
     * service's findPlayableIndexLocked, on timeline mediaIds.
     */
    public static int playableIndex(List<String> mediaIds, int start,
                                    int step, boolean repeatAll) {
        if (mediaIds == null || mediaIds.isEmpty()) return -1;
        if (step == 0) step = 1;
        int size = mediaIds.size();
        int limit = repeatAll ? size : size + 1;
        int i = start;
        for (int scanned = 0; scanned < limit; scanned++) {
            if (repeatAll) {
                i = ((i % size) + size) % size;
            } else if (i < 0 || i >= size) {
                return -1;
            }
            if (isPlayableMediaId(mediaIds.get(i))) return i;
            i += step;
        }
        return -1;
    }

    // ---- Repeat mapping ----

    public enum Repeat {
        OFF,
        /** Repeat-one and Repeat-2: player loops the item; the
         *  double-tap Next/Prev rule stays in the service. */
        ONE,
        /** Repeat-all: the full timeline loops inside ExoPlayer.
         *  Only Stage 2 may use this — the Stage 1 window must
         *  never see REPEAT_MODE_ALL (its wrap neighbours are
         *  materialised by refill instead). */
        ALL
    }

    public static Repeat repeatForMode(String mode) {
        if ("all".equals(mode)) return Repeat.ALL;
        if ("one".equals(mode) || "two".equals(mode)) return Repeat.ONE;
        return Repeat.OFF;
    }

    // ---- Timeline diff plan ----

    public enum PlanAction {
        /** Timeline already equals the target queue. */
        NONE,
        /** Target only appends entries after the live timeline
         *  (radio refill): addMediaItems at the end. */
        APPEND,
        /** Target is a prefix of the live timeline (tail removed):
         *  removeMediaItems from the target size. */
        TRIM_TAIL,
        /** The current item survives in the target queue: replace
         *  the head before it and the tail after it, never
         *  touching the current period, so playback does not
         *  reload or stutter on a queue edit. */
        PRESERVE_CURRENT,
        /** The current item is gone from the target queue (removed
         *  current / brand-new queue): setMediaItems at the
         *  pointer. */
        REBUILD
    }

    public static final class Plan {
        public final PlanAction action;
        /** APPEND: first target index to add. TRIM_TAIL: new size. */
        public final int fromIndex;
        /** PRESERVE_CURRENT: where the current item sits in the
         *  target queue. -1 otherwise. */
        public final int currentTargetIndex;

        Plan(PlanAction action, int fromIndex, int currentTargetIndex) {
            this.action = action;
            this.fromIndex = fromIndex;
            this.currentTargetIndex = currentTargetIndex;
        }

        @Override
        public String toString() {
            return action + "(from=" + fromIndex
                    + ", currentTarget=" + currentTargetIndex + ")";
        }
    }

    /**
     * Diff the live timeline mediaIds against the target queue
     * mediaIds. currentTimelineIndex is the player's current
     * index; targetIndex is the queue pointer (used to pick the
     * right copy when the current mediaId is a bare videoId that
     * appears more than once).
     *
     * The plan never reloads the current item when it survives:
     * APPEND / TRIM_TAIL / PRESERVE_CURRENT only touch items
     * before or after it. REBUILD is reserved for a current item
     * that no longer exists in the queue.
     */
    public static Plan plan(List<String> currentIds,
                            List<String> targetIds,
                            int currentTimelineIndex,
                            int targetIndex) {
        List<String> current = currentIds == null
                ? new ArrayList<>() : currentIds;
        List<String> target = targetIds == null
                ? new ArrayList<>() : targetIds;
        if (current.equals(target)) {
            return new Plan(PlanAction.NONE, target.size(), -1);
        }
        // APPEND / TRIM_TAIL are only safe when the current item
        // survives at the same index; a removed current item must
        // fall through to PRESERVE_CURRENT / REBUILD, never be
        // trimmed out from under playback.
        boolean currentSurvivesInPlace = currentTimelineIndex >= 0
                && currentTimelineIndex < current.size()
                && currentTimelineIndex < target.size()
                && current.get(currentTimelineIndex)
                        .equals(target.get(currentTimelineIndex));
        if (currentSurvivesInPlace
                && target.size() > current.size()
                && target.subList(0, current.size()).equals(current)) {
            return new Plan(PlanAction.APPEND, current.size(), -1);
        }
        if (currentSurvivesInPlace
                && current.size() > target.size()
                && current.subList(0, target.size()).equals(target)) {
            return new Plan(PlanAction.TRIM_TAIL, target.size(), -1);
        }
        if (currentTimelineIndex >= 0
                && currentTimelineIndex < current.size()) {
            String currentId = current.get(currentTimelineIndex);
            int match = occurrenceNear(target, currentId, targetIndex);
            if (match >= 0) {
                return new Plan(PlanAction.PRESERVE_CURRENT, -1, match);
            }
        }
        return new Plan(PlanAction.REBUILD, -1, -1);
    }

    /** Index of mediaId in ids closest to nearIndex, or -1. Exact
     *  instance mediaIds occur once; bare-videoId duplicates pick
     *  the copy nearest the pointer so stacked copies do not swap
     *  identity on a queue edit. */
    static int occurrenceNear(List<String> ids, String mediaId,
                              int nearIndex) {
        if (ids == null || mediaId == null || mediaId.isEmpty()) {
            return -1;
        }
        int best = -1;
        int bestDistance = Integer.MAX_VALUE;
        for (int i = 0; i < ids.size(); i++) {
            if (!mediaId.equals(ids.get(i))) continue;
            int distance = Math.abs(i - nearIndex);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = i;
            }
        }
        return best;
    }
}
