package tw.kevinzhang.moneylook.server.web

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.html.respondHtml
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import tw.kevinzhang.core.data.model.IngestionRun
import tw.kevinzhang.core.data.model.IngestionStatus
import tw.kevinzhang.core.data.model.IngestionTrigger
import tw.kevinzhang.moneylook.server.SecretBox
import tw.kevinzhang.moneylook.server.ServerDatabase

private const val RUNS_PER_PAGE = 20
private val TAIPEI: ZoneId = ZoneId.of("Asia/Taipei")
private val STAMP = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm")

/** Diagnostic history of each bank's runs, newest first; response bodies are never shown. */
class RunWeb(private val db: ServerDatabase, private val box: SecretBox) {
    fun install(application: Application) = application.routing {
        get("/banks/{extKey}/sync-runs") {
            val extensionId = call.parameters["extKey"]?.let(::extensionId)
            if (extensionId == null || db.serverDao().extension(extensionId) == null) {
                return@get call.respondHtml(HttpStatusCode.NotFound) { notFoundPage() }
            }
            val total = db.serverDao().runCount(extensionId)
            val pages = maxOf(1, (total + RUNS_PER_PAGE - 1) / RUNS_PER_PAGE)
            val page = (call.request.queryParameters["page"]?.toIntOrNull() ?: 1).coerceIn(1, pages)
            val rows = db.serverDao().runs(extensionId, RUNS_PER_PAGE, (page - 1) * RUNS_PER_PAGE).map { run ->
                RunRowView(extensionKey(run.id), stamp(run), triggerLabel(run.trigger), resultLabel(run.status), tone(run.status), detail(run))
            }
            call.respondHtml { runListPage(RunListView(call.parameters["extKey"]!!, rows, page, pages)) }
        }
        get("/sync-runs/{key}") {
            val run = call.parameters["key"]?.let(::extensionId)?.let { db.serverDao().run(it) }
            if (run == null) return@get call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(back = "/banks") }
            val documents = db.serverDao().documents(run.id).map { doc ->
                "${doc.method} ${doc.statusCode ?: "-"} ${path(doc.url)}"
            }
            val view = RunDetailView(
                bankKey = extensionKey(run.extensionId),
                result = resultLabel(run.status) + if (run.status == IngestionStatus.FAILED) run.failureCode?.let { " · $it" }.orEmpty() else "",
                tone = tone(run.status),
                summary = "${stamp(run)} · ${triggerLabel(run.trigger)} · 版本 ${run.extensionVersion}" +
                    if (run.status == IngestionStatus.FAILED) "" else " · ${detail(run)}",
                failureMessage = run.failureMessage?.takeIf { it.isNotBlank() }?.let { readableFailure(box, it) },
                stack = run.failureStack?.takeIf { it.isNotBlank() }?.let { readableFailure(box, it) },
                diagnostic = run.failureDiagnosticJson?.takeIf { it.isNotBlank() }?.let { readableFailure(box, it) },
                documents = documents,
            )
            call.respondHtml { runDetailPage(view) }
        }
    }

    private fun stamp(run: IngestionRun) = Instant.ofEpochMilli(run.startedAt).atZone(TAIPEI).format(STAMP)

    private fun triggerLabel(trigger: IngestionTrigger) = when (trigger) {
        IngestionTrigger.USER_SYNC -> "手動同步"
        IngestionTrigger.SCHEDULED_SYNC -> "排程同步"
        IngestionTrigger.MANUAL_FILE -> "匯入檔案"
        IngestionTrigger.BACKFILL -> "補同步"
        IngestionTrigger.UNKNOWN -> "未知"
    }

    private fun resultLabel(status: IngestionStatus) = when (status) {
        IngestionStatus.SUCCESS -> "成功"
        IngestionStatus.PARTIAL -> "部分成功"
        IngestionStatus.FAILED -> "失敗"
    }

    private fun tone(status: IngestionStatus) = when (status) {
        IngestionStatus.SUCCESS -> RunTone.OK
        IngestionStatus.PARTIAL -> RunTone.PARTIAL
        IngestionStatus.FAILED -> RunTone.FAILED
    }

    private fun detail(run: IngestionRun) =
        if (run.status == IngestionStatus.FAILED) run.failureCode.orEmpty()
        else "${run.accountCount} 個帳戶 · ${run.transferCount} 筆交易"

    /** Query strings can carry session tokens, so only the path is kept. */
    private fun path(url: String) = runCatching { URI(url).path.takeUnless { it.isNullOrEmpty() } ?: "/" }.getOrDefault("/")
}

/** Earlier versions sealed failure text; those rows are opened here, anything else is shown as is. */
internal fun readableFailure(box: SecretBox, text: String): String =
    if (text.startsWith("v1:")) runCatching { box.open(text) }.getOrDefault(text) else text
