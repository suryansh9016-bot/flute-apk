/* Flute service worker — offline-first app shell + images.
   Scope is /flute/ (registered from /flute/sw.js). Takes over immediately
   so an older Flute SW (flute-v1) cannot keep serving a stale index.html.

   v1.9.29 (item 8): full offline. The old SW only cached index.html —
   the JS/CSS bundle was never stored, so opening offline showed a
   blank page. Now the first online load stores the whole UI plus
   every cover already seen, and the app opens offline with its UI
   and pictures intact. Library, Liked Songs, playlists, Downloads
   and the queue already live in localStorage, so they work offline
   too. Limits: search and streaming still need the network, and
   only songs already downloaded play offline — the SW never caches
   search/stream APIs, so it can never serve stale results. */
// v4 (2026-12-23 phone: "kuch change nahi dikha"): flush the
// v3 shell cache — the 1800ms navigation race kept painting
// the OLD index on the first launch after an update, and the
// new UI only appeared next launch (or never, if he killed
// the app before the background cache put landed).
const CACHE_NAME = 'flute-msc-v4';
const SHELL_URLS = ['./', './index.html', './manifest.json'];
// Cover cache cap (2026-12-25, Gemini prompt gap): HD cover
// permanent cache tha par seema nahi — saalo me phone storage
// bhar sakta tha, quota par naya cover cache hona band ho jata.
// ~900 cover x ~50KB ≈ 45MB cap. Sirf cover entries udte hain,
// shell/bundle kabhi nahi. Har 50 naye cover par ek halki safai,
// sabse purane pehle (keys insertion order me aate hain).
const COVER_CACHE_MAX = 900;
let coverPutsSinceTrim = 0;
async function trimCoverCache(cache) {
  if (++coverPutsSinceTrim < 50) return;
  coverPutsSinceTrim = 0;
  try {
    const keys = await cache.keys();
    const covers = keys.filter((r) => r.url.includes('flute-cover-size='));
    const excess = covers.length - COVER_CACHE_MAX;
    for (let i = 0; i < excess; i++) await cache.delete(covers[i]);
  } catch { /* safai fail = cover phir bhi dikhega */ }
}

self.addEventListener('install', (e) => {
  // v1.9.44: cache each shell URL individually — addAll rejects
  // as a whole if ONE url fails, leaving NO shell cached, so an
  // offline open fell through to the raw Android error page.
  e.waitUntil(caches.open(CACHE_NAME).then((cache) =>
    Promise.all(SHELL_URLS.map((u) =>
      cache.add(new Request(u, { cache: 'reload' })).catch(() => {})))
  ).catch(() => {}));
  self.skipWaiting();
});

self.addEventListener('activate', (e) => {
  e.waitUntil(
    caches.keys().then((keys) =>
      Promise.all(keys.filter((k) => k !== CACHE_NAME).map((k) => caches.delete(k)))
    ).then(() => self.clients.claim())
  );
});

