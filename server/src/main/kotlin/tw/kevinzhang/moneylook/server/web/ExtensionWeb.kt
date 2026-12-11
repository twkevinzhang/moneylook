package tw.kevinzhang.moneylook.server.web

import io.ktor.server.application.Application
import io.ktor.server.html.respondHtml
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.flow.first
import tw.kevinzhang.core.data.model.AutoCategoryRuleOrigin
import tw.kevinzhang.moneylook.server.ServerDatabase

/**
 * Lists what the server has installed. Extensions come from a local checkout and read the full
 * password, so installing code from a remote marketplace is deliberately not offered here.
 */
class ExtensionWeb(private val db: ServerDatabase) {
    fun install(application: Application) = application.routing {
        get("/extensions") {
            val rows = db.serverDao().extensions().map {
                ExtensionRowView(it.name, it.version.toString(), it.repoUrl.removePrefix("https://github.com/"))
            }
            call.respondHtml { extensionsPage(rows) }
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
}
