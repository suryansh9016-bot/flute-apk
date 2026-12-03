// Flute v2 — InnerTube parser test (Node, no network).
// Extracts ONLY the InnerTube section from ~/workspace/flute/index.html
// (itPickAudio / innerTubeSearchWeb / innerTubePlayerWeb / innerTubeSimilarWeb)
// and runs it against canned InnerTube-shaped fixtures.
// This proves the PARSING + format-picking logic. It does NOT prove a
// live InnerTube call works — live calls were BLOCKED from this VM
// (curl to music.youtube.com returned HTTP 000, approval timed out,
// 2026-12-03). Live proof must be a phone test in the new APK.
// Run: node tools/InnerTubeParserTest.js
'use strict';
const fs = require('fs');
const path = require('path');
const html = fs.readFileSync(path.join(__dirname, '../../flute/index.html'), 'utf8');
const m = html.match(/\/\* ---------- InnerTube \(web attempt[\s\S]*?\/\* ---------- helpers/);
if (!m) { console.error('FAIL: InnerTube section not found in index.html'); process.exit(1); }
const section = m[0].replace(/\/\* ---------- helpers.*$/s, '');

// --- stubs: diag + a fake fetch that answers from fixtures ---
const log = [];
global.diag = (msg) => log.push(msg);
// Fixture player responses, keyed by videoId.
const PLAYERS = {
  // Rick Astley — Never Gonna Give You Up
  dQw4w9WgXcQ: { playabilityStatus: { status: 'OK' }, streamingData: { adaptiveFormats: [
    { itag: 251, mimeType: 'audio/webm; codecs="opus"', bitrate: 160000, url: 'https://rr1---sn.googlevideo.com/videoplayback?id=dQw4w9WgXcQ&itag=251' },
    { itag: 140, mimeType: 'audio/mp4; codecs="mp4a.40.2"', bitrate: 128000, url: 'https://rr1---sn.googlevideo.com/videoplayback?id=dQw4w9WgXcQ&itag=140' },
    { itag: 18, mimeType: 'video/mp4; codecs="avc1.42001E, mp4a.40.2"', bitrate: 500000, url: 'https://rr1---sn.googlevideo.com/videoplayback?id=dQw4w9WgXcQ&itag=18' } ] } },
  // Alan Walker — Faded (aac best, no opus 251)
  '60ItHLz5WEA': { playabilityStatus: { status: 'OK' }, streamingData: { adaptiveFormats: [
    { itag: 140, mimeType: 'audio/mp4; codecs="mp4a.40.2"', bitrate: 128000, url: 'https://rr1---sn.googlevideo.com/videoplayback?id=60ItHLz5WEA&itag=140' },
    { itag: 139, mimeType: 'audio/mp4; codecs="mp4a.40.5"', bitrate: 48000, url: 'https://rr1---sn.googlevideo.com/videoplayback?id=60ItHLz5WEA&itag=139' } ] } },
  // Despacito
  kJQP7kiw5Fk: { playabilityStatus: { status: 'OK' }, streamingData: { adaptiveFormats: [
    { itag: 251, mimeType: 'audio/webm; codecs="opus"', bitrate: 160000, url: 'https://rr1---sn.googlevideo.com/videoplayback?id=kJQP7kiw5Fk&itag=251' },
    { itag: 250, mimeType: 'audio/webm; codecs="opus"', bitrate: 70000, url: 'https://rr1---sn.googlevideo.com/videoplayback?id=kJQP7kiw5Fk&itag=250' } ] } },
  // Gangnam Style — SABR-only (modern WEB client shape): formats exist, no url
  '9bZkp7q19f0': { playabilityStatus: { status: 'OK' }, streamingData: { adaptiveFormats: [
    { itag: 251, mimeType: 'audio/webm; codecs="opus"', bitrate: 160000 },
    { itag: 140, mimeType: 'audio/mp4; codecs="mp4a.40.2"', bitrate: 128000 } ] } },
  // Arijit Singh — Tum Hi Ho (fixture id, parser test only)
  ARIJIT_TUM_HI_HO: { playabilityStatus: { status: 'OK' }, streamingData: { adaptiveFormats: [
    { itag: 251, mimeType: 'audio/webm; codecs="opus"', bitrate: 160000, url: 'https://rr1---sn.googlevideo.com/videoplayback?id=ARIJIT_TUM_HI_HO&itag=251' } ] } },
  // Arijit Singh — Channa Mereya (fixture id, parser test only)
  ARIJIT_CHANNA: { playabilityStatus: { status: 'OK' }, streamingData: { adaptiveFormats: [
    { itag: 140, mimeType: 'audio/mp4; codecs="mp4a.40.2"', bitrate: 128000, url: 'https://rr1---sn.googlevideo.com/videoplayback?id=ARIJIT_CHANNA&itag=140' } ] } },
  // Lofi — cipher-only (signatureCipher, needs deciphering — must NOT be served)
  LOFI_CIPHER: { playabilityStatus: { status: 'OK' }, streamingData: { adaptiveFormats: [
    { itag: 251, mimeType: 'audio/webm; codecs="opus"', bitrate: 160000, signatureCipher: 's=ABC123&sp=sig&url=https%3A%2F%2Frr1---sn.googlevideo.com%2Fvideoplayback%3Fitag%3D251' } ] } },
  // Lofi beats — LOGIN_REQUIRED (age / region locked shape)
  LOFI_LOCKED: { playabilityStatus: { status: 'LOGIN_REQUIRED', reason: 'Sign in to confirm your age' }, streamingData: { adaptiveFormats: [] } },
};
function listItem(videoId, title, artist) {
  return { musicResponsiveListItemRenderer: { flexColumns: [
    { musicResponsiveListItemFlexColumnRenderer: { text: { runs: [{ text: title }] } } },
    { musicResponsiveListItemFlexColumnRenderer: { text: { runs: [{ text: artist }] } } } ],
    thumbnail: { musicThumbnailRenderer: { thumbnail: { thumbnails: [{ url: 'https://i.ytimg.com/vi/' + videoId + '/hqdefault.jpg' }] } } },
    overlay: { musicItemThumbnailOverlayRenderer: { content: { musicPlayButtonRenderer: { playNavigationEndpoint: { watchEndpoint: { videoId } } } } } } } };
}
const SEARCH_FIXTURE = { contents: { tabbedSearchResultsRenderer: { tabs: [{ tabRenderer: { content: { sectionListRenderer: { contents: [
  { musicShelfRenderer: { contents: [
    listItem('dQw4w9WgXcQ', 'Never Gonna Give You Up', 'Rick Astley'),
    listItem('60ItHLz5WEA', 'Faded', 'Alan Walker'),
    listItem('ARIJIT_TUM_HI_HO', 'Tum Hi Ho', 'Arijit Singh') ] } } ] } } } }] } } };
const NEXT_FIXTURE = { contents: { singleColumnMusicWatchNextResultsRenderer: { tabbedRenderer: { watchNextTabbedResultsRenderer: { tabs: [{ tabRenderer: { content: { musicQueueRenderer: { content: { playlistPanelRenderer: { contents: [
  { playlistPanelVideoRenderer: { videoId: '60ItHLz5WEA', title: { runs: [{ text: 'Faded' }] }, shortBylineText: { runs: [{ text: 'Alan Walker' }] }, lengthText: { simpleText: '3:32' }, thumbnail: { thumbnails: [{ url: 'https://i.ytimg.com/vi/60ItHLz5WEA/hqdefault.jpg' }] } } },
  { playlistPanelVideoRenderer: { videoId: 'kJQP7kiw5Fk', title: { runs: [{ text: 'Despacito' }] }, shortBylineText: { runs: [{ text: 'Luis Fonsi' }] }, lengthText: { simpleText: '4:41' }, thumbnail: { thumbnails: [{ url: 'https://i.ytimg.com/vi/kJQP7kiw5Fk/hqdefault.jpg' }] } } } ] } } } } } }] } } } } };

global.fetch = async (url, opts) => {
  const body = JSON.parse(opts.body);
  const endpoint = url.split('/youtubei/v1/')[1];
  if (endpoint === 'search') return { ok: true, json: async () => SEARCH_FIXTURE };
  if (endpoint === 'player') {
    const p = PLAYERS[body.videoId];
    if (!p) return { ok: false, status: 404, json: async () => ({}) };
    return { ok: true, json: async () => p };
  }
  if (endpoint === 'next') return { ok: true, json: async () => NEXT_FIXTURE };
  return { ok: false, status: 404, json: async () => ({}) };
};

// Evaluate the extracted InnerTube section in its own function scope
// (direct eval() in 'use strict' keeps const/function decls local).
const { innerTubeSearchWeb, innerTubePlayerWeb, innerTubeSimilarWeb } =
  (new Function(section + '\nreturn { innerTubeSearchWeb, innerTubePlayerWeb, innerTubeSimilarWeb };'))();

let pass = 0, fail = 0;
function check(name, cond, detail) {
  if (cond) { pass++; console.log('PASS  ' + name); }
  else { fail++; console.log('FAIL  ' + name + ' — ' + (detail || '')); }
}
(async () => {
  // 1. Search parsing
  const s = await innerTubeSearchWeb('Never Gonna Give You Up');
  check('search returns 3 tracks', s.tracks.length === 3, JSON.stringify(s.tracks));
  check('search track 1 is Rick Astley dQw4w9WgXcQ', s.tracks[0].videoId === 'dQw4w9WgXcQ' && s.tracks[0].title === 'Never Gonna Give You Up' && s.tracks[0].uploader === 'Rick Astley');
  check('search track 3 is Arijit Singh', s.tracks[2].uploader === 'Arijit Singh');

  // 2. Player picking — per song
  const p1 = await innerTubePlayerWeb('dQw4w9WgXcQ');
  check('Rick Astley picks opus 251 @160kbps over aac 140', p1.itag === 251 && p1.bitrate === 160000 && p1.url.includes('itag=251'), JSON.stringify(p1));
  const p2 = await innerTubePlayerWeb('60ItHLz5WEA');
  check('Faded picks aac 140 @128kbps (no opus available)', p2.itag === 140 && p2.bitrate === 128000, JSON.stringify(p2));
  const p3 = await innerTubePlayerWeb('kJQP7kiw5Fk');
  check('Despacito picks opus 251 @160kbps', p3.itag === 251, JSON.stringify(p3));
  const p5 = await innerTubePlayerWeb('ARIJIT_TUM_HI_HO');
  check('Arijit Tum Hi Ho picks opus 251', p5.itag === 251, JSON.stringify(p5));
  const p6 = await innerTubePlayerWeb('ARIJIT_CHANNA');
  check('Arijit Channa Mereya picks aac 140', p6.itag === 140, JSON.stringify(p6));

  // 3. SABR-only must be reported, not served as a broken URL
  try { await innerTubePlayerWeb('9bZkp7q19f0'); check('Gangnam Style SABR-only throws (no fake URL)', false, 'returned a URL'); }
  catch (e) { check('Gangnam Style SABR-only throws (no fake URL)', /SABR-only/.test(e.message), e.message); }

  // 4. Cipher-only must be reported, not served
  try { await innerTubePlayerWeb('LOFI_CIPHER'); check('Lofi cipher-only throws (no fake URL)', false, 'returned a URL'); }
  catch (e) { check('Lofi cipher-only throws (no fake URL)', /cipher/.test(e.message), e.message); }

  // 5. LOGIN_REQUIRED must be reported
  try { await innerTubePlayerWeb('LOFI_LOCKED'); check('Lofi locked throws LOGIN_REQUIRED', false, 'returned a URL'); }
  catch (e) { check('Lofi locked throws LOGIN_REQUIRED', /LOGIN_REQUIRED/.test(e.message), e.message); }

  // 6. /next similar parsing
  const sim = await innerTubeSimilarWeb('dQw4w9WgXcQ');
  check('similar returns 2 tracks via /next', sim.tracks.length === 2, JSON.stringify(sim.tracks));
  check('similar track 1 is Faded / Alan Walker', sim.tracks[0].videoId === '60ItHLz5WEA' && sim.tracks[0].uploader === 'Alan Walker');

  console.log('\n' + pass + ' passed, ' + fail + ' failed');
  console.log('NOTE: canned fixtures only — live InnerTube was BLOCKED from this VM (HTTP 000).');
  process.exit(fail ? 1 : 0);
})().catch((e) => { console.error('HARNESS ERROR', e); process.exit(1); });
