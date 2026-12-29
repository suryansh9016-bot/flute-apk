package com.flute.music;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dhun ranking / tuning, native (2026-12-22). A line-by-line port
 * of the pure computation in the web app:
 *   - tasteRanker.ts  buildModel / scoreCandidate / rankRadioCandidates
 *   - dhunTuning.ts   tuneAutoplayBatch / tuneArtistTopPool /
 *                     enforceQueueCooldown / limitWeavePool /
 *                     tuneMixTracks / rotateMixOpeners / cooldownOrder /
 *                     dedupeBaseVersions / baseTitleKey / non-music
 *   - dhunFatigue.ts  applyFatigueToRefill / applyFatigueOutcome math
 *   - artistNames.ts  splitArtistNames / normArtistName
 *
 * Same weights, same caps, same order — the taste is deliberately
 * aggressive and must not soften. Nothing here reads storage, the
 * network or Android APIs: the web side sends JSON (candidates,
 * taste events, seed, fatigue state, precomputed follow-boost) and
 * gets back track indices. Any failure returns {"ok":false} and
 * the web side runs its original JS path, so playback never stops
 * because of this file. An old APK without the bridge method takes
 * the same web path (typeof check on the web side).
 *
 * Golden parity cases (same inputs must give these exact orders;
 * mirrored in tasteRanker.test.ts / dhunTuning.test.ts /
 * dhunFatigue.test.ts, generated from the web code 2026-12-22):
 *   rank seed=SeedSong/SeedSinger, loved/hated/24h/seed-cap/slowed:
 *     Alpha|Loved, Gamma|Fresh1, Eta (slowed + reverb)|Fresh2,
 *     Iota|Fresh3, Delta|SeedSinger, Kappa|Loved, Lambda|Fresh4,
 *     Mu|Fresh5, Nu|Fresh6, Epsilon|SeedSinger, Xi|Fresh7,
 *     Omicron|Fresh8, Pi|Fresh9, Rho|Fresh10, Sigma|Fresh11,
 *     Beta|Hated   (Theta 24h-out, Zeta seed-cap-out, plain Eta
 *     base-deduped behind its slowed version, meditation out)
 *   fatigue: 8 upcoming halved to F1,F3,F5,F7 (factor 0.5);
 *     refill at 0.5 keeps N1,N3(Other),N4 of N1..N5.
 */
final class FluteDhunNative {

    private FluteDhunNative() {}

    // --- tuning constants: dhunTuning.ts DHUN_TUNING, verbatim ---
    private static final int COOLDOWN_WINDOW = 5;
    private static final double SEED_SHARE = 0.15;
    private static final int SEED_MAX = 2;
    private static final long TRACK_COOLDOWN_MS = 24L * 60 * 60 * 1000;
    private static final int MIX_ARTIST_CAP = 3;
    private static final int MIX_ARTIST_GAP = 4;
    private static final int NON_MUSIC_SECONDS = 12 * 60;
    private static final int TUNED_RELEVANCE_TARGET = 2;
    private static final int FATIGUE_SKIP_SECONDS = 20;

    // ================= entry =================

    /** One JSON in, one JSON out. Never throws. */
    static String handle(String json) {
        try {
            Object parsed = new JsonParser(json == null ? "" : json).parse();
            if (!(parsed instanceof Map)) return "{\"ok\":false}";
            @SuppressWarnings("unchecked")
            Map<String, Object> in = (Map<String, Object>) parsed;
            String op = str(in, "op");
            switch (op) {
                case "rank": return orderJson(rank(in));
                case "tunePool": return orderJson(tunePool(in));
                case "queueCooldown": return orderJson(queueCooldown(in));
                case "limitWeavePool": return orderJson(limitWeavePool(in));
                case "tuneMix": return orderJson(tuneMix(in));
                case "rotateOpeners": return rotateOpeners(in);
                case "fatigueRefill": return fatigueRefill(in);
                case "fatigueOutcome": return fatigueOutcome(in);
                default: return "{\"ok\":false}";
            }
        } catch (Throwable t) {
            return "{\"ok\":false}";
        }
    }

