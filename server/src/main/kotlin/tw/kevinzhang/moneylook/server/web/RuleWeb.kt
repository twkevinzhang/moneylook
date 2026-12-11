package tw.kevinzhang.moneylook.server.web

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.html.respondHtml
import io.ktor.server.request.receiveParameters
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.util.UUID
import kotlinx.coroutines.flow.first
import tw.kevinzhang.core.data.db.AutoCategoryRuleWithTags
import tw.kevinzhang.core.data.model.AutoCategoryRule
import tw.kevinzhang.core.data.model.AutoCategoryRuleAmountSign
import tw.kevinzhang.core.data.model.AutoCategoryRuleOrigin
import tw.kevinzhang.moneylook.server.ServerDatabase
import tw.kevinzhang.moneylook.server.classify.ClassificationService

private fun originLabel(origin: AutoCategoryRuleOrigin) = when (origin) {
    AutoCategoryRuleOrigin.USER_CONFIRMED -> "我的規則"
    AutoCategoryRuleOrigin.IMPORTED -> "匯入"
    AutoCategoryRuleOrigin.PRIVATE_LEARNED -> "自動學習"
    AutoCategoryRuleOrigin.PUBLIC_DEFAULT -> "公版"
    AutoCategoryRuleOrigin.LEGACY -> "原有"
}

private fun signText(sign: AutoCategoryRuleAmountSign) = when (sign) {
    AutoCategoryRuleAmountSign.ANY -> null
    AutoCategoryRuleAmountSign.POSITIVE -> "收入"
    AutoCategoryRuleAmountSign.NEGATIVE -> "支出"
}

private fun AutoCategoryRuleWithTags.conditionText(): String {
    val patterns = conditions.sortedBy { it.position }.map { it.pattern }
    val text = when {
        patterns.isNotEmpty() -> patterns.take(3).joinToString("、") + if (patterns.size > 3) " 等 ${patterns.size} 項" else ""
        !rule.descriptionContains.isNullOrBlank() -> "包含「${rule.descriptionContains}」"
        else -> "（無文字條件）"
    }
    return listOfNotNull(text, signText(rule.amountSign)).joinToString(" · ")
}

