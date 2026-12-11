package tw.kevinzhang.moneylook.server.web

import java.util.Base64
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.head
import kotlinx.html.id
import kotlinx.html.header
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.link
import kotlinx.html.main
import kotlinx.html.meta
import kotlinx.html.p
import kotlinx.html.script
import kotlinx.html.span
import kotlinx.html.title
import kotlinx.html.ul
import kotlinx.html.unsafe
import tw.kevinzhang.core.data.model.AssetKind
import tw.kevinzhang.moneylook.ui.home.AccountRowPresentation
import tw.kevinzhang.moneylook.ui.home.CredentialFieldDefinition

fun extensionKey(id: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(id.toByteArray())

fun extensionId(key: String): String? =
    runCatching { Base64.getUrlDecoder().decode(key).decodeToString() }.getOrNull()

data class AccountView(val key: String, val name: String, val detail: String?, val kind: AssetKind, val row: AccountRowPresentation, val synced: String)

data class BankView(
    val key: String,
    val name: String,
    /** Null until credentials are saved. */
    val summary: String?,
    val busy: String?,
    val problem: String?,
    val problemIsPartial: Boolean = false,
    val problemOpensCredentials: Boolean = false,
    val accounts: List<AccountView> = emptyList(),
)

data class BanksView(val notices: List<String>, val banks: List<BankView>, val polling: Boolean)

data class CredentialsView(
    val key: String,
    val name: String,
    val fields: List<CredentialFieldDefinition>,
    /** Non-secret values only; password fields are never sent back. */
    val values: Map<String, String>,
    val configured: Boolean,
    val cron: String,
    val timezone: String,
    val invalidField: String? = null,
)

internal fun HTML.page(heading: String, back: String?, actions: FlowContent.() -> Unit = {}, nav: NavKey? = null, content: FlowContent.() -> Unit) {
    attributes["lang"] = "zh-Hant"
    head {
        meta(charset = "utf-8")
        meta(name = "viewport", content = "width=device-width, initial-scale=1, viewport-fit=cover")
        // htmx would otherwise inject a style element, which the content security policy refuses.
        meta(name = "htmx-config", content = """{"includeIndicatorStyles":false}""")
        title(heading)
        link(rel = "stylesheet", href = "/static/app.css")
        script(src = "/static/htmx.min.js") { defer = true }
    }
    body {
        header("app-bar") {
            if (back != null) {
                a(href = back, classes = "icon-button") {
                    attributes["aria-label"] = "返回"
                    icon(Icon.BACK)
                }
            }
            h1 { +heading }
            actions()
        }
        main { content() }
        if (nav != null) bottomNav(nav)
    }
}

fun HTML.banksPage(view: BanksView) = page("銀行", back = "/", actions = {
    a(href = "/imports", classes = "button text") { +"匯入" }
    if (view.banks.any { it.summary != null }) syncForm("scope", "all", "全部同步")
}) { banksList(view) }

/** The part htmx replaces while syncs are running. */
fun FlowContent.banksList(view: BanksView) {
    div("banks") {
        id = "banks"
        if (view.polling) {
            attributes["hx-get"] = "/sync-jobs"
            attributes["hx-trigger"] = "every 2s"
            attributes["hx-swap"] = "outerHTML"
        }
        view.notices.forEach { notice -> p("notice") { +notice } }
        view.banks.forEach { bankCard(it) }
    }
}

private fun FlowContent.bankCard(bank: BankView) {
    div("card") {
        div("bank-head") {
            span("avatar") { +bank.name.take(1) }
            h2 { +bank.name }
            when {
                bank.busy != null -> span("busy") {
                    attributes["aria-live"] = "polite"
                    span("spinner") {}
                    +bank.busy
                }
                bank.summary != null -> syncForm("ext", bank.key, "同步${bank.name}")
            }
        }
        if (bank.summary == null) {
            div("bank-setup") {
                a(href = "/banks/${bank.key}/credentials", classes = "button outline wide") { +"設定登入資料" }
            }
            return@div
        }
        div("bank-login") {
            span("grow") { +bank.summary }
            a(href = "/banks/${bank.key}/sync-runs") { +"同步紀錄" }
            a(href = "/banks/${bank.key}/credentials") { +"登入資料" }
        }
        bank.problem?.let { problem ->
            val classes = if (bank.problemIsPartial) "problem partial" else "problem"
            if (bank.problemOpensCredentials) {
                a(href = "/banks/${bank.key}/credentials", classes = classes) { +problem }
            } else {
                p(classes) { +problem }
            }
        }
        ul {
            bank.accounts.forEach { account ->
                li {
                  a(href = "/accounts/${account.key}", classes = "account") {
                    icon(if (account.kind == AssetKind.CREDIT_CARD) Icon.CARD else Icon.WALLET)
                    span("grow") {
                        span("name") { +account.name }
                        account.detail?.let { span("meta") { +it } }
                    }
                    span("amount") {
                        span(if (account.row.isLiability) "value liability" else "value") { +account.row.primaryAmount }
                        span("meta") { +account.synced }
                    }
                  }
                }
            }
        }
    }
}

private fun FlowContent.syncForm(field: String, value: String, description: String) {
    form(action = "/sync-jobs", method = FormMethod.post) {
        attributes["hx-post"] = "/sync-jobs"
        attributes["hx-target"] = "#banks"
        attributes["hx-swap"] = "outerHTML"
        input(type = InputType.hidden, name = field) { this.value = value }
        button(type = ButtonType.submit, classes = "icon-button") {
            attributes["aria-label"] = description
            icon(Icon.REFRESH)
        }
    }
}

fun HTML.credentialsPage(view: CredentialsView) = page(view.name, back = "/banks") {
    p("warning") { +"登入資料會完整交給擴充腳本，擴充可向任意網址送出。" }
    form(action = "/banks/${view.key}/credentials", method = FormMethod.post, classes = "fields") {
        attributes["autocomplete"] = "off"
        view.fields.forEach { field ->
            val inputId = "f.${field.key}"
            label {
                htmlFor = inputId
                +(if (field.required) "${field.label}（必填）" else field.label)
            }
            input(type = if (field.isPassword) InputType.password else InputType.text, name = inputId) {
                id = inputId
                attributes["autocomplete"] = if (field.isPassword) "new-password" else "off"
                attributes["autocapitalize"] = "off"
                attributes["spellcheck"] = "false"
                if (field.isPassword) {
                    if (view.configured) placeholder = "留空保留原值"
                } else {
                    value = view.values[field.key].orEmpty()
                }
            }
            if (view.invalidField == field.key) p("field-error") { +"${field.label}不可空白" }
        }
        // The server has no scheduler yet, so the schedule is shown but cannot be switched on.
        label("switch-row") {
            +"啟用排程"
            input(type = InputType.checkBox, classes = "switch") { disabled = true }
        }
        label {
            htmlFor = "cron"
            +"Cron"
        }
        input(type = InputType.text, name = "cron") { id = "cron"; value = view.cron; disabled = true }
        label {
            htmlFor = "timezone"
            +"時區"
        }
        input(type = InputType.text, name = "timezone") { id = "timezone"; value = view.timezone; disabled = true }
        div("save-bar") {
            a(href = "/banks", classes = "button text") { +"取消" }
            button(type = ButtonType.submit, classes = "button primary") { +"儲存" }
        }
    }
    if (view.configured) {
        button(type = ButtonType.button, classes = "button outline wide") {
            attributes["popovertarget"] = "confirm-delete"
            +"刪除登入資料"
        }
        div("dialog") {
            id = "confirm-delete"
            attributes["popover"] = "auto"
            h2 { +"刪除登入資料？" }
            p { +"排程一併取消；帳戶與歷史交易保留。" }
            div("actions") {
                button(type = ButtonType.button, classes = "button text") {
                    attributes["popovertarget"] = "confirm-delete"
                    attributes["popovertargetaction"] = "hide"
                    +"取消"
                }
                form(action = "/banks/${view.key}/credentials/delete", method = FormMethod.post) {
                    button(type = ButtonType.submit, classes = "button danger") { +"刪除" }
                }
            }
        }
    }
}

fun HTML.notFoundPage(title: String = "找不到", back: String = "/banks") = page(title, back = back) {}

internal enum class Icon(val paths: String) {
    BACK("""<path d="m15 18-6-6 6-6"/>"""),
    REFRESH("""<path d="M3 12a9 9 0 0 1 9-9 9.75 9.75 0 0 1 6.74 2.74L21 8"/><path d="M21 3v5h-5"/><path d="M21 12a9 9 0 0 1-9 9 9.75 9.75 0 0 1-6.74-2.74L3 16"/><path d="M8 16H3v5"/>"""),
    WALLET("""<path d="M19 7V4a1 1 0 0 0-1-1H5a2 2 0 0 0 0 4h15a1 1 0 0 1 1 1v4h-3a2 2 0 0 0 0 4h3a1 1 0 0 0 1-1v-2a1 1 0 0 0-1-1"/><path d="M3 5v14a2 2 0 0 0 2 2h15a1 1 0 0 0 1-1v-4"/>"""),
    CARD("""<rect width="20" height="14" x="2" y="5" rx="2"/><path d="M2 10h20"/>"""),
    HOME("""<path d="M15 21v-8a1 1 0 0 0-1-1h-4a1 1 0 0 0-1 1v8"/><path d="M3 10a2 2 0 0 1 .709-1.528l7-5.999a2 2 0 0 1 2.582 0l7 5.999A2 2 0 0 1 21 10v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>"""),
    LEDGER("""<path d="M2 6h4"/><path d="M2 10h4"/><path d="M2 14h4"/><path d="M2 18h4"/><rect width="16" height="20" x="4" y="2" rx="2"/><path d="M9.5 8h5"/><path d="M9.5 12H16"/><path d="M9.5 16H14"/>"""),
    SETTINGS("""<path d="M9.671 4.136a2.34 2.34 0 0 1 4.659 0 2.34 2.34 0 0 0 3.319 1.915 2.34 2.34 0 0 1 2.33 4.033 2.34 2.34 0 0 0 0 3.831 2.34 2.34 0 0 1-2.33 4.033 2.34 2.34 0 0 0-3.319 1.915 2.34 2.34 0 0 1-4.659 0 2.34 2.34 0 0 0-3.32-1.915 2.34 2.34 0 0 1-2.33-4.033 2.34 2.34 0 0 0 0-3.831A2.34 2.34 0 0 1 6.35 6.051a2.34 2.34 0 0 0 3.319-1.915"/><circle cx="12" cy="12" r="3"/>"""),
    CHEVRON("""<path d="m9 18 6-6-6-6"/>"""),
    PLUS("""<path d="M5 12h14"/><path d="M12 5v14"/>"""),
    SEARCH("""<circle cx="11" cy="11" r="8"/><path d="m21 21-4.3-4.3"/>"""),
    FILTER("""<polygon points="22 3 2 3 10 12.46 10 19 14 21 14 12.46 22 3"/>"""),
}

internal fun FlowContent.icon(icon: Icon) {
    span("icon") {
        unsafe {
            +"""<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${icon.paths}</svg>"""
        }
    }
}
