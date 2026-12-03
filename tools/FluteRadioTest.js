/* Flute v2.5 jsdom test — RDAMVM radio, continuation, fallbacks, v2.5 Up Next / covers / sheet / playback priority.
   Run: npm install jsdom --no-audit --no-fund && node FluteRadioTest.js
   (jsdom is a TEST-ONLY dependency, not part of the app)
   No network: fetch is stubbed with canned InnerTube/Piped/Last.fm answers. */
const fs = require('fs');
const { JSDOM } = require('jsdom');
const assert = require('assert');

const html = fs.readFileSync('/home/hatch/workspace/flute/index.html', 'utf8');

function renderer(id, title, artist) {
  return { playlistPanelVideoRenderer: {
    videoId: id,
    title: { runs: [{ text: title }] },
    shortBylineText: { runs: [{ text: artist }] },
    lengthText: { simpleText: '3:21' },
    thumbnail: { thumbnails: [{ url: 'https://i.ytimg.com/vi/' + id + '/hqdefault.jpg' }] } } };
}
function radioResponse(items, continuation) {
  return { contents: { singleColumnMusicWatchNextResultsRenderer: { tabbedRenderer: {
    watchNextTabbedResultsRenderer: { tabs: [{ tabRenderer: { content: { musicQueueRenderer: {
      content: { playlistPanelRenderer: {
        contents: items,
        continuations: continuation ? [{ nextContinuationData: { continuation, clickTrackingParams: '' } }] : []
      } } } } } }] } } } } };
}
function continuationResponse(items, continuation) {
  return { onResponseReceivedActions: [{ appendContinuationItemsAction: {
    continuationItems: items,
    continuations: continuation ? [{ nextContinuationData: { continuation } }] : [] } }] };
}
function searchItem(id, title, artist) {
  return { musicResponsiveListItemRenderer: {
    flexColumns: [
      { musicResponsiveListItemFlexColumnRenderer: { text: { runs: [{ text: title }] } } },
      { musicResponsiveListItemFlexColumnRenderer: { text: { runs: [{ text: artist }] } } }],
    overlay: { musicItemThumbnailOverlayRenderer: { content: { musicPlayButtonRenderer: {
      playNavigationEndpoint: { watchEndpoint: { videoId: id } } } } } } } };
}

let calls = { next: 0, pipedStreams: 0, lastfm: 0, search: 0, player: 0 };
let failNext = false;