class RuleWeb(private val db: ServerDatabase, private val classification: ClassificationService) {
    fun install(application: Application) = application.routing {
        get("/rules") {
            val q = call.request.queryParameters["q"].orEmpty().trim()
            val bySource = call.request.queryParameters["group"] == "source"
            val onlyDisabled = call.request.queryParameters["disabled"] == "1"
            val categories = db.categoryDao().observeAll().first().associateBy { it.id }
            val rows = db.ruleDao().observeAll().first()
                .filter { (!onlyDisabled || !it.rule.enabled) }
                .map { it to (categories[it.rule.categoryId]?.name ?: "未指定分類") }
                .filter { (row, category) -> q.isEmpty() || "${row.rule.name} ${row.conditionText()} $category".contains(q, ignoreCase = true) }
                .map { (row, category) ->
                    RuleRowView(extensionKey(row.rule.id), row.rule.name, row.conditionText(), row.rule.enabled, if (bySource) originLabel(row.rule.origin) else category)
                }
                .sortedBy { it.group }
            call.respondHtml { rulesPage(RulesView(rows, q, bySource, onlyDisabled)) }
        }
        get("/rules/new") { val view = blank(); call.respondHtml { ruleFormPage(view) } }
        post("/rules") { save(null) }
        get("/rules/{key}") {
            val rule = find()
            if (rule == null) call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(back = "/rules") }
            else { val view = form(rule); call.respondHtml { ruleFormPage(view) } }
        }
        post("/rules/{key}") { save(find()?.rule?.id ?: return@post call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(back = "/rules") }) }
        post("/rules/{key}/enabled") {
            val rule = find()
            val on = call.receiveParameters().getAll("enabled").orEmpty().contains("1")
            if (rule != null) db.ruleDao().upsert(rule.rule.copy(enabled = on))
            call.seeOther("/rules")
        }
        post("/rules/{key}/delete") {
            call.parameters["key"]?.let(::extensionId)?.let { db.ruleDao().deleteById(it) }
            call.seeOther("/rules")
        }
        post("/rules/apply") {
            classification.applyAll()
            call.seeOther("/rules")
        }
        post("/rules/reset") {
            classification.reset()
            call.seeOther("/rules")
        }
    }

    private suspend fun RoutingContext.find(): AutoCategoryRuleWithTags? {
        val id = call.parameters["key"]?.let(::extensionId) ?: return null
        return db.ruleDao().observeAll().first().firstOrNull { it.rule.id == id }
    }

    private suspend fun choices() = db.categoryDao().observeAll().first().sortedBy { it.name }.map { it.id to "${it.emoji} ${it.name}" }
    private suspend fun tagChoices() = db.tagDao().observeAll().first().sortedBy { it.name }.map { ChoiceView(it.id, it.name) }

    private suspend fun blank() = RuleFormView(null, "", "", null, "any", null, choices(), tagChoices(), emptySet(), true)

    private suspend fun form(row: AutoCategoryRuleWithTags) = RuleFormView(
        key = extensionKey(row.rule.id),
        name = row.rule.name,
        contains = row.rule.descriptionContains.orEmpty(),
        structured = if (row.conditions.isNotEmpty()) row.conditionText() else null,
        sign = when (row.rule.amountSign) {
            AutoCategoryRuleAmountSign.ANY -> "any"
            AutoCategoryRuleAmountSign.POSITIVE -> "income"
            AutoCategoryRuleAmountSign.NEGATIVE -> "expense"
        },
        categoryId = row.rule.categoryId,
        categories = choices(),
        tags = tagChoices(),
        selectedTags = row.tags.mapTo(mutableSetOf()) { it.id },
        enabled = row.rule.enabled,
    )

    private suspend fun RoutingContext.save(id: String?) {
        val form = call.receiveParameters()
        val existing = id?.let { key -> db.ruleDao().observeAll().first().firstOrNull { it.rule.id == key } }
        val name = form["name"].orEmpty().trim()
        val contains = form["contains"].orEmpty().trim()
        val categoryId = form["category"]?.takeIf { it.isNotEmpty() }
        val tagIds = form.getAll("tag").orEmpty().toSet()
        val sign = when (form["sign"]) {
            "income" -> AutoCategoryRuleAmountSign.POSITIVE
            "expense" -> AutoCategoryRuleAmountSign.NEGATIVE
            else -> AutoCategoryRuleAmountSign.ANY
        }
        val structured = existing != null && existing.conditions.isNotEmpty()
        val validCategories = db.categoryDao().observeAll().first().mapTo(mutableSetOf()) { it.id }
        val validTags = db.tagDao().observeAll().first().mapTo(mutableSetOf()) { it.id }
        val error = when {
            name.isEmpty() -> "名稱不可空白"
            !structured && contains.isEmpty() -> "請輸入交易文字條件"
            categoryId != null && categoryId !in validCategories -> "找不到這個分類"
            !validTags.containsAll(tagIds) -> "找不到這個標籤"
            categoryId == null && tagIds.isEmpty() -> "請至少指定分類或標籤"
            else -> null
        }
        if (error != null) {
            val draft = (existing?.let { form(it) } ?: blank()).copy(
                name = name, contains = contains, sign = form["sign"] ?: "any", categoryId = categoryId,
                selectedTags = tagIds, enabled = form["enabled"] == "1", error = error,
            )
            return call.respondHtml(HttpStatusCode.UnprocessableEntity) { ruleFormPage(draft) }
        }
        val rule = (existing?.rule ?: AutoCategoryRule(id = UUID.randomUUID().toString(), name = name, origin = AutoCategoryRuleOrigin.USER_CONFIRMED)).copy(
            name = name,
            descriptionContains = if (structured) existing?.rule?.descriptionContains else contains,
            amountSign = sign,
            categoryId = categoryId,
            enabled = form["enabled"] == "1",
        )
        db.ruleDao().upsertWithDetails(rule, existing?.conditions.orEmpty(), tagIds)
        call.seeOther("/rules")
    }
}
