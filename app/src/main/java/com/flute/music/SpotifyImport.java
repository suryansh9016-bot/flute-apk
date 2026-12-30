package com.flute.music;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Import from Spotify" — v1.7. No Spotify API key, no Premium: the
 * playlist content comes from Spotify's own public pages.
 *
 *   1. Embed fetch (fetchEmbedPlaylist): GET
 *      https://open.spotify.com/embed/playlist/{id} with a browser UA.
 *      The page inlines a __NEXT_DATA__ JSON blob with the playlist
 *      name + every track (title, artists, album, duration_ms, cover).
 *      Runs natively, so there is no CORS problem — the web app could
 *      never fetch this itself (Spotify sends no
 *      Access-Control-Allow-Origin). Private playlists are not served
 *      by the embed: those only come in through the in-app browser
 *      scrape (SpotifyBrowserActivity) or a CSV export.
 *   2. CSV parse (parseCsv): Spotify exports, header-tolerant.
 *   3. Id extraction (extractPlaylistId): links, spotify: URIs, bare ids.
 *
 * Everything here runs on a background thread (called from FluteBridge
 * / MainActivity) and never throws: failures come back as null / empty
 * so the caller can report them instead of crashing.
 */
public final class SpotifyImport {

    private SpotifyImport() {}

    private static final int TIMEOUT_MS = 15000;
    // Night hunt 2026-12-18: was 2MB — large public playlist embed
    // pages exceed that, the truncated __NEXT_DATA__ failed to parse
    // and a public playlist was misreported as private. 8MB covers
    // 100+ track embeds with artwork metadata.
    private static final int MAX_BODY_BYTES = 8 * 1024 * 1024;

    /** Known Spotify-export header cells (exact match, lower-cased). */
    private static final java.util.Set<String> KNOWN_CSV_HEADERS =
            new java.util.HashSet<>(java.util.Arrays.asList(
                    "track name", "track", "title", "song", "name", "artist",
                    "artists", "artist name", "album", "album name", "duration",
                    "duration (ms)", "length", "track duration", "track uri",
                    "uri", "added at", "spotify track uri"));

