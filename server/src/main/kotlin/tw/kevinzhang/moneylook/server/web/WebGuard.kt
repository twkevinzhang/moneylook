package tw.kevinzhang.moneylook.server.web

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.response.header
import io.ktor.server.response.respondText

/**
 * There is no login (the tailnet is the boundary), so cross-site requests are stopped here: every
 * request must name an allowed Host, and anything that can change state must come from this site.
 */
class AllowedHosts(loopbackPort: Int, remoteHosts: Collection<String>) {
    private val loopback = setOf("127.0.0.1:$loopbackPort", "localhost:$loopbackPort")
    private val remote = remoteHosts.map(String::lowercase).toSet()

    /** The only Origin accepted for [host], or null when the host is not served. */
    fun origin(host: String): String? = when (val name = host.lowercase()) {
        in loopback -> "http://$name"
        in remote -> "https://$name"
        else -> null
    }
}

fun Application.installWebGuard(hosts: AllowedHosts) {
    intercept(ApplicationCallPipeline.Plugins) {
        val origin = call.request.header(HttpHeaders.Host)?.let(hosts::origin)
        val method = call.request.httpMethod
        val reads = method == HttpMethod.Get || method == HttpMethod.Head
        if (origin == null || (!reads && call.request.header(HttpHeaders.Origin)?.lowercase() != origin)) {
            call.respondText("Forbidden", ContentType.Text.Plain, HttpStatusCode.Forbidden)
            finish()
            return@intercept
        }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header("Referrer-Policy", "same-origin")
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header(
            "Content-Security-Policy",
            "default-src 'self'; style-src-attr 'unsafe-inline'; frame-ancestors 'none'; form-action 'self'; base-uri 'none'",
        )
    }
}
