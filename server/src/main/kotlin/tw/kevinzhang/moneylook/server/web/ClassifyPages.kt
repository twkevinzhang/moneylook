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
import kotlinx.html.p
import kotlinx.html.span
import tw.kevinzhang.core.data.model.Category
import tw.kevinzhang.core.data.model.CategoryReportingGroup
import tw.kevinzhang.core.data.model.Tag

data class SettingsView(val bankCount: Int, val categoryCount: Int, val tagCount: Int, val ruleCount: Int)

fun HTML.settingsPage(view: SettingsView) = page("設定", back = null, nav = NavKey.SETTINGS) {
    div("card") {
        linkRow("/banks", "銀行", "${view.bankCount} 家")
        linkRow("/categories", "分類", "${view.categoryCount} 個")
        linkRow("/tags", "標籤", "${view.tagCount} 個")
        linkRow("/rules", "自動分類", "${view.ruleCount} 條規則")
        linkRow("/imports", "資料匯入與匯出")
        linkRow("/extensions", "擴充")
    }
}

internal fun groupLabel(group: CategoryReportingGroup) = when (group) {
    CategoryReportingGroup.EXPENSE -> "支出"
    CategoryReportingGroup.INCOME -> "收入"
    CategoryReportingGroup.EXCLUDED -> "不統計"
}

internal fun groupParam(group: CategoryReportingGroup) = group.name.lowercase()

internal fun groupFrom(value: String?): CategoryReportingGroup =
    CategoryReportingGroup.entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: CategoryReportingGroup.EXPENSE

fun HTML.categoriesPage(group: CategoryReportingGroup, categories: List<Category>) = page("分類", back = "/settings", actions = {
    a(href = "/categories/new?group=${groupParam(group)}", classes = "button text") { +"新增" }
}) {
    div("tabs") {
        CategoryReportingGroup.entries.forEach { entry ->
            a(href = "/categories?group=${groupParam(entry)}", classes = if (entry == group) "active" else null) { +groupLabel(entry) }
        }
    }
    if (categories.isEmpty()) emptyState("這個群組沒有分類")
    else div("card") {
        categories.forEach { category ->
            linkRow("/categories/${extensionKey(category.id)}/edit?group=${groupParam(group)}", category.name) {
                span("emoji") { +category.emoji }
            }
        }
    }
}

fun HTML.categoryFormPage(category: Category?, group: CategoryReportingGroup, error: String?, draft: Category? = category) =
    page(if (category == null) "新增分類" else "編輯分類", back = "/categories?group=${groupParam(group)}") {
        val action = if (category == null) "/categories" else "/categories/${extensionKey(category.id)}"
        form(action = action, method = FormMethod.post, classes = "fields") {
            attributes["autocomplete"] = "off"
            label { htmlFor = "name"; +"名稱" }
            input(type = InputType.text, name = "name") { id = "name"; value = draft?.name.orEmpty(); required = true }
            error?.let { p("field-error") { +it } }
            label { +"歸屬" }
            div("radio-row") {
                CategoryReportingGroup.entries.forEach { entry ->
                    label {
                        input(type = InputType.radio, name = "group") {
                            value = groupParam(entry)
                            checked = entry == (draft?.reportingGroup ?: group)
                        }
                        +groupLabel(entry)
                    }
                }
            }
            label { htmlFor = "emoji"; +"圖示" }
            input(type = InputType.text, name = "emoji") { id = "emoji"; value = draft?.emoji ?: Category.DEFAULT_EMOJI; required = true }
            label { htmlFor = "color"; +"顏色" }
            input(type = InputType.color, name = "color") { id = "color"; value = draft?.color ?: "#6650a4" }
            div("save-bar") {
                a(href = "/categories?group=${groupParam(group)}", classes = "button text") { +"取消" }
                button(type = ButtonType.submit, classes = "button primary") { +"儲存" }
            }
        }
        if (category != null) deleteDialog("刪除分類？", "已指定這個分類的交易會變成未分類；規則保留但失去分類。", "/categories/${extensionKey(category.id)}/delete")
    }

fun HTML.tagsPage(tags: List<Tag>) = page("標籤", back = "/settings", actions = {
    a(href = "/tags/new", classes = "button text") { +"新增" }
}) {
    if (tags.isEmpty()) emptyState("還沒有標籤")
    else div("card") {
        tags.forEach { tag ->
            linkRow("/tags/${extensionKey(tag.id)}/edit", tag.name) {
                span("swatch") { attributes["style"] = "background:${tag.color}" }
            }
        }
    }
}

fun HTML.tagFormPage(tag: Tag?, error: String?, draft: Tag? = tag) = page(if (tag == null) "新增標籤" else "編輯標籤", back = "/tags") {
    form(action = if (tag == null) "/tags" else "/tags/${extensionKey(tag.id)}", method = FormMethod.post, classes = "fields") {
        attributes["autocomplete"] = "off"
        label { htmlFor = "name"; +"名稱" }
        input(type = InputType.text, name = "name") { id = "name"; value = draft?.name.orEmpty(); required = true }
        error?.let { p("field-error") { +it } }
        label { htmlFor = "color"; +"顏色" }
        input(type = InputType.color, name = "color") { id = "color"; value = draft?.color ?: "#6650a4" }
        div("save-bar") {
            a(href = "/tags", classes = "button text") { +"取消" }
            button(type = ButtonType.submit, classes = "button primary") { +"儲存" }
        }
    }
    if (tag != null) deleteDialog("刪除標籤？", "已套用這個標籤的交易會移除它。", "/tags/${extensionKey(tag.id)}/delete")
}

internal fun kotlinx.html.FlowContent.deleteDialog(title: String, body: String, action: String) {
    button(type = ButtonType.button, classes = "button outline wide") {
        attributes["popovertarget"] = "confirm-delete"
        +"刪除"
    }
    div("dialog") {
        id = "confirm-delete"
        attributes["popover"] = "auto"
        h2 { +title }
        p { +body }
        div("actions") {
            button(type = ButtonType.button, classes = "button text") {
                attributes["popovertarget"] = "confirm-delete"
                attributes["popovertargetaction"] = "hide"
                +"取消"
            }
            form(action = action, method = FormMethod.post) {
                button(type = ButtonType.submit, classes = "button danger") { +"刪除" }
            }
        }
    }
}
