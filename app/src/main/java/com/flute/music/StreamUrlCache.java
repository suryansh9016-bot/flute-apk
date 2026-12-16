package com.flute.music;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * v1.8.7: in-memory cache of resolved NewPipe stream URLs.
 *
 * Why: a NewPipe extraction is a ~1s network call with no
 * cancellation (NewPipeAudio uses a cached thread pool), and the
 * web re-syncs the native [prev, current, next] window on EVERY
 * track change. The neighbour URLs were re-extracted from scratch
 * every time, so SET_NEXT landed 1-2s after the track started and
 * a fast second tap always missed and fell back to a full
 * ACTION_PLAY teardown (the play -> micro-stop -> play stutter).
 * With the cache, a neighbour re-sync for a recently-resolved
 * track costs no network at all, and a fallback play of a
 * recently-played track skips the extraction too.
 *
 * Safety: YouTube googlevideo URLs are signed and expire after
 * hours; a 15-minute TTL is safely inside that. The cache holds
 * URLs only — the User-Agent never varies here (NewPipe's Chrome
 * UA is the same string as FlutePlaybackService.DEFAULT_UA, and
 * playNativeTrack passes no explicit UA), so a cached URL is
 * always played with the UA it was fetched with. LRU-capped at
 * 50 entries so a long session can't grow it unboundedly.
 * Threading: all access is synchronized; FluteBridge calls it
 * from the main thread and from extraction callbacks (also main
 * thread — NewPipeAudio posts results there).
 */
public class StreamUrlCache {

    /** Stream URLs stay valid for hours; 15 minutes is safely inside. */
    public static final long TTL_MS = 8 * 60 * 1000;
    private static final int MAX_ENTRIES = 50;

    public static class Entry {
        public final String url;
        public final long bitrate;
        public final String mimeType;
        public final String formatName;
        public final long fetchedAtMs;

        public Entry(String url, long bitrate, String mimeType, String formatName, long fetchedAtMs) {
            this.url = url;
            this.bitrate = bitrate;
            this.mimeType = mimeType;
            this.formatName = formatName;
            this.fetchedAtMs = fetchedAtMs;
        }

        public boolean isExpired(long nowMs) {
            if (nowMs - fetchedAtMs > TTL_MS) return true;
            // googlevideo URLs carry expire=<epoch-seconds>; never hand
            // out a URL inside its last 90s (2004 source error).
            try {
                int i = url.indexOf("expire=");
                if (i >= 0) {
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
        return e;
    }

    public static synchronized void put(String videoId, String url, long bitrate,
                                        String mimeType, String formatName) {
        if (videoId == null || url == null || url.isEmpty()) return;
        CACHE.put(videoId, new Entry(url, bitrate, mimeType, formatName,
                System.currentTimeMillis()));
    }

    public static synchronized void invalidate(String videoId) {
        if (videoId != null) CACHE.remove(videoId);
    }

    public static synchronized void clear() {
        CACHE.clear();
    }
}
