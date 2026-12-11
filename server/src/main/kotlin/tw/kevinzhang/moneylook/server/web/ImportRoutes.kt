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
import tw.kevinzhang.moneylook.server.imports.CredentialImports
import tw.kevinzhang.moneylook.server.imports.MAX_IMPORT_CHARS
import tw.kevinzhang.moneylook.server.imports.PrepareResult

private const val REJECTED = "不是 Moneylook 的帳號密碼 CSV，或檔案已損毀"
private const val TOO_LARGE = "檔案超過上限"

/** A CSV of at most [MAX_IMPORT_CHARS] characters is at most this many UTF-8 bytes. */
private const val MAX_IMPORT_BYTES = MAX_IMPORT_CHARS * 3 + 3

class ImportWeb(private val imports: CredentialImports) {
    fun install(application: Application) {
        application.routing {
            get("/imports") { call.respondHtml { importsPage() } }
            post("/imports/credentials") {
                val csv = call.readUpload()
                val result = when {
                    csv == null -> null
                    csv.length > MAX_IMPORT_CHARS -> null
                    else -> imports.prepare(csv)
                }
                val message = if (csv != null && csv.length > MAX_IMPORT_CHARS) TOO_LARGE else REJECTED
                when {
                    result is PrepareResult.Ready && call.isHtmx() -> {
                        call.response.header("HX-Redirect", "/imports/${result.id}")
                        call.respondText("", ContentType.Text.Html)
                    }
                    result is PrepareResult.Ready -> call.seeOther("/imports/${result.id}")
                    call.isHtmx() -> call.respondText(
                        createHTML().p("field-error") { attributes["id"] = "import-error"; +message },
                        ContentType.Text.Html,
                    )
                    else -> call.respondHtml(HttpStatusCode.UnprocessableEntity) { importsPage(message) }
                }
            }
            get("/imports/{id}") {
                val preview = call.parameters["id"]?.let(imports::preview)
                if (preview == null) {
                    call.respondHtml(HttpStatusCode.NotFound) { notFoundPage("預覽已過期", back = "/imports") }
                } else {
                    call.respondHtml { importPreviewPage(preview) }
                }
            }
            post("/imports/{id}/commit") {
                val id = call.parameters["id"].orEmpty()
                if (imports.commit(id)) {
                    call.seeOther("/imports/$id")
                } else {
                    call.respondHtml(HttpStatusCode.Conflict) { notFoundPage("預覽已過期", back = "/imports") }
                }
            }
            post("/imports/{id}/cancel") {
                call.parameters["id"]?.let(imports::cancel)
                call.seeOther("/imports")
            }
        }
    }

    /** The first uploaded file as text, or null when none came or it is over the size limit. */
    private suspend fun ApplicationCall.readUpload(): String? {
        var text: String? = null
        receiveMultipart().forEachPart { part ->
            try {
                if (part is PartData.FileItem && text == null) {
                    val bytes = part.provider().readRemaining(MAX_IMPORT_BYTES.toLong() + 1).readByteArray()
                    text = if (bytes.size > MAX_IMPORT_BYTES) "x".repeat(MAX_IMPORT_CHARS + 1) else bytes.decodeToString()
                }
            } finally {
                part.dispose()
            }
        }
        return text
    }

    private fun ApplicationCall.isHtmx() = request.header("HX-Request") == "true"

    private suspend fun ApplicationCall.seeOther(location: String) {
        response.header(HttpHeaders.Location, location)
        respondText("", status = HttpStatusCode.SeeOther)
    }
}
