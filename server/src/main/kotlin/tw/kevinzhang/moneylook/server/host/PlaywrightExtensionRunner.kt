package tw.kevinzhang.moneylook.server.host

import com.google.gson.Gson
import com.microsoft.playwright.Browser
import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.options.Proxy
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import tw.kevinzhang.core.data.model.InstalledExtension
import tw.kevinzhang.extension_runtime.ExtensionCredential
import tw.kevinzhang.extension_runtime.ExtensionRunner
import tw.kevinzhang.extension_runtime.ExtensionSyncContext
import tw.kevinzhang.extension_runtime.bridge.HttpRequestJsonParser
import tw.kevinzhang.extension_runtime.bridge.NativeHttpTransport
import tw.kevinzhang.extension_runtime.bridge.RunRequestBudget
import tw.kevinzhang.extension_runtime.bridge.SafeHttpException
import tw.kevinzhang.extension_runtime.browser.BrowserBridgeRequestValidator
import tw.kevinzhang.extension_runtime.browser.SafeBrowserException
import tw.kevinzhang.extension_runtime.buildWrappedScript
import tw.kevinzhang.extension_runtime.canonicalCredentialJson
import tw.kevinzhang.extension_runtime.capture.ResponseCaptureCollector
import tw.kevinzhang.extension_runtime.data.SyncResult
import tw.kevinzhang.extension_runtime.runtimeFailure
import tw.kevinzhang.extension_runtime.safeBridgeError
import tw.kevinzhang.extension_runtime.scriptErrorResult
import tw.kevinzhang.extension_runtime.scriptSuccessResult
import tw.kevinzhang.extension_runtime.withAttemptIdentity
import tw.kevinzhang.extension_runtime.withCapturedSources

/** The browser could not be prepared, so the script never ran and retrying cannot resend a login. */
class ScriptNotStartedException(cause: Throwable) : Exception("extension host could not start", cause)

/**
 * Runs the published extension bundle in Chrome. [http] and the browser must both be routed through
 * the egress proxy given as [proxyServer].
 */
