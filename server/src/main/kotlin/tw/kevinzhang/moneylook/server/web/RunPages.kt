package tw.kevinzhang.moneylook.server.web

import kotlinx.html.FlowContent
import kotlinx.html.HTML
import kotlinx.html.a
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.h2
import kotlinx.html.p
import kotlinx.html.pre
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.summary

enum class RunTone(val css: String) { OK(""), PARTIAL("partial-text"), FAILED("failed-text") }

data class RunRowView(val key: String, val at: String, val trigger: String, val result: String, val tone: RunTone, val detail: String)

data class RunListView(val bankKey: String, val rows: List<RunRowView>, val page: Int, val pages: Int)

fun HTML.runListPage(view: RunListView) = page("同步紀錄", back = "/banks") {
    if (view.rows.isEmpty()) {
        emptyState("尚無可顯示的同步診斷紀錄")
        return@page
    }
    div("card") {
        view.rows.forEach { row ->
            linkRow("/sync-runs/${row.key}", "${row.at} · ${row.trigger}", "${row.result}${if (row.detail.isEmpty()) "" else " · " + row.detail}") {}
        }
    }
    if (view.pages > 1) {
        div("pager") {
            val base = "/banks/${view.bankKey}/sync-runs"
            if (view.page > 1) a(href = "$base?page=${view.page - 1}", classes = "button outline") { +"上一頁" }
            else span("button outline disabled") { +"上一頁" }
            if (view.page < view.pages) a(href = "$base?page=${view.page + 1}", classes = "button outline") { +"下一頁" }
            else span("button outline disabled") { +"下一頁" }
        }
    }
}

data class RunDetailView(
    val bankKey: String,
    val result: String,
    val tone: RunTone,
    val summary: String,
    val failureMessage: String?,
    val stack: String?,
    val diagnostic: String?,
    val documents: List<String>,
)

fun HTML.runDetailPage(view: RunDetailView) = page("單次紀錄", back = "/banks/${view.bankKey}/sync-runs") {
    div("stack") {
        p("figure small ${view.tone.css}") { +view.result }
        p("meta") { +view.summary }
    }
    view.failureMessage?.let { labelled("錯誤訊息", it) }
    view.stack?.let { labelled("堆疊", it) }
    view.diagnostic?.let {
        details("fold") {
            summary { +"診斷" }
            pre("code") { +it }
        }
    }
    section {
        h2("section-title") { +"來源文件（${view.documents.size}）" }
        div("card") {
            view.documents.forEach { name -> div("row") { span("mono") { +name } } }
        }
    }
}

private fun FlowContent.labelled(label: String, text: String) {
    section {
        h2("section-title") { +label }
        pre("code") { +text }
    }
}
