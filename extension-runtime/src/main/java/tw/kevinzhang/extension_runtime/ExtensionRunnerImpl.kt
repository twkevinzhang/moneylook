package tw.kevinzhang.extension_runtime

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.google.gson.Gson
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import tw.kevinzhang.core.data.model.InstalledExtension
import tw.kevinzhang.extension_runtime.browser.BrowserWebViewSession
import tw.kevinzhang.extension_runtime.browser.NativeSdkBrowserBridge
import tw.kevinzhang.extension_runtime.bridge.HttpRequestJsonParser
import tw.kevinzhang.extension_runtime.bridge.NativeHttpTransport
import tw.kevinzhang.extension_runtime.bridge.RunRequestBudget
import tw.kevinzhang.extension_runtime.bridge.SafeHttpException
import tw.kevinzhang.extension_runtime.capture.ResponseCaptureCollector
import tw.kevinzhang.extension_runtime.data.SyncResult
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.UUID
import javax.inject.Inject

class ExtensionRunnerImpl @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val gson: Gson,
) : ExtensionRunner {

    override suspend fun run(
        extension: InstalledExtension,
        credential: ExtensionCredential,
        syncContext: ExtensionSyncContext,
    ): SyncResult = withContext(Dispatchers.IO) {
        val runId = UUID.randomUUID().toString()
        val runStartedAt = System.currentTimeMillis()
        val captureCollector = ResponseCaptureCollector(gson)
        val scriptFile = File(extension.syncTriggerCachePath)
        if (!scriptFile.isFile) return@withContext SyncResult.Error(
            message = "extension script file not found",
            origin = "RUNTIME",
            runId = runId,
            runStartedAt = runStartedAt,
        )
        if (scriptFile.length() > MAX_SCRIPT_BYTES) {
            return@withContext SyncResult.Error(
                message = "extension script exceeds size limit",
                origin = "RUNTIME",
                runId = runId,
                runStartedAt = runStartedAt,
            )
        }
        val script = try {
            scriptFile.readText()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext SyncResult.Error(
                message = "extension script could not be read",
                origin = "RUNTIME",
                rawMessage = e.message,
                rawStack = e.stackTraceToString(),
                runId = runId,
                runStartedAt = runStartedAt,
            )
        }
        val canonicalCredentialJson = canonicalCredentialJson(credential.json)
            ?: return@withContext SyncResult.Error(
                message = "stored credential JSON is invalid",
                origin = "RUNTIME",
                runId = runId,
                runStartedAt = runStartedAt,
            )
        val outcome = try {
            runInWebView(
                script = script,
                credential = ExtensionCredential(canonicalCredentialJson),
                syncContext = syncContext,
                captureCollector = captureCollector,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runtimeFailure(e, captureCollector)
        }
        outcome.withAttemptIdentity(runId, runStartedAt)
    }

    private suspend fun runInWebView(
        script: String,
        credential: ExtensionCredential,
        syncContext: ExtensionSyncContext,
        captureCollector: ResponseCaptureCollector,
    ): SyncResult = withContext(Dispatchers.Main) {
        val deferred = CompletableDeferred<SyncResult>()
        val webView = WebView(context)
        val requestBudget = RunRequestBudget()
        val httpBridge = NativeSdkHttpBridge(
            webView = webView,
            transport = NativeHttpTransport(okHttpClient),
            requestBudget = requestBudget,
            gson = gson,
            captureCollector = captureCollector,
        )
        val browserBridge = NativeSdkBrowserBridge(
            controllerWebView = webView,
            session = BrowserWebViewSession(context, gson),
            requestBudget = requestBudget,
            gson = gson,
            captureCollector = captureCollector,
        )
        @Suppress("SetJavaScriptEnabled")
        webView.settings.apply {
            javaScriptEnabled = true
            blockNetworkLoads = true
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        webView.addJavascriptInterface(httpBridge, "__native_http__")
        webView.addJavascriptInterface(browserBridge, "__native_browser__")
        webView.addJavascriptInterface(ScriptResultBridge(deferred, gson), "__result_bridge__")
        val evaluated = AtomicBoolean(false)
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

            @Deprecated("Deprecated in Android")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = true

            override fun onPageFinished(view: WebView, url: String) {
                if (evaluated.compareAndSet(false, true)) {
                    view.evaluateJavascript(buildWrappedScript(script, credential, syncContext), null)
                }
            }
        }
        webView.loadData("<html><body></body></html>", "text/html", "utf-8")
        var pendingFailure: Exception? = null
        val outcome: SyncResult? = try {
            withTimeout(SCRIPT_TIMEOUT_MS) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            SyncResult.Error(
                origin = "RUNTIME",
                message = "extension script timed out",
                code = "SCRIPT_TIMEOUT",
                rawMessage = e.message,
                rawStack = e.stackTraceToString(),
            )
        } catch (e: CancellationException) {
            pendingFailure = e
            null
        } catch (e: Exception) {
            pendingFailure = e
            null
        }
        val cleanupFailure = cleanupRunResources(browserBridge, httpBridge, webView)
        pendingFailure?.let { failure ->
            cleanupFailure?.let(failure::addSuppressed)
            throw failure
        }
        val completedOutcome = checkNotNull(outcome) { "extension outcome was not completed" }
        if (cleanupFailure != null) {
            if (cleanupFailure is CancellationException) throw cleanupFailure
            return@withContext runtimeCleanupFailure(
                error = cleanupFailure,
                captureCollector = captureCollector,
                completedOutcome = completedOutcome,
            )
        }
        completedOutcome.withCapturedSources(captureCollector)
    }

    private fun cleanupRunResources(
        browserBridge: NativeSdkBrowserBridge,
        httpBridge: NativeSdkHttpBridge,
        webView: WebView,
    ): Exception? {
        var failure: Exception? = null
        fun record(error: Exception) {
            val first = failure
            when {
                first == null -> failure = error
                error is CancellationException && first !is CancellationException -> {
                    error.addSuppressed(first)
                    failure = error
                }
                else -> first.addSuppressed(error)
            }
        }
        fun attempt(block: () -> Unit) {
            try {
                block()
            } catch (e: CancellationException) {
                record(e)
            } catch (e: Exception) {
                record(e)
            }
        }
        attempt(browserBridge::cancel)
        attempt(httpBridge::cancel)
        attempt { webView.removeJavascriptInterface("__native_http__") }
        attempt { webView.removeJavascriptInterface("__native_browser__") }
        attempt { webView.removeJavascriptInterface("__result_bridge__") }
        attempt(webView::stopLoading)
        attempt(webView::destroy)
        return failure
    }

    internal fun buildWrappedScript(
        script: String,
        credential: ExtensionCredential,
        syncContext: ExtensionSyncContext,
    ): String = buildWrappedScript(script, credential, syncContext, gson)

    internal fun canonicalCredentialJson(json: String): String? = canonicalCredentialJson(json, gson)

    private companion object {
        const val MAX_SCRIPT_BYTES = 2L * 1024 * 1024
        const val SCRIPT_TIMEOUT_MS = 60_000L
    }
}

private class NativeSdkHttpBridge(
    private val webView: WebView,
    private val transport: NativeHttpTransport,
    private val requestBudget: RunRequestBudget,
    private val gson: Gson,
    private val captureCollector: ResponseCaptureCollector,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val active = AtomicBoolean(true)

    @JavascriptInterface
    fun request(id: String, requestJson: String) {
        if (!active.get()) return
        try {
            requestBudget.acquire()
            if (requestJson.length > MAX_REQUEST_JSON_CHARS) {
                throw SafeHttpException("REQUEST_TOO_LARGE", "HTTP request rejected")
            }
        } catch (e: Exception) {
            postResult(id, null, gson.toJson(safeBridgeError(e)))
            return
        }
        scope.launch {
            try {
                val request = HttpRequestJsonParser.parse(requestJson, gson)
                val response = transport.execute(request)
                val sourceDocumentId = captureCollector.capture(
                    options = request.capture,
                    transport = "native_http",
                    method = request.method,
                    url = request.url,
                    statusCode = response.status,
                    headers = response.headers,
                    body = response.body,
                    bodyEncoding = response.bodyEncoding,
                    representation = "exact_bytes",
                    exactBodyBytes = response.exactBodyBytes,
                )
                postResult(id, gson.toJson(response.copy(sourceDocumentId = sourceDocumentId)), null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                postResult(id, null, gson.toJson(safeBridgeError(e)))
            }
        }
    }

    fun cancel() {
        active.set(false)
        scope.cancel()
    }

    private fun postResult(id: String, resultJson: String?, errorJson: String?) {
        val idLiteral = gson.toJson(id)
        val resultLiteral = resultJson?.let(gson::toJson) ?: "null"
        val errorLiteral = errorJson?.let(gson::toJson) ?: "null"
        mainHandler.post {
            if (active.get()) {
                webView.evaluateJavascript(
                    "window.__sdkResolve($idLiteral,$resultLiteral,$errorLiteral);",
                    null,
                )
            }
        }
    }

    private companion object {
        const val MAX_REQUEST_JSON_CHARS = 4 * 1024 * 1024
    }
}

internal class ScriptResultBridge(
    private val deferred: CompletableDeferred<SyncResult>,
    private val gson: Gson,
) {
    @JavascriptInterface
    fun onResult(json: String) {
        deferred.complete(scriptSuccessResult(json, gson))
    }

    @JavascriptInterface
    fun onError(diagnosticJson: String) {
        deferred.complete(scriptErrorResult(diagnosticJson, gson))
    }
}
