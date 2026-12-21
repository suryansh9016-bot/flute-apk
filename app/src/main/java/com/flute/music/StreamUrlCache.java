package com.flute.music;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * v1.8.7: in-memory cache of resolved NewPipe stream URLs.
 *
 * Why: a NewPipe extraction is a ~1s network call with no
 * cancellation (NewPipeAudio's pool has no cancellation), and the
 * web re-syncs the native [prev, current, next] window on EVERY
 * track change. The neighbour URLs were re-extracted from scratch
 * every time, so the next item landed 1-2s after the track started and
 * a fast second tap always missed and fell back to a full
 * ACTION_PLAY teardown (the play -> micro-stop -> play stutter).
 * With the cache, a neighbour re-sync for a recently-resolved
 * track costs no network at all, and a fallback play of a
 * recently-played track skips the extraction too.
 *
 * Safety: YouTube googlevideo URLs are signed and expire after
 * hours; an 8-minute TTL (3 for opus, see below) plus the URL's
 * own expire= guard is safely inside that. Each entry also
 * carries the User-Agent its URL was fetched with ("" = NewPipe's
 * Chrome UA = FlutePlaybackService.DEFAULT_UA; InnerTube
 * fast-path entries carry the InnerTube client UA) so a cached
 * URL is always played with the UA it was fetched with — a
 * mismatched UA is a CDN 403 (ExoPlayer 2004). LRU-capped at
 * 50 entries so a long session can't grow it unboundedly.
 * Threading: all access is synchronized; FluteBridge calls it
 * from the main thread and from extraction callbacks (also main
 * thread — NewPipeAudio posts results there).
 */
public class StreamUrlCache {

    /** Stream URLs stay valid for hours; 8 minutes is safely inside. */
    public static final long TTL_MS = 8 * 60 * 1000;
    /** 2026-12-16: cached OPUS URLs are the ones that keep 2004ing
     *  on seek-back/neighbour play (fresh opus plays fine), so opus
     *  entries age out much faster; m4a keeps the full TTL. */
    public static final long OPUS_TTL_MS = 3 * 60 * 1000;
    /** Fresh-link prefetch (2026-12-18 evening): a neighbour item
     *  already inserted in the player window is NOT re-checked
     *  against this cache, so its URL ages for the whole current
     *  song and 403s on advance (Brothers of Blood prev-seek,
     *  As the World Caves In opus 403 -> m4a ~10s). The service's
     *  periodic refresh re-extracts a neighbour whose cached link
     *  is older than these (well inside the TTLs above, so the
     *  replacement lands long before the old link can die). */
    public static final long PREFETCH_OPUS_STALE_MS = 100 * 1000;
    public static final long PREFETCH_M4A_STALE_MS = 240 * 1000;
    /** Urgent play/advance must not gamble on an aged cached link:
     *  past these ages it extracts fresh instead of serving the
     *  cache. The entry is KEPT (background neighbour resolve may
     *  still use it inside the full TTL, and it is the last-resort
     *  fallback if the fresh extraction fails). */
    public static final long URGENT_OPUS_MAX_AGE_MS = 120 * 1000;
    public static final long URGENT_M4A_MAX_AGE_MS = 300 * 1000;
    private static final int MAX_ENTRIES = 50;

    public static class Entry {
        public final String url;
        public final long bitrate;
        public final String mimeType;
        public final String formatName;
        /** Format-health class (opus/m4a/"") — see NewPipeAudio. */
        public final String formatClass;
        /** When the URL was MINTED by its extraction (extraction
         *  audit 2026-12-19) — not when put() happened to run.
         *  An instant alternate swapped in minutes after its
         *  extraction keeps its real age, so TTL / urgent-age /
         *  dead-mark checks cannot be reset by a late put. */
        public final long fetchedAtMs;
        /** Extraction-known itag/duration (0 = legacy put without
         *  them) so a cache hit is a complete result, not a
         *  url-only shell the caller must guess around. */
        public final int itag;
        public final long durationSec;
        /** UA the URL was fetched with; "" = default Chrome UA. */
        public final String userAgent;
        /** Extraction source ("InnerTube/ANDROID_VR", "" =
         *  NewPipe/legacy) — carried so a cache hit reports its
         *  real origin in the stream-resolved diagnostic instead
         *  of guessing NewPipe (2026-12-21, Claude patch 6). */
        public final String source;

        public Entry(String url, long bitrate, String mimeType, String formatName, long fetchedAtMs) {
            this(url, bitrate, mimeType, formatName, fetchedAtMs, 0, 0);
        }

        public Entry(String url, long bitrate, String mimeType, String formatName,
                     long fetchedAtMs, int itag, long durationSec) {
            this(url, bitrate, mimeType, formatName, fetchedAtMs, itag,
                    durationSec, "");
        }

        public Entry(String url, long bitrate, String mimeType, String formatName,
                     long fetchedAtMs, int itag, long durationSec,
                     String userAgent) {
            this(url, bitrate, mimeType, formatName, fetchedAtMs, itag,
                    durationSec, userAgent, "");
        }

        public Entry(String url, long bitrate, String mimeType, String formatName,
                     long fetchedAtMs, int itag, long durationSec,
                     String userAgent, String source) {
            this.url = url;
            this.bitrate = bitrate;
            this.mimeType = mimeType;
            this.formatName = formatName;
            String cls = NewPipeAudio.formatClassOf(itag, mimeType, formatName);
            this.formatClass = cls.isEmpty()
                    ? NewPipeAudio.formatClassOfUrl(url) : cls;
            this.fetchedAtMs = fetchedAtMs;
            this.itag = itag;
            this.durationSec = durationSec;
            this.userAgent = userAgent == null ? "" : userAgent;
            this.source = source == null ? "" : source;
        }

        public boolean isExpired(long nowMs) {
            long ttl = NewPipeAudio.FORMAT_OPUS.equals(formatClass)
                    ? OPUS_TTL_MS : TTL_MS;
            if (nowMs - fetchedAtMs > ttl) return true;
            // googlevideo URLs carry expire=<epoch-seconds>; never hand
            // out a URL inside its last 90s (2004 source error).
            try {
                // Match the expire= PARAMETER, not any substring
                // that happens to contain it.
                int i = url.indexOf("&expire=");
                if (i < 0) i = url.indexOf("?expire=");
                if (i >= 0) {
                    i += 1;
                    int j = i + 7, k = j;
                    while (k < url.length() && Character.isDigit(url.charAt(k))) k++;
                    if (k > j) {
                        long expMs = Long.parseLong(url.substring(j, k)) * 1000L;
                        if (nowMs > expMs - 90_000) return true;
                    }
                }
            } catch (Throwable ignored) {}
            return false;
        }

        public long ageMs(long nowMs) {
            return Math.max(0, nowMs - fetchedAtMs);
        }

        /** Too old to hand to an urgent play/advance (see
         *  URGENT_*_MAX_AGE_MS) — still inside the full TTL. */
        public boolean isTooOldForUrgent(long nowMs) {
            long max = NewPipeAudio.FORMAT_OPUS.equals(formatClass)
                    ? URGENT_OPUS_MAX_AGE_MS : URGENT_M4A_MAX_AGE_MS;
            return ageMs(nowMs) > max;
        }

        /** Old enough that the fresh-link prefetch should replace
         *  the neighbour item carrying this link (see
         *  PREFETCH_*_STALE_MS). */
        public boolean isStaleForPrefetch(long nowMs) {
            long max = NewPipeAudio.FORMAT_OPUS.equals(formatClass)
                    ? PREFETCH_OPUS_STALE_MS : PREFETCH_M4A_STALE_MS;
            return ageMs(nowMs) > max;
        }
    }

    private static final Map<String, Entry> CACHE =
            new LinkedHashMap<String, Entry>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, StreamUrlCache.Entry> eldest) {
                    return size() > MAX_ENTRIES;
                }
            };

    public static synchronized Entry get(String videoId) {
        if (videoId == null) return null;
        Entry e = CACHE.get(videoId);
        if (e == null) return null;
        if (e.isExpired(System.currentTimeMillis())) {
            CACHE.remove(videoId);
            return null;
        }
        // Format health: never hand out a cached URL whose format
        // recently 2004'd FOR THIS VIDEO — that is the
        // seek-back-into-dead-opus loop. Global-only death
        // (Abyss Watchers 2026-12-18) condemns AGED urls of that
        // format, not a fresh mint: drop it only once it is older
        // than the fresh-link stale threshold, so a both-globally-
        // dead neighbour refill can pre-buffer and re-serve the
        // fresh m4a it just extracted instead of backing off.
        long nowMs = System.currentTimeMillis();
        // Extraction audit 2026-12-19: a per-video-dead entry
        // MINTED BEFORE the dead mark is the pre-mark shape — an
        // extraction that started before the 2004 and landed
        // after the cache purge re-cached it, and the fresh-age
        // exemption below then served it as a "fresh mint" even
        // though this video's format had just failed. Drop it at
        // any age. An entry minted AFTER the mark is the
        // deliberate both-dead fresh mint and keeps the exemption
        // until the stale threshold. Global-only death keeps the
        // age rule only (Abyss Watchers: another song's 403 does
        // not condemn this fresh URL).
        long videoMarkAt = NewPipeAudio.videoFormatDeadMarkAtMs(
                videoId, e.formatClass);
        if (videoMarkAt > 0 && e.fetchedAtMs < videoMarkAt) {
            CACHE.remove(videoId);
            DiagnosticsLog.log("ENGINE", "stream URL cache dropped pre-mark "
                    + e.formatClass + " entry for \"" + videoId
                    + "\" (minted before this video's dead mark)");
            return null;
        }
        // Stale-flag fix 22:02: a FRESH mint is served even when
        // its format carries a dead mark (the mark is about the
        // aged URL that 403'd, not this one); only an aged
        // dead-marked entry is dropped.
        if ((NewPipeAudio.isFormatDeadForVideo(videoId, e.formatClass)
                || NewPipeAudio.isFormatDeadGlobally(e.formatClass))
                && e.isStaleForPrefetch(nowMs)) {
            CACHE.remove(videoId);
            DiagnosticsLog.log("ENGINE", "stream URL cache dropped dead "
                    + e.formatClass + " entry for \"" + videoId + "\"");
            return null;
        }
        return e;
    }

    /** Urgent-path read: like get(), but an entry older than the
     *  urgent max age (opus 120s / m4a 300s) is NOT served — the
     *  caller extracts fresh instead of gambling the tap/advance
     *  on a link that may 403. The entry stays cached: background
     *  resolve keeps the full TTL, and peek() still finds it as a
     *  last-resort fallback if the fresh extraction fails. */
    public static synchronized Entry getForUrgent(String videoId) {
        Entry e = get(videoId);
        if (e == null) return null;
        long now = System.currentTimeMillis();
        if (e.isTooOldForUrgent(now)) {
            DiagnosticsLog.log("ENGINE", "stream URL cache entry for \""
                    + videoId + "\" is " + (e.ageMs(now) / 1000)
                    + "s old (" + e.formatClass
                    + ") — too old for urgent play, extracting fresh"
                    + " (entry kept for background/fallback)");
            return null;
        }
        return e;
    }

    /** Entry without expiry/health filtering — the 2004 handler
     *  reads the failed format off it before invalidating. */
    public static synchronized Entry peek(String videoId) {
        return videoId == null ? null : CACHE.get(videoId);
    }

    /** Drop EVERY cached URL of one format class. Called on a
     *  real 2004: if one cached opus URL is dead, its cached
     *  siblings (same age/shape, pre-resolved neighbours) are
     *  suspect too — re-extracting them as m4a in the background
     *  is cheaper than each 2004ing on tap. Returns the count. */
    public static synchronized int invalidateFormat(String formatClass) {
        if (formatClass == null || formatClass.isEmpty()) return 0;
        int removed = 0;
        java.util.Iterator<Map.Entry<String, Entry>> it =
                CACHE.entrySet().iterator();
        while (it.hasNext()) {
            if (formatClass.equals(it.next().getValue().formatClass)) {
                it.remove();
                removed++;
            }
        }
        return removed;
    }

    /** Cache an extraction result with its real mint time, itag
     *  and duration. Preferred over put(): a result that lands
     *  late (joined extraction, instant alternate) must not
     *  reset the URL's age clock. */
    public static synchronized void putResult(
            String videoId, NewPipeAudio.AudioResult result) {
        if (result == null) return;
        // 2026-12-21 (Claude patch 5): InnerTube URLs ARE cached
        // now, with result.userAgent stored by putAt below. The
        // old no-cache reason (one volatile currentUserAgent for
        // every request) died with strict Stage 1: the timeline
        // resolver stamps each item's own UA into its DataSpec
        // headers, and every cache-hit path copies
        // cached.userAgent onto the hit (FluteBridge,
        // FlutePlaybackService, MixSongPlayer), so a cached
        // neighbour pre-buffers under its own mint UA.
        putAt(videoId, result.url, result.bitrate, result.mimeType,
                result.formatName,
                result.mintedAtMs > 0 ? result.mintedAtMs
                        : System.currentTimeMillis(),
                result.itag, result.durationSec, result.userAgent,
                result.source);
    }

    public static synchronized void putAt(String videoId, String url,
                                          long bitrate, String mimeType,
                                          String formatName, long fetchedAtMs,
                                          int itag, long durationSec) {
        putAt(videoId, url, bitrate, mimeType, formatName, fetchedAtMs,
                itag, durationSec, "");
    }

    public static synchronized void putAt(String videoId, String url,
                                          long bitrate, String mimeType,
                                          String formatName, long fetchedAtMs,
                                          int itag, long durationSec,
                                          String userAgent) {
        putAt(videoId, url, bitrate, mimeType, formatName, fetchedAtMs,
                itag, durationSec, userAgent, "");
    }

    public static synchronized void putAt(String videoId, String url,
                                          long bitrate, String mimeType,
                                          String formatName, long fetchedAtMs,
                                          int itag, long durationSec,
                                          String userAgent, String source) {
        if (videoId == null || url == null || url.isEmpty()) return;
        Entry existing = CACHE.get(videoId);
        if (existing != null) {
            if (existing.url.equals(url)) {
                // Same URL re-put (several waiters, an alternate
                // swap re-caching it): age never resets. Keep the
                // earliest mint proof; only an earlier fetchedAt
                // replaces the entry.
                if (existing.fetchedAtMs <= fetchedAtMs) return;
            } else if (existing.fetchedAtMs > fetchedAtMs) {
                // Extraction audit 2026-12-19: an older extraction
                // landing after a newer one (watchdog zombie
                // callbacks are discarded, but a deferred/joined
                // resolve can still deliver late) must not poison
                // the cache by overwriting the fresher URL with
                // its older one.
                DiagnosticsLog.log("ENGINE", "stream URL cache kept newer entry for \""
                        + videoId + "\" (late older extraction ignored)");
                return;
            }
        }
        Entry e = new Entry(url, bitrate, mimeType, formatName,
                fetchedAtMs, itag, durationSec, userAgent, source);
        // Re-check (2026-12-16): an extraction that STARTED before a
        // 2004 marked this format dead FOR THIS VIDEO can land
        // AFTER the purge and re-cache the dead shape. get() would
        // filter it while the mark lives, but never store it at
        // all. Global-only death does not refuse a fresh mint
        // (Abyss Watchers 2026-12-18): refusing it left the
        // both-globally-dead neighbour with no cache age proof,
        // so the window treated its fresh link as dead forever.
        // Stale-flag fix 22:02: store it even when its format is
        // dead-marked — refusing it left the window slot with no
        // cache age proof, isDeadWindowItem treated the fresh
        // link as dead forever, and refill backed off instead of
        // pre-buffering. get() above drops it once aged past the
        // stale threshold, and (2026-12-19) at any age when it was
        // minted before this video's dead mark. The entry is the
        // age proof either way; serving is get()'s decision.
        CACHE.put(videoId, e);
    }

    /** Legacy put without mint proof: fetchedAt = now. Callers
     *  holding an AudioResult should use putResult so a late
     *  landing cannot reset the URL's age. */
    public static synchronized void put(String videoId, String url, long bitrate,
                                        String mimeType, String formatName) {
        putAt(videoId, url, bitrate, mimeType, formatName,
                System.currentTimeMillis(), 0, 0);
    }

    public static synchronized void invalidate(String videoId) {
        if (videoId != null) CACHE.remove(videoId);
    }

    public static synchronized void clear() {
        CACHE.clear();
    }
}
