package tw.kevinzhang.extension_runtime.browser

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class BrowserDocumentUrlTracker {
    private var startedUrl: String? = null
    private var committedUrl: String? = null
    private val navigationUrls = mutableListOf<String>()

    fun reset() {
        startedUrl = null
        committedUrl = null
        navigationUrls.clear()
    }

    fun onPageStarted(url: String) {
        validatedUrlOrNull(url)?.let {
            startedUrl = it
            record(it)
        }
    }

    fun onPageCommitVisible(url: String) {
        validatedUrlOrNull(url)?.let {
            committedUrl = it
            record(it)
        }
    }

    fun onNavigationCandidate(url: String) {
        validatedUrlOrNull(url)?.let(::record)
    }

    fun resolve(finalUrl: String): String =
        startedUrl ?: committedUrl ?: validatedUrlOrNull(finalUrl) ?: finalUrl

    fun candidates(finalUrl: String): List<String> {
        val final = validatedUrlOrNull(finalUrl)
        return if (final == null || navigationUrls.lastOrNull() == final) {
            navigationUrls.toList()
        } else {
            navigationUrls.toList() + final
        }
    }

    private fun record(url: String) {
        if (navigationUrls.lastOrNull() == url) return
        if (navigationUrls.size == MAX_CANDIDATES) navigationUrls.removeAt(0)
        navigationUrls += url
    }

    private fun validatedUrlOrNull(value: String): String? {
        val parsed = value.toHttpUrlOrNull() ?: return null
        return value.takeIf { parsed.scheme == "http" || parsed.scheme == "https" }
    }

    private companion object {
        const val MAX_CANDIDATES = 32
    }
}

class BrowserResourceUrlTracker {
    private val urls = mutableListOf<String>()

    @Synchronized
    fun reset() {
        urls.clear()
    }

    @Synchronized
    fun record(url: String) {
        val parsed = url.toHttpUrlOrNull() ?: return
        if (parsed.scheme != "http" && parsed.scheme != "https") return
        if (urls.lastOrNull() == url) return
        if (urls.size == MAX_CANDIDATES) urls.removeAt(0)
        urls += url
    }

    @Synchronized
    fun snapshot(): List<String> = urls.toList()

    private companion object {
        const val MAX_CANDIDATES = 256
    }
}