async function fakeFetch(url, opts) {
  const body = (opts && opts.body) || '';
  const json = (o) => ({ ok: true, status: 200, json: async () => o });
  if (url.includes('youtubei/v1/next')) {
    calls.next++;
    if (failNext) return { ok: false, status: 500, json: async () => ({}) };
    if (body.includes('CONT_TOKEN_1')) return json(continuationResponse(
      [renderer('DDD', 'Radio Next 1', 'Artist D'), renderer('EEE', 'Radio Next 2', 'Artist E')], 'CONT_TOKEN_2'));
    if (body.includes('RDAMVMdQw4w9WgXcQ')) return json(radioResponse(
      [renderer('dQw4w9WgXcQ', 'Never Gonna Give You Up', 'Rick Astley'),
       renderer('BBB', 'Radio Song B', 'Artist B'),
       renderer('CCC', 'Radio Song C', 'Artist C')], 'CONT_TOKEN_1'));
    return json({ contents: {} });
  }
  if (url.includes('youtubei/v1/search')) {
    calls.search++;
    return json({ contents: { sectionListRenderer: { contents: [{ musicShelfRenderer: { contents: [
      searchItem('ORIG1', 'Tum Hi Ho', 'Arijit Singh'),
      searchItem('ALT1', 'Tum Hi Ho (Audio)', 'Arijit Singh - Topic'),
      searchItem('ALT2', 'Tum Hi Ho - Official Audio', 'T-Series') ] } }] } } });
  }
  if (url.includes('youtubei/v1/player')) { calls.player++; return json({ streamingData: { adaptiveFormats: [] } }); }
  if (url.includes('/streams/ALT1')) {
    return json({ audioStreams: [{ url: 'https://example.com/alt1.opus', format: 'opus', bitrate: 160000 }],
      videoStreams: [], relatedStreams: [] });
  }
  if (url.includes('/streams/FFF')) {
    calls.pipedStreams++;
    return json({ audioStreams: [], videoStreams: [], relatedStreams: [
      { videoId: 'GGG', title: 'Piped Related 1', uploaderName: 'Artist G', duration: 200, thumbnail: '' },
      { videoId: 'HHH', title: 'Piped Related 2', uploaderName: 'Artist H', duration: 180, thumbnail: '' } ] });
  }
  if (url.includes('/streams/')) return json({ audioStreams: [], videoStreams: [], relatedStreams: [] });
  if (url.includes('ws.audioscrobbler.com')) {
    calls.lastfm++;
    return { ok: false, status: 403, json: async () => ({ error: 33, message: 'Pro Required' }) };
  }
  if (url.includes('invidious') || url.includes('yt.chocolatemoo53.com')) throw new Error('Invidious down (stub)');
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
      // Fake YouTube IFrame API (pre-loaded, so ytPlayVideo never fetches the script)
      window.YT = {
        PlayerState: { PLAYING: 1, PAUSED: 2, ENDED: 0, BUFFERING: 3, CUED: 5 },
        Player: class {
          constructor(id, opts) { this.id = id; this.opts = opts; window.__ytCreated = this; }
          loadVideoById(v) { window.__ytLoaded = v; }
          stopVideo() { window.__ytLoaded = null; }
          playVideo() {}
          pauseVideo() {}
          seekTo() {}
          getDuration() { return 200; }
          getCurrentTime() { return 10; }
          getPlayerState() { return 1; }
        }
      };
      window.onerror = (m) => { window.__bootErrors = (window.__bootErrors || []).concat(m); };
    }
  });
  const { window } = dom;
  const ev = (code) => window.eval(code);
  await new Promise(r => setTimeout(r, 1200)); // let boot settle

  // --- A. RDAMVM radio is primary, current song skipped, continuation saved
  const listA = await ev(`fetchSimilar({videoId:'dQw4w9WgXcQ',title:'Never Gonna Give You Up',uploader:'Rick Astley'})`);
  check('A1 radio returns tracks (current skipped)', Array.isArray(listA) && listA.length === 2, 'got ' + JSON.stringify(listA && listA.map(t => t.videoId)));
  check('A2 first radio track is InnerTube/BBB', listA[0] && listA[0].videoId === 'BBB' && listA[0].src === 'InnerTube');
  check('A3 continuation token saved', ev(`radioCont['dQw4w9WgXcQ']`) === 'CONT_TOKEN_1', 'got ' + ev(`radioCont['dQw4w9WgXcQ']`));
  check('A4 /next was called (RDAMVM)', calls.next >= 1);

  // --- B. Continuation tops the queue up
  ev(`current={videoId:'dQw4w9WgXcQ',title:'Never Gonna Give You Up',uploader:'Rick Astley'}; queue=[current]; qi=0; similarList=${JSON.stringify(listA)};`);
  const more = await ev('fetchRadioMore()');
  check('B1 fetchRadioMore adds a batch', more === true);
  check('B2 queue grew with DDD/EEE', ev(`queue.map(t=>t.videoId).join(',')`).includes('DDD') && ev(`queue.map(t=>t.videoId).join(',')`).includes('EEE'), ev(`queue.map(t=>t.videoId).join(',')`));
  check('B3 fresh continuation saved', ev(`radioCont['dQw4w9WgXcQ']`) === 'CONT_TOKEN_2');

  // --- C. RDAMVM failure -> Piped related fallback
  failNext = true;
  const listC = await ev(`fetchSimilar({videoId:'FFF',title:'Unknown Song',uploader:'Nobody'})`);
  failNext = false;
  check('C1 Piped related fills queue when RDAMVM fails', listC.some(t => t.videoId === 'GGG') && listC.some(t => t.videoId === 'HHH'), 'got ' + JSON.stringify(listC.map(t => t.videoId)));
  check('C2 Piped fallback rows tagged Piped', listC.find(t => t.videoId === 'GGG').src === 'Piped');

  // --- D. Last.fm 403 -> disabled, queue still filled by radio
  ev(`delete similarCache['dQw4w9WgXcQ']; safeLS.set('flute.lastfm','TESTKEY123')`);
  const listD = await ev(`fetchSimilar({videoId:'dQw4w9WgXcQ',title:'Never Gonna Give You Up',uploader:'Rick Astley'})`);
  check('D1 Last.fm 403 disables Last.fm for session', ev('lastfmProBlocked') === true, 'lastfmProBlocked=' + ev('lastfmProBlocked'));
  check('D2 radio still fills queue despite 403', listD.length >= 2 && listD[0].src === 'InnerTube');

  // --- E. Alternate-upload retry
  const altTrack = { videoId: 'ORIG1', title: 'Tum Hi Ho (Official Video)', uploader: 'Arijit Singh' };
  ev(`current=${JSON.stringify(altTrack)}; queue=[current]; qi=0;`);
  const altOk = await ev(`tryAlternateUploads(current)`);
  check('E1 alternate upload plays (2nd/3rd match)', altOk === true);
  check('E2 current swapped to ALT1', ev('current.videoId') === 'ALT1', 'got ' + ev('current.videoId'));

  // --- F. Hidden YouTube IFrame fallback
  const ytOk = await ev(`ytPlayVideo('dQw4w9WgXcQ')`);
  check('F1 YT IFrame player loads the video', ytOk === true && window.__ytLoaded === 'dQw4w9WgXcQ', 'loaded=' + window.__ytLoaded);
  check('F2 ytActive set', ev('ytActive') === true);
  ev('ytStop()');
  check('F3 ytStop clears ytActive', ev('ytActive') === false);

  // --- G. Toast is the dark frosted pill, not the white one
  const styleText = [...window.document.querySelectorAll('style')].map(s => s.textContent).join('\n');
  check('G1 toast uses dark frosted glass', /#toast\{[^}]*background:rgba\(20,22,26/.test(styleText));
  check('G2 toast height is 36px', /#toast\{[^}]*height:36px/.test(styleText));
  check('G5 toast is a tiny top-pinned single-line pill', /#toast\{[^}]*top:10px/.test(styleText) && /#toast\{[^}]*font-size:12px/.test(styleText) && /#toast\{[^}]*white-space:nowrap/.test(styleText));
  check('G3 no white toast rule remains', !/#toast\{[^}]*background:#fff/.test(styleText));
  ev(`toast('test toast')`);
  check('G4 toast shows', window.document.querySelector('#toast').classList.contains('show'));

  // --- H. Title cleaning (Bollywood titles)
  check('H1 cleans (From "...") + (Official Video)', ev(`cleanTitleForLfm('Tum Hi Ho (From "Aashiqui 2")')`) === 'Tum Hi Ho');
  check('H2 cleans [Lyrics] | channel', ev(`cleanTitleForLfm('Raabta [Lyrics] | T-Series')`) === 'Raabta');
  check('H3 cleans feat.', ev(`cleanTitleForLfm('Chaiyya Chaiyya feat. Sukhwinder Singh')`) === 'Chaiyya Chaiyya');
  check('H4 strips - Topic from artist', ev(`cleanArtistForLfm('Arijit Singh - Topic')`) === 'Arijit Singh');

  // --- I. v2.5: hi-res covers, clean rows, Up Next IS radio, sheet, browser-first YT
  check('I1 lh3 thumb rewritten to 544x544', ev(`hiResThumb('https://lh3.googleusercontent.com/abc=w120-h120-l90-rj')`) === 'https://lh3.googleusercontent.com/abc=w544-h544-l90-rj');
  check('I2 i.ytimg mqdefault rewritten to hqdefault', ev(`hiResThumb('https://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg')`) === 'https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg');
  check('I3 i.ytimg hqdefault left alone', ev(`hiResThumb('https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg')`) === 'https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg');
  const row0 = ev(`trackRow({videoId:'BBB',title:'Radio Song B',uploader:'Artist B',duration:0,thumbnail:'',src:'InnerTube'},[])`);
  check('I4 row strips InnerTube tag', !row0.includes('InnerTube'));
  check('I5 row hides unknown duration (no 0:00)', !row0.includes('0:00'));
  const row180 = ev(`trackRow({videoId:'BBB',title:'Radio Song B',uploader:'Artist B',duration:180,thumbnail:'',src:'InnerTube'},[])`);
  check('I6 row shows real duration 3:00', row180.includes('3:00'));
  check('I7 no duplicate Similar section in the DOM', !window.document.querySelector('#similarList') && !window.document.querySelector('#similarTitle'));
  ev(`setPlayerTab('queue')`);
  check('I8 Up Next opens the 75dvh sheet', window.document.querySelector('#pSheet').classList.contains('open') && window.document.querySelector('#pSheetTitle').textContent === 'Up Next');
  check('I9 sheet is 75dvh', /#pSheet\{[^}]*height:75dvh/.test(styleText));
  ev(`setPlayerTab('queue')`);
  check('I10 tapping the same tab closes the sheet', !window.document.querySelector('#pSheet').classList.contains('open'));

  // --- J. v2.5 browser-first playback: YT IFrame first, no Piped candidate list
  const pipedBefore = calls.pipedStreams;
  ev(`queue=[{videoId:'dQw4w9WgXcQ',title:'Never Gonna Give You Up',uploader:'Rick Astley',duration:212,thumbnail:'https://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg'}]; qi=0; curCandidates=[];`);
  await ev('playIndex(0)');
  await new Promise(r => setTimeout(r, 800)); // renderSimilar (radio) settles
  check('J1 browser plays via hidden YouTube player first', window.__ytLoaded === 'dQw4w9WgXcQ', 'loaded=' + window.__ytLoaded);
  check('J2 no Piped candidate list was built for playback', ev('curCandidates.length') === 0 && calls.pipedStreams === pipedBefore, 'curCandidates=' + ev('curCandidates.length'));
  check('J3 RDAMVM radio replaced Up Next in the queue', ev(`queue.some(t=>t.videoId==='BBB'&&t.radio)`) && ev(`queue.some(t=>t.videoId==='CCC'&&t.radio)`), ev(`queue.map(t=>t.videoId+':'+!!t.radio).join(',')`));
  check('J4 disc art is hi-res hqdefault', String(window.document.querySelector('#pArt').src).includes('hqdefault.jpg'), window.document.querySelector('#pArt').src);
  check('J5 disc img carries the ytimg crop class', window.document.querySelector('#pArt').classList.contains('ytimg'));

  console.log(`\n${pass} passed, ${fail} failed`);
  if (window.__bootErrors) console.log('boot errors:', window.__bootErrors);
  process.exit(fail ? 1 : 0);
})().catch(e => { console.error('HARNESS ERROR', e); process.exit(2); });
