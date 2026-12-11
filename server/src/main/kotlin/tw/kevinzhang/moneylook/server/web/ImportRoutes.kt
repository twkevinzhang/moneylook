package tw.kevinzhang.moneylook.server.web

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.html.respondHtml
import io.ktor.server.request.header
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readRemaining
import kotlinx.html.p
import kotlinx.html.stream.createHTML
import kotlinx.io.readByteArray
import java.nio.file.Files
import java.nio.file.Path
import tw.kevinzhang.moneylook.server.imports.CsvImports
import tw.kevinzhang.moneylook.server.imports.ImportKind
import tw.kevinzhang.moneylook.server.imports.PrepareResult
import tw.kevinzhang.moneylook.server.ServerDao

private const val TOO_LARGE = "檔案超過上限"

class ImportWeb(
    imports: List<CsvImports>,
    private val workDir: Path,
    private val canImportTransactions: suspend () -> Boolean = { true },
) {
    private val byPath = imports.associateBy { it.kind.path }
    private val all = imports

    fun install(application: Application) {
        application.routing {
            get("/imports") {
                val view = ImportsView(canImportTransactions())
                call.respondHtml { importsPage(view) }
            }
            post("/imports/{kind}") {
                val source = byPath[call.parameters["kind"]] ?: return@post call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(back = "/imports") }
                val upload = call.readUpload(source.maxBytes)
                var tooLarge = false
                val result = try {
                    when (upload) {
                        Upload.None -> null
                        Upload.TooLarge -> { tooLarge = true; null }
                        is Upload.File -> source.prepare(upload.path)
                    }
                } finally {
                    (upload as? Upload.File)?.let { Files.deleteIfExists(it.path) }
                }
                val canImport = canImportTransactions()
                val message = if (tooLarge) TOO_LARGE else "不是 Moneylook 的${source.kind.title} CSV，或檔案已損毀"
                when {
                    result is PrepareResult.Ready && call.isHtmx() -> {
                        call.response.header("HX-Redirect", "/imports/${result.id}")
                        call.respondText("", ContentType.Text.Html)
                    }
                    result is PrepareResult.Ready -> call.seeOther("/imports/${result.id}")
                    call.isHtmx() -> call.respondText(
                        createHTML().p("field-error") { attributes["id"] = "import-error-${source.kind.path}"; +message },
                        ContentType.Text.Html,
                    )
                    else -> call.respondHtml(HttpStatusCode.UnprocessableEntity) { importsPage(ImportsView(canImport, source.kind, message)) }
                }
            }
            get("/imports/{id}") {
                val preview = call.parameters["id"]?.let { id -> all.firstNotNullOfOrNull { it.preview(id) } }
                if (preview == null) {
                    call.respondHtml(HttpStatusCode.NotFound) { notFoundPage("預覽已過期", back = "/imports") }
                } else {
                    call.respondHtml { importPreviewPage(preview) }
                }
            }
            post("/imports/{id}/commit") {
                val id = call.parameters["id"].orEmpty()
                val source = all.firstOrNull { it.preview(id) != null }
                if (source != null && source.commit(id)) {
                    call.seeOther("/imports/$id")
                } else {
                    call.respondHtml(HttpStatusCode.Conflict) { notFoundPage("預覽已過期", back = "/imports") }
                }
            }
            post("/imports/{id}/cancel") {
                call.parameters["id"]?.let { id -> all.forEach { it.cancel(id) } }
                call.seeOther("/imports")
            }
        }
    }

    private sealed interface Upload {
        data object None : Upload
        data object TooLarge : Upload
        class File(val path: Path) : Upload
    }

    /** The first uploaded file, saved under the private work directory, bounded by [limit] bytes. */
    private suspend fun ApplicationCall.readUpload(limit: Long): Upload {
        var upload: Upload = Upload.None
        receiveMultipart().forEachPart { part ->
            try {
                if (part is PartData.FileItem && upload == Upload.None) {
                    val bytes = part.provider().readRemaining(limit + 1).readByteArray()
                    upload = if (bytes.size > limit) Upload.TooLarge else {
                        Files.createDirectories(workDir)
                        Upload.File(Files.createTempFile(workDir, "up-", ".csv").also { Files.write(it, bytes) })
                    }
                }
            } finally {
                part.dispose()
            }
        }
        return upload
    }

    private fun ApplicationCall.isHtmx() = request.header("HX-Request") == "true"

    private suspend fun ApplicationCall.seeOther(location: String) {
        response.header(HttpHeaders.Location, location)
        respondText("", status = HttpStatusCode.SeeOther)
    }
}
