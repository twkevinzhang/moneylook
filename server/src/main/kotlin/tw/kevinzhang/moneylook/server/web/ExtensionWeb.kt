package tw.kevinzhang.moneylook.server.web

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.html.respondHtml
import io.ktor.server.request.receiveParameters
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import tw.kevinzhang.core.data.model.AutoCategoryRuleOrigin
import tw.kevinzhang.core.data.model.InstalledExtension
import tw.kevinzhang.moneylook.server.ExtensionInstaller
import tw.kevinzhang.moneylook.server.ServerDatabase

/**
 * Installed extensions, the repositories they may come from, and the install flow. An extension
 * reads the full password, so a repository only becomes a source after an explicit confirmation,
 * and each install is bound to the commit and script digest the user was shown.
 */
class ExtensionWeb(private val db: ServerDatabase, private val installer: ExtensionInstaller) {
    fun install(application: Application) = application.routing {
        get("/extensions") {
            val dao = db.serverDao()
            val rows = dao.extensions().map(::rowOf)
            val repos = dao.repos().map { RepoRowView(it.url, repoLabel(it.url)) }
            call.respondHtml { extensionsPage(rows, repos) }
        }
        get("/extensions/browse") {
            val repo = call.request.queryParameters["repo"].orEmpty()
            guarded("/extensions") {
                val rows = installer.browse(repo)
                val canonical = installer.registered(repo)
                call.respondHtml { extensionBrowsePage(RepoRowView(canonical, repoLabel(canonical)), rows) }
            }
        }
        get("/extensions/review") {
            val repo = call.request.queryParameters["repo"].orEmpty()
            val path = call.request.queryParameters["path"].orEmpty()
            guarded("/extensions/browse?repo=${enc(repo)}") {
                val preview = installer.preview(repo, path)
                call.respondHtml { extensionReviewPage(preview) }
            }
        }
        post("/extensions/install") {
            val form = call.receiveParameters()
            val repo = form["repo"].orEmpty()
            guarded("/extensions/browse?repo=${enc(repo)}") {
                installer.install(repo, form["path"].orEmpty(), form["revision"].orEmpty(), form["sha256"].orEmpty())
                call.seeOther("/extensions")
            }
        }
        get("/extensions/repos/new") { call.respondHtml { addRepoPage() } }
        post("/extensions/repos/review") {
            val repo = call.receiveParameters()["repo"].orEmpty().trim()
            try {
                val (url, entries) = installer.inspect(repo)
                call.respondHtml { addRepoConfirmPage(url, entries) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                call.respondHtml(HttpStatusCode.BadRequest) { addRepoPage(failure(e), repo) }
            }
        }
        post("/extensions/repos") {
            val repo = call.receiveParameters()["repo"].orEmpty()
            guarded("/extensions/repos/new") {
                installer.addRepo(repo, System.currentTimeMillis())
                call.seeOther("/extensions")
            }
        }
        post("/extensions/repos/remove") {
            val repo = call.receiveParameters()["repo"].orEmpty()
            guarded("/extensions") {
                installer.removeRepo(repo)
                call.seeOther("/extensions")
            }
        }
        get("/extensions/{key}/remove") {
            val extension = call.parameters["key"]?.let(::extensionId)?.let { db.serverDao().extension(it) }
                ?: return@get call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(back = "/extensions") }
            call.respondHtml { removeExtensionPage(rowOf(extension)) }
        }
        post("/extensions/{key}/remove") {
            val id = call.parameters["key"]?.let(::extensionId)
                ?: return@post call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(back = "/extensions") }
            installer.remove(id)
            call.seeOther("/extensions")
        }
        get("/imports/guide") {
            val dao = db.serverDao()
            val extensions = dao.extensions().isNotEmpty()
            val credentials = dao.profiles().isNotEmpty()
            val accounts = dao.accounts().isNotEmpty()
            val transactions = accounts && db.transferDao().classificationCount() > 0
            val rules = db.ruleDao().observeAll().first().any { it.rule.origin == AutoCategoryRuleOrigin.IMPORTED }
            val steps = listOf(
                GuideStep("安裝擴充", "/extensions", extensions),
                GuideStep("匯入帳號密碼", "/imports", credentials),
                GuideStep("同步銀行", "/banks", accounts),
                GuideStep("匯入交易明細", "/imports", transactions),
                GuideStep("匯入分類規則", "/imports", rules),
            )
            call.respondHtml { importGuidePage(steps) }
        }
    }

    private fun rowOf(extension: InstalledExtension) = ExtensionRowView(
        extension.name, extension.version.toString(), repoLabel(extension.repoUrl), extensionKey(extension.id),
    )

    private fun repoLabel(url: String) = url.removePrefix("https://github.com/")

    private fun failure(e: Exception): String = when (e) {
        is IllegalArgumentException, is IllegalStateException, is IOException -> e.message?.take(200)
        else -> null
    } ?: "無法讀取這個來源"

    private suspend fun RoutingContext.guarded(back: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val status = if (e is IOException) HttpStatusCode.BadGateway else HttpStatusCode.BadRequest
            call.respondHtml(status) { extensionErrorPage(failure(e), back) }
        }
    }
}
