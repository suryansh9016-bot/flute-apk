/* Flute v2.7 jsdom test — ANDROID_VR 1.60.19 Oculus player payload,
   TVHTML5 embedded fallback, ExoPlayer UA passthrough (Java, checked by
   source grep below), Invidious proxied (local=true) streams first,
   Piped HTTP-500 session blacklist, honest /streams probes in
   Diagnostics, and clean alternate-upload retry queries.
   Run: NODE_PATH=/tmp/flute-jsdom/node_modules node FluteV27Test.js
   (jsdom is a TEST-ONLY dependency, not part of the app)
   No network: fetch is stubbed with canned answers. */
const fs = require('fs');
const { JSDOM } = require('jsdom');
const assert = require('assert');

const html = fs.readFileSync('/home/hatch/workspace/flute/index.html', 'utf8');
const java = fs.readFileSync('/home/hatch/workspace/flute-apk/app/src/main/java/com/flute/music/InnerTubeClient.java', 'utf8');
const svc = fs.readFileSync('/home/hatch/workspace/flute-apk/app/src/main/java/com/flute/music/FlutePlaybackService.java', 'utf8');
const bridge = fs.readFileSync('/home/hatch/workspace/flute-apk/app/src/main/java/com/flute/music/FluteBridge.java', 'utf8');

let playerBodies = [];
let pipedStreamsCalls = { 'private.coffee': 0, 'ducks.party': 0 };
let invVideosCalls = 0;

async function fakeFetch(url, opts) {
  const body = (opts && opts.body) || '';
  const json = (o) => ({ ok: true, status: 200, json: async () => o });
  const http500 = () => ({ ok: false, status: 500, json: async () => ({}) });
  if (url.includes('youtubei/v1/player')) { playerBodies.push(body); return json({ streamingData: { adaptiveFormats: [] } }); }
  if (url.includes('youtubei/v1/search')) {
    const item = { musicResponsiveListItemRenderer: {
      flexColumns: [
        { musicResponsiveListItemFlexColumnRenderer: { text: { runs: [{ text: 'Test Song' }] } } },
        { musicResponsiveListItemFlexColumnRenderer: { text: { runs: [{ text: 'Test Artist' }] } } }
      ],
      overlay: { musicItemThumbnailOverlayRenderer: { content: { musicPlayButtonRenderer: { playNavigationEndpoint: { watchEndpoint: { videoId: 'TEST1' } } } } } }
    } };
    return json({ contents: { sectionListRenderer: { contents: [{ musicShelfRenderer: { contents: [item] } }] } } });
  }
  if (url.includes('youtubei/v1/next')) return json({ contents: {} });
  if (url.includes('/streams/dQw4w9WgXcQ')) {
    if (url.includes('private.coffee')) { pipedStreamsCalls['private.coffee']++; return http500(); }
    pipedStreamsCalls['ducks.party']++;
    return json({ audioStreams: [{ url: 'https://example.com/ducks.opus', format: 'opus', bitrate: 160000 }], videoStreams: [], relatedStreams: [] });
  }
  if (url.includes('/streams/')) return json({ audioStreams: [], videoStreams: [], relatedStreams: [] });
  if (url.includes('chocolatemoo53.com/api/v1/search')) {
    return json([{ videoId: 'TEST1', title: 'Test Song', author: 'Test Artist', lengthSeconds: 200, viewCount: 1, videoThumbnails: [{ quality: 'medium', url: 'https://i.ytimg.com/vi/TEST1/mqdefault.jpg' }] }]);
  }
  if (url.includes('/search')) return json({ items: [{ videoId: 'TEST1', title: 'Test Song', uploaderName: 'Test Artist', duration: 200, thumbnail: '' }] });
  if (url.includes('/api/v1/videos/')) {
    invVideosCalls++;
    return json({ adaptiveFormats: [
      { itag: 140, type: 'audio/mp4; codecs="mp4a.40.2"', url: 'https://rr1.googlevideo.com/videoplayback?x=1', bitrate: 128000 },
      { itag: 251, type: 'audio/webm; codecs="opus"', url: 'https://rr1.googlevideo.com/videoplayback?x=2', bitrate: 160000 } ],
      formatStreams: [], recommendedVideos: [] });
  }
  if (url.includes('ws.audioscrobbler.com')) return { ok: false, status: 403, json: async () => ({ error: 33 }) };
  if (url.includes('itunes.apple.com')) return json({ results: [] });
  return json({});
}

