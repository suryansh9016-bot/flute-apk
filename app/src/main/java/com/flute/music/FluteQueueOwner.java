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
        ACCEPT_LEGACY,
        /** Stale baseNativeRevision, but the native queue only
         *  grew by appending (radio refill) past the incoming
         *  queue, which is an exact prefix of it: accept the
         *  incoming queue and keep the native tail. */
        ACCEPT_MERGE_TAIL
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
        return decideSync(incomingSessionId, incomingRevision,
                lastSessionId, lastRevision, sameSignature,
                0, 0, false);
    }

    /**
     * Base-revision check (audit batch B, 2026-12-22): the web
     * stamps each sync with baseNativeRevision — the native
     * revision its queue snapshot was taken against. The old
     * decideSync ignored it, so a sync authored BEFORE a native
     * mutation (radio refill append, notification advance) but
     * delivered after it replaced the whole native queue and
     * silently dropped the appended tail / moved the pointer
     * back. Now: base > 0 and base < currentNativeRevision means
     * native mutated after the web snapshot. That sync is only
     * safe when the native change was a pure append past the
     * incoming queue (nativeTailMergeable, computed by the
     * caller: incoming is an exact prefix of the native queue)
     * — then ACCEPT_MERGE_TAIL keeps the tail. Anything else
     * accepts: the web refreshes its base stamp only on adopt,
     * so a stale base alone must never reject a genuine edit
     * (see the newer-revision branch). base == 0 and
     * base >= current (no native mutation since the snapshot)
     * keep the previous behaviour exactly. A new web session
     * still accepts outright (page reload re-authors from the
     * state it read back; the pending-advance guard in the
     * service covers an in-flight advance).
     */
    public static SyncDecision decideSync(
            String incomingSessionId,
            long incomingRevision,
            String lastSessionId,
            long lastRevision,
            boolean sameSignature,
            long baseNativeRevision,
            long currentNativeRevision,
            boolean nativeTailMergeable) {
        if (incomingRevision <= 0 || incomingSessionId == null
                || incomingSessionId.isEmpty()) {
            return SyncDecision.ACCEPT_LEGACY;
        }
        if (lastSessionId == null || lastSessionId.isEmpty()
                || !incomingSessionId.equals(lastSessionId)) {
            // New session accepts (reload must not strand), but a
            // stale-base snapshot still must not drop a native
            // appended tail it never saw.
            if (baseNativeRevision > 0
                    && baseNativeRevision < currentNativeRevision
                    && nativeTailMergeable) {
                return SyncDecision.ACCEPT_MERGE_TAIL;
            }
            return SyncDecision.ACCEPT;
        }
        if (incomingRevision < lastRevision) {
            return SyncDecision.REJECT_STALE;
        }
        if (incomingRevision == lastRevision) {
            return sameSignature
                    ? SyncDecision.ACCEPT_IDEMPOTENT
                    : SyncDecision.REJECT_STALE;
        }
        // Newer web revision, but authored against a stale
        // native snapshot that native has since mutated.
        // Merge-tail when the caller proved native appended
        // entries this sync never saw; otherwise ACCEPT — never
        // reject on base alone: the web only refreshes its base
        // stamp on adopt (boot/unlock), not after every sync,
        // so base < current is the NORMAL state after the first
        // native pointer move, and rejecting would strand every
        // later web edit. Stale WEB revisions still reject
        // above, which is the debounced-sync race guard.
        if (baseNativeRevision > 0
                && baseNativeRevision < currentNativeRevision
                && nativeTailMergeable) {
            return SyncDecision.ACCEPT_MERGE_TAIL;
        }
        return SyncDecision.ACCEPT;
    }

    /**
     * Native index final (2026-12-30, ping-pong index0/1):
     * playback/queue owner native ek hai, web sirf dikhaye.
     * Web sync queue CONTENT author kar sakta hai (edit,
     * refill, Dhun reorder), par bajte/load hue native item
     * ka pointer sync se override nahi hoga. Pehle stale-sync
     * guard sirf advance ke 2s grace tak tha: iframe index0
     * khatm -> Exo index1 land -> der se aaya debounced web
     * sync index0 le aaya -> pointer/reconcile wapas 0 ->
     * UNPLAYABLE extraction/iframe -> fir 1, yahi ping-pong
     * tha. Ab jab native player asal me usi entry par hai
     * jo incoming queue me native index par waisi hi hai,
     * sync ka alag index ignore hota hai — chahe kitni bhi
     * der baad aaye. Asal web jump explicit play/seek se
     * native item pehle badalta hai (landing pointer set
     * karti hai), isliye woh is rule se nahi rukta; iframe
     * (web engine) ke dauraan caller ye rule lagata hi nahi,
     * wahan sync hi pointer ka saboot hai.
     */
    public static boolean nativeIndexFinal(
            int nativeIndex, int syncIndex,
            boolean webEngineActive, boolean advancePending,
            boolean mergeTail, boolean playingMatchesSync,
            boolean nativeEntryIntactInSync,
            boolean playerHoldsNativeEntry) {
        return nativeIndex >= 0
                && syncIndex != nativeIndex
                && !webEngineActive
                && !advancePending
                && !mergeTail
                && !playingMatchesSync
                && nativeEntryIntactInSync
                && playerHoldsNativeEntry;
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
