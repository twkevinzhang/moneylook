package tw.kevinzhang.moneylook.server.web

import java.net.URLEncoder
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.id
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.textArea
import tw.kevinzhang.moneylook.ui.transactions.GlobalLedgerAmountTone

/** The query string of a ledger page; every link is derived from it so filters survive navigation. */
class LedgerParams(val raw: Map<String, String>) {
    operator fun get(key: String): String? = raw[key]?.takeIf { it.isNotEmpty() }

    fun with(vararg patch: Pair<String, String?>): LedgerParams {
        val next = raw.toMutableMap()
        patch.forEach { (key, value) -> if (value.isNullOrEmpty()) next.remove(key) else next[key] = value }
        if (patch.any { it.first != "page" }) next.remove("page")
        return LedgerParams(next)
    }

    fun query(): String = raw.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${enc(it.value)}" }

    fun href(path: String = "/transactions") = query().let { if (it.isEmpty()) path else "$path?$it" }
}

internal fun enc(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

data class TxnRowView(
    val key: String,
    val emoji: String,
    val title: String,
    val meta: String,
    val amount: String,
    val tone: GlobalLedgerAmountTone,
    val day: String,
    val returnTo: String,
)

data class CategoryRowView(val href: String, val emoji: String, val name: String, val count: Int, val amount: String, val percent: Int, val difference: String?)

data class ChoiceView(val id: String, val name: String)

data class FilterOptions(
    val extensions: List<ChoiceView>,
    val accounts: List<ChoiceView>,
    val categories: List<ChoiceView>,
    val tags: List<ChoiceView>,
)

data class LedgerView(
    val params: LedgerParams,
    val path: String,
    val title: String,
    val back: String?,
    val nav: Boolean,
    val periodLabel: String,
    val periodSubtitle: String,
    val previousHref: String?,
    val nextHref: String?,
    val incomeText: String,
    val expenseText: String,
    val netText: String,
    val direction: String,
    val tab: String,
    val showSummary: Boolean,
    val excluded: Int,
    val comparison: String?,
    val missingCurrencies: List<String>,
    val categories: List<CategoryRowView>,
    val rows: List<TxnRowView>,
    val hasMore: Boolean,
    val options: FilterOptions,
    val activeFilters: Int,
    val query: String,
    val categoryName: String? = null,
)

private fun FlowContent.popover(id: String, title: String, content: FlowContent.() -> Unit) {
    div("dialog sheet") {
        this.id = id
        attributes["popover"] = "auto"
        h2 { +title }
        content()
    }
}

private fun FlowContent.hiddenParams(params: LedgerParams, vararg skip: String) {
    params.raw.filterKeys { it !in skip }.forEach { (key, value) -> input(type = InputType.hidden, name = key) { this.value = value } }
}

private fun FlowContent.choiceSelect(name: String, label: String, current: String?, choices: List<ChoiceView>) {
    label { htmlFor = "f-$name"; +label }
    select {
        this.id = "f-$name"
        this.name = name
        option { value = ""; +"全部" }
        choices.forEach { choice -> option { value = choice.id; selected = choice.id == current; +choice.name } }
    }
}

fun HTML.ledgerPage(view: LedgerView) = page(
    view.title,
    back = view.back,
    nav = if (view.nav) NavKey.LEDGER else null,
    actions = {
        if (view.nav || view.back != null) {
            button(type = ButtonType.button, classes = "icon-button") {
                attributes["aria-label"] = "搜尋"
                attributes["popovertarget"] = "search-sheet"
                icon(Icon.SEARCH)
            }
            button(type = ButtonType.button, classes = "icon-button") {
                attributes["aria-label"] = if (view.activeFilters > 0) "篩選（${view.activeFilters} 項）" else "篩選"
                attributes["popovertarget"] = "filter-sheet"
                icon(Icon.FILTER)
                if (view.activeFilters > 0) span("badge") { +view.activeFilters.toString() }
            }
        }
    },
) {
    val params = view.params
    if (view.showSummary) {
        div("period") {
            if (view.previousHref != null) a(href = view.previousHref, classes = "icon-button") { attributes["aria-label"] = "上一期"; icon(Icon.BACK) }
            div("period-title") {
                h2 { a(href = params.with("month" to null, "from" to null, "to" to null).href(view.path)) { +view.periodLabel } }
                p("meta") { +view.periodSubtitle }
            }
            if (view.nextHref != null) a(href = view.nextHref, classes = "icon-button flip") { attributes["aria-label"] = "下一期"; icon(Icon.BACK) }
            else span("icon-button flip disabled") { icon(Icon.BACK) }
        }
        div("summary") {
            a(href = params.with("direction" to "income").href(view.path), classes = "tile" + if (view.direction == "income") " active" else "") {
                span("meta") { +"收入" }
                span("figure income") { +view.incomeText }
            }
            a(href = params.with("direction" to "expense").href(view.path), classes = "tile" + if (view.direction == "expense") " active" else "") {
                span("meta") { +"支出" }
                span("figure unfavorable") { +view.expenseText }
            }
        }
        div("net") {
            p { +"結餘 ${view.netText}" }
            view.comparison?.let { p("meta") { +it } }
            if (view.excluded > 0) a(href = params.href("/transactions/excluded"), classes = "meta") { +"不統計 ${view.excluded} 筆 ›" }
            if (view.missingCurrencies.isNotEmpty()) p("meta") { +"缺少匯率：${view.missingCurrencies.joinToString("、")}" }
        }
        div("tabs") {
            a(href = params.with("tab" to null).href(view.path), classes = if (view.tab == "category") "active" else null) { +"分類" }
            a(href = params.with("tab" to "details").href(view.path), classes = if (view.tab == "details") "active" else null) { +"明細" }
        }
    }
    view.categoryName?.let { p("section-title") { +it } }
    when {
        view.tab == "category" && view.showSummary ->
            if (view.categories.isEmpty()) emptyState("這個條件下沒有交易明細")
            else div("card") {
                view.categories.forEach { row ->
                    a(href = row.href, classes = "row") {
                        span("emoji") { +row.emoji }
                        span("grow") {
                            span("name") { +row.name; span("meta") { +"  ${row.count} 筆" } }
                            span("bar") { span("fill") { attributes["style"] = "width:${row.percent}%" } }
                        }
                        span("amount") {
                            span("value") { +row.amount }
                            row.difference?.let { span("meta") { +it } }
                        }
                    }
                }
            }
        view.rows.isEmpty() -> emptyState("這個條件下沒有交易明細")
        else -> {
            txnRows(view.rows)
            if (view.hasMore) {
                val next = ((params["page"]?.toIntOrNull() ?: 1) + 1).toString()
                a(href = params.with("page" to next).href(view.path), classes = "button outline wide") { +"載入更多" }
            }
        }
    }

    popover("search-sheet", "搜尋") {
        form(action = view.path, method = FormMethod.get, classes = "fields") {
            hiddenParams(params, "q", "page")
            input(type = InputType.search, name = "q") { value = view.query; attributes["aria-label"] = "搜尋"; autoFocus = true }
            div("save-bar") { button(type = ButtonType.submit, classes = "button primary") { +"搜尋" } }
        }
    }
    popover("filter-sheet", "篩選") {
        form(action = view.path, method = FormMethod.get, classes = "fields") {
            hiddenParams(params, "ext", "account", "category", "tag", "assignment", "min", "max", "page", "from", "to")
            choiceSelect("ext", "銀行", params["ext"], view.options.extensions)
            choiceSelect("account", "帳戶", params["account"], view.options.accounts)
            choiceSelect("category", "分類", params["category"], view.options.categories)
            choiceSelect("tag", "標籤", params["tag"], view.options.tags)
            label { htmlFor = "f-assignment"; +"分類狀態" }
            select {
                id = "f-assignment"; name = "assignment"
                listOf("" to "全部", "categorized" to "已分類", "uncategorized" to "尚未分類").forEach { (v, l) ->
                    option { value = v; selected = (params["assignment"] ?: "") == v; +l }
                }
            }
            div("pairs") {
                div { label { htmlFor = "f-min"; +"最低金額" }; input(type = InputType.number, name = "min") { id = "f-min"; value = params["min"].orEmpty(); attributes["min"] = "0" } }
                div { label { htmlFor = "f-max"; +"最高金額" }; input(type = InputType.number, name = "max") { id = "f-max"; value = params["max"].orEmpty(); attributes["min"] = "0" } }
            }
            div("pairs") {
                div { label { htmlFor = "f-from"; +"起日" }; input(type = InputType.date, name = "from") { id = "f-from"; value = params["from"].orEmpty() } }
                div { label { htmlFor = "f-to"; +"迄日" }; input(type = InputType.date, name = "to") { id = "f-to"; value = params["to"].orEmpty() } }
            }
            div("save-bar") {
                a(href = LedgerParams(params.raw.filterKeys { it in setOf("month", "tab", "direction", "q") }).href(view.path), classes = "button text") { +"清除" }
                button(type = ButtonType.submit, classes = "button primary") { +"套用" }
            }
        }
    }
}

data class TxnDetailView(
    val key: String,
    val title: String,
    val amount: String,
    val tone: GlobalLedgerAmountTone,
    val dateTime: String,
    val account: String,
    val cardLabel: String?,
    val memo: String,
    val status: String?,
    val categories: List<Pair<String, String>>,
    val selectedCategory: String?,
    val tags: List<ChoiceView>,
    val selectedTags: Set<String>,
    val note: String,
    val isManual: Boolean,
    val autoRule: String?,
    val returnTo: String,
    val error: String? = null,
)

fun HTML.transactionDetailPage(view: TxnDetailView) = page("交易明細", back = view.returnTo) {
    div("card pad stack") {
        h2 { +view.title }
        span("figure " + when (view.tone) {
            GlobalLedgerAmountTone.POSITIVE -> "income"
            GlobalLedgerAmountTone.NEGATIVE -> "unfavorable"
            GlobalLedgerAmountTone.MUTED -> "muted"
        }) { +view.amount }
        p("meta") { +view.dateTime }
        p("meta") { +(view.account + (view.cardLabel?.let { " · $it" } ?: "")) }
        if (view.memo.isNotBlank()) p("meta") { +view.memo }
        view.status?.let { p("meta") { +it } }
        view.autoRule?.let { p("meta") { +"自動分類：$it" } }
    }
    form(action = "/transactions/${view.key}", method = FormMethod.post, classes = "fields") {
        attributes["autocomplete"] = "off"
        input(type = InputType.hidden, name = "return") { value = view.returnTo }
        label { +"分類" }
        div("radio-row") {
            label { input(type = InputType.radio, name = "category") { value = ""; checked = view.selectedCategory == null }; +"尚未分類" }
            view.categories.forEach { (id, name) ->
                label { input(type = InputType.radio, name = "category") { value = id; checked = view.selectedCategory == id }; +name }
            }
        }
        view.error?.let { p("field-error") { +it } }
        if (view.tags.isNotEmpty()) {
            label { +"標籤" }
            div("radio-row") {
                view.tags.forEach { tag ->
                    label { input(type = InputType.checkBox, name = "tag") { value = tag.id; checked = tag.id in view.selectedTags }; +tag.name }
                }
            }
        }
        label { htmlFor = "note"; +"備註" }
        textArea { id = "note"; name = "note"; rows = "3"; +view.note }
        div("save-bar") {
            a(href = view.returnTo, classes = "button text") { +"取消" }
            button(type = ButtonType.submit, classes = "button primary") { +"儲存" }
        }
    }
    if (view.isManual) {
        form(action = "/transactions/${view.key}/resume", method = FormMethod.post) {
            input(type = InputType.hidden, name = "return") { value = view.returnTo }
            button(type = ButtonType.submit, classes = "button outline wide") { +"恢復自動分類" }
        }
    }
}

/** Transaction rows grouped under their day headings, as one card. */
internal fun FlowContent.txnRows(rows: List<TxnRowView>) {
    div("card") {
        var day = ""
        rows.forEach { row ->
            if (row.day != day) { day = row.day; p("day") { +day } }
            a(href = "/transactions/${row.key}?return=${enc(row.returnTo)}", classes = "row") {
                span("emoji") { +row.emoji }
                span("grow") {
                    span("name") { +row.title }
                    span("meta") { +row.meta }
                }
                span("value " + when (row.tone) {
                    GlobalLedgerAmountTone.POSITIVE -> "income"
                    GlobalLedgerAmountTone.NEGATIVE -> "unfavorable"
                    GlobalLedgerAmountTone.MUTED -> "muted"
                }) { +row.amount }
            }
        }
    }
}