class PlaywrightExtensionRunner(
    private val http: OkHttpClient,
    private val proxyServer: String,
    private val gson: Gson = Gson(),
    private val scriptTimeoutMs: Long = 60_000,
) : ExtensionRunner {

    override suspend fun run(
        extension: InstalledExtension,
        credential: ExtensionCredential,
        syncContext: ExtensionSyncContext,
    ): SyncResult {
        val runId = UUID.randomUUID().toString()
        val startedAt = System.currentTimeMillis()
        fun invalid(message: String) = SyncResult.Error(message, origin = "RUNTIME", runId = runId, runStartedAt = startedAt)

        val script = File(extension.syncTriggerCachePath).takeIf { it.isFile && it.length() <= MAX_SCRIPT_BYTES }
            ?.readText() ?: return invalid("extension script file is not available")
        if (canonicalCredentialJson(credential.json, gson) == null) return invalid("stored credential JSON is invalid")
        val wrapped = buildWrappedScript(script, credential, syncContext, gson)

        // Playwright objects are confined to the thread that created them.
        return Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { thread ->
            withContext(thread) { execute(wrapped).withAttemptIdentity(runId, startedAt) }
        }
    }

    private fun execute(wrapped: String): SyncResult {
        val captures = ResponseCaptureCollector(gson)
        val transport = NativeHttpTransport(http)
        val budget = RunRequestBudget()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val httpDone = ConcurrentLinkedQueue<Reply>()
        val browserCalls = ArrayDeque<Triple<String, String, String>>()
        var outcome: SyncResult? = null
        var playwright: Playwright? = null
        var session: BrowserSession? = null
        try {
            val controller: Page
            val browser: Browser
            try {
                playwright = Playwright.create(
                    Playwright.CreateOptions().setEnv(System.getenv() + ("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD" to "1")),
                )
                browser = playwright.chromium().launch(
                    BrowserType.LaunchOptions().setChannel("chrome").setHeadless(true)
                        // Loopback must go through the proxy too, otherwise Chrome would reach it directly.
                        .setProxy(Proxy(proxyServer).setBypass("<-loopback>"))
                        .setArgs(
                            listOf(
                                "--disable-blink-features=AutomationControlled",
                                "--webrtc-ip-handling-policy=disable_non_proxied_udp",
                            ),
                        ),
                )
                val context = browser.newContext()
                context.route("**/*") { it.abort() }
                context.setOffline(true)
                controller = context.newPage()
                controller.exposeFunction("__ml_http") { args ->
                    val id = args[0] as String
                    val json = args[1] as String
                    try {
                        budget.acquire()
                        if (json.length > MAX_REQUEST_JSON_CHARS) {
                            throw SafeHttpException("REQUEST_TOO_LARGE", "HTTP request rejected")
                        }
                        scope.launch { httpDone.add(perform(id, json, transport, captures)) }
                    } catch (e: Exception) {
                        httpDone.add(Reply(id, null, gson.toJson(safeBridgeError(e))))
                    }
                    ""
                }
                controller.exposeFunction("__ml_browser") { args ->
                    browserCalls.add(Triple(args[0] as String, args[1] as String, args[2] as String))
                    ""
                }
                controller.exposeFunction("__ml_result") { args ->
                    val json = args[1] as String
                    outcome = if (args[0] as Boolean) scriptSuccessResult(json, gson) else scriptErrorResult(json, gson)
                    ""
                }
                controller.evaluate(BRIDGES)
            } catch (e: Exception) {
                throw ScriptNotStartedException(e)
            }

            val deadline = System.currentTimeMillis() + scriptTimeoutMs
            val remaining = { deadline - System.currentTimeMillis() }
            controller.evaluate("(code) => { setTimeout(() => { (0, eval)(code) }, 0) }", wrapped)
            while (outcome == null) {
                if (remaining() <= 0) return timedOut(captures)
                while (true) {
                    val reply = httpDone.poll() ?: break
                    controller.resolve("__sdkResolve", reply, remaining())
                }
                while (browserCalls.isNotEmpty()) {
                    val (method, id, json) = browserCalls.removeFirst()
                    if (method == "close") {
                        session?.close()
                        session = null
                        continue
                    }
                    val reply = try {
                        budget.acquire()
                        BrowserBridgeRequestValidator.validate(json)
                        val active = session
                            ?: BrowserSession(browser, gson, captures, remaining).also { session = it }
                        Reply(id, active.call(method, json), null)
                    } catch (e: Exception) {
                        Reply(id, null, gson.toJson(browserError(e)))
                    }
                    controller.resolve("__sdkBrowserResolve", reply, remaining())
                }
                controller.waitForTimeout(20.0)
            }
            return outcome!!.withCapturedSources(captures)
        } catch (e: ScriptNotStartedException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: ScriptBusyTimeout) {
            return timedOut(captures)
        } catch (e: Exception) {
            return runtimeFailure(e, captures)
        } finally {
            scope.cancel()
            session?.close()
            runCatching { playwright?.close() }
        }
    }

    private suspend fun perform(
        id: String,
        json: String,
        transport: NativeHttpTransport,
        captures: ResponseCaptureCollector,
    ): Reply = try {
        val request = HttpRequestJsonParser.parse(json, gson)
        val response = transport.execute(request)
        val documentId = captures.capture(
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
        Reply(id, gson.toJson(response.copy(sourceDocumentId = documentId)), null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Reply(id, null, gson.toJson(safeBridgeError(e)))
    }

    /**
     * `evaluate` waits for the page without any limit, so a script stuck in a loop would hold the run
     * forever. `waitForFunction` runs the same code but gives up from the driver side.
     */
    private fun Page.resolve(function: String, reply: Reply, remainingMs: Long) {
        try {
            // A null element arrives as undefined, and the wrapper tells success from failure by null.
            waitForFunction(
                "([i, r, e]) => { window.$function(i, r ?? null, e ?? null); return true }",
                listOf(reply.id, reply.result, reply.error),
                Page.WaitForFunctionOptions().setTimeout(maxOf(1L, remainingMs).toDouble()),
            )
        } catch (e: com.microsoft.playwright.TimeoutError) {
            throw ScriptBusyTimeout(e)
        }
    }

    private fun timedOut(captures: ResponseCaptureCollector): SyncResult = SyncResult.Error(
        origin = "RUNTIME",
        message = "extension script timed out",
        code = "SCRIPT_TIMEOUT",
    ).withCapturedSources(captures)

    private class ScriptBusyTimeout(cause: Throwable) : Exception(cause)

    private fun browserError(e: Exception) = mapOf(
        "origin" to "NATIVE_BRIDGE",
        "code" to when (e) {
            is SafeBrowserException -> e.code
            is SafeHttpException -> e.code
            else -> "BROWSER_ERROR"
        },
        "message" to (e.message ?: e.toString()),
        "stack" to e.stackTraceToString(),
        "exceptionType" to e.javaClass.name,
    )

    private data class Reply(val id: String, val result: String?, val error: String?)

    private companion object {
        const val MAX_SCRIPT_BYTES = 2L * 1024 * 1024
        const val MAX_REQUEST_JSON_CHARS = 4 * 1024 * 1024

        /** The names the shared wrapper expects, backed by functions exposed from the JVM. */
        const val BRIDGES = """
            window.__native_http__ = { request: (id, json) => { window.__ml_http(id, json) } };
            window.__native_browser__ = {
              open: (id, json) => { window.__ml_browser('open', id, json) },
              post: (id, json) => { window.__ml_browser('post', id, json) },
              request: (id, json) => { window.__ml_browser('request', id, json) },
              close: () => { window.__ml_browser('close', '', '') },
            };
            window.__result_bridge__ = {
              onResult: (json) => { window.__ml_result(true, json) },
              onError: (json) => { window.__ml_result(false, json) },
            };
        """
    }
}