self.addEventListener('fetch', (e) => {
  if (e.request.method !== 'GET') return;
  const url = new URL(e.request.url);
  if (url.protocol !== 'http:' && url.protocol !== 'https:') return;
  const sameOrigin = url.origin === self.location.origin;
  const isImage =
    e.request.destination === 'image' ||
    /\.(png|jpe?g|webp|avif|gif|svg|ico)$/i.test(url.pathname);

  // Navigations: network first so a new deploy shows up, cache as
  // fallback — but bounded (2026-12-23, "splash ke bad black screen
  // long time"): unbounded network-first meant every cold launch
  // sat on black for the full Pages round-trip even with the whole
  // shell already cached, and on slow 4G that wait was seconds.
  // Now the network gets 1800ms; if it has not answered and a
  // cached shell exists, the cached shell paints immediately and
  // the network copy still updates the cache in the background
  // (next launch gets the new deploy; version.json updater check
  // is network-fresh either way). No cache (first launch) waits
  // for the network exactly as before.
  if (e.request.mode === 'navigate') {
    // cache:'no-store': GitHub Pages sends max-age=600, so a
    // plain fetch could return the 10-minute-old index from
    // HTTP cache and re-cache it as "new" (web-first rule:
    // live web always beats seed/cache).
    const network = fetch(e.request, { cache: 'no-store' }).then(async (res) => {
      if (res.ok) {
        try {
          const cache = await caches.open(CACHE_NAME);
          const old = await cache.match('./index.html', { ignoreSearch: true });
          const [newText, oldText] = await Promise.all([
            res.clone().text().catch(() => ''),
            old ? old.clone().text().catch(() => '') : Promise.resolve(''),
          ]);
          await cache.put('./index.html', res.clone());
          // Background copy differs from the shell that just
          // painted (race lost): tell open pages to reload
          // ONCE so the new UI shows this session, not next
          // launch. main.tsx guards the reload.
          if (newText && oldText && newText !== oldText) {
            // Hash saath bhejo: page ka reload guard boolean tha,
            // ek session me dusra deploy kabhi reload nahi hota
            // tha (SW stuck purane shell par). Hash badla = naya
            // deploy = ek aur reload allowed, wahi hash = loop band.
            let h = 0;
            for (let i = 0; i < newText.length; i++) h = ((h << 5) - h + newText.charCodeAt(i)) | 0;
            const clients = await self.clients.matchAll({ type: 'window' });
            for (const c of clients) c.postMessage({ type: 'flute-new-shell', hash: String(h) });
          }
        } catch { /* cache best-effort */ }
      }
      return res;
    });
    e.waitUntil(network.catch(() => {}));
    e.respondWith((async () => {
      const cached = (await caches.match('./index.html', { ignoreSearch: true }))
        || (await caches.match('./', { ignoreSearch: true }));
      if (!cached) {
        return network.catch(() =>
          new Response('<!doctype html><title>Flute</title><body style="background:#000;color:#fff;font-family:sans-serif;display:flex;align-items:center;justify-content:center;height:100vh;margin:0"><div style="text-align:center"><h1>You\'re offline</h1><p style="color:#9ca3af">Connect to the internet and reopen Flute.</p></div></body>', { headers: { 'Content-Type': 'text/html' } }));
      }
      const timeout = new Promise((resolve) => setTimeout(() => resolve(cached), 1800));
      return Promise.race([network.catch(() => cached), timeout]);
    })());
    return;
  }

  // Images (any origin — covers come from iTunes / YouTube): cache
  // first, so artwork already seen on screen shows offline. <img>
  // fetches are opaque (no CORS), and opaque responses are
  // cacheable — a failed fetch falls back to the stored copy.
  if (isImage) {
    // Data audit 2026-12-24: cache-first WITHOUT revalidation.
    // Cover URLs are content-addressed (a new cover = a new URL),
    // so the old stale-while-revalidate fetched every photo again
    // on every app-open/tab-switch remount — up to MBs of repeat
    // downloads for pictures already on the phone. Hit = serve
    // from cache, zero network. Miss = fetch once and store.
    //
    // HD permanent cache (2026-12-25 cover audit): ek hi photo ke
    // size-variant (180/360/544, mq/hq, 100/600) pehle alag-alag
    // download hote the. Ab variant ek base par map hote hain:
    // cached BADI variant chhoti request ko serve karti hai
    // (zero network, sharp), cached chhoti variant badi request
    // ko KABHI nahi (low quality permanent na ho) — badi ek baar
    // download hokar permanent ho jati hai, koi expiry/
    // revalidation nahi. Logic src/lib/cover.ts coverCacheInfo
    // ka mirror hai, test dono ko bandhta hai.
    const coverInfo = (u) => {
      const href = u.href;
      if (href.includes('lh3.googleusercontent.com')
        || href.includes('yt3.ggpht.com')
        || href.includes('yt3.googleusercontent.com')) {
        const m = href.match(/=w(\d+)-h\d+/) || href.match(/=s(\d+)/);
        if (!m) return null;
        return { base: href.replace(/=[sw]\d+(-h\d+)?.*$/, ''), size: parseInt(m[1], 10) };
      }
      if (href.includes('mzstatic.com')) {
        const m = href.match(/(\d+)x\d+bb\.(jpg|png|webp)/);
        if (!m) return null;
        return { base: href.replace(/\d+x\d+bb\.(jpg|png|webp)/, 'cover.$1'), size: parseInt(m[1], 10) };
      }
      if (href.includes('i.ytimg.com')) {
        const m = href.match(/\/(default|mqdefault|hqdefault|sddefault|maxresdefault)\.jpg$/);
        if (!m) return null;
        const size = m[1] === 'maxresdefault' ? 1280
          : m[1] === 'sddefault' ? 640
          : m[1] === 'hqdefault' ? 480
          : m[1] === 'mqdefault' ? 320 : 120;
        return { base: href.replace(/\/(default|mqdefault|hqdefault|sddefault|maxresdefault)\.jpg$/, '/cover.jpg'), size };
      }
      return null;
    };
    const info = coverInfo(url);
    e.respondWith((async () => {
      const cache = await caches.open(CACHE_NAME);
      if (info) {
        // Badi-se-chhoti candidate key: pehla hit jo request se
        // bada/barabar ho, wahi serve. Size list cover sizes +
        // ytimg/iTunes asal size dono cover karti hai.
        const candidates = [1280, 640, 600, 544, 480, 360, 320, 180, 120, 100]
          .filter((n) => n >= info.size);
        for (const n of candidates) {
          const hit = await cache.match(`${info.base}?flute-cover-size=${n}`);
          if (hit) return hit;
        }
        // Purani exact-URL entry (is update se pehle ki): sirf
        // tab jab woh khud request jitni badi ho.
        const exact = await cache.match(e.request);
        if (exact) return exact;
        const res = await fetch(e.request);
        if (res.ok || res.type === 'opaque') {
          try {
            await cache.put(
              `${info.base}?flute-cover-size=${info.size}`, res.clone());
            trimCoverCache(cache);
          } catch { /* quota: photo phir bhi dikhegi */ }
        }
        return res;
      }
      const hit = await cache.match(e.request);
      if (hit) return hit;
      const res = await fetch(e.request);
      if (res.ok || res.type === 'opaque') {
        const copy = res.clone();
        cache.put(e.request, copy).catch(() => {});
      }
      return res;
    })());
    return;
  }

  if (!sameOrigin) return; // search / stream APIs: network only, never cached.

  // version.json must stay fresh or the in-app updater misses new
  // releases — network first, cache only as an offline fallback.
  if (url.pathname.endsWith('/version.json') || url.pathname.endsWith('/sw.js')) {
    // Night bug 105: store under the query-stripped URL. Every
    // updater check fetches version.json?t=<now> — caching under
    // the full request URL grew the cache without bound, and the
    // offline match with a fresh ?t= always missed.
    const cleanUrl = `${url.origin}${url.pathname}`;
    e.respondWith(
      fetch(e.request).then((res) => {
        if (res.ok) {
          const copy = res.clone();
          caches.open(CACHE_NAME).then((c) => c.put(cleanUrl, copy)).catch(() => {});
        }
        return res;
      }).catch(() => caches.match(cleanUrl))
    );
    return;
  }

  // Same-origin static assets (hashed JS/CSS/fonts): cache first with
  // runtime fill. Filenames are content-hashed, so a new deploy
  // means new URLs — cache-first can never serve a stale bundle.
  e.respondWith(
    caches.match(e.request).then((hit) => hit || fetch(e.request).then((res) => {
      if (res.ok) {
        const copy = res.clone();
        caches.open(CACHE_NAME).then((c) => c.put(e.request, copy)).catch(() => {});
      }
      return res;
    }).catch(() => caches.match(e.request)))
  );
});
