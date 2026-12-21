package com.flute.music;

import java.util.List;

/**
 * Strict Stage 1: ExoPlayer's timeline IS the whole queue.
 * The web authors user edits and syncs them with a session id +
 * monotonic revision; native rejects stale revisions, bumps its
 * own revision on every native queue/pointer mutation, and the
 * web mirrors native index verbatim. There is no second timeline
 * representation to reconcile against.
 *
 * Pure Java (no Android / org.json) so the protocol compiles and
 * tests on a plain JVM.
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

}
