package com.flute.music;

import java.util.ArrayList;
import java.util.List;

/**
 * Stage 1 of the ExoPlayer single-queue-owner migration.
 *
 * Today three representations of the queue exist:
 *   1. the web queue (author of user edits),
 *   2. FlutePlaybackService.sNativeQueue (persisted decision store),
 *   3. the ExoPlayer timeline window [prev, current, next, next2].
 *
 * Stage 1 does NOT cut playback over to a full-queue timeline. It
 * establishes the ownership protocol and the invariant the cutover
 * will rely on:
 *   - every web queue sync carries a session id + monotonic revision;
 *   - native rejects a same-session stale revision instead of letting
 *     a debounced/old sync overwrite a newer queue;
 *   - every native queue/pointer mutation bumps a persisted native
 *     revision that the web adopts back as its base revision;
 *   - the ExoPlayer window is shadow-checked against the queue store
 *     (diagnostics only, never a playback mutation).
 *
 * This class is deliberately pure Java (no Android / org.json) so the
 * protocol and timeline classification can be compiled and tested on
 * a plain JVM. Stage 2 can move the timeline itself behind the same
 * revision contract; Stage 1 keeps the proven window playback path.
 */
public final class FluteQueueOwner {

    public static final int STAGE = 1;

    public enum SyncDecision {
        /** Newer revision, new web session, or first Stage-1 sync. */
        ACCEPT,
        /** Same session + revision + signature: already applied. */
        ACCEPT_IDEMPOTENT,
        /** Same session but older revision, or same revision with a
         *  different queue: a stale sync must not overwrite. */
        REJECT_STALE,
        /** Payload from an older web build (no revision fields). */
        ACCEPT_LEGACY
    }

    public enum TimelineStatus {
        /** Window exactly matches [prev, current, next, next2]. */
        OK,
        /** A neighbour slot is not filled yet (extraction/refill in
         *  flight) or the current item is not in the queue yet
         *  (explicit play landed before its sync). Not an error. */
        PENDING,
        /** A slot holds the wrong entry, stale items sit outside the
         *  window, or the current item is not where the queue says. */
        MISMATCH
    }

    private FluteQueueOwner() {
    }

    /**
     * Decide whether a web queue sync may replace the native store.
     *
     * A new web session (page reload / WebView restart) restarts its
     * revision counter, so a different session id always accepts —
     * the existing pending-advance stale-sync guard in the service
     * still protects an in-flight native advance in that case.
     * Within one session revisions only move forward: lower is
     * stale, equal is idempotent only when the queue signature is
     * identical (equal revision + different queue means two writers
     * raced and the already-applied one wins).
     */
    public static SyncDecision decideSync(
            String incomingSessionId,
            long incomingRevision,
            String lastSessionId,
            long lastRevision,
            boolean sameSignature) {
        if (incomingRevision <= 0 || incomingSessionId == null
                || incomingSessionId.isEmpty()) {
            return SyncDecision.ACCEPT_LEGACY;
        }
        if (lastSessionId == null || lastSessionId.isEmpty()
                || !incomingSessionId.equals(lastSessionId)) {
            return SyncDecision.ACCEPT;
        }
        if (incomingRevision > lastRevision) return SyncDecision.ACCEPT;
        if (incomingRevision == lastRevision && sameSignature) {
            return SyncDecision.ACCEPT_IDEMPOTENT;
        }
        return SyncDecision.REJECT_STALE;
    }

    /**
     * Deterministic FNV-1a signature over canonical queue rows plus
     * pointer/session flags. The web computes the same shape of
     * signature to decide when its revision must increment; native
     * recomputes it from the received payload so a same-revision
     * sync can be proven idempotent (or rejected) without trusting
     * a client-supplied hash.
     */
    public static String signature(List<String> canonicalRows,
                                   int index,
                                   boolean isPlaylist,
                                   boolean noRefillAtEnd) {
        long hash = 0xcbf29ce484222325L;
        hash = mix(hash, "stage" + STAGE);
        hash = mix(hash, "index=" + index);
        hash = mix(hash, "playlist=" + isPlaylist);
        hash = mix(hash, "noRefill=" + noRefillAtEnd);
        if (canonicalRows != null) {
            for (String row : canonicalRows) {
                hash = mix(hash, row == null ? "" : row);
            }
        }
        return Long.toHexString(hash);
    }

