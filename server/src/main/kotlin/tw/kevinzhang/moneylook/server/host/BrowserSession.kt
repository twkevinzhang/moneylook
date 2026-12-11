package tw.kevinzhang.moneylook.server.host

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.microsoft.playwright.Browser
import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.Page
import com.microsoft.playwright.Route
import com.microsoft.playwright.options.LoadState
import com.microsoft.playwright.options.WaitUntilState
import java.util.UUID
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tw.kevinzhang.extension_runtime.browser.BrowserDocumentUrlTracker
import tw.kevinzhang.extension_runtime.browser.BrowserFormPostRequest
import tw.kevinzhang.extension_runtime.browser.BrowserOpenRequest
import tw.kevinzhang.extension_runtime.browser.BrowserOpenResponse
import tw.kevinzhang.extension_runtime.browser.BrowserRequestJsonParser
import tw.kevinzhang.extension_runtime.browser.BrowserResourceUrlTracker
import tw.kevinzhang.extension_runtime.browser.BrowserResponseValidator
import tw.kevinzhang.extension_runtime.browser.BrowserXhrScriptBuilder
import tw.kevinzhang.extension_runtime.browser.SafeBrowserException
import tw.kevinzhang.extension_runtime.browser.parseBrowserXhrEnvelope
import tw.kevinzhang.extension_runtime.capture.ResponseCaptureCollector

/**
 * Server counterpart of Android's WebView session: one fresh, isolated context per extension run.
 * Every method must be called on the thread that owns [browser].
 */
