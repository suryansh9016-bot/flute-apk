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
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import okhttp3.Headers.Companion.toHeaders
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Collections
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import java.util.concurrent.atomic.AtomicBoolean

@RequiresApi(Build.VERSION_CODES.O)
class FlutePoTokenWebView private constructor(
    context: Context,
    // to be used exactly once only during initialization! resumeOnce
    // guard: init success/error dono race karein to dusra resume
    // IllegalStateException nahi marega.
    private val continuation: CancellableContinuation<FlutePoTokenWebView>,
) {
    private val webView = WebView(context)
    private val scope = MainScope()
    private val poTokenContinuations =
        Collections.synchronizedMap(
            java.util.concurrent.ConcurrentHashMap<String, CancellableContinuation<String>>())
    private val closed = AtomicBoolean(false)
    private val exceptionHandler = CoroutineExceptionHandler { _, t ->
        onInitializationErrorCloseAndCancel(t)
    }
    @Volatile private var expirationInstant: Instant? = null

    //region Initialization
    init {
        val webViewSettings = webView.settings
        //noinspection SetJavaScriptEnabled we want to use JavaScript!
        webViewSettings.javaScriptEnabled = true
        webViewSettings.safeBrowsingEnabled = false
        webViewSettings.userAgentString = USER_AGENT
        webViewSettings.blockNetworkLoads = true // the WebView does not need internet access

        // so that we can run async functions and get back the result
        webView.addJavascriptInterface(this, JS_INTERFACE)

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                if (m.message().contains("Uncaught")) {
                    // There should not be any uncaught errors while executing the code, because
                    // everything that can fail is guarded by try-catch. Therefore, this likely
                    // indicates that there was a syntax error in the code, i.e. the WebView only
                    // supports a really old version of JS.

                    val fmt = "\"${m.message()}\", source: ${m.sourceId()} (${m.lineNumber()})"
                    val exception = FluteBadWebViewException(fmt)
                    Log.e(TAG, "This WebView implementation is broken: $fmt")

                    onInitializationErrorCloseAndCancel(exception)
                }
                return super.onConsoleMessage(m)
            }
        }
    }

    /**
     * Must be called right after instantiating [FlutePoTokenWebView] to perform the actual
     * initialization. This will asynchronously go through all the steps needed to load BotGuard,
     * run it, and obtain an `integrityToken`.
     */
    private fun loadHtmlAndObtainBotguard() {
        Log.d(TAG, "loadHtmlAndObtainBotguard() called")

        scope.launch(exceptionHandler) {
            val html = withContext(Dispatchers.IO) {
                webView.context.assets.open("po_token.html").bufferedReader().use { it.readText() }
            }

            // calls downloadAndRunBotguard() when the page has finished loading
            val data = html.replaceFirst("</script>", "\n$JS_INTERFACE.downloadAndRunBotguard()</script>")
            webView.loadDataWithBaseURL("https://www.youtube.com", data, "text/html", "utf-8", null)
        }
    }

    /**
     * Called during initialization by the JavaScript snippet appended to the HTML page content in
     * [loadHtmlAndObtainBotguard] after the WebView content has been loaded.
     */
    @JavascriptInterface
    fun downloadAndRunBotguard() {
        Log.d(TAG, "downloadAndRunBotguard() called")

        makeBotguardServiceRequest(
            "https://www.youtube.com/api/jnn/v1/Create",
            "[ \"$REQUEST_KEY\" ]",
        ) { responseBody ->
            val parsedChallengeData = parseFluteChallengeData(responseBody)
            webView.evaluateJavascript(
                """try {
                    data = $parsedChallengeData
                    runBotGuard(data).then(function (result) {
                        this.webPoSignalOutput = result.webPoSignalOutput
                        $JS_INTERFACE.onRunBotguardResult(result.botguardResponse)
                    }, function (error) {
                        $JS_INTERFACE.onJsInitializationError(error + "\n" + error.stack)
                    })
                } catch (error) {
                    $JS_INTERFACE.onJsInitializationError(error + "\n" + error.stack)
                }""",
                null
            )
        }
    }

    /**
     * Called during initialization by the JavaScript snippets from either
     * [downloadAndRunBotguard] or [onRunBotguardResult].
     */
    @JavascriptInterface
    fun onJsInitializationError(error: String) {
        Log.e(TAG, "Initialization error from JavaScript: $error")

        onInitializationErrorCloseAndCancel(buildFlutePoTokenException(error))
    }

    /**
     * Called during initialization by the JavaScript snippet from [downloadAndRunBotguard] after
     * obtaining the BotGuard execution output [botguardResponse].
     */
    @JavascriptInterface
    fun onRunBotguardResult(botguardResponse: String) {
        Log.d(TAG, "BotGuard response received")
        makeBotguardServiceRequest(
            "https://www.youtube.com/api/jnn/v1/GenerateIT",
            "[ \"$REQUEST_KEY\", \"$botguardResponse\" ]",
        ) { responseBody ->
            Log.d(TAG, "GenerateIT response received")
            val (integrityToken, expirationTimeInSeconds) = parseFluteIntegrityToken(responseBody)

            // leave 10 minutes of margin just to be sure
            expirationInstant = Instant.now().plusSeconds(expirationTimeInSeconds).minus(10, ChronoUnit.MINUTES)

            webView.evaluateJavascript("this.integrityToken = $integrityToken") {
                Log.d(TAG, "initialization finished, expiration=${expirationTimeInSeconds}s")
                continuation.resumeOnce(this)
            }
        }
    }
    //endregion

    //region Obtaining poTokens
    suspend fun generatePoToken(identifier: String): String {
        if (closed.get()) throw FlutePoTokenException("PoToken WebView closed")
        // JS timeout (20-audit native): obtainPoToken JS that never
        // calls back used to hang the mint until the manager
        // watchdog. ON: withTimeout around the continuation;
        // clear success/failure: JS callback resumes it; expiry:
        // JS_TIMEOUT_MS, continuation removed by the cancellation
        // handler, caller recreates. Reader: this call only.
        return try {
            withTimeout(JS_TIMEOUT_MS) {
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                Log.d(TAG, "generatePoToken() called")
                // Cancellation cleanup: mint cancel/timeout ho to
                // continuation map se hate, warna JS result baad me
                // mare hue continuation ko resume karne aata tha.
                cont.invokeOnCancellation {
                    poTokenContinuations.remove(identifier, cont)
                }
                addPoTokenEmitter(identifier, cont)
                webView.evaluateJavascript(
                    """try {
                        identifier = "$identifier"
                        u8Identifier = ${fluteStringToU8(identifier)}
                        poTokenU8 = obtainPoToken(webPoSignalOutput, integrityToken, u8Identifier)
                        poTokenU8String = poTokenU8.join(",")
                        $JS_INTERFACE.onObtainPoTokenResult(identifier, poTokenU8String)
                    } catch (error) {
                        $JS_INTERFACE.onObtainPoTokenError(identifier, error + "\n" + error.stack)
                    }""",
                    null
                )
            }
        }
            }
        } catch (e: TimeoutCancellationException) {
            poTokenContinuations.remove(identifier)
            DiagnosticsLog.log("POTOKEN",
                "BotGuard JS timeout ${JS_TIMEOUT_MS}ms identifier=" +
                    identifier.take(12) + " — generator recreate hoga")
            throw FlutePoTokenException(
                "BotGuard JS timeout ${JS_TIMEOUT_MS}ms")
        }
    }

    /**
     * Called by the JavaScript snippet from [generatePoToken] when an error occurs in calling the
     * JavaScript `obtainPoToken()` function.
     */
    @JavascriptInterface
    fun onObtainPoTokenError(identifier: String, error: String) {

        Log.e(TAG, "obtainPoToken error from JavaScript: $error")

        popPoTokenContinuation(identifier)
            ?.resumeOnceWithException(buildFlutePoTokenException(error))
    }

    /**
     * Called by the JavaScript snippet from [generatePoToken] with the original identifier and the
     * result of the JavaScript `obtainPoToken()` function.
     */
    @JavascriptInterface
    fun onObtainPoTokenResult(identifier: String, poTokenU8: String) {
        Log.d(TAG, "Generated PoToken for identifier")
        val poToken = try {
            fluteU8ToBase64(poTokenU8)
        } catch (t: Throwable) {
            popPoTokenContinuation(identifier)?.resumeOnceWithException(t)
            return
        }

        popPoTokenContinuation(identifier)?.resumeOnce(poToken)
    }

    val isExpired: Boolean
        get() = closed.get() ||
            (expirationInstant?.let { Instant.now().isAfter(it) } ?: true)

    /** Integrity-token expiry epoch ms (0 = abhi set nahi) — cache
     *  expiry isse bandhne ke liye. */
    fun expirationEpochMs(): Long = expirationInstant?.toEpochMilli() ?: 0L
    //endregion

    //region Handling multiple emitters
    /**
     * Adds the ([identifier], [continuation]) pair to the [poTokenContinuations] list. This makes
     * it so that multiple poToken requests can be generated in parallel, and the results will be
     * notified to the right continuations.
     */
    private fun addPoTokenEmitter(
        identifier: String,
        continuation: CancellableContinuation<String>,
    ) {
        // Duplicate identifier: purana waiter chup-chaap overwrite
        // hokar hamesha latka rehta tha — use saaf fail karo.
        val previous = poTokenContinuations.put(identifier, continuation)
        if (previous != null && previous !== continuation) {
            previous.resumeOnceWithException(
                FlutePoTokenException("duplicate poToken identifier superseded"))
        }
    }

    /**
     * Extracts and removes from the [poTokenContinuations] list a [Continuation] based on its
     * [identifier]. The continuation is supposed to be used immediately after to either signal a
     * success or an error.
     */
    private fun popPoTokenContinuation(
        identifier: String,
    ): CancellableContinuation<String>? {
        return poTokenContinuations.remove(identifier)
    }

    /**
     * Clears [poTokenContinuations] and returns its previous contents. The continuations are supposed
     * to be used immediately after to either signal a success or an error.
     */
    private fun popAllPoTokenContinuations(
    ): Map<String, CancellableContinuation<String>> {
        val result = poTokenContinuations.toMap()
        poTokenContinuations.clear()
        return result
    }
    //endregion

    //region Utils
    /**
     * Makes a POST request to [url] with the given [data] by setting the correct headers. Calls
     * [onInitializationErrorCloseAndCancel] in case of any network errors and also if the response
     * does not have HTTP code 200, therefore this is supposed to be used only during
     * initialization. Calls [handleResponseBody] with the response body if the response is
     * successful. The request is performed in the background and a disposable is added to
     * [disposables].
     */
    private fun makeBotguardServiceRequest(
        url: String,
        data: String,
        handleResponseBody: (String) -> Unit,
    ) {
        scope.launch(exceptionHandler) {
            val requestBuilder = okhttp3.Request.Builder()
                .post(data.toRequestBody())
                .headers(mapOf(
                    "User-Agent" to USER_AGENT,
                    "Accept" to "application/json",
                    "Content-Type" to "application/json+protobuf",
                    "x-goog-api-key" to GOOGLE_API_KEY,
                    "x-user-agent" to "grpc-web-javascript/0.1",
                ).toHeaders())
                .url(url)
            // response.use: non-200 par bhi body/connection close —
            // pehle sirf 200 path body padhta tha, error path leak tha.
            val (httpCode, body) = withContext(Dispatchers.IO) {
                httpClient.newCall(requestBuilder.build()).execute().use { response ->
                    response.code to (response.body?.string() ?: "")
                }
            }
            if (httpCode != 200) {
                onInitializationErrorCloseAndCancel(FlutePoTokenException("Invalid response code: $httpCode"))
            } else {
                handleResponseBody(body)
            }
        }
    }

    /**
     * Handles any error happening during initialization, releasing resources and sending the error
     * to [continuation].
     */
    private fun onInitializationErrorCloseAndCancel(error: Throwable) {
        close()
        continuation.resumeOnceWithException(error)
    }

    /**
     * Releases all [webView] resources.
     */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Pending mint waiters ko latka mat chhodo — saaf fail.
        popAllPoTokenContinuations().forEach { (_, cont) ->
            cont.resumeOnceWithException(
                FlutePoTokenException("PoToken WebView closed"))
        }
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            android.os.Handler(android.os.Looper.getMainLooper()).post { closeOnMain() }
            return
        }
        closeOnMain()
    }

    private fun closeOnMain() {
        scope.cancel()
        webView.clearHistory()
        // clearCache(true) is GLOBAL for all WebViews — it would wipe
        // Flute's own UI WebView cache. Removed (V6 examination fix).

        // ensures that the WebView isn't doing anything when destroying it
        webView.loadUrl("about:blank")

        webView.onPause()
        webView.removeAllViews()
        webView.destroy()
    }
    //endregion

    /** Exactly-once resume guard. tryResume/tryResumeWithException
     *  are @InternalCoroutinesApi members (not importable top-level
     *  extensions) and need completeResume(token) besides — using
     *  them broke the 1.8.70 compile. isActive + IllegalState catch
     *  gives the same no-crash-on-double-resume behaviour on the
     *  public API. */
    private fun <T> CancellableContinuation<T>.resumeOnce(value: T) {
        if (isActive) {
            try { resume(value) } catch (_: IllegalStateException) {}
        }
    }

    private fun <T> CancellableContinuation<T>.resumeOnceWithException(
        error: Throwable,
    ) {
        if (isActive) {
            try { resumeWithException(error) }
            catch (_: IllegalStateException) {}
        }
    }

    companion object {
        private const val TAG = "FlutePoTokenWebView"
        private const val GOOGLE_API_KEY = "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw"
        private const val REQUEST_KEY = "O43z0dpjhgX20SCx4KAo"
        private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.3"
        private const val JS_INTERFACE = "FlutePoTokenWebView"

        private val httpClient = OkHttpClient.Builder()
            .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
            // Data-usage ginti: PoToken/BotGuard HTTP bytes
            // extraction hisse me (Content-Length wire size;
            // body padha nahi jata, mint raasta untouched).
            .addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                try {
                    val reqBytes = chain.request().body?.contentLength() ?: 0L
                    val resBytes = response.body?.contentLength() ?: 0L
                    if (reqBytes > 0) {
                        FluteDataUsage.noteVisitorBytes(reqBytes)
                    }
                    if (resBytes > 0) {
                        FluteDataUsage.noteVisitorBytes(resBytes)
                        FluteDataUsage.noteHostBytes(
                            chain.request().url.toString(), resBytes)
                    }
                } catch (_: Throwable) {}
                response
            }
            .build()

        // BotGuard timeouts (20-audit native): init (page load +
        // Create + runBotGuard + GenerateIT) and each JS mint are
        // bounded; expiry closes the half-built/wedged WebView via
        // the cancellation handler and the next mint recreates.
        private const val INIT_TIMEOUT_MS = 6_000L
        private const val JS_TIMEOUT_MS = 4_000L

        suspend fun getNewPoTokenGenerator(context: Context): FlutePoTokenWebView {
            return try {
                withTimeout(INIT_TIMEOUT_MS) {
                    withContext(Dispatchers.Main) {
                        suspendCancellableCoroutine { cont ->
                            val potWv = FlutePoTokenWebView(context, cont)
                            // Init cancel/timeout: aadha bana
                            // WebView band karo.
                            cont.invokeOnCancellation { potWv.close() }
                            potWv.loadHtmlAndObtainBotguard()
                        }
                    }
                }
            } catch (e: TimeoutCancellationException) {
                DiagnosticsLog.log("POTOKEN",
                    "BotGuard init timeout ${INIT_TIMEOUT_MS}ms" +
                        " — WebView closed, next mint recreates")
                throw FlutePoTokenException(
                    "BotGuard init timeout ${INIT_TIMEOUT_MS}ms")
            }
        }
    }
}
