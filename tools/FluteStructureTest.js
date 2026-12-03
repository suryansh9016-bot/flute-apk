/* Flute structural test — run with plain node, no dependencies:
     node tools/FluteStructureTest.js
   Catches the v2.2 boot-crash class of bug: the v2.1 Spotify redesign
   removed #homeSearch / #homeGo / #quickChips from the HTML but left the
   JS bindings — `$('#homeGo').addEventListener` on null threw at boot and
   killed the ENTIRE script, so Home never loaded and nothing played,
   while the UI looked perfect ("server not connect"). This test fails
   the build if any JS-referenced element id is missing from the HTML,
   if the script does not parse, or if an APK copy lacks the real bridge
   <script> tag (v2.1 sync bug: a filename check matched a JS comment
   and wrongly concluded the tag was present). */
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const root = path.resolve(__dirname, '..');
const webSrc = path.join(root, '..', 'flute', 'index.html'); // canonical source (not the APK copy)
const apkWeb = path.join(root, 'web', 'index.html');
const apkAssets = path.join(root, 'app', 'src', 'main', 'assets', 'www', 'index.html');
const bridge = path.join(root, 'web', 'flute-native-bridge.js');

let pass = 0, fail = 0;
function check(name, cond, extra) {
  if (cond) { pass++; console.log('  PASS  ' + name); }
  else { fail++; console.log('  FAIL  ' + name + (extra ? ' — ' + extra : '')); }
}
const md5 = p => crypto.createHash('md5').update(fs.readFileSync(p)).digest('hex');

const html = fs.readFileSync(webSrc, 'utf8');
const scriptMatch = html.match(/<script>([\s\S]*?)<\/script>/);
check('main <script> block exists', !!scriptMatch);
const script = scriptMatch ? scriptMatch[1] : '';
try { new Function(script); check('web script parses (no syntax error)', true); }
catch (e) { check('web script parses (no syntax error)', false, e.message); }

// every id the JS touches must exist in the HTML
const ids = new Set([...html.matchAll(/id="([^"]+)"/g)].map(m => m[1]));
const refs = new Set([
  ...[...script.matchAll(/\$\('#([A-Za-z0-9_]+)'\)/g)].map(m => m[1]),
  ...[...script.matchAll(/getElementById\('([A-Za-z0-9_]+)'\)/g)].map(m => m[1]),
]);
const missing = [...refs].filter(r => !ids.has(r));
check('every JS-referenced id exists in HTML (' + refs.size + ' refs)',
  missing.length === 0, missing.length ? 'missing: ' + missing.join(', ') : '');

// tag balance (a dropped </div> broke Chaturanga Settings in v28.46 — same class)
for (const tag of ['div', 'main', 'button', 'span']) {
  const open = (html.match(new RegExp('<' + tag + '(\\s|>)', 'g')) || []).length;
  const close = (html.match(new RegExp('</' + tag + '>', 'g')) || []).length;
  check('<' + tag + '> balanced (' + open + '/' + close + ')', open === close);
}

// APK copies must contain the REAL bridge <script> tag (not just the filename in a comment)
for (const [label, p] of [['web/', apkWeb], ['assets/www/', apkAssets]]) {
  const copy = fs.readFileSync(p, 'utf8');
  check(label + 'has real bridge <script> tag',
    copy.includes('<script src="flute-native-bridge.js"></script>'));
  check(label + 'matches web source + bridge line',
    copy === html.replace('</body>', '<script src="flute-native-bridge.js"></script>\n</body>', 1));
}

// bridge parses
try { new Function(fs.readFileSync(bridge, 'utf8')); check('bridge.js parses', true); }
catch (e) { check('bridge.js parses', false, e.message); }

console.log('\nmd5 web/index.html ' + md5(webSrc));
console.log('md5 bridge.js      ' + md5(bridge));
console.log(pass + ' passed, ' + fail + ' failed');
process.exit(fail ? 1 : 0);
