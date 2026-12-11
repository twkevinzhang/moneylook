package tw.kevinzhang.moneylook.server.web

import kotlinx.html.FlowContent
import kotlinx.html.HTML
import kotlinx.html.a
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.dd
import kotlinx.html.dl
import kotlinx.html.dt
import kotlinx.html.h2
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.summary

data class CardLine(val label: String, val detail: String?)

data class AccountLedgerView(
    val title: String,
    val balanceLabel: String,
    val balance: String,
    val liability: Boolean,
    val accountNumber: String?,
    val partial: Boolean,
    val cards: List<CardLine>,
    val months: List<Pair<String, List<TxnRowView>>>,
    val hasMore: Boolean,
    val moreHref: String,
    val extension: String,
    val sourceKey: String?,
    val lastSync: String,
)

fun HTML.accountLedgerPage(view: AccountLedgerView) = page(view.title, back = "/banks") {
    div("card pad stack") {
        p("meta") { +view.balanceLabel }
        span("figure" + if (view.liability) " unfavorable" else "") { +view.balance }
        view.accountNumber?.let { p("meta") { +"帳號 $it" } }
        if (view.partial) span("badge") { +"部分明細尚未同步完成" }
    }
    if (view.cards.isNotEmpty()) {
        div("card pad stack") {
            h2 { +"卡片" }
            view.cards.forEach { card ->
                div {
                    p { +card.label }
                    card.detail?.let { p("meta") { +it } }
                }
            }
        }
    }
    if (view.months.isEmpty()) emptyState("這個帳戶還沒有交易明細")
    view.months.forEach { (month, rows) ->
        section {
            h2("section-title") { +month }
            txnRows(rows)
        }
    }
    if (view.hasMore) a(href = view.moreHref, classes = "button outline wide") { +"載入更多" }
    details("fold") {
        summary { +"帳戶來源" }
        dl("facts") {
            dt { +"擴充" }; dd { +view.extension }
            view.sourceKey?.let { dt { +"來源鍵" }; dd("mono") { +it } }
            dt { +"最後同步" }; dd { +view.lastSync }
        }
    }
}
