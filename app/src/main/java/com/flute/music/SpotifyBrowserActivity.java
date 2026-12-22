package com.flute.music;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Browse My Spotify" — v1.7. open.spotify.com in its own WebView.
 *
 * Why native: the Flute web app runs inside MainActivity's WebView and
 * open.spotify.com sends X-Frame-Options: DENY, so it cannot be
 * iframed or embedded in the web app at all. This Activity owns a
 * second WebView with cookies enabled, so the user logs into their
 * free Spotify account once and the session persists (WebView cookie
 * store survives app restarts).
 *
 * Flow: the user browses to any playlist (or Liked Songs) and the
 * green "Import This Playlist" button appears at the bottom. Tapping
 * it injects JS that reads the visible tracklist rows
 * ([data-testid="tracklist-row"] — title, artist, cover, duration)
 * and hands {name, tracks} to MainActivity, which delivers them to
 * the web app's __fluteImportSpotifyTracks handler. If the scrape
 * finds nothing (e.g. a lazy-loaded list that hasn't rendered), the
 * native embed fetch runs as a fallback for public playlists.
 *
 * open.spotify.com is a single-page app: in-app navigation does not
 * reload the page, so the button state is refreshed from BOTH
 * onPageFinished and doUpdateVisitedHistory.
 */
public class SpotifyBrowserActivity extends Activity {

    private static final String SPOTIFY_HOME = "https://open.spotify.com/";
    /** v1.7.2: Spotify blocks the default WebView ("Playback disabled").
     *  A stock WebView sends a User-Agent containing "; wv" (WebView),
     *  which Spotify treats as an incompatible/embedded browser, and
     *  it requires the protected-media permission. So this browser
     *  pretends to be real mobile Chrome (no "; wv") and grants
     *  RESOURCE_PROTECTED_MEDIA_ID for spotify.com (see below). */
    private static final String CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
    private static final Pattern PLAYLIST_URL =
            Pattern.compile("open\\.spotify\\.com/playlist/([A-Za-z0-9]+)");
    private static final Pattern LIKED_URL =
            Pattern.compile("open\\.spotify\\.com/collection/tracks");

    /** Scrape the visible tracklist. Runs inside the Spotify page:
     *  rows carry data-testid="tracklist-row"; the first link in a row
     *  is the track title, the second the artist; the cover is the
     *  row's <img>; the duration is the trailing m:ss in the row text.
     *  Returns a JSON string {name, tracks:[{title,artist,album,
     *  duration,artworkUrl}]} (duration in seconds) — or "null" when
     *  the page has no tracklist rows yet. */
    private static final String SCRAPE_JS =
            "(function(){"
            + "var rows=document.querySelectorAll('[data-testid=\"tracklist-row\"]');"
            + "var out=[];"
            + "rows.forEach(function(r){"
            + "var img=r.querySelector('img');"
            + "var links=r.querySelectorAll('a');"
            + "var title=links.length>0?links[0].textContent.trim():'';"
            + "var artist=links.length>1?links[1].textContent.trim():'';"
            + "var dur='';"
            + "var m=(r.innerText||'').match(/(\\d+:\\d+)\\s*$/);"
            + "if(m)dur=m[1];"
            + "if(title)out.push({title:title,artist:artist,album:'',duration:dur,artworkUrl:img?img.src:''});"
            + "});"
            + "var name='';"
            + "var h=document.querySelector('h1');"
            + "if(h)name=h.textContent.trim();"
            + "if(!name){var t=document.title||'';name=t.replace(/\\s*\\|\\s*Spotify\\s*$/,'').replace(/^Spotify\\s*[\\u2013\\u2014-]\\s*/,'');}"
            + "return JSON.stringify({name:name,tracks:out});"
            + "})()";

    private WebView webView;
    private Button importButton;
    private String currentUrl = "";
    /** Audit batch C: set in onDestroy so late callbacks (scrape
     *  result, embed-fetch thread) never touch a dead activity /
     *  destroyed WebView. */
    private volatile boolean destroyed = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_spotify_browser);

        webView = findViewById(R.id.spotify_webview);
        importButton = findViewById(R.id.spotify_import);

        // Cookies persist the Spotify login between visits — without
        // this the user would have to log in every single time.
        try {
            CookieManager cookies = CookieManager.getInstance();
            cookies.setAcceptCookie(true);
            cookies.setAcceptThirdPartyCookies(webView, true);
        } catch (Exception ignored) {
        }

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        // v1.7.2: look like real mobile Chrome — the stock WebView UA
        // contains "; wv" and Spotify answers "Playback disabled".
        settings.setUserAgentString(CHROME_UA);
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                // v1.7.2: Spotify needs RESOURCE_PROTECTED_MEDIA_ID to
                // play/load protected content. Grant it for Spotify
                // origins only; deny everything else.
                try {
                    String origin = request.getOrigin() != null
                            ? request.getOrigin().toString() : "";
                    if (origin.contains("spotify.com")) {
                        request.grant(request.getResources());
                    } else {
                        request.deny();
                    }
                } catch (Throwable ignored) {
                    try { request.deny(); } catch (Throwable ignored2) {}
                }
            }
        });
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // Stay inside this browser for http(s); block app schemes.
                String url = request.getUrl().toString();
                return !url.startsWith("http://") && !url.startsWith("https://");
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                updateImportButton(url);
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                // SPA navigation (open.spotify.com never reloads).
                updateImportButton(url);
            }
        });

        findViewById(R.id.spotify_close).setOnClickListener(v -> finish());
        importButton.setOnClickListener(v -> importCurrentPlaylist());

        webView.loadUrl(SPOTIFY_HOME);
    }

    /** Show the green button only on a playlist page or Liked Songs. */
    private void updateImportButton(String url) {
        if (url == null) return;
        currentUrl = url;
        boolean isPlaylist = PLAYLIST_URL.matcher(url).find()
                || LIKED_URL.matcher(url).find();
        importButton.setVisibility(isPlaylist ? View.VISIBLE : View.GONE);
    }

    private void importCurrentPlaylist() {
        importButton.setEnabled(false);
        try {
            webView.evaluateJavascript(SCRAPE_JS, new ValueCallback<String>() {
                @Override
                public void onReceiveValue(String value) {
                    if (destroyed) return;
                    importButton.setEnabled(true);
                    handleScrapeResult(value);
                }
            });
        } catch (Exception ignored) {
            importButton.setEnabled(true);
        }
    }

    private void handleScrapeResult(String value) {
        try {
            if (value == null || "null".equals(value)) {
                fallbackToEmbed();
                return;
            }
            JSONObject data = new JSONObject(value);
            JSONArray tracks = data.optJSONArray("tracks");
            if (tracks == null || tracks.length() == 0) {
                fallbackToEmbed();
                return;
            }
            // Normalize durations ("4:29" → 269s) to match the shape the
            // web app's __fluteImportSpotifyTracks handler expects.
            JSONArray normalized = new JSONArray();
            for (int i = 0; i < tracks.length(); i++) {
                JSONObject t = tracks.optJSONObject(i);
                if (t == null) continue;
                JSONObject n = new JSONObject();
                n.put("title", t.optString("title", ""));
                n.put("artist", t.optString("artist", ""));
                n.put("album", t.optString("album", ""));
                n.put("duration", SpotifyImport.parseDuration(t.optString("duration", "")));
                n.put("artworkUrl", t.optString("artworkUrl", ""));
                normalized.put(n);
            }
            JSONObject out = new JSONObject();
            String name = data.optString("name", "");
            if (LIKED_URL.matcher(currentUrl).find()) name = "Liked Songs";
            out.put("name", name.isEmpty() ? "Spotify Playlist" : name);
            out.put("tracks", normalized);
            deliver(out.toString(), normalized.length());
        } catch (Exception ignored) {
            fallbackToEmbed();
        }
    }

    /** The scrape found nothing — for a public playlist the embed page
     *  still has the tracks. Liked Songs has no embed page, so there
     *  the user just sees a "nothing found" toast. */
    private void fallbackToEmbed() {
        Matcher m = PLAYLIST_URL.matcher(currentUrl);
        if (!m.find()) {
            Toast.makeText(this,
                    "No songs found on this page yet — let the list load, then try again.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        final String playlistId = m.group(1);
        Toast.makeText(this, "Reading playlist…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final JSONObject data = SpotifyImport.fetchEmbedPlaylist(playlistId);
            if (destroyed) return;
            runOnUiThread(() -> {
                if (destroyed) return;
                if (data == null) {
                    Toast.makeText(SpotifyBrowserActivity.this,
                            "Could not read this playlist — it may be private.",
                            Toast.LENGTH_LONG).show();
                    return;
                }
                deliver(data.toString(), data.optJSONArray("tracks") != null
                        ? data.optJSONArray("tracks").length() : 0);
            });
        }).start();
    }

    /** Hand the tracks to the Flute web app and close this browser. */
    private void deliver(String json, int count) {
        MainActivity main = MainActivity.getCurrent();
        if (main != null) {
            main.deliverSpotifyTracks(json);
        }
        Toast.makeText(this,
                "Imported " + count + " tracks — check your Library",
                Toast.LENGTH_LONG).show();
        finish();
    }

    /** Audit batch C: WebView teardown. There was no onDestroy at
     *  all — the Spotify WebView (a full Chromium page with media
     *  playback allowed) kept loading/playing and held the activity
     *  (and its JS bridges/clients) after finish(), leaking the
     *  whole activity per visit and sometimes leaving Spotify
     *  audio running behind Flute. Standard teardown: stop
     *  loading, blank the page, detach from the parent, drop the
     *  clients, destroy. Cookies are flushed first so the Spotify
     *  login still persists for the next visit. */
    @Override
    protected void onDestroy() {
        destroyed = true;
        try {
            CookieManager.getInstance().flush();
        } catch (Throwable ignored) {
        }
        if (webView != null) {
            try {
                webView.stopLoading();
                webView.loadUrl("about:blank");
                webView.setWebChromeClient(null);
                webView.setWebViewClient(null);
                ViewGroup parent = (ViewGroup) webView.getParent();
                if (parent != null) parent.removeView(webView);
                webView.removeAllViews();
                webView.destroy();
            } catch (Throwable ignored) {
            }
            webView = null;
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }
}