    private static String orderJson(List<Integer> order) {
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"order\":[");
        for (int i = 0; i < order.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(order.get(i).intValue());
        }
        return sb.append("]}").toString();
    }

    // ================= data =================

    private static final class T {
        int idx;
        String id = "", youtubeId = "", title = "", artist = "", genre = "";
        Double duration; // null = unknown, never guessed
        double boost;    // artistAffinityBoost, computed web-side
        boolean movable, isRadio, addedManually;
    }

    private static final class Ev {
        String videoId = "", title = "", artist = "", outcome = "", genre = "";
        double startedAt, seconds;
        boolean liked;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> arr(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof List ? (List<Object>) v : new ArrayList<>();
    }

    private static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof String ? (String) v : "";
    }

    private static double num(Map<String, Object> m, String key, double dflt) {
        Object v = m.get(key);
        return v instanceof Number ? ((Number) v).doubleValue() : dflt;
    }

    private static boolean bool(Map<String, Object> m, String key) {
        return Boolean.TRUE.equals(m.get(key));
    }

    @SuppressWarnings("unchecked")
    private static List<T> tracks(Map<String, Object> in, String key) {
        List<T> out = new ArrayList<>();
        List<Object> raw = arr(in, key);
        for (int i = 0; i < raw.size(); i++) {
            T t = new T();
            t.idx = i;
            if (raw.get(i) instanceof Map) {
                Map<String, Object> m = (Map<String, Object>) raw.get(i);
                t.id = str(m, "id");
                t.youtubeId = str(m, "youtubeId");
                t.title = str(m, "title");
                t.artist = str(m, "artist");
                t.genre = str(m, "genre");
                Object d = m.get("duration");
                t.duration = d instanceof Number ? ((Number) d).doubleValue() : null;
                t.boost = num(m, "boost", 0);
                t.movable = bool(m, "movable");
                t.isRadio = bool(m, "isRadio");
                t.addedManually = bool(m, "addedManually");
            }
            out.add(t);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Ev> events(Map<String, Object> in) {
        List<Ev> out = new ArrayList<>();
        for (Object o : arr(in, "events")) {
            if (!(o instanceof Map)) continue;
            Map<String, Object> m = (Map<String, Object>) o;
            Ev e = new Ev();
            e.videoId = str(m, "videoId");
            e.title = str(m, "title");
            e.artist = str(m, "artist");
            e.outcome = str(m, "outcome");
            e.genre = str(m, "genre");
            e.startedAt = num(m, "startedAt", 0);
            e.seconds = num(m, "seconds", 0);
            e.liked = bool(m, "liked");
            out.add(e);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static T seedOf(Map<String, Object> in) {
        Object v = in.get("seed");
        if (!(v instanceof Map)) return null;
        Map<String, Object> m = (Map<String, Object>) v;
        T t = new T();
        t.title = str(m, "title");
        t.artist = str(m, "artist");
        t.youtubeId = str(m, "youtubeId");
        return t;
    }

    private static List<Integer> indices(List<T> list) {
        List<Integer> out = new ArrayList<>(list.size());
        for (T t : list) out.add(t.idx);
        return out;
    }

    // ================= artistNames.ts =================

    private static final String[] PROTECTED_ARTIST_NAMES = {
        "Crosby, Stills, Nash & Young", "Crosby, Stills & Nash",
        "Earth, Wind & Fire", "Earth Wind & Fire", "Tyler, The Creator",
        "Emerson, Lake & Palmer", "Blood, Sweat & Tears",
        "Peter, Paul and Mary", "King Gizzard & the Lizard Wizard",
        "Sly & the Family Stone", "Tom Petty & the Heartbreakers",
        "Bob Marley & The Wailers", "Gladys Knight & the Pips",
        "Diana Ross & The Supremes", "KC & the Sunshine Band",
        "Joan Jett & the Blackhearts", "Huey Lewis & the News",
        "The Mamas & the Papas", "Daryl Hall & John Oates",
        "Mumford & Sons", "Simon & Garfunkel", "Hall & Oates",
        "Ike & Tina Turner", "Angus & Julia Stone", "Brooks & Dunn",
        "Big & Rich", "Sonny & Cher", "Sam & Dave", "She & Him",
    };

    private static final Pattern[] PROTECTED_PATTERNS = buildProtected();
    private static Pattern[] buildProtected() {
        Pattern[] out = new Pattern[PROTECTED_ARTIST_NAMES.length];
        for (int i = 0; i < out.length; i++) {
            out[i] = Pattern.compile(
                "(?<![\\p{L}\\p{N}])" + Pattern.quote(PROTECTED_ARTIST_NAMES[i])
                    + "(?![\\p{L}\\p{N}])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        }
        return out;
    }

    /** JS \s is Unicode whitespace; Java \s is ASCII. Spell the JS
     *  set out so \b stays ASCII exactly like the JS regexes. */
    private static final String WS =
        "[\\s\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]";

    private static final Pattern SPLIT_RE = Pattern.compile(
        ",|&|•|×|;|\\||" + WS + "+/" + WS + "*|" + WS + "*/" + WS + "+"
            + "|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bfeaturing\\b|\\bwith\\b",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern PLACEHOLDER_RE =
        Pattern.compile("\\uE000(\\d+)\\uE001");
    private static final Pattern EDGE_LEAD =
        Pattern.compile("^[^\\p{L}\\p{N}\\p{M}]+");
    private static final Pattern EDGE_TAIL =
        Pattern.compile("[^\\p{L}\\p{N}\\p{M}]+$");
    private static final Pattern NON_NAME =
        Pattern.compile("[^\\p{L}\\p{N}\\p{M}]+");
    private static final Pattern COMBINING =
        Pattern.compile("[\\u0300-\\u036F\\u200C\\u200D]");

    /** normArtistName: NFD, accents folded, non-letter/number/mark
     *  runs become one space. */
    static String normArtistName(String s) {
        String nfd = Normalizer.normalize(s == null ? "" : s,
            Normalizer.Form.NFD);
        String folded = COMBINING.matcher(nfd).replaceAll("");
        String lower = folded.toLowerCase(Locale.ROOT);
        return NON_NAME.matcher(lower).replaceAll(" ").trim();
    }

    /** splitArtistNames, verbatim rules (protected band names,
     *  separators, edge punctuation, dedupe, Unknown Artist out). */
    static List<String> splitArtistNames(String artist) {
        List<String> out = new ArrayList<>();
        if (artist == null || artist.isEmpty()) return out;
        List<String> hits = new ArrayList<>();
        String masked = artist;
        for (Pattern re : PROTECTED_PATTERNS) {
            Matcher m = re.matcher(masked);
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                hits.add(m.group());
                m.appendReplacement(sb, Matcher.quoteReplacement(
                    "\uE000" + (hits.size() - 1) + "\uE001"));
            }
            m.appendTail(sb);
            masked = sb.toString();
        }
        Set<String> seen = new HashSet<>();
        for (String part : SPLIT_RE.split(masked, -1)) {
            Matcher pm = PLACEHOLDER_RE.matcher(part);
            StringBuffer sb = new StringBuffer();
            while (pm.find()) {
                int i = Integer.parseInt(pm.group(1));
                pm.appendReplacement(sb, Matcher.quoteReplacement(
                    i < hits.size() ? hits.get(i) : ""));
            }
            pm.appendTail(sb);
            String p = EDGE_TAIL.matcher(
                EDGE_LEAD.matcher(sb.toString()).replaceAll(""))
                .replaceAll("").trim();
            if (p.isEmpty()) continue;
            String key = normArtistName(p);
            if (key.isEmpty()) key = p.toLowerCase(Locale.ROOT);
            if (key.equals("unknown artist") || seen.contains(key)) continue;
            seen.add(key);
            out.add(p);
        }
        return out;
    }

    /** artistKeyOf (tasteRanker) == keyOfName (dhunTuning). */
    private static final Pattern TOPIC_SUFFIX =
        Pattern.compile(WS + "+topic$");
    private static final Pattern VEVO_SUFFIX = Pattern.compile("vevo$");

    static String artistKeyOf(String name) {
        String key = normArtistName(name == null ? "" : name);
        String stripped = TOPIC_SUFFIX.matcher(key).replaceAll("").trim();
        if (!stripped.contains(" ")) {
            stripped = VEVO_SUFFIX.matcher(stripped).replaceAll("");
        }
        return stripped.isEmpty() ? key : stripped;
    }

    /** tuningArtistKey: first credited name, canonical. */
    static String tuningArtistKey(String artist) {
        List<String> parts = splitArtistNames(artist == null ? "" : artist);
        String first = !parts.isEmpty() ? parts.get(0)
            : (artist == null ? "" : artist);
        return artistKeyOf(first);
    }

    /** artistKeysOf: every credited singer, deduped, order kept. */
    static List<String> artistKeysOf(String artist) {
        List<String> keys = new ArrayList<>();
        for (String p : splitArtistNames(artist == null ? "" : artist)) {
            String k = artistKeyOf(p);
            if (!k.isEmpty() && !keys.contains(k)) keys.add(k);
        }
        if (!keys.isEmpty()) return keys;
        String k = artistKeyOf(artist == null ? "" : artist);
        if (!k.isEmpty()) keys.add(k);
        return keys;
    }

    private static String firstArtistKey(String artist) {
        List<String> keys = artistKeysOf(artist);
        return keys.isEmpty() ? "" : keys.get(0);
    }

    private static String titleArtistKey(String title, String artist) {
        return normArtistName(title == null ? "" : title)
            + "::" + firstArtistKey(artist == null ? "" : artist);
    }

    private static final Pattern X_SPLIT = Pattern.compile(
        WS + "+x" + WS + "+",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /** creditedArtistKeys (dhunTuning): whole credit, split parts,
     *  and "A x B" collab parts. Not deduped, like the original. */
    static List<String> creditedArtistKeys(String artist) {
        String a = artist == null ? "" : artist;
        List<String> credited = splitArtistNames(a);
        List<String> parts = new ArrayList<>();
        parts.add(a);
        parts.addAll(credited);
        for (String p : credited) {
            for (String sub : X_SPLIT.split(p, -1)) parts.add(sub);
        }
        List<String> out = new ArrayList<>();
        for (String p : parts) {
            String k = artistKeyOf(p);
            if (!k.isEmpty()) out.add(k);
        }
        return out;
    }

    // ================= dhunTuning.ts helpers =================

    // Web parity + user rule: slowed/sped/reverb/nightcore
    // alag gaane, identity se kabhi strip nahi. Sirf
    // official/lyrics jaise upload label strip.
    private static final String VARIANT_TAG =
        "(?:official(?:" + WS + "+(?:music" + WS
        + "+)?(?:video|audio))?|lyrics?|visualizer|audio|video"
        + "|remaster(?:ed)?|topic)";
    private static final Pattern BRACKET_VARIANT = Pattern.compile(
        "[\\[(][^\\])]*\\b" + VARIANT_TAG + "\\b[^\\])]*[\\])]");
    private static final Pattern TRAIL_VARIANT = Pattern.compile(
        WS + "*-" + WS + "*" + VARIANT_TAG
            + "(?:" + WS + "*\\+" + WS + "*reverb)?" + WS + "*\\z");
    private static final Pattern OFFICIAL_TAG = Pattern.compile(
        "\\bofficial" + WS + "+(?:music" + WS + "+)?(?:video|audio)\\b");

    /** baseTitleKey: sirf official/lyrics upload label strip.
     *  Slowed/sped/reverb variant identity me rehte hain. */
    static String baseTitleKey(String title) {
        String cleaned = (title == null ? "" : title)
            .toLowerCase(Locale.ROOT);
        cleaned = BRACKET_VARIANT.matcher(cleaned).replaceAll(" ");
        cleaned = TRAIL_VARIANT.matcher(cleaned).replaceAll(" ");
        cleaned = OFFICIAL_TAG.matcher(cleaned).replaceAll(" ");
        return normArtistName(cleaned);
    }

    static String songBaseKey(String title, String artist) {
        // User rule: slowed/sped-up/reverb alag gaane — exact
        // variant identity, sirf official decoration same.
        String exact = normArtistName(OFFICIAL_TAG.matcher(
            (title == null ? "" : title).toLowerCase(Locale.ROOT))
            .replaceAll(" "));
        return exact.isEmpty() ? "" : exact + "::" + tuningArtistKey(artist);
    }

    private static final Pattern NON_MUSIC_RE = Pattern.compile(
        "\\b(?:meditation|meditate|manifest(?:ation|ing)?|affirmations?"
            + "|hypnosis|sleep" + WS + "+(?:story|sounds?|music)"
            + "|guided" + WS + "+(?:sleep|meditation)|yoga" + WS
            + "+nidra|binaural|asmr)\\b",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    static boolean isNonMusicTrack(T t) {
        if (t.duration != null && t.duration > NON_MUSIC_SECONDS) return true;
        return NON_MUSIC_RE.matcher(t.title).find()
            || NON_MUSIC_RE.matcher(t.artist).find();
    }

    static boolean isNonMusicEvent(Ev e) {
        if (e.seconds > NON_MUSIC_SECONDS) return true;
        return NON_MUSIC_RE.matcher(e.title).find()
            || NON_MUSIC_RE.matcher(e.artist).find();
    }

    static List<T> dedupeBaseVersions(List<T> list) {
        Set<String> seenBase = new HashSet<>();
        Set<String> seenVideo = new HashSet<>();
        List<T> out = new ArrayList<>();
        for (T t : list) {
            String base = songBaseKey(t.title, t.artist);
            if (!base.isEmpty() && seenBase.contains(base)) continue;
            if (!t.youtubeId.isEmpty() && seenVideo.contains(t.youtubeId)) continue;
            if (!base.isEmpty()) seenBase.add(base);
            if (!t.youtubeId.isEmpty()) seenVideo.add(t.youtubeId);
            out.add(t);
        }
        return out;
    }

    static List<T> cooldownOrder(List<T> list, int gap,
                                 List<String> precedingArtists) {
        List<T> remaining = new ArrayList<>(list);
        List<String> recent = new ArrayList<>();
        if (precedingArtists != null) {
            int from = Math.max(0, precedingArtists.size() - gap);
            recent.addAll(precedingArtists.subList(from, precedingArtists.size()));
        }
        List<T> out = new ArrayList<>();
        while (!remaining.isEmpty()) {
            int idx = -1;
            for (int i = 0; i < remaining.size(); i++) {
                String k = tuningArtistKey(remaining.get(i).artist);
                if (k.isEmpty() || !recent.contains(k)) { idx = i; break; }
            }
            T pick = remaining.remove(idx >= 0 ? idx : 0);
            out.add(pick);
            String k = tuningArtistKey(pick.artist);
            if (!k.isEmpty()) {
                recent.add(k);
                while (recent.size() > gap) recent.remove(0);
            }
        }
        return out;
    }

    private static final class RecentKeys {
        final Set<String> video = new HashSet<>();
        final Set<String> base = new HashSet<>();
    }

    private static RecentKeys recentPlayedKeys(List<Ev> events, double now) {
        RecentKeys r = new RecentKeys();
        for (Ev e : events) {
            double age = now - e.startedAt;
            if (age < -5 * 60 * 1000 || age >= TRACK_COOLDOWN_MS) continue;
            boolean counts = e.outcome.equals("finished")
                || e.outcome.equals("skipped-early")
                || e.outcome.equals("skipped")
                || (e.outcome.equals("stopped") && e.seconds >= 30);
            if (!counts) continue;
            if (!e.videoId.isEmpty()) r.video.add(e.videoId);
            String base = songBaseKey(e.title, e.artist);
            if (!base.isEmpty()) r.base.add(base);
        }
        return r;
    }

    /** tuneAutoplayBatch, verbatim: non-music out, base dupes out,
     *  24h out, seed capped 15%/max 2, 1-in-5 cooldown. Never
     *  returns empty for a non-empty batch. */
    static List<T> tuneAutoplayBatch(List<T> batch, T seed,
                                     List<Ev> events, double now) {
        List<T> notNonMusic = new ArrayList<>();
        for (T t : batch) if (!isNonMusicTrack(t)) notNonMusic.add(t);
        List<T> input = dedupeBaseVersions(notNonMusic);
        String seedKey = seed != null ? tuningArtistKey(seed.artist) : "";
        List<String> preceding = new ArrayList<>();
        if (!seedKey.isEmpty()) preceding.add(seedKey);
        if (input.isEmpty()) {
            return cooldownOrder(dedupeBaseVersions(batch),
                COOLDOWN_WINDOW - 1, preceding);
        }
        String seedBase = seed != null ? songBaseKey(seed.title, seed.artist) : "";
        RecentKeys recent = recentPlayedKeys(events, now);
        int nonSeed = input.size();
        if (!seedKey.isEmpty()) {
            nonSeed = 0;
            for (T t : input) {
                if (!tuningArtistKey(t.artist).equals(seedKey)) nonSeed++;
            }
        }
        int seedCap = Math.max(1, Math.min(SEED_MAX, Math.min(
            (int) Math.round(input.size() * SEED_SHARE),
            Math.max(1, nonSeed / (COOLDOWN_WINDOW - 1)))));
        List<T> trimmed = new ArrayList<>();
        int seedSeen = 0;
        for (T t : input) {
            if (!t.youtubeId.isEmpty() && recent.video.contains(t.youtubeId)) continue;
            String base = songBaseKey(t.title, t.artist);
            if (!base.isEmpty() && recent.base.contains(base)) continue;
            if (!base.isEmpty() && base.equals(seedBase)) continue;
            if (!seedKey.isEmpty() && tuningArtistKey(t.artist).equals(seedKey)) {
                seedSeen++;
                if (seedSeen > seedCap) continue;
            }
            trimmed.add(t);
        }
        List<T> pool = !trimmed.isEmpty() ? trimmed : input;
        return cooldownOrder(pool, COOLDOWN_WINDOW - 1, preceding);
    }

    // ================= tasteRanker.ts scoring =================

    private static final class Agg {
        double score;
        int finished, liked;
        double lastStartedAt;
    }

    private static final class Model {
        final Map<String, Agg> byVideo = new HashMap<>();
        final Map<String, Agg> byTitleArtist = new HashMap<>();
        final Map<String, Agg> byArtist = new HashMap<>();
        final Map<String, Double> byGenre = new HashMap<>();
        final Map<String, List<String>> artistGenres = new HashMap<>();
    }

    private static double eventWeight(String outcome) {
        switch (outcome) {
            case "finished": return 3;
            case "skipped-early": return -3;
            case "skipped": return -1;
            default: return 0; // stopped / unknown: neutral
        }
    }

    private static void touch(Map<String, Agg> map, String key, Ev e, double w) {
        if (key.isEmpty()) return;
        Agg a = map.get(key);
        if (a == null) { a = new Agg(); map.put(key, a); }
        a.score += w;
        if (e.outcome.equals("finished")) a.finished++;
        if (e.liked) a.liked++;
        if (e.startedAt > a.lastStartedAt) a.lastStartedAt = e.startedAt;
    }

    static Model buildModel(List<Ev> events) {
        Model m = new Model();
        Map<String, Map<String, Integer>> genreCounts = new LinkedHashMap<>();
        for (Ev e : events) {
            if (e.videoId.isEmpty()) continue;
            if (isNonMusicEvent(e)) continue;
            double w = eventWeight(e.outcome) + (e.liked ? 2 : 0);
            touch(m.byVideo, e.videoId, e, w);
            touch(m.byTitleArtist, titleArtistKey(e.title, e.artist), e, w);
            List<String> aKeys = artistKeysOf(e.artist);
            for (String k : aKeys) touch(m.byArtist, k, e, w);
            if (!e.genre.isEmpty()) {
                Double g = m.byGenre.get(e.genre);
                m.byGenre.put(e.genre, (g == null ? 0 : g) + w);
                for (String k : aKeys) {
                    Map<String, Integer> counts = genreCounts.get(k);
                    if (counts == null) {
                        counts = new LinkedHashMap<>();
                        genreCounts.put(k, counts);
                    }
                    Integer c = counts.get(e.genre);
                    counts.put(e.genre, (c == null ? 0 : c) + 1);
                }
            }
        }
        for (Map.Entry<String, Map<String, Integer>> en : genreCounts.entrySet()) {
            List<Map.Entry<String, Integer>> rows =
                new ArrayList<>(en.getValue().entrySet());
            // Stable sort, count desc — JS Map order + stable sort.
            rows.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
            List<String> genres = new ArrayList<>();
            for (Map.Entry<String, Integer> r : rows) genres.add(r.getKey());
            m.artistGenres.put(en.getKey(), genres);
        }
        return m;
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : v > hi ? hi : v;
    }

    private static double recencyPenalty(double lastStartedAt, double now) {
        if (lastStartedAt == 0) return 0;
        double ageMs = now - lastStartedAt;
        if (ageMs < 24.0 * 60 * 60 * 1000) return -5;
        if (ageMs < 7.0 * 24 * 60 * 60 * 1000) return -2;
        return 0;
    }

    private static List<String> artistGenresFor(Model m, String artist) {
        for (String k : artistKeysOf(artist)) {
            List<String> gs = m.artistGenres.get(k);
            if (gs != null && !gs.isEmpty()) return gs;
        }
        return new ArrayList<>();
    }

    /** scoreCandidate, verbatim weights/caps. The follow boost is
     *  added from the value the web side computed (it reads
     *  followed/signal storage; capped there, block wins there). */
    static double scoreCandidate(T t, Model m, double now) {
        double score = 0;
        Agg trackAgg = !t.youtubeId.isEmpty() ? m.byVideo.get(t.youtubeId) : null;
        if (trackAgg == null) {
            trackAgg = m.byTitleArtist.get(titleArtistKey(t.title, t.artist));
        }
        if (trackAgg != null) {
            score += clamp(trackAgg.score, -12, 12);
            if (trackAgg.finished >= 2) score += 2;
            score += recencyPenalty(trackAgg.lastStartedAt, now);
        }
        double artistScore = 0, artistPenalty = 0;
        for (String k : artistKeysOf(t.artist)) {
            Agg agg = m.byArtist.get(k);
            if (agg == null) continue;
            artistScore += clamp(agg.score, -6, 6);
            artistPenalty += recencyPenalty(agg.lastStartedAt, now);
        }
        if (artistScore != 0) score += clamp(artistScore, -6, 6) * 0.5;
        if (artistPenalty != 0) score += clamp(artistPenalty, -5, 0) * 0.5;
        List<String> genres = new ArrayList<>();
        if (!t.genre.isEmpty()) {
            genres.add(t.genre);
        } else {
            List<String> ag = artistGenresFor(m, t.artist);
            if (!ag.isEmpty()) genres.add(ag.get(0));
        }
        for (String g : genres) {
            Double gs = m.byGenre.get(g);
            if (gs != null) score += clamp(gs, -6, 6) * 0.3;
        }
        score += t.boost;
        return score;
    }

    /** rankRadioCandidates core (blocked filter stays web-side,
     *  before the call, exactly as today). */
    private static List<Integer> rank(Map<String, Object> in) {
        List<T> candidates = tracks(in, "candidates");
        List<Ev> events = events(in);
        double now = num(in, "now", 0);
        Model model = buildModel(events);
        List<T> ranked = new ArrayList<>(candidates);
        Map<T, Double> scores = new HashMap<>();
        for (T t : ranked) scores.put(t, scoreCandidate(t, model, now));
        ranked.sort((a, b) -> {
            int byScore = Double.compare(scores.get(b), scores.get(a));
            return byScore != 0 ? byScore : Integer.compare(a.idx, b.idx);
        });
        return indices(tuneAutoplayBatch(ranked, seedOf(in), events, now));
    }

    /** tuneArtistTopPool, verbatim. */
    private static List<Integer> tunePool(Map<String, Object> in) {
        List<T> pool = tracks(in, "candidates");
        T seed = seedOf(in);
        double now = num(in, "now", 0);
        RecentKeys recent = recentPlayedKeys(events(in), now);
        String seedBase = seed != null ? songBaseKey(seed.title, seed.artist) : "";
        List<T> kept = new ArrayList<>();
        for (T t : pool) {
            if (isNonMusicTrack(t)) continue;
            if (!t.youtubeId.isEmpty() && recent.video.contains(t.youtubeId)) continue;
            String base = songBaseKey(t.title, t.artist);
            if (!base.isEmpty() && recent.base.contains(base)) continue;
            if (!base.isEmpty() && base.equals(seedBase)) continue;
            kept.add(t);
        }
        return indices(dedupeBaseVersions(kept));
    }

    /** enforceQueueCooldown, verbatim. Movable flags arrive from
     *  the web side (its Set identity rule); manual/fixed tracks
     *  keep exact slots and count toward the window. */
    private static List<Integer> queueCooldown(Map<String, Object> in) {
        List<T> list = tracks(in, "candidates");
        T current = seedOf(in);
        Set<String> fixedBase = new HashSet<>();
        Set<String> fixedVideo = new HashSet<>();
        for (T t : list) {
            if (t.movable) continue;
            String base = songBaseKey(t.title, t.artist);
            if (!base.isEmpty()) fixedBase.add(base);
            if (!t.youtubeId.isEmpty()) fixedVideo.add(t.youtubeId);
        }
        Set<String> seenBase = new HashSet<>();
        Set<String> seenVideo = new HashSet<>();
        List<T> pool = new ArrayList<>();
        for (T t : list) {
            if (!t.movable) continue;
            String base = songBaseKey(t.title, t.artist);
            if (!base.isEmpty()
                && (fixedBase.contains(base) || seenBase.contains(base))) continue;
            if (!t.youtubeId.isEmpty()
                && (fixedVideo.contains(t.youtubeId)
                    || seenVideo.contains(t.youtubeId))) continue;
            if (!base.isEmpty()) seenBase.add(base);
            if (!t.youtubeId.isEmpty()) seenVideo.add(t.youtubeId);
            pool.add(t);
        }
        List<T> out = new ArrayList<>();
        if (pool.isEmpty()) {
            for (T t : list) if (!t.movable) out.add(t);
            return indices(out);
        }
        int gap = COOLDOWN_WINDOW - 1;
        List<String> recent = new ArrayList<>();
        String currentKey = current != null ? tuningArtistKey(current.artist) : "";
        if (!currentKey.isEmpty()) recent.add(currentKey);
        List<T> remaining = new ArrayList<>(pool);
        for (T t : list) {
            T pick;
            if (t.movable) {
                if (remaining.isEmpty()) continue; // dropped duplicate slot
                int idx = -1;
                for (int i = 0; i < remaining.size(); i++) {
                    String k = tuningArtistKey(remaining.get(i).artist);
                    if (k.isEmpty() || !recent.contains(k)) { idx = i; break; }
                }
                pick = remaining.remove(idx >= 0 ? idx : 0);
            } else {
                pick = t;
            }
            out.add(pick);
            String k = tuningArtistKey(pick.artist);
            if (!k.isEmpty()) {
                recent.add(k);
                while (recent.size() > gap) recent.remove(0);
            }
        }
        return indices(out);
    }

    /** limitWeavePool, verbatim (credited-singer match, base/id/
     *  video dedupe before the slice). */
    private static List<Integer> limitWeavePool(Map<String, Object> in) {
        List<T> pool = tracks(in, "candidates");
        int already = (int) num(in, "alreadyInWindow", 0);
        int room = Math.max(0, TUNED_RELEVANCE_TARGET - already);
        String want = artistKeyOf(str(in, "seedKey"));
        List<T> out = new ArrayList<>();
        if (room == 0 || want.isEmpty()) return indices(out);
        Set<String> seenBase = new HashSet<>();
        Set<String> seenId = new HashSet<>();
        Set<String> seenVideo = new HashSet<>();
        for (T t : pool) {
            if (out.size() >= room) break;
            if (!creditedArtistKeys(t.artist).contains(want)) continue;
            String base = baseTitleKey(t.title); // official strip, variant alag gaana
            if (!base.isEmpty() && seenBase.contains(base)) continue;
            if (!t.id.isEmpty() && seenId.contains(t.id)) continue;
            if (!t.youtubeId.isEmpty() && seenVideo.contains(t.youtubeId)) continue;
            if (!base.isEmpty()) seenBase.add(base);
            if (!t.id.isEmpty()) seenId.add(t.id);
            if (!t.youtubeId.isEmpty()) seenVideo.add(t.youtubeId);
            out.add(t);
        }
        return indices(out);
    }

    /** tuneMixTracks, verbatim (cap 3, gap 4, title artist exempt,
     *  own-song mixes dedupe + non-music only). */
    private static List<Integer> tuneMix(Map<String, Object> in) {
        List<T> tracks = tracks(in, "candidates");
        List<T> notNonMusic = new ArrayList<>();
        for (T t : tracks) if (!isNonMusicTrack(t)) notNonMusic.add(t);
        List<T> clean = dedupeBaseVersions(notNonMusic);
        if (bool(in, "own")) return indices(clean);
        String titleKeyRaw = str(in, "titleArtistKey");
        String titleKey = titleKeyRaw.isEmpty() ? "" : tuningArtistKey(titleKeyRaw);
        Map<String, Integer> perArtist = new HashMap<>();
        List<T> capped = new ArrayList<>();
        for (T t : clean) {
            String k = tuningArtistKey(t.artist);
            if (k.isEmpty() || k.equals(titleKey)) { capped.add(t); continue; }
            int n = (perArtist.containsKey(k) ? perArtist.get(k) : 0) + 1;
            perArtist.put(k, n);
            if (n <= MIX_ARTIST_CAP) capped.add(t);
        }
        if (titleKey.isEmpty()) {
            return indices(cooldownOrder(capped, MIX_ARTIST_GAP, null));
        }
        List<T> similarIn = new ArrayList<>();
        for (T t : capped) {
            if (!tuningArtistKey(t.artist).equals(titleKey)) similarIn.add(t);
        }
        List<T> similar = cooldownOrder(similarIn, MIX_ARTIST_GAP, null);
        List<T> out = new ArrayList<>();
        int s = 0;
        for (T t : capped) {
            out.add(tuningArtistKey(t.artist).equals(titleKey)
                ? t : similar.get(s++));
        }
        return indices(out);
    }

    /** rotateMixOpeners, verbatim. Returns one order per mix plus
     *  a changed flag so the web side keeps untouched mix objects. */
    @SuppressWarnings("unchecked")
    private static String rotateOpeners(Map<String, Object> in) {
        List<Object> mixes = arr(in, "mixes");
        Set<String> usedOpeners = new HashSet<>();
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"mixes\":[");
        for (int mi = 0; mi < mixes.size(); mi++) {
            if (mi > 0) sb.append(',');
            Map<String, Object> mix = mixes.get(mi) instanceof Map
                ? (Map<String, Object>) mixes.get(mi) : new HashMap<>();
            String id = str(mix, "id");
            List<String> artists = new ArrayList<>();
            for (Object a : arr(mix, "artists")) {
                artists.add(a instanceof String ? (String) a : "");
            }
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < artists.size(); i++) order.add(i);
            boolean changed = false;
            if (!artists.isEmpty()) {
                String openerKey = tuningArtistKey(artists.get(0));
                boolean identityMix = !id.isEmpty()
                    && (id.startsWith("artist-")
                        || id.equals("on-repeat-mix")
                        || id.equals("rediscover-mix"));
                if (identityMix || openerKey.isEmpty()
                    || !usedOpeners.contains(openerKey)) {
                    if (!openerKey.isEmpty()) usedOpeners.add(openerKey);
                } else {
                    for (int idx = 1; idx < artists.size(); idx++) {
                        String k = tuningArtistKey(artists.get(idx));
                        if (k.isEmpty() || usedOpeners.contains(k)) continue;
                        List<Integer> rotated = new ArrayList<>(order);
                        rotated.remove(idx);
                        rotated.add(0, idx);
                        boolean gapOk = true;
                        for (int i = 0; i < rotated.size() && gapOk; i++) {
                            String key = tuningArtistKey(artists.get(rotated.get(i)));
                            if (key.isEmpty()) continue;
                            for (int j = Math.max(0, i - MIX_ARTIST_GAP); j < i; j++) {
                                if (tuningArtistKey(artists.get(rotated.get(j)))
                                    .equals(key)) { gapOk = false; break; }
                            }
                        }
                        if (!gapOk) continue;
                        usedOpeners.add(k);
                        order = rotated;
                        changed = true;
                        break;
                    }
                }
            }
            sb.append("{\"changed\":").append(changed).append(",\"order\":[");
            for (int i = 0; i < order.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(order.get(i).intValue());
            }
            sb.append("]}");
        }
        return sb.append("]}").toString();
    }

    // ================= dhunFatigue.ts =================

    /** applyFatigueToRefill math. Fatigue state lives web-side;
     *  entries round-trip so refillSeen keeps counting across
     *  batches in the same queue, exactly like the JS Map. */
    @SuppressWarnings("unchecked")
    private static String fatigueRefill(Map<String, Object> in) {
        List<T> batch = tracks(in, "candidates");
        Map<String, double[]> state = new LinkedHashMap<>(); // key -> [factor, refillSeen]
        for (Object o : arr(in, "fatigue")) {
            if (!(o instanceof Map)) continue;
            Map<String, Object> m = (Map<String, Object>) o;
            state.put(str(m, "key"),
                new double[]{num(m, "factor", 1), num(m, "refillSeen", 0)});
        }
        List<Integer> order = new ArrayList<>();
        if (state.isEmpty() || batch.isEmpty()) {
            for (T t : batch) order.add(t.idx);
        } else {
            for (T t : batch) {
                double[] entry = state.get(tuningArtistKey(t.artist));
                if (entry == null || entry[0] >= 1) { order.add(t.idx); continue; }
                entry[1] += 1;
                long every = Math.round(1.0 / entry[0]);
                if (((long) entry[1] - 1) % every == 0) order.add(t.idx);
            }
            if (order.isEmpty() && !batch.isEmpty()) order.add(batch.get(0).idx);
        }
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"order\":[");
        for (int i = 0; i < order.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(order.get(i).intValue());
        }
        sb.append("],\"fatigue\":[");
        boolean first = true;
        for (Map.Entry<String, double[]> en : state.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"key\":").append(jsonString(en.getKey()))
                .append(",\"refillSeen\":").append((long) en.getValue()[1])
                .append('}');
        }
        return sb.append("]}").toString();
    }

    /** applyFatigueOutcome math: forgive / halve / no-op plus the
     *  queue positions to drop. State and log text stay web-side. */
    private static String fatigueOutcome(Map<String, Object> in) {
        String artist = str(in, "artist");
        double seconds = num(in, "seconds", 0);
        boolean finished = bool(in, "finished");
        boolean hasEntry = bool(in, "hasEntry");
        double prevFactor = num(in, "prevFactor", 1);
        int queueIndex = (int) num(in, "queueIndex", 0);
        List<T> queue = tracks(in, "candidates");
        String key = tuningArtistKey(artist);
        if (key.isEmpty()) return "{\"ok\":true,\"action\":\"none\"}";
        if (finished) {
            return hasEntry
                ? "{\"ok\":true,\"action\":\"forgive\"}"
                : "{\"ok\":true,\"action\":\"none\"}";
        }
        if (!(seconds <= FATIGUE_SKIP_SECONDS)) {
            return "{\"ok\":true,\"action\":\"none\"}";
        }
        double factor = (hasEntry ? prevFactor : 1) / 2;
        List<Integer> upcoming = new ArrayList<>();
        for (int i = queueIndex + 1; i < queue.size(); i++) {
            T t = queue.get(i);
            if (t.isRadio && !t.addedManually
                && tuningArtistKey(t.artist).equals(key)) upcoming.add(i);
        }
        int keepCount = (int) Math.ceil(upcoming.size() / 2.0);
        List<Integer> drop = new ArrayList<>();
        for (int n = 0; n < upcoming.size(); n++) {
            if (n % 2 == 1 && upcoming.size() - drop.size() > keepCount) {
                drop.add(upcoming.get(n));
            }
        }
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"action\":\"halve\"");
        sb.append(",\"factor\":").append(factor);
        sb.append(",\"upcoming\":").append(upcoming.size());
        sb.append(",\"drop\":[");
        for (int i = 0; i < drop.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(drop.get(i).intValue());
        }
        return sb.append("]}").toString();
    }

    private static String jsonString(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    // ================= minimal JSON parser =================
    // Known schema only: objects, arrays, strings (full escape
    // set incl. unicode-escape surrogate pairs, which pass through as
    // UTF-16 chars exactly like JS), numbers, true/false/null.

    private static final class JsonParser {
        private final String s;
        private int pos;

        JsonParser(String s) { this.s = s; }

        Object parse() {
            Object v = value();
            ws();
            if (pos != s.length()) throw new IllegalArgumentException("trailing");
            return v;
        }

        private void ws() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
                else break;
            }
        }

        private Object value() {
            ws();
            if (pos >= s.length()) throw new IllegalArgumentException("eof");
            char c = s.charAt(pos);
            switch (c) {
                case '{': return object();
                case '[': return array();
                case '"': return string();
                case 't': expect("true"); return Boolean.TRUE;
                case 'f': expect("false"); return Boolean.FALSE;
                case 'n': expect("null"); return null;
                default: return number();
            }
        }

        private void expect(String lit) {
            if (!s.startsWith(lit, pos)) throw new IllegalArgumentException(lit);
            pos += lit.length();
        }

        private Map<String, Object> object() {
            Map<String, Object> out = new LinkedHashMap<>();
            pos++; // {
            ws();
            if (pos < s.length() && s.charAt(pos) == '}') { pos++; return out; }
            while (true) {
                ws();
                String key = string();
                ws();
                if (pos >= s.length() || s.charAt(pos) != ':') {
                    throw new IllegalArgumentException(":");
                }
                pos++;
                out.put(key, value());
                ws();
                if (pos >= s.length()) throw new IllegalArgumentException("}");
                char c = s.charAt(pos++);
                if (c == '}') return out;
                if (c != ',') throw new IllegalArgumentException(",");
            }
        }

        private List<Object> array() {
            List<Object> out = new ArrayList<>();
            pos++; // [
            ws();
            if (pos < s.length() && s.charAt(pos) == ']') { pos++; return out; }
            while (true) {
                out.add(value());
                ws();
                if (pos >= s.length()) throw new IllegalArgumentException("]");
                char c = s.charAt(pos++);
                if (c == ']') return out;
                if (c != ',') throw new IllegalArgumentException(",");
            }
        }

        private String string() {
            if (pos >= s.length() || s.charAt(pos) != '"') {
                throw new IllegalArgumentException("quote");
            }
            pos++;
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= s.length()) break;
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > s.length()) {
                                throw new IllegalArgumentException("\\u");
                            }
                            sb.append((char) Integer.parseInt(
                                s.substring(pos, pos + 4), 16));
                            pos += 4;
                            break;
                        default: throw new IllegalArgumentException("escape");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("unterminated");
        }

        private Double number() {
            int start = pos;
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if ((c >= '0' && c <= '9') || c == '-' || c == '+'
                    || c == '.' || c == 'e' || c == 'E') pos++;
                else break;
            }
            if (start == pos) throw new IllegalArgumentException("number");
            return Double.parseDouble(s.substring(start, pos));
        }
    }
}