let pass = 0, fail = 0;
function check(name, cond, extra) {
  if (cond) { pass++; console.log('  PASS  ' + name); }
  else { fail++; console.log('  FAIL  ' + name + (extra ? ' — ' + extra : '')); }
}

(async () => {
  const dom = new JSDOM(html, {
    url: 'https://suryansh9016-bot.github.io/flute/',
    runScripts: 'dangerously',
    pretendToBeVisual: true,
    beforeParse(window) {
      window.fetch = fakeFetch;
      window.HTMLMediaElement.prototype.play = () => Promise.resolve();
      window.HTMLMediaElement.prototype.pause = () => {};
      window.HTMLMediaElement.prototype.load = () => {};
      window.YT = { PlayerState: { PLAYING: 1, PAUSED: 2, ENDED: 0, BUFFERING: 3, CUED: 5 },
        Player: class { constructor(id, opts) { this.id = id; this.opts = opts; } loadVideoById(v) { window.__ytLoaded = v; } stopVideo() {} playVideo() {} pauseVideo() {} seekTo() {} getDuration() { return 200; } getCurrentTime() { return 10; } getPlayerState() { return 1; } } };
      window.onerror = (m) => { window.__bootErrors = (window.__bootErrors || []).concat(m); };
    }
  });
  const { window } = dom;
  const ev = (code) => window.eval(code);
  await new Promise(r => setTimeout(r, 1200));

  // --- A. ANDROID_VR exact Oculus payload (web mirror of the Java client)
  const vr = ev('IT_CLIENTS.ANDROID_VR');
  check('A1 ANDROID_VR version 1.60.19', vr.clientVersion === '1.60.19', 'got ' + vr.clientVersion);
  check('A2 ANDROID_VR client header 28', vr.clientNameHeader === '28', 'got ' + vr.clientNameHeader);
  check('A3 ANDROID_VR UA is the Oculus one', vr.ua.includes('vr.oculus/1.60.19') && vr.ua.includes('eureka-user'), vr.ua);
  check('A4 ANDROID_VR device fields (Oculus/Quest 3/12L/32)', vr.deviceMake === 'Oculus' && vr.deviceModel === 'Quest 3' && vr.osVersion === '12L' && vr.androidSdkVersion === 32);
  check('A5 TVHTML5 client exists, version 2.0, header 85', ev(`IT_CLIENTS.TVHTML5_SIMPLY_EMBEDDED_PLAYER.clientVersion`) === '2.0' && ev(`IT_CLIENTS.TVHTML5_SIMPLY_EMBEDDED_PLAYER.clientNameHeader`) === '85');
  check('A6 player ladder drops plain ANDROID, TV is 2nd', html.includes("['ANDROID_VR','TVHTML5_SIMPLY_EMBEDDED_PLAYER','IOS','ANDROID_MUSIC']") && !html.includes("['ANDROID_VR','IOS','ANDROID_MUSIC','ANDROID']"));

  // --- B. TVHTML5 body carries thirdParty.embedUrl
  playerBodies = [];
  try { await ev(`innerTubePlayerWeb('dQw4w9WgXcQ')`); } catch (e) { /* all clients SABR-only in stub */ }
  const tvBody = playerBodies.find(b => b.includes('TVHTML5_SIMPLY_EMBEDDED_PLAYER'));
  check('B1 TVHTML5 /player body has thirdParty.embedUrl', tvBody && tvBody.includes('https://www.youtube.com/') && tvBody.includes('thirdParty'), tvBody || 'no TV body captured');
  const vrBody = playerBodies.find(b => b.includes('ANDROID_VR'));
  check('B2 ANDROID_VR body carries deviceMake/deviceModel/osVersion/sdk', vrBody && vrBody.includes('Oculus') && vrBody.includes('Quest 3') && vrBody.includes('12L') && vrBody.includes('androidSdkVersion'), vrBody || 'no VR body captured');

  // --- C. Java: ladder, UA passthrough, per-request UA factory
  check('C1 Java ANDROID_VR 1.60.19 / header 28 / Oculus UA', java.includes('"ANDROID_VR", "1.60.19", "28"') && java.includes('vr.oculus/1.60.19') && java.includes('eureka-user'));
  check('C2 Java TVHTML5 fallback in ladder', java.includes('TVHTML5_SIMPLY_EMBEDDED_PLAYER') && java.includes('PLAYER_CLIENTS = {ANDROID_VR, TVHTML5, IOS, ANDROID_MUSIC}'));
  check('C3 Java plain ANDROID out of player ladder', !java.includes('PLAYER_CLIENTS = {ANDROID_VR, IOS, ANDROID_MUSIC, ANDROID}'));
  check('C4 Java StreamResult carries userAgent', java.includes('public String userAgent') && java.includes('r.userAgent = c.userAgent'));
  check('C5 Java bridge passes UA to playNative', bridge.includes('result.userAgent'));
  check('C6 ExoPlayer factory reads UA per request (no player rebuild)', svc.includes('currentUserAgent') && svc.includes('setUserAgent(currentUserAgent)') && svc.includes('setAllowCrossProtocolRedirects(true)'));
  check('C7 ExoPlayer startPlay carries EXTRA_USER_AGENT', svc.includes('EXTRA_USER_AGENT'));

  // --- D. Invidious proxied URLs first
  const inv = await ev(`invCandidates('dQw4w9WgXcQ')`);
  check('D1 first Invidious candidate is proxied (local=true)', inv.candidates[0] && inv.candidates[0].url.includes('local=true'), inv.candidates[0] && inv.candidates[0].url);
  check('D2 proxied candidate shape is inv-140p', inv.candidates[0] && inv.candidates[0].shape === 'inv-140p', inv.candidates[0] && inv.candidates[0].shape);
  check('D3 raw googlevideo URL kept as fallback', inv.candidates.some(c => c.url.includes('googlevideo.com')));

  // --- E. Piped HTTP 500 -> session blacklist, never retried
  pipedStreamsCalls = { 'private.coffee': 0, 'ducks.party': 0 };
  ev(`pipedBlacklist.clear()`);
  const pc1 = await ev(`pipedCandidates('dQw4w9WgXcQ')`);
  check('E1 streams still resolve via ducks.party after private.coffee 500s', pc1.candidates.length >= 1 && pc1.candidates[0].backend === 'ducks.party', JSON.stringify(pc1.candidates.map(c => c.backend)));
  check('E2 private.coffee blacklisted for the session', ev(`pipedBlacklist.has('private.coffee')`) === true);
  const before = pipedStreamsCalls['private.coffee'];
  await ev(`pipedCandidates('dQw4w9WgXcQ')`);
  check('E3 blacklisted instance is not retried on the next song', pipedStreamsCalls['private.coffee'] === before, 'calls=' + pipedStreamsCalls['private.coffee'] + ' before=' + before);

  // --- F. Diagnostics probe: streams, not pings
  ev(`pipedBlacklist.clear(); pipedStreamsCalls={};`);
  pipedStreamsCalls = { 'private.coffee': 0, 'ducks.party': 0 };
  await ev('probeBackends()');
  check('F1 Piped DOWN when /streams 500s (ping alone is not UP)', ev(`BACKENDS.piped.state`) === 'down', 'state=' + ev(`BACKENDS.piped.state`) + ' detail=' + ev(`BACKENDS.piped.detail`));
  check('F2 Piped detail names the 500', /500/.test(ev(`BACKENDS.piped.detail`) || ''), ev(`BACKENDS.piped.detail`));
  check('F3 Invidious UP only because /videos returned audio formats', ev(`BACKENDS.invidious.state`) === 'ok' && /streams OK/.test(ev(`BACKENDS.invidious.detail`) || ''), 'state=' + ev(`BACKENDS.invidious.state`) + ' detail=' + ev(`BACKENDS.invidious.detail`));

  // --- G. Clean retry query
  check('G1 strips • album + • timestamp', ev(`cleanRetryQuery('Shree Ram Dhun • Bhakti Album • 3:25','Some Artist • 13:18')`) === 'Shree Ram Dhun Some Artist official audio', ev(`cleanRetryQuery('Shree Ram Dhun • Bhakti Album • 3:25','Some Artist • 13:18')`));
  check('G2 strips (Official Video) + feat.', ev(`cleanRetryQuery('Tum Hi Ho (Official Video)','Arijit Singh feat. Someone')`) === 'Tum Hi Ho Arijit Singh official audio', ev(`cleanRetryQuery('Tum Hi Ho (Official Video)','Arijit Singh feat. Someone')`));
  check('G3 plain title unchanged apart from suffix', ev(`cleanRetryQuery('Love You Again','The Weeknd')`) === 'Love You Again The Weeknd official audio');

  console.log('\n' + pass + ' passed, ' + fail + ' failed');
  process.exit(fail ? 1 : 0);
})().catch(e => { console.error(e); process.exit(1); });
