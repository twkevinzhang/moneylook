package tw.kevinzhang.moneylook.server.web

import io.ktor.server.response.header
import io.ktor.server.response.respondText
import kotlinx.html.BODY
import kotlinx.html.FlowContent
import kotlinx.html.a
import kotlinx.html.div
import kotlinx.html.nav
import kotlinx.html.span

internal enum class NavKey(val href: String, val label: String, val icon: Icon) {
    HOME("/", "首頁", Icon.HOME),
    LEDGER("/transactions", "帳本", Icon.LEDGER),
    SETTINGS("/settings", "設定", Icon.SETTINGS),
}

internal fun BODY.bottomNav(active: NavKey) {
    nav("main-nav") {
        attributes["aria-label"] = "主要導覽"
        NavKey.entries.forEach { item ->
            a(href = item.href, classes = if (item == active) "active" else null) {
                if (item == active) attributes["aria-current"] = "page"
                span("pill") { icon(item.icon) }
                span("label") { +item.label }
            }
        }
    }
}

/** A tappable list row: title and optional detail on the left, trailing text and chevron on the right. */
internal fun FlowContent.linkRow(href: String, title: String, detail: String? = null, trailing: String? = null, lead: FlowContent.() -> Unit = {}) {
    a(href = href, classes = "row") {
        lead()
        span("grow") {
            span("name") { +title }
            detail?.let { span("meta") { +it } }
        }
        trailing?.let { span("meta") { +it } }
        icon(Icon.CHEVRON)
    }
}

internal fun FlowContent.emptyState(text: String) {
    div("empty") { +text }
}

/** A POST is answered with 303 so the browser follows with GET. */
internal suspend fun io.ktor.server.application.ApplicationCall.seeOther(location: String) {
    response.header(io.ktor.http.HttpHeaders.Location, location)
    respondText("", status = io.ktor.http.HttpStatusCode.SeeOther)
}
