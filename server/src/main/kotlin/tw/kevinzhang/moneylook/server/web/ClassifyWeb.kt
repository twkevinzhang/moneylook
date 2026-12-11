package tw.kevinzhang.moneylook.server.web

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.html.respondHtml
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.util.UUID
import kotlinx.coroutines.flow.first
import tw.kevinzhang.core.data.model.Category
import tw.kevinzhang.core.data.model.Tag
import tw.kevinzhang.moneylook.server.ServerDatabase

private val COLOR = Regex("^#[0-9a-fA-F]{6}$")

class ClassifyWeb(private val db: ServerDatabase) {
    fun install(application: Application) = application.routing {
        get("/settings") {
            val view = SettingsView(
                bankCount = db.serverDao().profiles().size,
                categoryCount = db.categoryDao().observeAll().first().size,
                tagCount = db.tagDao().observeAll().first().size,
                ruleCount = db.ruleDao().observeAll().first().size,
            )
            call.respondHtml { settingsPage(view) }
        }

        get("/categories") {
            val group = groupFrom(call.request.queryParameters["group"])
            val categories = db.categoryDao().getByReportingGroup(group).sortedBy { it.name }
            call.respondHtml { categoriesPage(group, categories) }
        }
        get("/categories/new") { call.respondHtml { categoryFormPage(null, groupFrom(call.request.queryParameters["group"]), null) } }
        post("/categories") { saveCategory(null) }
        get("/categories/{key}/edit") {
            val id = call.parameters["key"]?.let(::extensionId)
            val category = id?.let { db.categoryDao().getById(it) }
            if (category == null) call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(back = "/categories") }
            else call.respondHtml { categoryFormPage(category, groupFrom(call.request.queryParameters["group"] ?: category.reportingGroup.name), null) }
        }
        post("/categories/{key}") { saveCategory(call.parameters["key"]?.let(::extensionId)) }
        post("/categories/{key}/delete") {
            call.parameters["key"]?.let(::extensionId)?.let { db.categoryDao().deleteById(it) }
            call.respondRedirect("/categories")
        }

        get("/tags") {
            val tags = db.tagDao().observeAll().first().sortedBy { it.name }
            call.respondHtml { tagsPage(tags) }
        }
        get("/tags/new") { call.respondHtml { tagFormPage(null, null) } }
        post("/tags") { saveTag(null) }
        get("/tags/{key}/edit") {
            val id = call.parameters["key"]?.let(::extensionId)
            val tag = id?.let { db.tagDao().getById(it) }
            if (tag == null) call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(back = "/tags") } else call.respondHtml { tagFormPage(tag, null) }
        }
        post("/tags/{key}") { saveTag(call.parameters["key"]?.let(::extensionId)) }
        post("/tags/{key}/delete") {
            call.parameters["key"]?.let(::extensionId)?.let { db.tagDao().deleteById(it) }
            call.respondRedirect("/tags")
        }
    }

    private suspend fun io.ktor.server.routing.RoutingContext.saveCategory(id: String?) {
        val form = call.receiveParameters()
        val existing = id?.let { db.categoryDao().getById(it) }
        val group = groupFrom(form["group"])
        val name = form["name"].orEmpty().trim()
        val emoji = form["emoji"].orEmpty().trim()
        val color = form["color"].orEmpty().takeIf(COLOR::matches) ?: existing?.color ?: "#6650a4"
        val taken = db.categoryDao().observeAll().first().any { it.name.equals(name, ignoreCase = true) && it.id != existing?.id }
        val error = when {
            id != null && existing == null -> return call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(back = "/categories") }
            name.isEmpty() -> "名稱不可空白"
            emoji.isEmpty() -> "圖示不可空白"
            taken -> "已有同名分類"
            else -> null
        }
        if (error != null) return call.respondHtml(HttpStatusCode.UnprocessableEntity) { categoryFormPage(existing, group, error, Category(id = "", name = name.ifEmpty { "x" }, color = color, emoji = emoji.ifEmpty { Category.DEFAULT_EMOJI }, reportingGroup = group)) }
        db.categoryDao().upsert(Category(id = existing?.id ?: UUID.randomUUID().toString(), name = name, color = color, emoji = emoji, reportingGroup = group))
        call.respondRedirect("/categories?group=${groupParam(group)}")
    }

    private suspend fun io.ktor.server.routing.RoutingContext.saveTag(id: String?) {
        val form = call.receiveParameters()
        val existing = id?.let { db.tagDao().getById(it) }
        val name = form["name"].orEmpty().trim()
        val color = form["color"].orEmpty().takeIf(COLOR::matches) ?: existing?.color ?: "#6650a4"
        val taken = db.tagDao().observeAll().first().any { it.name.equals(name, ignoreCase = true) && it.id != existing?.id }
        val error = when {
            id != null && existing == null -> return call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(back = "/tags") }
            name.isEmpty() -> "名稱不可空白"
            taken -> "已有同名標籤"
            else -> null
        }
        if (error != null) return call.respondHtml(HttpStatusCode.UnprocessableEntity) { tagFormPage(existing, error, Tag(id = "", name = name.ifEmpty { "x" }, color = color)) }
        db.tagDao().upsert(Tag(id = existing?.id ?: UUID.randomUUID().toString(), name = name, color = color))
        call.respondRedirect("/tags")
    }
}
