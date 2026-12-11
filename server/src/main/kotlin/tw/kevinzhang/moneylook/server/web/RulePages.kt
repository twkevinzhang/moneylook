package tw.kevinzhang.moneylook.server.web

import kotlinx.html.ButtonType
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

data class RuleRowView(val key: String, val name: String, val condition: String, val enabled: Boolean, val group: String)

data class RulesView(
    val rows: List<RuleRowView>,
    val query: String,
    val bySource: Boolean,
    val onlyDisabled: Boolean,
)

private fun RulesView.href(query: String = this.query, bySource: Boolean = this.bySource, onlyDisabled: Boolean = this.onlyDisabled): String {
    val parts = listOfNotNull(
        query.takeIf { it.isNotBlank() }?.let { "q=${enc(it)}" },
        "group=source".takeIf { bySource },
        "disabled=1".takeIf { onlyDisabled },
    )
    return if (parts.isEmpty()) "/rules" else "/rules?" + parts.joinToString("&")
}

fun HTML.rulesPage(view: RulesView) = page("自動分類", back = "/settings", actions = {
    a(href = "/rules/new", classes = "button text") { +"新增" }
}) {
    form(action = "/rules", method = FormMethod.get, classes = "search") {
        if (view.bySource) input(type = InputType.hidden, name = "group") { value = "source" }
        if (view.onlyDisabled) input(type = InputType.hidden, name = "disabled") { value = "1" }
        input(type = InputType.search, name = "q") { value = view.query; placeholder = "搜尋名稱、條件或分類"; attributes["aria-label"] = "搜尋名稱、條件或分類" }
    }
    div("filter-row") {
        div("tabs grow") {
            a(href = view.href(bySource = false), classes = if (!view.bySource) "active" else null) { +"依分類" }
            a(href = view.href(bySource = true), classes = if (view.bySource) "active" else null) { +"依來源" }
        }
        a(href = view.href(onlyDisabled = !view.onlyDisabled), classes = "button outline" + if (view.onlyDisabled) " on" else "") { +"停用" }
    }
    if (view.rows.isEmpty()) {
        emptyState("找不到符合的規則")
    } else {
        view.rows.groupBy { it.group }.forEach { (group, rows) ->
            p("section-title") { +"$group（${rows.size}）" }
            div("card") {
                rows.forEach { row ->
                    div("row rule") {
                        a(href = "/rules/${row.key}", classes = "grow") {
                            span("name") { +row.name }
                            span("meta") { +row.condition }
                        }
                        form(action = "/rules/${row.key}/enabled", method = FormMethod.post) {
                            attributes["hx-post"] = "/rules/${row.key}/enabled"
                            attributes["hx-trigger"] = "change"
                            attributes["hx-swap"] = "none"
                            input(type = InputType.hidden, name = "enabled") { value = "0" }
                            input(type = InputType.checkBox, name = "enabled", classes = "switch") { value = "1"; checked = row.enabled; attributes["aria-label"] = "啟用${row.name}" }
                        }
                    }
                }
            }
        }
    }
    div("section-actions stack") {
        form(action = "/rules/apply", method = FormMethod.post) {
            button(type = ButtonType.submit, classes = "button outline wide") { +"重新分類" }
        }
        button(type = ButtonType.button, classes = "button outline wide") {
            attributes["popovertarget"] = "confirm-reset"
            +"重設並重新分類"
        }
    }
    div("dialog") {
        id = "confirm-reset"
        attributes["popover"] = "auto"
        h2 { +"重設並重新分類？" }
        p { +"會清除所有分類、標籤與自動分類規則並還原預設值，所有交易的分類（含手動指定）也會清空後重新分類。" }
        div("actions") {
            button(type = ButtonType.button, classes = "button text") {
                attributes["popovertarget"] = "confirm-reset"
                attributes["popovertargetaction"] = "hide"
                +"取消"
            }
            form(action = "/rules/reset", method = FormMethod.post) {
                button(type = ButtonType.submit, classes = "button danger") { +"重設" }
            }
        }
    }
}

data class RuleFormView(
    val key: String?,
    val name: String,
    val contains: String,
    val structured: String?,
    val sign: String,
    val categoryId: String?,
    val categories: List<Pair<String, String>>,
    val tags: List<ChoiceView>,
    val selectedTags: Set<String>,
    val enabled: Boolean,
    val error: String? = null,
)

fun HTML.ruleFormPage(view: RuleFormView) = page(if (view.key == null) "新增規則" else "編輯規則", back = "/rules") {
    form(action = if (view.key == null) "/rules" else "/rules/${view.key}", method = FormMethod.post, classes = "fields") {
        attributes["autocomplete"] = "off"
        label { htmlFor = "name"; +"名稱" }
        input(type = InputType.text, name = "name") { id = "name"; value = view.name; required = true }
        if (view.structured != null) {
            label { +"條件" }
            p("meta") { +view.structured }
        } else {
            label { htmlFor = "contains"; +"交易文字包含" }
            input(type = InputType.text, name = "contains") { id = "contains"; value = view.contains; required = true }
        }
        view.error?.let { p("field-error") { +it } }
        label { +"金額方向" }
        div("radio-row") {
            listOf("any" to "不限", "income" to "收入", "expense" to "支出").forEach { (v, l) ->
                label { input(type = InputType.radio, name = "sign") { value = v; checked = view.sign == v }; +l }
            }
        }
        label { htmlFor = "category"; +"分類" }
        select {
            id = "category"; name = "category"
            option { value = ""; selected = view.categoryId == null; +"不指定" }
            view.categories.forEach { (id, name) -> option { value = id; selected = id == view.categoryId; +name } }
        }
        if (view.tags.isNotEmpty()) {
            label { +"標籤" }
            div("radio-row") {
                view.tags.forEach { tag ->
                    label { input(type = InputType.checkBox, name = "tag") { value = tag.id; checked = tag.id in view.selectedTags }; +tag.name }
                }
            }
        }
        label("switch-row") {
            +"啟用"
            input(type = InputType.checkBox, name = "enabled", classes = "switch") { value = "1"; checked = view.enabled }
        }
        div("save-bar") {
            a(href = "/rules", classes = "button text") { +"取消" }
            button(type = ButtonType.submit, classes = "button primary") { +"儲存" }
        }
    }
    if (view.key != null) deleteDialog("刪除規則？", "已經套用過這條規則的交易維持原本的分類。", "/rules/${view.key}/delete")
}