    private static final Pattern PLAYLIST_URL =
            Pattern.compile("open\\.spotify\\.com/playlist/([A-Za-z0-9]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PLAYLIST_URI =
            Pattern.compile("spotify:playlist:([A-Za-z0-9]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern LIKED_URL =
            Pattern.compile("open\\.spotify\\.com/collection/tracks", Pattern.CASE_INSENSITIVE);
    private static final Pattern BARE_ID = Pattern.compile("^[A-Za-z0-9]{22}$");

    /** Extract a playlist id from shared text. "liked" for
     *  /collection/tracks (Liked Songs), null when there is none. */
    public static String extractPlaylistId(String text) {
        if (text == null) return null;
        if (LIKED_URL.matcher(text).find()) return "liked";
        Matcher tm = Pattern.compile(
                "open\\.spotify\\.com/(?:[^/\\s]+/)?(track|album)/([A-Za-z0-9]{22})",
                Pattern.CASE_INSENSITIVE).matcher(text);
        if (tm.find()) return tm.group(1).toLowerCase() + ":" + tm.group(2);
        tm = Pattern.compile("spotify:(track|album):([A-Za-z0-9]{22})",
                Pattern.CASE_INSENSITIVE).matcher(text);
        if (tm.find()) return tm.group(1).toLowerCase() + ":" + tm.group(2);
        Matcher m = PLAYLIST_URL.matcher(text);
        if (m.find()) return m.group(1);
        m = PLAYLIST_URI.matcher(text);
        if (m.find()) return m.group(1);
        if (BARE_ID.matcher(text.trim()).matches()) return text.trim();
        return null;
    }

    /** Fetch + parse the public embed page for one playlist id.
     *  Returns {name, tracks:[{title,artist,album,duration,artworkUrl}],
     *  coverImage} (duration in seconds; coverImage only when the page
     *  had an og:image), or null on any failure. */
    public static JSONObject fetchEmbedPlaylist(String playlistId) {
        if (playlistId == null || playlistId.isEmpty() || "liked".equals(playlistId)) return null;
        // External link (2026-12-29): "track:ID" / "album:ID" bhi aata
        // hai — embed page teeno ki ek jaisi, sirf path badalta hai.
        String type = "playlist";
        if (playlistId.startsWith("track:") || playlistId.startsWith("album:")) {
            type = playlistId.substring(0, playlistId.indexOf(':'));
            playlistId = playlistId.substring(playlistId.indexOf(':') + 1);
            if (!playlistId.matches("[A-Za-z0-9]{22}")) return null;
        }
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://open.spotify.com/embed/" + type + "/" + playlistId);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 11; Pixel 5) AppleWebKit/537.36 "
                            + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36");
            conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;
            InputStream in = conn.getInputStream();
            byte[] body = readUpTo(in, MAX_BODY_BYTES);
            FluteDataUsage.noteOtherNativeBytes(body.length);
            FluteDataUsage.noteHostBytes("spotify.com", body.length);
            String html = new String(body, StandardCharsets.UTF_8);
            return parseEmbedHtml(html);
        } catch (Exception ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] readUpTo(InputStream in, int max) throws Exception {
        byte[] buf = new byte[8192];
        byte[] out = new byte[0];
        int n;
        int total = 0;
        while ((n = in.read(buf)) != -1 && total < max) {
            int take = Math.min(n, max - total);
            byte[] next = new byte[total + take];
            System.arraycopy(out, 0, next, 0, total);
            System.arraycopy(buf, 0, next, total, take);
            out = next;
            total += take;
        }
        return out;
    }

    /** Parse an embed-page HTML string. Same shape-matching strategy as
     *  the web side's parseEmbedHtml (lib/spotifyImport.ts): pull the
     *  __NEXT_DATA__ JSON and collect every track-shaped object — the OLD
     *  shape (name + artists[{name}] + duration_ms) and the NEW shape
     *  (title + subtitle + duration in ms, in trackList arrays) — plus
     *  the og:title / <title> for the playlist name and the og:image
     *  for the playlist's own cover (v1.9.27). */
    public static JSONObject parseEmbedHtml(String html) {
        if (html == null || html.isEmpty()) return null;
        try {
            String name = null;
            Matcher og = Pattern.compile(
                    "<meta[^>]+property=[\"']og:title[\"'][^>]+content=[\"']([^\"']+)[\"']",
                    Pattern.CASE_INSENSITIVE).matcher(html);
            if (og.find()) name = og.group(1).trim();
            if (name == null || name.isEmpty()) {
                Matcher t = Pattern.compile("<title[^>]*>([^<]+)</title>",
                        Pattern.CASE_INSENSITIVE).matcher(html);
                if (t.find()) {
                    name = t.group(1).replaceAll("\\s*\\|\\s*Spotify\\s*$", "").trim();
                }
            }

            // v1.9.27 parity with the web parseEmbedHtml: the playlist's
            // own cover (Spotify og:image, an i.scdn.co URL). Same
            // dual-order match as og:title — property first, then
            // content-first.
            String coverImage = "";
            Matcher ogImg = Pattern.compile(
                    "<meta[^>]+property=[\"']og:image[\"'][^>]+content=[\"']([^\"']+)[\"']",
                    Pattern.CASE_INSENSITIVE).matcher(html);
            boolean imgFound = ogImg.find();
            if (!imgFound) {
                ogImg = Pattern.compile(
                        "<meta[^>]+content=[\"']([^\"']+)[\"'][^>]+property=[\"']og:image[\"']",
                        Pattern.CASE_INSENSITIVE).matcher(html);
                imgFound = ogImg.find();
            }
            if (imgFound) coverImage = ogImg.group(1).trim();

            String jsonText = null;
            Matcher nd = Pattern.compile(
                    "<script[^>]+id=[\"']__NEXT_DATA__[\"'][^>]*>([\\s\\S]*?)</script>",
                    Pattern.CASE_INSENSITIVE).matcher(html);
            if (nd.find()) jsonText = nd.group(1);

            JSONArray tracks = new JSONArray();
            if (jsonText != null) {
                JSONObject root = new JSONObject(jsonText);
                collectTracks(root, tracks);
            }
            if (tracks.length() == 0) return null;
            // De-dupe CONSECUTIVE duplicates only (the page inlines
            // tracks twice back-to-back). Night hunt 2026-12-18: the
            // old global HashSet silently dropped legitimate repeat
            // entries and same-title songs by different artists.
            JSONArray deduped = new JSONArray();
            String prevKey = null;
            for (int i = 0; i < tracks.length(); i++) {
                JSONObject t = tracks.getJSONObject(i);
                String key = t.optString("title", "").toLowerCase()
                        + "::" + t.optString("artist", "").toLowerCase();
                if (!key.equals(prevKey)) deduped.put(t);
                prevKey = key;
            }
            JSONObject out = new JSONObject();
            out.put("name", name == null || name.isEmpty() ? "Spotify Playlist" : name);
            out.put("tracks", deduped);
            if (!coverImage.isEmpty()) out.put("coverImage", coverImage);
            return out;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void collectTracks(Object node, JSONArray out) {
        if (node == null) return;
        if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) collectTracks(arr.opt(i), out);
            return;
        }
        if (!(node instanceof JSONObject)) return;
        JSONObject rec = (JSONObject) node;
        String name = rec.optString("name", "").trim();
        JSONArray artists = rec.optJSONArray("artists");
        long durMs = rec.optLong("duration_ms", -1);
        if (!name.isEmpty() && artists != null && artists.length() > 0 && durMs > 0) {
            List<String> artistNames = new ArrayList<>();
            for (int i = 0; i < artists.length(); i++) {
                JSONObject a = artists.optJSONObject(i);
                if (a != null) {
                    String an = a.optString("name", "").trim();
                    if (!an.isEmpty()) artistNames.add(an);
                }
            }
            if (!artistNames.isEmpty()) {
                String album = "";
                String artwork = "";
                JSONObject albumRec = rec.optJSONObject("album");
                if (albumRec != null) {
                    album = albumRec.optString("name", "").trim();
                    JSONArray images = albumRec.optJSONArray("images");
                    if (images != null && images.length() > 0) {
                        // Widest image wins (Spotify API order is
                        // largest-first — position alone took the
                        // 64px thumb); no widths keeps last-entry.
                        JSONObject best = null;
                        int bestW = -1;
                        for (int i = 0; i < images.length(); i++) {
                            JSONObject im = images.optJSONObject(i);
                            if (im == null) continue;
                            int w = im.optInt("width", 0);
                            if (w >= bestW) { bestW = w; best = im; }
                        }
                        if (best != null) artwork = best.optString("url", "");
                    }
                }
                try {
                    JSONObject t = new JSONObject();
                    t.put("title", name);
                    t.put("artist", join(artistNames, ", "));
                    t.put("album", album);
                    t.put("duration", Math.round(durMs / 1000.0));
                    t.put("artworkUrl", artwork);
                    out.put(t);
                } catch (Exception ignored) {
                }
                return; // don't descend into a track already taken
            }
        }
        // New embed shape (Spotify's current format): trackList entries
        // carry {uri:"spotify:track:...", title, subtitle, duration} —
        // duration in MILLISECONDS, subtitle = artist(s), no album or
        // artwork. Guard on the track URI / entityType so the playlist
        // entity itself (which also has title/subtitle/duration) is
        // never mistaken for a track.
        String newTitle = rec.optString("title", "").trim();
        long newDurMs = rec.optLong("duration", -1);
        String newUri = rec.optString("uri", "");
        String newType = rec.optString("entityType", "");
        if (!newTitle.isEmpty() && newDurMs > 0
                && (newUri.startsWith("spotify:track:") || "track".equals(newType))) {
            try {
                JSONObject t = new JSONObject();
                t.put("title", newTitle);
                t.put("artist", rec.optString("subtitle", "").trim());
                t.put("album", "");
                t.put("duration", Math.round(newDurMs / 1000.0));
                t.put("artworkUrl", "");
                out.put(t);
            } catch (Exception ignored) {
            }
            return; // don't descend into a track already taken
        }
        java.util.Iterator<String> keys = rec.keys();
        while (keys.hasNext()) collectTracks(rec.opt(keys.next()), out);
    }

    private static String join(List<String> parts, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // CSV
    // ------------------------------------------------------------------

    /** Parse an exported Spotify CSV into {name, tracks:[...]} (duration
     *  in seconds). Header-tolerant: Track Name/Title, Artist(s), Album,
     *  Duration (ms or m:ss); header-less files are assumed to be
     *  Title, Artist, Album, Duration. Returns null when no track rows
     *  were found. */
    public static JSONObject parseCsv(String text, String playlistName) {
        if (text == null || text.isEmpty()) return null;
        try {
            List<String[]> rows = parseCsvRows(text);
            if (rows.isEmpty()) return null;
            String[] first = rows.get(0);
            // A header row needs at least two exact known header cells —
            // a plain "Song A" data cell must never count, or a
            // header-less file loses its first song to the header check.
            int headerLike = 0;
            for (String c : first) {
                if (KNOWN_CSV_HEADERS.contains(c.trim().toLowerCase())) headerLike++;
            }
            boolean header = headerLike >= 2;
            int titleIdx = 0, artistIdx = 1, albumIdx = 2, durationIdx = 3;
            int start = 0;
            if (header) {
                titleIdx = headerIndex(first, "track name", "track", "title", "song", "name");
                artistIdx = headerIndex(first, "artist", "artist name", "artists");
                albumIdx = headerIndex(first, "album", "album name");
                durationIdx = headerIndex(first, "duration", "duration (ms)", "length", "track duration");
                if (titleIdx < 0) titleIdx = 0;
                if (artistIdx < 0) artistIdx = 1;
                start = 1;
            }
            JSONArray tracks = new JSONArray();
            for (int r = start; r < rows.size(); r++) {
                String[] row = rows.get(r);
                String title = cell(row, titleIdx);
                if (title.isEmpty()) continue;
                JSONObject t = new JSONObject();
                t.put("title", title);
                t.put("artist", cell(row, artistIdx));
                t.put("album", albumIdx >= 0 ? cell(row, albumIdx) : "");
                t.put("duration", durationIdx >= 0 ? parseDuration(cell(row, durationIdx)) : 0);
                t.put("artworkUrl", "");
                tracks.put(t);
            }
            if (tracks.length() == 0) return null;
            JSONObject out = new JSONObject();
            out.put("name", playlistName == null || playlistName.isEmpty()
                    ? "Spotify CSV" : playlistName);
            out.put("tracks", tracks);
            return out;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String cell(String[] row, int idx) {
        if (idx < 0 || idx >= row.length) return "";
        return row[idx].trim();
    }

    private static int headerIndex(String[] headers, String... names) {
        String[] lower = new String[headers.length];
        for (int i = 0; i < headers.length; i++) lower[i] = headers[i].trim().toLowerCase();
        for (String n : names) {
            for (int i = 0; i < lower.length; i++) {
                if (lower[i].equals(n)) return i;
            }
        }
        for (int i = 0; i < lower.length; i++) {
            for (String n : names) {
                if (lower[i].contains(n)) return i;
            }
        }
        return -1;
    }

    /** "4:29" / "1:02:03" / "269000" (ms) / "269" (seconds) → seconds. */
    static int parseDuration(String value) {
        if (value == null) return 0;
        String s = value.trim();
        if (s.isEmpty()) return 0;
        try {
            if (s.matches("\\d+:\\d{1,2}(:\\d{1,2})?")) {
                String[] parts = s.split(":");
                int total = 0;
                for (String p : parts) total = total * 60 + Integer.parseInt(p);
                return total;
            }
            double n = Double.parseDouble(s.replaceAll("[^\\d.]", ""));
            if (n <= 0) return 0;
            return n > 10000 ? (int) Math.round(n / 1000.0) : (int) Math.round(n);
        } catch (Exception ignored) {
            return 0;
        }
    }

    /** Minimal CSV row parser: quoted fields, "" escapes, \r\n ends. */
    static List<String[]> parseCsvRows(String text) {
        List<String[]> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        boolean fieldStarted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(c);
                }
            } else if (c == '"') {
                if (!fieldStarted && field.length() == 0) {
                    inQuotes = true;
                    fieldStarted = true;
                } else {
                    field.append(c);
                }
            } else if (c == ',') {
                row.add(field.toString());
                field.setLength(0);
                fieldStarted = false;
            } else if (c == '\n') {
                row.add(field.toString());
                field.setLength(0);
                fieldStarted = false;
                rows.add(row.toArray(new String[0]));
                row = new ArrayList<>();
            } else if (c == '\r') {
                if (i + 1 >= text.length() || text.charAt(i + 1) != '\n') {
                    row.add(field.toString());
                    field.setLength(0);
                    fieldStarted = false;
                    rows.add(row.toArray(new String[0]));
                    row = new ArrayList<>();
                }
            } else {
                field.append(c);
                fieldStarted = true;
            }
        }
        if (field.length() > 0 || !row.isEmpty()) {
            row.add(field.toString());
            rows.add(row.toArray(new String[0]));
        }
        List<String[]> out = new ArrayList<>();
        for (String[] r : rows) {
            boolean any = false;
            for (String c : r) {
                if (!c.trim().isEmpty()) { any = true; break; }
            }
            if (any) out.add(r);
        }
        return out;
    }

    /** Read a whole stream as UTF-8 text (for CSV intents). */
    public static String readStream(InputStream in) {
        try {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[8192];
            int n;
            while ((n = reader.read(buf)) != -1) sb.append(buf, 0, n);
            return sb.toString();
        } catch (Exception ignored) {
            return "";
        }
    }
}
