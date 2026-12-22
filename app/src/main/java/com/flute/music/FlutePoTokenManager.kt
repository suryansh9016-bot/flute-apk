/*
 * PoToken/BotGuard module — adapted from an upstream Android
 * PoToken implementation distributed under GNU GPL version 3.0.
 * See THIRD_PARTY_NOTICES.md and THIRD_PARTY_GPL-3.0.txt in the
 * project root. Do not remove this notice or the license file.
 */
package com.flute.music

import android.content.Context
import android.os.Build
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * One persistent BotGuard/WebView generator per visitorData session.
 * Generation runs off the playback thread. A player request waits only a
 * small bounded interval; if the token is not ready, normal playback fallback
 * continues and the generated token is cached for a later request.
 */
object FlutePoTokenManager {
    private const val TAG = "FlutePoTokenManager"
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Flute-PoToken").apply { isDaemon = true }
    }
    private data class CachedToken(val value: FlutePoTokenResult, val expiresAtMs: Long)
    private val cache = ConcurrentHashMap<String, CachedToken>()
    private val inFlight = ConcurrentHashMap<String, Future<FlutePoTokenResult?>>()
    private const val TOKEN_CACHE_TTL_MS = 30L * 60L * 1000L
    @Volatile private var appContext: Context? = null
    @Volatile private var generator: FlutePoTokenGenerator? = null

    @JvmStatic fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    @JvmStatic
    fun getTokens(videoId: String, visitorData: String, waitMs: Long = 650L): FlutePoTokenResult? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || videoId.isBlank() || visitorData.isBlank()) return null
        val key = visitorData + "|" + videoId
        val now = System.currentTimeMillis()
        cache[key]?.let {
            if (now < it.expiresAtMs) return it.value
            cache.remove(key, it)
        }
        val future = inFlight[key] ?: synchronized(inFlight) {
            inFlight[key] ?: executor.submit<FlutePoTokenResult?> {
                try {
                    val ctx = appContext ?: return@submit null
                    val gen = generator ?: synchronized(this) {
                        generator ?: FlutePoTokenGenerator(ctx).also { generator = it }
                    }
                    gen.getWebClientPoToken(videoId, visitorData)?.also { result ->
                        cache[key] = CachedToken(result, System.currentTimeMillis() + TOKEN_CACHE_TTL_MS)
                        // Bound memory for long listening sessions.
                        if (cache.size > 96) cache.keys.take(cache.size - 64).forEach(cache::remove)
                    }
                } catch (t: Throwable) {
                    DiagnosticsLog.log("POTOKEN", "token fail ${t.javaClass.simpleName}: ${t.message} — bina token aage")
                    Log.w(TAG, "PoToken generation unavailable; continuing without token", t)
                    null
                } finally {
                    inFlight.remove(key)
                }
            }.also { inFlight[key] = it }
        }
        return try {
            future.get(waitMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS).also {
                inFlight.remove(key, future)
            }
        } catch (_: java.util.concurrent.TimeoutException) {
            DiagnosticsLog.log("POTOKEN", "token timeout waitMs=$waitMs videoId=$videoId — bina token aage")
            null
        } catch (t: Throwable) {
            Log.w(TAG, "PoToken not ready", t)
            null
        }
    }
}