    private static long mix(long hash, String value) {
        long h = hash;
        for (int i = 0; i < value.length(); i++) {
            h ^= value.charAt(i);
            h *= 0x100000001b3L;
        }
        // Row separator so ["ab","c"] and ["a","bc"] differ.
        h ^= 0x1f;
        h *= 0x100000001b3L;
        return h;
    }

    /**
     * Expected window mediaIds around queueIndex:
     * [prev, current, next, next2]. A null slot means the queue says
     * nothing playable belongs there (queue edge, or an empty-videoId
     * placeholder that advance paths skip). Repeat-all wraps exactly
     * like the existing window refill; a 2-entry repeat-all queue has
     * no distinct next2, and a 1-entry queue has no neighbours.
     *
     * queueMediaIds entries are "videoId#instanceId" (or bare
     * videoId); an empty string marks a placeholder entry.
     */
    public static List<String> expectedWindow(List<String> queueMediaIds,
                                              int queueIndex,
                                              boolean repeatAll) {
        List<String> window = new ArrayList<>(4);
        for (int i = 0; i < 4; i++) window.add(null);
        if (queueMediaIds == null || queueIndex < 0
                || queueIndex >= queueMediaIds.size()) {
            return window;
        }
        int size = queueMediaIds.size();
        boolean wrap = repeatAll && size > 1;
        int[] idxs = {
                queueIndex - 1 >= 0 ? queueIndex - 1 : (wrap ? size - 1 : -1),
                queueIndex,
                queueIndex + 1 < size ? queueIndex + 1 : (wrap ? 0 : -1),
                queueIndex + 2 < size ? queueIndex + 2
                        : (wrap && size > 2 ? (queueIndex + 2) % size : -1),
        };
        for (int slot = 0; slot < 4; slot++) {
            int idx = idxs[slot];
            if (idx < 0 || (slot != 1 && idx == queueIndex)) continue;
            String mediaId = queueMediaIds.get(idx);
            if (mediaId != null && !mediaId.isEmpty()) {
                window.set(slot, mediaId);
            }
        }
        return window;
    }

    /**
     * Classify the live ExoPlayer timeline against the expected
     * window. actualMediaIds is the timeline in order;
     * currentTimelineIndex is player.getCurrentMediaItemIndex().
     *
     * Missing neighbour slots are PENDING (refill/extraction has not
     * landed yet). A wrong entry in any slot, an item where the
     * queue says the slot is empty, stale items outside the window,
     * or a current index beyond the window head are MISMATCH — the
     * exact drift Stage 2 must eliminate before the timeline can be
     * the queue itself.
     */
    public static TimelineStatus classifyTimeline(
            List<String> expectedWindow,
            List<String> actualMediaIds,
            int currentTimelineIndex) {
        if (expectedWindow == null || expectedWindow.size() != 4
                || actualMediaIds == null || actualMediaIds.isEmpty()
                || currentTimelineIndex < 0
                || currentTimelineIndex >= actualMediaIds.size()) {
            return TimelineStatus.PENDING;
        }
        String expectedCurrent = expectedWindow.get(1);
        if (expectedCurrent == null) return TimelineStatus.PENDING;
        if (!expectedCurrent.equals(actualMediaIds.get(currentTimelineIndex))) {
            return TimelineStatus.MISMATCH;
        }
        // Window head invariant: at most one item (prev) may sit
        // before current; anything earlier is a stale leftover.
        if (currentTimelineIndex > 1) return TimelineStatus.MISMATCH;
        // Nothing may sit beyond next2.
        if (actualMediaIds.size() > currentTimelineIndex + 3) {
            return TimelineStatus.MISMATCH;
        }
        boolean pending = false;
        int[] offsets = {-1, 1, 2};
        int[] slots = {0, 2, 3};
        for (int i = 0; i < offsets.length; i++) {
            String expected = expectedWindow.get(slots[i]);
            int timelineIndex = currentTimelineIndex + offsets[i];
            boolean present = timelineIndex >= 0
                    && timelineIndex < actualMediaIds.size();
            if (expected == null) {
                if (present) return TimelineStatus.MISMATCH;
            } else if (!present) {
                pending = true;
            } else if (!expected.equals(actualMediaIds.get(timelineIndex))) {
                return TimelineStatus.MISMATCH;
            }
        }
        return pending ? TimelineStatus.PENDING : TimelineStatus.OK;
    }
}