class BrowserSession(
    private val browser: Browser,
    private val gson: Gson,
    private val captures: ResponseCaptureCollector,
    private val remainingMs: () -> Long,
) : AutoCloseable {
    private var context: BrowserContext? = null
    private var page: Page? = null
    private val documents = BrowserDocumentUrlTracker()
    private val resources = BrowserResourceUrlTracker()
    private var navigations = 0
    private var opened = false

    /** Handles one `sdk.browser` call and returns its JSON result. */
    fun call(method: String, json: String): String = when (method) {
        "open" -> {
            val request = BrowserRequestJsonParser.parseOpen(json, gson)
            val response = open(request)
            gson.toJson(response.withCapture(request.capture, "browser_open", "GET"))
        }
        "post" -> {
            val request = BrowserRequestJsonParser.parsePost(json, gson)
            val response = post(request)
            gson.toJson(response.withCapture(request.capture, "browser_post", "POST"))
        }
        else -> xhr(json)
    }

    private fun BrowserOpenResponse.withCapture(
        options: tw.kevinzhang.extension_runtime.bridge.ResponseCaptureOptions?,
        transport: String,
        method: String,
    ): BrowserOpenResponse {
        val id = body?.let {
            captures.capture(options, transport, method, url, null, emptyMap(), it, bodyEncoding ?: "text", "serialized_dom")
        }
        return copy(sourceDocumentId = id)
    }

    private fun open(request: BrowserOpenRequest): BrowserOpenResponse {
        if (request.returnAtDocumentStartUrl != null) {
            throw SafeBrowserException("BROWSER_UNSUPPORTED", "returnAtDocumentStartUrl is not supported yet")
        }
        val current = ensurePage(request.userAgent)
        return navigate(current, request.url, request.timeoutMs, request.settleMs, request.capture?.authenticated == true)
    }

    private fun post(request: BrowserFormPostRequest): BrowserOpenResponse {
        val current = ensurePage(null)
        var pending = true
        // Chrome reports the normalised URL, which may differ from the text the script passed.
        val target = request.url.toHttpUrlOrNull()?.newBuilder()?.fragment(null)?.build()
        val matches = java.util.function.Predicate<String> { it.toHttpUrlOrNull() == target }
        current.route(matches) { route ->
            if (pending) {
                pending = false
                val headers = route.request().headers() + ("content-type" to "application/x-www-form-urlencoded")
                route.resume(Route.ResumeOptions().setMethod("POST").setPostData(request.body).setHeaders(headers))
            } else {
                route.resume()
            }
        }
        return try {
            navigate(current, request.url, request.timeoutMs, request.settleMs, request.capture?.authenticated == true)
                .also { if (pending) throw SafeBrowserException("BROWSER_NAVIGATION", "form was not submitted") }
        } finally {
            current.unroute(matches)
        }
    }

    private fun navigate(
        current: Page,
        url: String,
        timeoutMs: Long,
        settleMs: Long,
        captureHtml: Boolean,
    ): BrowserOpenResponse = guard("BROWSER_NAVIGATION") {
        documents.reset()
        resources.reset()
        val timeout = bounded(timeoutMs)
        current.navigate(url, Page.NavigateOptions().setTimeout(timeout).setWaitUntil(WaitUntilState.LOAD))
        // A script redirect during the settle window starts the window again.
        do {
            val before = navigations
            if (settleMs > 0) current.waitForTimeout(minOf(settleMs.toDouble(), bounded(settleMs)))
            current.waitForLoadState(LoadState.LOAD, Page.WaitForLoadStateOptions().setTimeout(bounded(timeoutMs)))
        } while (before != navigations && remainingMs() > 0)

        val finalUrl = current.url()
        val parsed = finalUrl.toHttpUrlOrNull()
            ?: throw SafeBrowserException("BROWSER_NAVIGATION", "browser returned an invalid URL")
        val html = if (captureHtml) {
            current.evaluate("document.documentElement ? document.documentElement.outerHTML : ''") as String
        } else {
            null
        }
        if (html != null && html.toByteArray(Charsets.UTF_8).size > BrowserResponseValidator.MAX_RESPONSE_BODY_BYTES) {
            throw SafeBrowserException("RESPONSE_TOO_LARGE", "browser document exceeds size limit")
        }
        opened = true
        BrowserOpenResponse(
            url = finalUrl,
            origin = parsed.origin(),
            documentUrl = documents.resolve(finalUrl),
            documentUrls = documents.candidates(finalUrl),
            requestUrls = resources.snapshot(),
            body = html,
            bodyEncoding = html?.let { "text" },
        )
    }

    private fun xhr(json: String): String = guard("BROWSER_ERROR") {
        val current = page.takeIf { opened } ?: throw SafeBrowserException("BROWSER_NOT_READY", "browser session is not ready")
        val parsedRequest = BrowserRequestJsonParser.parseRequest(json, gson)
        val resolved = current.url().toHttpUrlOrNull()?.resolve(parsedRequest.url)
            ?: throw SafeBrowserException("INVALID_URL", "URL is invalid")
        val request = parsedRequest.copy(url = resolved.toString())
        val slot = "__moneylook_xhr_${UUID.randomUUID().toString().replace("-", "")}"
        val started = System.currentTimeMillis()
        try {
            current.evaluate(BrowserXhrScriptBuilder.start(request, slot, gson))
            while (true) {
                val state = JsonParser.parseString(current.evaluate(BrowserXhrScriptBuilder.poll(slot, gson)) as String)
                    .asJsonObject
                when (state.get("state").asString) {
                    "done" -> {
                        if (state.get("bodyBytes").asInt > BrowserResponseValidator.MAX_RESPONSE_BODY_BYTES) {
                            throw SafeBrowserException("RESPONSE_TOO_LARGE", "browser response exceeds size limit")
                        }
                        val metadata = read(current, slot, "metadata", state.get("metadataLength").asInt)
                        val body = read(current, slot, "body", state.get("bodyLength").asInt)
                        val response = parseBrowserXhrEnvelope(metadata, body, gson)
                        val id = captures.capture(
                            request.capture, "browser_xhr", request.method, response.url, response.status,
                            response.headers, response.body, response.bodyEncoding,
                            if (response.bodyEncoding == "base64") "exact_bytes" else "decoded_text",
                        )
                        return@guard gson.toJson(response.copy(sourceDocumentId = id))
                    }
                    "pending" -> {
                        if (System.currentTimeMillis() - started > request.timeoutMs || remainingMs() <= 0) {
                            throw SafeBrowserException("BROWSER_TIMEOUT", "browser request timed out")
                        }
                        current.waitForTimeout(50.0)
                    }
                    else -> throw SafeBrowserException("BROWSER_ERROR", "browser request state was lost")
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        } finally {
            runCatching { current.evaluate(BrowserXhrScriptBuilder.cleanup(slot, gson)) }
        }
    }

    private fun read(current: Page, slot: String, field: String, length: Int): String =
        if (length == 0) "" else current.evaluate(BrowserXhrScriptBuilder.readChunk(slot, field, 0, length, gson)) as String

    private fun ensurePage(userAgent: String?): Page = page ?: run {
        val major = browser.version().substringBefore('.')
        // Banks block the headless desktop identity; this matches what an Android phone sends.
        val agent = userAgent ?: "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/$major.0.0.0 Mobile Safari/537.36"
        val created = browser.newContext(
            Browser.NewContextOptions().setUserAgent(agent).setLocale("zh-TW").setViewportSize(412, 915)
                .setIsMobile(true).setHasTouch(true),
        )
        context = created
        created.newPage().also { fresh ->
            fresh.onRequest { request ->
                resources.record(request.url())
                if (request.isNavigationRequest && request.frame() == fresh.mainFrame()) {
                    navigations++
                    documents.onNavigationCandidate(request.url())
                }
            }
            fresh.onResponse { response ->
                val request = response.request()
                if (request.isNavigationRequest && response.frame() == fresh.mainFrame() && response.status() !in 300..399) {
                    documents.onPageStarted(response.url())
                }
            }
            fresh.onFrameNavigated { frame ->
                if (frame == fresh.mainFrame()) documents.onNavigationCandidate(frame.url())
            }
            page = fresh
        }
    }

    private fun bounded(timeoutMs: Long): Double = minOf(timeoutMs, maxOf(1L, remainingMs())).toDouble()

    private fun <T> guard(code: String, block: () -> T): T = try {
        block()
    } catch (e: SafeBrowserException) {
        throw e
    } catch (e: com.microsoft.playwright.TimeoutError) {
        throw SafeBrowserException("BROWSER_TIMEOUT", "browser navigation timed out", e)
    } catch (e: com.microsoft.playwright.PlaywrightException) {
        throw SafeBrowserException(code, "browser operation failed", e)
    }

    private fun HttpUrl.origin(): String {
        val displayHost = if (host.contains(':')) "[$host]" else host
        return "$scheme://$displayHost${if (port == HttpUrl.defaultPort(scheme)) "" else ":$port"}"
    }

    override fun close() {
        runCatching { context?.close() }
        context = null
        page = null
        opened = false
    }
}
