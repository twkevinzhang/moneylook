package tw.kevinzhang.moneylook.server.web

import kotlinx.html.HTML
import kotlinx.html.a
import kotlinx.html.div
import kotlinx.html.h2
import kotlinx.html.li
import kotlinx.html.ol
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span

data class ExtensionRowView(val name: String, val version: String, val repo: String)

fun HTML.extensionsPage(rows: List<ExtensionRowView>) = page("擴充", back = "/settings") {
    if (rows.isEmpty()) emptyState("尚未安裝擴充")
    rows.groupBy { it.repo }.forEach { (repo, items) ->
        section {
            h2("section-title mono") { +repo }
            div("card") {
                items.forEach { item ->
                    div("row") {
                        span("avatar") { +item.name.take(1) }
                        span("grow") {
                            span("name") { +item.name }
                            span("meta") { +"版本 ${item.version}" }
                        }
                    }
                }
            }
        }
    }
}

data class GuideStep(val label: String, val href: String, val done: Boolean)

fun HTML.importGuidePage(steps: List<GuideStep>) = page("從 Android 匯入", back = "/imports") {
    val current = steps.indexOfFirst { !it.done }
    p("meta") { +"請安裝 Android 上所有已設登入資料的擴充，且來源相同。" }
    div("card") {
        ol("steps") {
            steps.forEachIndexed { index, step ->
                li {
                    a(href = step.href, classes = "row") {
                        if (index == current) attributes["aria-current"] = "step"
                        span("step-mark" + if (step.done) " done" else if (index == current) " now" else "") {
                            +(if (step.done) "✓" else (index + 1).toString())
                        }
                        span("grow") { span("name") { +step.label } }
                    }
                }
            }
        }
    }
    p("meta") { +"匯入帳號密碼不會產生帳戶，同步後才能匯入交易明細。" }
}
