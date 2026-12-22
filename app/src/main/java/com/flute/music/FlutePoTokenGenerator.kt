/*
 * PoToken/BotGuard module — adapted from an upstream Android
 * PoToken implementation distributed under GNU GPL version 3.0.
 * See THIRD_PARTY_NOTICES.md and THIRD_PARTY_GPL-3.0.txt in the
 * project root. Do not remove this notice or the license file.
 */
package com.flute.music

import android.os.Build
import android.webkit.CookieManager
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class FlutePoTokenGenerator(private val appContext: android.content.Context) {
    private val TAG = "PoTokenGenerator"

    private val webViewSupported by lazy { runCatching { CookieManager.getInstance() }.isSuccess }
    // Bad WebView implementation: permanent band ke bajaye cooldown —
    // WebView update / transient syntax failure ke baad retry mile.
    @Volatile private var webViewBadUntilMs = 0L
    @Volatile private var lastBadLogMs = 0L

    private val webPoTokenGenLock = Mutex()
    @Volatile private var webPoTokenSessionId: String? = null
    @Volatile private var webPoTokenStreamingPot: String? = null
    @Volatile private var webPoTokenGenerator: FlutePoTokenWebView? = null

    /** BotGuard integrity-token expiry (epoch ms, 0 = unknown) taaki
     *  Manager cache expiry usse aage na badhaye. */
    fun integrityExpiresAtMs(): Long =
        webPoTokenGenerator?.expirationEpochMs() ?: 0L

    /** Watchdog reset (20-audit native): a wedged generator is
     *  closed and its session fields cleared so the next mint
     *  recreates from scratch. Never blocks the watchdog thread:
     *  if the mint lock is held by the wedged call, the WebView
     *  is force-closed (thread-safe, posts to main) which fails
     *  that call, and fields are nulled volatile-ly. ON: manager
     *  mint-overall-timeout. Clear: fields null here; success of
     *  the next mint reassigns all three atomically in the lock.
     *  Expiry: immediate. Reader: getWebClientPoToken recreate
     *  check (existing==null / session mismatch). */
    fun resetWedged(why: String) {
        val existing = webPoTokenGenerator
        webPoTokenGenerator = null
        webPoTokenStreamingPot = null
        webPoTokenSessionId = null
        DiagnosticsLog.log("POTOKEN",
            "BotGuard generator reset ($why) — next mint recreates")
        if (existing != null) {
            try { existing.close() } catch (_: Throwable) {}
        }
    }

    private fun logBadWebViewNull(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastBadLogMs < BAD_LOG_THROTTLE_MS) return
        lastBadLogMs = now
        DiagnosticsLog.log("POTOKEN", "token null — $reason")
    }

    @RequiresApi(Build.VERSION_CODES.O)
    fun getWebClientPoToken(videoId: String, sessionId: String): FlutePoTokenResult? {
        if (!webViewSupported) {
            logBadWebViewNull("WebView unsupported (CookieManager fail)")
            return null
        }
        val now = System.currentTimeMillis()
        if (now < webViewBadUntilMs) {
            logBadWebViewNull(
                "BadWebView cooldown ${(webViewBadUntilMs - now) / 1000}s baki")
            return null
        }

        return try {
            runBlocking { getWebClientPoToken(videoId, sessionId, forceRecreate = false) }
                .also { webViewBadUntilMs = 0L }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            when (e) {
                is FluteBadWebViewException -> {
                    webViewBadUntilMs = System.currentTimeMillis() + BAD_WEBVIEW_COOLDOWN_MS
                    DiagnosticsLog.log("POTOKEN",
                        "BadWebView — cooldown ${BAD_WEBVIEW_COOLDOWN_MS / 1000}s, " +
                            "uske baad retry: ${e.message}")
                    null
                }
                else -> throw e // includes FlutePoTokenException
            }
        }
    }

    /**
     * @param forceRecreate whether to force the recreation of [webPoTokenGenerator], to be used in
     * case the current [webPoTokenGenerator] threw an error last time
     * [FlutePoTokenWebView.generatePoToken] was called
     */
    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun getWebClientPoToken(videoId: String, sessionId: String, forceRecreate: Boolean): FlutePoTokenResult {
        val (poTokenGenerator, streamingPot, hasBeenRecreated) =
            webPoTokenGenLock.withLock {
                val existing = webPoTokenGenerator
                val shouldRecreate =
                    forceRecreate || existing == null || existing.isExpired ||
                        webPoTokenSessionId != sessionId || webPoTokenStreamingPot == null

                if (!shouldRecreate) {
                    // existing/streaming non-null yahan shouldRecreate
                    // ki sharton se pakka hai; phir bhi !! ke bajaye
                    // saaf exception — null streaming pot NPE band.
                    val gen = existing
                        ?: throw FlutePoTokenException("PoToken generator missing")
                    val streaming = webPoTokenStreamingPot
                        ?: throw FlutePoTokenException("streaming poToken missing")
                    return@withLock Triple(gen, streaming, false)
                }

                // Atomic recreate: fields pehle null, assign sirf
                // poori kamyabi par. Beech me fail ho to band/closed
                // generator dobara reuse nahi hoga — agli call fresh
                // recreate karegi.
                webPoTokenGenerator = null
                webPoTokenStreamingPot = null
                webPoTokenSessionId = null
                if (existing != null) {
                    withContext(Dispatchers.Main) { existing.close() }
                }

                val fresh = FlutePoTokenWebView.getNewPoTokenGenerator(appContext)
                val streaming = try {
                    // The streaming poToken needs to be generated exactly once before generating
                    // any other (player) tokens.
                    fresh.generatePoToken(sessionId)
                } catch (t: Throwable) {
                    withContext(Dispatchers.Main) { fresh.close() }
                    throw t
                }

                webPoTokenGenerator = fresh
                webPoTokenStreamingPot = streaming
                webPoTokenSessionId = sessionId
                Triple(fresh, streaming, true)
            }

        val playerPot = try {
            // Not using synchronized here, since poTokenGenerator would be able to generate
            // multiple poTokens in parallel if needed. The only important thing is for exactly one
            // streaming poToken (based on [sessionId]) to be generated before anything else.
            poTokenGenerator.generatePoToken(videoId)
        } catch (e: CancellationException) {
            throw e
        } catch (throwable: Throwable) {
            if (hasBeenRecreated) {
                // the poTokenGenerator has just been recreated (and possibly this is already the
                // second time we try), so there is likely nothing we can do
                throw throwable
            } else {
                // retry, this time recreating the [webPoTokenGenerator] from scratch;
                // this might happen for example if the app goes in the background and the WebView
                // content is lost
                return getWebClientPoToken(videoId = videoId, sessionId = sessionId, forceRecreate = true)
            }
        }

        return FlutePoTokenResult(playerPot, streamingPot)
    }

    private companion object {
        const val BAD_WEBVIEW_COOLDOWN_MS = 5L * 60L * 1000L
        const val BAD_LOG_THROTTLE_MS = 30_000L
    }
}
