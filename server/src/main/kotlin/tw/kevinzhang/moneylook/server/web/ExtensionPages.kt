package tw.kevinzhang.moneylook.server.web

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
import kotlinx.html.hiddenInput
import kotlinx.html.id
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.ol
import kotlinx.html.p
import kotlinx.html.section
import kotlinx.html.span
import tw.kevinzhang.marketplace.data.ExtensionIndexEntry
import tw.kevinzhang.moneylook.server.ExtensionPreview
import tw.kevinzhang.moneylook.server.IndexRow

data class ExtensionRowView(val name: String, val version: String, val repo: String, val key: String)

data class RepoRowView(val url: String, val label: String)

private fun repoLabel(url: String) = url.removePrefix("https://github.com/")

fun HTML.extensionsPage(rows: List<ExtensionRowView>, repos: List<RepoRowView>) = page("擴充", back = "/settings") {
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
                        a(href = "/extensions/${item.key}/remove", classes = "button text") { +"移除" }
                    }
                }
            }
        }
    }
    section {
        h2("section-title") { +"來源" }
        div("card") {
            repos.forEach { repo ->
                linkRow("/extensions/browse?repo=${enc(repo.url)}", repo.label)
            }
            linkRow("/extensions/repos/new", "新增來源")
        }
    }
}

fun HTML.extensionBrowsePage(repo: RepoRowView, rows: List<IndexRow>) = page(repo.label, back = "/extensions") {
    if (rows.isEmpty()) emptyState("沒有可安裝的擴充")
    div("card") {
        rows.forEach { row ->
            val state = when {
                row.installedVersion == null -> "安裝"
                row.installedVersion < row.entry.version -> "更新"
                else -> "已安裝"
            }
            linkRow(
                href = "/extensions/review?repo=${enc(repo.url)}&path=${enc(row.entry.path)}",
                title = row.entry.name,
                detail = "版本 ${row.entry.versionName}",
                trailing = state,
            )
        }
    }
    form(action = "/extensions/repos/remove", method = FormMethod.post) {
        hiddenInput(name = "repo") { value = repo.url }
        button(type = ButtonType.submit, classes = "button outline wide") { +"移除來源" }
    }
}

fun HTML.extensionReviewPage(preview: ExtensionPreview) = page(preview.manifest.name, back = "/extensions/browse?repo=${enc(preview.repoUrl)}") {
    div("card") {
        fact("來源", repoLabel(preview.repoUrl))
        fact("版本", preview.installedVersion?.let { "v$it → v${preview.manifest.version}" } ?: "v${preview.manifest.version}")
        fact("commit", preview.revision, mono = true)
        fact("腳本 SHA-256", preview.sha256, mono = true)
        fact("腳本大小", "${(preview.sizeBytes + 1023) / 1024} KB")
    }
    section {
        h2("section-title") { +"會讀取" }
        div("card") {
            preview.manifest.credential.fields.forEach { field ->
                div("row") {
                    span("grow") { span("name") { +field.label } }
                    if (field.type == "password") span("chip") { +"密碼" }
                }
            }
        }
    }
    form(action = "/extensions/install", method = FormMethod.post, classes = "fields") {
        hiddenInput(name = "repo") { value = preview.repoUrl }
        hiddenInput(name = "path") { value = preview.path }
        hiddenInput(name = "revision") { value = preview.revision }
        hiddenInput(name = "sha256") { value = preview.sha256 }
        div("save-bar") {
            a(href = "/extensions/browse?repo=${enc(preview.repoUrl)}", classes = "button text") { +"取消" }
            button(type = ButtonType.submit, classes = "button primary") {
                +(if (preview.installedVersion == null) "確認安裝" else "確認更新")
            }
        }
    }
}

fun HTML.addRepoPage(error: String? = null, current: String = "") = page("新增來源", back = "/extensions") {
    form(action = "/extensions/repos/review", method = FormMethod.post, classes = "fields") {
        attributes["autocomplete"] = "off"
        label { htmlFor = "repo"; +"GitHub 網址" }
        input(type = InputType.url, name = "repo") {
            id = "repo"; value = current; required = true; placeholder = "https://github.com/owner/repo"
        }
        error?.let { p("field-error") { +it } }
        div("save-bar") {
            a(href = "/extensions", classes = "button text") { +"取消" }
            button(type = ButtonType.submit, classes = "button primary") { +"下一步" }
        }
    }
}

fun HTML.addRepoConfirmPage(url: String, entries: List<ExtensionIndexEntry>) = page("確認新增來源", back = "/extensions/repos/new") {
    div("card") {
        fact("來源", url, mono = true)
        fact("擴充", entries.joinToString("、") { it.name }.ifEmpty { "無" })
    }
    form(action = "/extensions/repos", method = FormMethod.post, classes = "fields") {
        hiddenInput(name = "repo") { value = url }
        div("save-bar") {
            a(href = "/extensions", classes = "button text") { +"取消" }
            button(type = ButtonType.submit, classes = "button primary") { +"確認新增" }
        }
    }
}

fun HTML.removeExtensionPage(row: ExtensionRowView) = page("移除 ${row.name}", back = "/extensions") {
    div("card") {
        fact("來源", row.repo, mono = true)
        fact("版本", row.version)
        fact("同時刪除", "此銀行已儲存的帳號密碼")
        fact("保留", "帳戶與交易明細")
    }
    form(action = "/extensions/${row.key}/remove", method = FormMethod.post, classes = "fields") {
        div("save-bar") {
            a(href = "/extensions", classes = "button text") { +"取消" }
            button(type = ButtonType.submit, classes = "button danger") { +"移除" }
        }
    }
}

fun HTML.extensionErrorPage(message: String, back: String) = page("無法完成", back = back) {
    p("field-error") { +message }
}

private fun FlowContent.fact(label: String, value: String, mono: Boolean = false) {
    div("row") {
        span("grow") {
            span("meta") { +label }
            span(if (mono) "name mono" else "name") { +value }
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
