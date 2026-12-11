package tw.kevinzhang.moneylook.server.web

import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.ButtonType
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.input
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.summary

data class CurrencyLine(val currency: String, val net: String)

data class MonthBar(val label: String, val amount: String, val percent: Int, val current: Boolean)

data class HomeView(
    val hasAccounts: Boolean,
    val netWorth: String,
    val assets: String,
    val liabilities: String,
    val assetShare: Int,
    val currencies: List<CurrencyLine>,
    val monthTitle: String,
    val monthRemaining: String,
    val expense: String,
    val income: String,
    val comparison: String?,
    val bars: List<MonthBar>,
    val averageText: String,
    val averagePercent: Int,
    val bankSummary: String,
    val bankFailed: Int,
    val missingCurrencies: List<String>,
)

fun HTML.homePage(view: HomeView) = page("Moneylook", back = null, nav = NavKey.HOME, actions = {
    if (view.hasAccounts) form(action = "/sync-jobs", method = FormMethod.post) {
        input(type = InputType.hidden, name = "scope") { value = "all" }
        button(type = ButtonType.submit, classes = "icon-button") {
            attributes["aria-label"] = "全部同步"
            icon(Icon.REFRESH)
        }
    }
}) {
    if (!view.hasAccounts) {
        div("empty stack") {
            p { +"尚未新增任何銀行" }
            a(href = "/banks", classes = "button primary") { +"設定銀行" }
            a(href = "/imports", classes = "button outline") { +"從 Android 匯入" }
        }
        return@page
    }
    section {
        attributes["aria-label"] = "淨值"
        details {
            summary("plain") {
                span("meta") { +"淨值" }
                span("big") { +view.netWorth }
            }
            view.currencies.forEach { line -> div("split") { span { +line.currency }; span { +line.net } } }
        }
        div("share") {
            span("share-a") { attributes["style"] = "width:${view.assetShare}%" }
            span("share-b") {}
        }
        div("split small") {
            span("income") { +"資產 ${view.assets}" }
            span("unfavorable") { +"負債 ${view.liabilities}" }
        }
        if (view.missingCurrencies.isNotEmpty()) p("meta") { +"未計入外幣：${view.missingCurrencies.joinToString("、")}" }
    }
    div("card pad stack") {
        div("split") { h2 { +view.monthTitle }; span("meta") { +view.monthRemaining } }
        div("pairs") {
            div { span("meta") { +"支出" }; span("figure unfavorable") { +view.expense } }
            div { span("meta") { +"收入" }; span("figure income") { +view.income } }
        }
        view.comparison?.let { p("meta") { +it } }
    }
    a(href = "/transactions", classes = "chart") {
        div("split") { h2 { +"近 6 個月支出" }; span("meta") { +view.averageText } }
        div("bars") {
            view.bars.forEach { bar -> span("bar-col" + if (bar.current) " now" else "") { attributes["style"] = "height:${bar.percent}%"; attributes["title"] = "${bar.label} ${bar.amount}" } }
            span("avg-line") { attributes["style"] = "bottom:${view.averagePercent}%" }
        }
        div("bar-labels") { view.bars.forEach { span { +it.label } } }
    }
    div("bank-line") {
        a(href = "/banks", classes = "row") {
            span("dot" + if (view.bankFailed > 0) " bad" else "") {}
            span("grow") { +view.bankSummary; if (view.bankFailed > 0) span("unfavorable") { +" · ${view.bankFailed} 家失敗" } }
            icon(Icon.CHEVRON)
        }
    }
}
