package tw.kevinzhang.moneylook.server.web

import kotlinx.html.ButtonType
import kotlinx.html.FormEncType
import kotlinx.html.FormMethod
import kotlinx.html.HTML
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.span
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.id
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.p
import kotlinx.html.ul
import tw.kevinzhang.moneylook.server.imports.ImportKind
import tw.kevinzhang.moneylook.server.imports.ImportPreview
import tw.kevinzhang.moneylook.server.imports.ImportState

data class ImportsView(val canImportTransactions: Boolean, val errorKind: ImportKind? = null, val error: String? = null)

fun HTML.importsPage(view: ImportsView) = page("資料匯入與匯出", back = "/settings") {
    ImportKind.entries.forEach { kind ->
        div("card panel") {
            h2 { +"${kind.title}.csv" }
            if (kind == ImportKind.TRANSACTIONS && !view.canImportTransactions) {
                a(href = "/imports/guide", classes = "button text") { +"搬移引導" }
                a(href = "/banks", classes = "button outline wide") { +"先同步銀行建立帳戶" }
            } else {
                form(action = "/imports/${kind.path}", method = FormMethod.post, encType = FormEncType.multipartFormData) {
                    attributes["hx-post"] = "/imports/${kind.path}"
                    attributes["hx-encoding"] = "multipart/form-data"
                    attributes["hx-trigger"] = "change"
                    attributes["hx-target"] = "#import-error-${kind.path}"
                    attributes["hx-swap"] = "outerHTML"
                    label("button outline wide") {
                        +"匯入"
                        input(type = InputType.file, name = "file") {
                            accept = ".csv,text/csv"
                            attributes["hidden"] = "hidden"
                        }
                    }
                }
            }
            form(action = "/exports/${kind.path}", method = FormMethod.post) {
                button(type = ButtonType.submit, classes = "button outline wide") { +"匯出" }
            }
            importError(kind, if (view.errorKind == kind) view.error else null)
        }
    }
}

/** Also the htmx swap target, so it exists even when empty. */
fun kotlinx.html.FlowContent.importError(kind: ImportKind, message: String?) {
    p("field-error") {
        id = "import-error-${kind.path}"
        if (message != null) +message
    }
}

fun HTML.importPreviewPage(preview: ImportPreview) = page("匯入預覽：${preview.kind.title}", back = "/imports") {
    val done = preview.state == ImportState.COMMITTED
    div("counts") {
        listOf("新增" to preview.newCount, "更新" to preview.updateCount, "略過" to preview.skipped.size, "錯誤" to preview.errorCount)
            .forEachIndexed { index, (label, count) ->
                div {
                    span("label") { +label }
                    span(if (index == 3 && count > 0) "value bad" else "value") { +count.toString() }
                }
            }
    }
    if (preview.errors.isNotEmpty()) {
        h2("section") { +"錯誤" }
        ul("rows") { preview.errors.forEach { li { p("field-error") { +it } } } }
    }
    if (preview.skipped.isNotEmpty()) {
        h2("section") { +"略過" }
        ul("rows") {
            preview.skipped.forEach { item ->
                li {
                    p { +item.title }
                    if (item.reason.isNotEmpty()) p("meta") { +item.reason }
                }
            }
        }
    }
    div("bottom-bar") {
        if (done) {
            a(href = "/imports", classes = "button primary wide") { +"完成" }
        } else {
            p {
                +when (preview.kind) {
                    ImportKind.CREDENTIALS -> "只儲存登入資料與排程，匯入的排程預設停用，不會立即登入或同步。"
                    ImportKind.TRANSACTIONS -> "依來源帳戶比對；同一筆交易會覆蓋，手動分類與備註以檔案為準。"
                    ImportKind.RULES -> "同編號的規則會覆蓋，系統預設規則不會被取代。"
                }
            }
            div("save-bar") {
                form(action = "/imports/${preview.id}/cancel", method = FormMethod.post) {
                    button(type = ButtonType.submit, classes = "button text") { +"取消" }
                }
                form(action = "/imports/${preview.id}/commit", method = FormMethod.post) {
                    button(type = ButtonType.submit, classes = "button primary") {
                        disabled = preview.errorCount > 0 || preview.importable == 0
                        +"確認匯入"
                    }
                }
            }
        }
    }
}
