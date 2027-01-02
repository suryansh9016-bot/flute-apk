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
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * One persistent BotGuard/WebView generator per visitorData session.
 * Generation runs off the playback thread. A player request waits only a
 * small bounded interval; if the token is not ready, normal playback fallback
 * continues and the generated token is cached for a later request.
 *
 * Audit fix batch A (2026-12-22):
 *  - cache is checked BEFORE cancelling stale mints, and every inFlight
 *    removal is conditional on the exact Future, so a cancelled queued mint
 *    can never poison its key (a later request for the same song used to
 *    join the cancelled Future and fail forever).
 *  - a mint has an overall ~10s watchdog: on expiry the Future is cancelled
 *    (interrupting the mint thread) and its inFlight entry removed.
 *  - both tokens are format-validated before caching and on cache hit;
 *    invalid entries are evicted, never served.
 *  - cache expiry is bound to the BotGuard integrity-token expiry when the
 *    generator reports one (never longer than the plain TTL).
 *  - HTTP 429/5xx from BotGuard or the token leg opens a short negative
 *    cache window during which no new mint is started.
 */
object FlutePoTokenManager {
    private const val TAG = "FlutePoTokenManager"
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Flute-PoToken").apply { isDaemon = true }
    }
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "Flute-PoToken-Watchdog").apply { isDaemon = true }
    }
    private data class CachedToken(val value: FlutePoTokenResult, val expiresAtMs: Long)
    private val cache = ConcurrentHashMap<String, CachedToken>()
    private val inFlight = ConcurrentHashMap<String, Future<FlutePoTokenResult?>>()
    private const val TOKEN_CACHE_TTL_MS = 30L * 60L * 1000L
    private const val MINT_OVERALL_TIMEOUT_MS = 10_000L
    private const val NEGATIVE_429_MS = 60_000L
    private const val NEGATIVE_5XX_MS = 30_000L
    @Volatile private var appContext: Context? = null
    @Volatile private var generator: FlutePoTokenGenerator? = null
    // Idle-close (audit 2026-12-24): generator ka hidden WebView
    // ek baar ban kar hamesha zinda rehta tha — RAM bojh, aur
    // renderer process phone ke kill-list me upar. Aakhri mint
    // ke 10 min baad (koi mint chal na raha ho to) generator
    // band; agla mint fresh banayega (cold mint jaisa hi,
    // bounded wait ke baad bina token aage badhta hai).
    // ON: har mint submit par schedule. Clear: naya mint
    // lastMintAtMs aage badhata hai, purana check khud ruk
    // jata hai. Reader: watchdog idle check.
    private const val IDLE_CLOSE_MS = 10L * 60L * 1000L
    @Volatile private var lastMintAtMs = 0L
    @Volatile private var negativeUntilMs = 0L
    @Volatile private var negativeReason = ""

    @JvmStatic fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    /** Same format sanity the InnerTube leg applies; both tokens must pass. */
    private fun isPlausible(t: String?): Boolean {
        if (t == null || t.length < 40 || t.length > 4096) return false
        return t.all { ch ->
            ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '-' || ch == '_' || ch == '=' || ch == '+' || ch == '/'
        }
    }

    private fun isPlausible(result: FlutePoTokenResult?): Boolean =
        result != null && isPlausible(result.playerRequestPoToken) &&
            isPlausible(result.streamingDataPoToken)

    /** Drop one cached token (rejected by the player leg / format invalid). */
    @JvmStatic fun evict(videoId: String, visitorData: String) {
        cache.remove(visitorData + "|" + videoId)
    }

    /** Drop every cached token minted under a visitorData session that is
     *  being invalidated, so a re-scraped session never reuses them. */
    @JvmStatic fun invalidateSession(visitorData: String) {
        if (visitorData.isBlank()) return
        val prefix = visitorData + "|"
        cache.keys.filter { it.startsWith(prefix) }.forEach(cache::remove)
    }

    /** Short negative cache after a 429/5xx (BotGuard mint or token leg):
     *  hammering a rate-limited endpoint only extends the limit. */
    @JvmStatic fun noteHttpFailure(httpCode: Int) {
        val backoff = when {
            httpCode == 429 -> NEGATIVE_429_MS
            httpCode in 500..599 -> NEGATIVE_5XX_MS
            else -> return
        }
        val until = System.currentTimeMillis() + backoff
        if (until > negativeUntilMs) {
            negativeUntilMs = until
            negativeReason = "HTTP $httpCode"
            DiagnosticsLog.log("POTOKEN",
                "negative cache ${backoff / 1000}s after HTTP $httpCode — mint band")
        }
    }

    private fun noteFailureMessage(message: String?) {
        if (message == null) return
        // BotGuard errors arrive as "Invalid response code: 429" etc.
        Regex("""\b(429|5\d\d)\b""").find(message)?.let {
            noteHttpFailure(it.groupValues[1].toInt())
        }
    }

    @JvmStatic
    fun getTokens(videoId: String, visitorData: String, waitMs: Long = 650L): FlutePoTokenResult? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || videoId.isBlank() || visitorData.isBlank()) return null
        val key = visitorData + "|" + videoId
        val now = System.currentTimeMillis()
        // Cache pehle: valid cached token ke liye dusre gaano ke mint
        // cancel karne ki zaroorat nahi, aur cancel loop kabhi is key
        // ke fresh mint ko nahi chhu sakta.
        cache[key]?.let {
            if (now < it.expiresAtMs && isPlausible(it.value)) return it.value
            cache.remove(key, it)
            if (now < it.expiresAtMs) {
                DiagnosticsLog.log("POTOKEN",
                    "cached token format invalid — evict videoId=\"$videoId\"")
            }
        }
        if (now < negativeUntilMs) {
            DiagnosticsLog.log("POTOKEN",
                "token skipped — negative cache ($negativeReason) " +
                    "${(negativeUntilMs - now) / 1000}s baki videoId=\"$videoId\"")
            return null
        }
        // Rapid Next: purane gaano ke token single-thread queue me
        // naye gaane ke aage khade na rahein — stale mint cancel AUR
        // uski inFlight entry usi waqt hatao (cancelled queued Future
        // key me pada rahe to wahi gaana dobara aane par hamesha
        // cancelled Future join karke fail hota tha).
        for ((k, f) in inFlight) {
            if (k != key && !f.isDone && inFlight.remove(k, f)) {
                f.cancel(true)
            }
        }
        val future = inFlight[key] ?: synchronized(inFlight) {
            inFlight[key] ?: run {
                val selfRef = AtomicReference<Future<FlutePoTokenResult?>>()
                // Recheck 2026-12-24 (batch B race): lastMint
                // submit se PEHLE stamp karo. Pehle ye submit ke
                // baad lagta tha — idle-close check usi pal chal
                // jaye to executor thread purana generator use
                // kar raha hota aur idle-close use beech-mint
                // band kar deta (token fail, gaana bina token).
                lastMintAtMs = System.currentTimeMillis()
                // GPT audit 2027-01-02: FutureTask pehle banao,
                // selfRef/inFlight me publish karo, FIR execute —
                // submit pehle karne par task selfRef.set se pehle
                // khatm ho sakta tha aur completed Future inFlight
                // me reh jata tha (usi videoId par mint poison).
                val submitted = FutureTask<FlutePoTokenResult?> {
                    try {
                        val ctx = appContext ?: run {
                            DiagnosticsLog.log("POTOKEN",
                                "token null — manager initialize nahi hua videoId=\"$videoId\"")
                            return@FutureTask null
                        }
                        val gen = generator ?: synchronized(this) {
                            generator ?: FlutePoTokenGenerator(ctx).also { generator = it }
                        }
                        val result = gen.getWebClientPoToken(videoId, visitorData)
                        when {
                            result == null -> {
                                DiagnosticsLog.log("POTOKEN",
                                    "token null — generator ne kuch nahi diya videoId=\"$videoId\"")
                                null
                            }
                            !isPlausible(result) -> {
                                DiagnosticsLog.log("POTOKEN",
                                    "token format invalid (playerLen=" +
                                        "${result.playerRequestPoToken.length} streamingLen=" +
                                        "${result.streamingDataPoToken.length}) — cache nahi, " +
                                        "bheja nahi videoId=\"$videoId\"")
                                null
                            }
                            else -> result.also {
                                // Cache expiry integrity token ki expiry se
                                // bandhi: integrity khatm to cached token
                                // bhi bekaar, TTL usse aage nahi badhega.
                                val ttlExpiry = System.currentTimeMillis() + TOKEN_CACHE_TTL_MS
                                val integrityExpiry = gen.integrityExpiresAtMs()
                                val expiresAt = if (integrityExpiry > 0) {
                                    minOf(ttlExpiry, integrityExpiry)
                                } else ttlExpiry
                                if (expiresAt > System.currentTimeMillis()) {
                                    cache[key] = CachedToken(it, expiresAt)
                                    // Bound memory for long listening sessions.
                                    if (cache.size > 96) {
                                        cache.keys.take(cache.size - 64).forEach(cache::remove)
                                    }
                                }
                            }
                        }
                    } catch (t: CancellationException) {
                        DiagnosticsLog.log("POTOKEN",
                            "mint cancelled videoId=\"$videoId\" — bina token aage")
                        null
                    } catch (t: InterruptedException) {
                        Thread.currentThread().interrupt()
                        DiagnosticsLog.log("POTOKEN",
                            "mint interrupted videoId=\"$videoId\" — bina token aage")
                        null
                    } catch (t: Throwable) {
                        noteFailureMessage(t.message)
                        DiagnosticsLog.log("POTOKEN", "token fail ${t.javaClass.simpleName}: ${t.message} — bina token aage")
                        Log.w(TAG, "PoToken generation unavailable; continuing without token", t)
                        null
                    } finally {
                        // Sirf apni entry hatao — blind remove(key) ek
                        // naye mint ki entry uda sakta tha.
                        selfRef.get()?.let { inFlight.remove(key, it) }
                    }
                }
                selfRef.set(submitted)
                inFlight[key] = submitted
                executor.execute(submitted)
                watchdog.schedule({
                    val idleFor = System.currentTimeMillis() - lastMintAtMs
                    if (inFlight.isEmpty() && idleFor >= IDLE_CLOSE_MS) {
                        val idle = synchronized(this) {
                            // Beech me naya mint submit hua ho to
                            // band mat karo — wahi generator use karega.
                            // inFlight bhi lock ke andar dobara dekho:
                            // bahar wala isEmpty check purana ho sakta hai.
                            if (!inFlight.isEmpty()
                                    || System.currentTimeMillis() - lastMintAtMs
                                    < IDLE_CLOSE_MS) {
                                null
                            } else {
                                val g = generator
                                generator = null
                                g
                            }
                        }
                        if (idle != null) {
                            DiagnosticsLog.log("POTOKEN",
                                "generator idle ${idleFor / 60000}min — " +
                                    "hidden WebView band, agla mint fresh banayega")
                            try { idle.resetWedged("idle-close") }
                            catch (_: Throwable) {}
                        }
                    }
                }, IDLE_CLOSE_MS, TimeUnit.MILLISECONDS)
                // Overall mint timeout: BotGuard/WebView atak jaye to
                // single mint thread hamesha ke liye band na rahe.
                watchdog.schedule({
                    if (inFlight.remove(key, submitted) && !submitted.isDone) {
                        DiagnosticsLog.log("POTOKEN",
                            "mint overall timeout ${MINT_OVERALL_TIMEOUT_MS}ms " +
                                "videoId=\"$videoId\" — cancel + " +
                                "generator close/recreate")
                        submitted.cancel(true)
                        // Wedged generator: drop it entirely so the
                        // next mint builds a fresh one; closing its
                        // WebView fails the wedged call instead of
                        // leaving the single mint thread stuck.
                        val wedged = synchronized(this) {
                            val g = generator
                            generator = null
                            g
                        }
                        try { wedged?.resetWedged("mint overall timeout") }
                        catch (_: Throwable) {}
                    }
                }, MINT_OVERALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                submitted
            }
        }
        return try {
            future.get(waitMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS).also {
                inFlight.remove(key, future)
            }
        } catch (_: java.util.concurrent.TimeoutException) {
            DiagnosticsLog.log("POTOKEN", "token timeout waitMs=$waitMs videoId=$videoId — bina token aage")
            null
        } catch (t: Throwable) {
            // Cancellation/Execution: entry hatao taaki key poison na ho.
            inFlight.remove(key, future)
            Log.w(TAG, "PoToken not ready", t)
            null
        }
    }
}
