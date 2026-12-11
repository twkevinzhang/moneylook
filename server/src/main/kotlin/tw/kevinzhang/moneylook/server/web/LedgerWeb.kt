package tw.kevinzhang.moneylook.server.web

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.html.respondHtml
import io.ktor.server.request.receiveParameters
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.time.LocalDate
import java.time.Instant
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import tw.kevinzhang.core.data.model.AssetKind
import tw.kevinzhang.moneylook.ui.home.accountRowPresentation
import java.time.ZoneId
import kotlin.math.abs
import kotlinx.coroutines.flow.first
import tw.kevinzhang.core.data.model.AssignmentSource
import tw.kevinzhang.core.data.model.CategoryReportingGroup
import tw.kevinzhang.core.data.model.TransferAnnotation
import tw.kevinzhang.moneylook.server.ServerDatabase
import tw.kevinzhang.moneylook.ui.home.formatCurrencyAmount
import tw.kevinzhang.moneylook.ui.transactions.GlobalCategoryAssignment
import tw.kevinzhang.moneylook.ui.transactions.GlobalDateRange
import tw.kevinzhang.moneylook.ui.transactions.GlobalLedgerAmountTone
import tw.kevinzhang.moneylook.ui.transactions.GlobalLedgerDirection
import tw.kevinzhang.moneylook.ui.transactions.GlobalLedgerFilter
import tw.kevinzhang.moneylook.ui.transactions.GlobalLedgerItem
import tw.kevinzhang.moneylook.ui.transactions.baselineHistoryRange
import tw.kevinzhang.moneylook.ui.transactions.comparisonBasis
import tw.kevinzhang.moneylook.ui.transactions.comparisonText
import tw.kevinzhang.moneylook.ui.transactions.customGlobalDateRange
import tw.kevinzhang.moneylook.ui.transactions.excludedGlobalLedgerItems
import tw.kevinzhang.moneylook.ui.transactions.filterCategoryTransactions
import tw.kevinzhang.moneylook.ui.transactions.filterGlobalLedger
import tw.kevinzhang.moneylook.ui.transactions.globalCategorySummaries
import tw.kevinzhang.moneylook.ui.transactions.globalLedgerAmountTone
import tw.kevinzhang.moneylook.ui.transactions.globalLedgerDirection
import tw.kevinzhang.moneylook.ui.transactions.globalLedgerSummary
import tw.kevinzhang.moneylook.ui.transactions.ledgerComparison
import tw.kevinzhang.moneylook.ui.transactions.missingExchangeCurrencies
import tw.kevinzhang.moneylook.ui.transactions.monthSubtitle
import tw.kevinzhang.moneylook.ui.transactions.moveGlobalMonth
import tw.kevinzhang.moneylook.ui.transactions.reportingAmountTwd
import tw.kevinzhang.moneylook.ui.transactions.toGlobalLedgerItem

private const val PAGE_SIZE = 50
private val TAIPEI: ZoneId = ZoneId.of("Asia/Taipei")
private val KEYS = setOf("month", "from", "to", "tab", "direction", "q", "ext", "account", "category", "tag", "assignment", "min", "max", "page")

internal fun safeReturn(value: String?, fallback: String = "/transactions"): String =
    value?.takeIf { it.startsWith("/") && !it.startsWith("//") && !it.contains('\\') } ?: fallback

class LedgerWeb(private val db: ServerDatabase, private val today: () -> LocalDate = { LocalDate.now(TAIPEI) }) {
    fun install(application: Application) = application.routing {
        get("/transactions") { respond("/transactions", "帳本", back = null, nav = true) }
        get("/transactions/by-category") { respond("/transactions/by-category", "分類明細", back = "/transactions", nav = false) }
        get("/transactions/excluded") { respond("/transactions/excluded", "不統計明細", back = "/transactions", nav = false) }
        get("/transactions/{key}") {
            val id = call.parameters["key"]?.let(::extensionId)
            val back = safeReturn(call.request.queryParameters["return"])
            val view = id?.let { detail(it, back, null, null) }
            if (view == null) call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(back = back) }
            else call.respondHtml { transactionDetailPage(view) }
        }
        get("/accounts/{key}") { accountLedger() }
        post("/transactions/{key}") { save(resume = false) }
        post("/transactions/{key}/resume") { save(resume = true) }
    }

    private suspend fun RoutingContext.accountLedger() {
        val id = call.parameters["key"]?.let(::extensionId)
        val account = id?.let { key -> db.serverDao().accounts().firstOrNull { it.id == key } }
        if (account == null) return call.respondHtml(HttpStatusCode.NotFound) { notFoundPage() }
        val page = call.request.queryParameters["page"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val all = db.annotationDao().observeGlobalBetween("0000", "9999").first()
            .map { it.toGlobalLedgerItem(emptyMap()) }
            .filter { it.accountId == account.id }
        val shown = all.take(page * PAGE_SIZE)
        val returnTo = "/accounts/${extensionKey(account.id)}"
        val isCard = account.kind == AssetKind.CREDIT_CARD
        val row = accountRowPresentation(account.kind, account.balance, account.currency, account.availableCredit, account.accountNo)
        val cards = db.serverDao().cards(account.id).map { card ->
            CardLine(
                label = listOfNotNull(card.network?.uppercase(), card.lastFour?.let { "•••• $it" } ?: card.displayName).joinToString(" "),
                detail = card.availableCredit?.let { "可用額度 ${formatCurrencyAmount(it, account.currency)}" },
            )
        }
        val extension = db.serverDao().extension(account.extensionId)
        val months = shown.groupBy { it.transactionDateTime.take(7) }.map { (month, items) ->
            val label = runCatching { YearMonth.parse(month) }.getOrNull()?.let { "${it.year} 年 ${it.monthValue} 月" } ?: month
            label to items.map { rowOf(it, returnTo) }
        }
        val view = AccountLedgerView(
            title = "${account.extensionName} ${account.accountName}",
            balanceLabel = if (isCard) "應繳金額" else "餘額",
            balance = row.primaryAmount,
            liability = row.isLiability,
            accountNumber = if (isCard) null else row.accountNumberText,
            partial = account.transferSyncComplete == false,
            cards = cards,
            months = months,
            hasMore = all.size > shown.size,
            moreHref = "$returnTo?page=${page + 1}",
            extension = extension?.let { "${it.name} v${it.version}" } ?: account.extensionName,
            sourceKey = account.sourceAccountKey,
            lastSync = Instant.ofEpochMilli(account.lastSyncAt).atZone(TAIPEI).format(DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm")),
        )
        call.respondHtml { accountLedgerPage(view) }
    }

    private fun params(raw: io.ktor.http.Parameters) = LedgerParams(KEYS.mapNotNull { key -> raw[key]?.takeIf { it.isNotBlank() }?.let { key to it } }.toMap())

    private fun range(params: LedgerParams): GlobalDateRange {
        val now = today()
        val from = params["from"]?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val to = params["to"]?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        customGlobalDateRange(from, to, now)?.let { return it }
        val month = params["month"]?.let { runCatching { YearMonth.parse(it) }.getOrNull() }
        return if (month != null && month >= YearMonth.of(1970, 1) && month <= YearMonth.from(now)) GlobalDateRange.month(month)
        else GlobalDateRange.thisMonth(now)
    }

    private suspend fun items(range: GlobalDateRange): List<GlobalLedgerItem> =
        db.annotationDao().observeGlobalBetween(range.startKey, range.endExclusiveKey).first().map { it.toGlobalLedgerItem(emptyMap()) }

    private fun filter(params: LedgerParams, direction: GlobalLedgerDirection?) = GlobalLedgerFilter(
        query = params["q"].orEmpty(),
        extensionId = params["ext"],
        accountId = params["account"],
        categoryId = params["category"]?.takeIf { it != "none" },
        tagId = params["tag"],
        direction = direction,
        assignment = when (params["assignment"]) {
            "categorized" -> GlobalCategoryAssignment.CATEGORIZED
            "uncategorized" -> GlobalCategoryAssignment.UNCATEGORIZED
            else -> GlobalCategoryAssignment.ALL
        },
        minimumAmount = params["min"].orEmpty(),
        maximumAmount = params["max"].orEmpty(),
    )

    private suspend fun RoutingContext.respond(path: String, title: String, back: String?, nav: Boolean) {
        val params = params(call.request.queryParameters)
        val range = range(params)
        val now = today()
        val all = items(range)
        val direction = if (params["direction"] == "income") GlobalLedgerDirection.INCOME else GlobalLedgerDirection.EXPENSE
        val shared = filter(params, null)
        val scoped = filterGlobalLedger(all, shared)
        val summary = globalLedgerSummary(scoped)
        val isMonth = !range.isCustom
        val basis = if (isMonth) comparisonBasis(range, now) else null
        val history = if (basis != null) items(baselineHistoryRange(basis)) else emptyList()
        val compared = ledgerComparison(all, history, shared, basis, direction)
        val tab = if (params["tab"] == "details") "details" else "category"
        val categoryParam = params["category"]
        val byCategory = path == "/transactions/by-category"
        val excludedPage = path == "/transactions/excluded"

        val detailItems = when {
            excludedPage -> excludedGlobalLedgerItems(all, shared)
            byCategory -> filterCategoryTransactions(all, shared.copy(categoryId = null, direction = direction), categoryParam?.takeIf { it != "none" })
            else -> filterGlobalLedger(all, filter(params, direction))
        }
        val page = params["page"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val returnTo = params.href(path)
        val shown = detailItems.take(page * PAGE_SIZE)
        val summaries = globalCategorySummaries(scoped, direction)
        val categoryRows = summaries.map { row ->
            val difference = compared.categoryDifferences[row.id]?.takeIf { abs(it) >= 0.5 }
            CategoryRowView(
                href = params.href("/transactions/by-category").let { base ->
                    LedgerParams(params.raw + ("category" to (row.id ?: "none")) + ("direction" to if (direction == GlobalLedgerDirection.INCOME) "income" else "expense"))
                        .href("/transactions/by-category")
                },
                emoji = row.emoji,
                name = row.name,
                count = row.transactionCount,
                amount = formatCurrencyAmount(row.amount, "TWD"),
                percent = (row.percentage * 100).toInt().coerceIn(0, 100),
                difference = difference?.let { (if (direction == GlobalLedgerDirection.INCOME) (if (it > 0) "多收 " else "少收 ") else (if (it > 0) "多花 " else "少花 ")) + formatCurrencyAmount(abs(it), "TWD") },
            )
        }
        val shiftBack = moveGlobalMonth(range, -1, now)
        val shiftForward = moveGlobalMonth(range, 1, now)
        val options = FilterOptions(
            extensions = db.serverDao().extensions().map { ChoiceView(it.id, it.name) },
            accounts = db.serverDao().accounts().map { ChoiceView(it.id, it.accountName) },
            categories = db.categoryDao().observeAll().first().sortedBy { it.name }.map { ChoiceView(it.id, it.name) },
            tags = db.tagDao().observeAll().first().sortedBy { it.name }.map { ChoiceView(it.id, it.name) },
        )
        val categoryName = if (byCategory) detailItems.firstOrNull()?.categoryName ?: if (categoryParam == "none") "尚未分類" else null else null
        val view = LedgerView(
            params = params,
            path = path,
            title = title,
            back = back,
            nav = nav,
            periodLabel = range.label(),
            periodSubtitle = monthSubtitle(range, now),
            previousHref = if (isMonth && shiftBack != range) params.with("month" to YearMonth.from(shiftBack.startInclusive).toString(), "from" to null, "to" to null).href(path) else null,
            nextHref = if (isMonth && shiftForward != range) params.with("month" to YearMonth.from(shiftForward.startInclusive).toString(), "from" to null, "to" to null).href(path) else null,
            incomeText = formatCurrencyAmount(summary.income, "TWD"),
            expenseText = formatCurrencyAmount(summary.expense, "TWD"),
            netText = formatCurrencyAmount(summary.net, "TWD"),
            direction = if (direction == GlobalLedgerDirection.INCOME) "income" else "expense",
            tab = if (byCategory || excludedPage) "details" else tab,
            showSummary = path == "/transactions",
            excluded = summary.excludedCount,
            comparison = compared.comparison?.let(::comparisonText),
            missingCurrencies = missingExchangeCurrencies(scoped),
            categories = categoryRows,
            rows = shown.map { rowOf(it, returnTo) },
            hasMore = detailItems.size > shown.size,
            options = options,
            activeFilters = listOf("ext", "account", "category", "tag", "assignment", "min", "max").count { params[it] != null },
            query = params["q"].orEmpty(),
            categoryName = categoryName,
        )
        call.respondHtml { ledgerPage(view) }
    }

    private fun rowOf(item: GlobalLedgerItem, returnTo: String): TxnRowView {
        val time = item.transactionDateTime.drop(11).take(5)
        val title = item.description.ifBlank { item.memo.ifBlank { "（無說明）" } }
        val sign = if (item.amount > 0) "+" else if (item.amount < 0) "−" else ""
        return TxnRowView(
            key = extensionKey(item.transferId),
            emoji = item.categoryEmoji ?: "❔",
            title = title,
            meta = listOfNotNull(item.categoryName ?: "尚未分類", item.cardDisplayLabel ?: item.accountName, time.takeIf { it.isNotBlank() }).joinToString(" · "),
            amount = sign + formatCurrencyAmount(abs(item.amount), item.currency),
            tone = globalLedgerAmountTone(item),
            day = item.transactionDateTime.take(10).let { d -> runCatching { LocalDate.parse(d) }.getOrNull()?.let { "${it.monthValue}/${it.dayOfMonth}" } ?: d },
            returnTo = returnTo,
        )
    }

    private suspend fun detail(transferId: String, back: String, draft: Set<String>?, error: String?): TxnDetailView? {
        val detail = db.annotationDao().observeDetail(transferId).first() ?: return null
        val account = db.serverDao().accounts().firstOrNull { it.id == detail.transfer.accountId }
        val allowed = allowedGroups(detail.transfer.amount)
        val categories = db.categoryDao().observeAll().first().filter { it.reportingGroup in allowed }.sortedBy { it.name }
        val item = db.annotationDao().observeGlobalBetween(detail.transfer.txnDateTime.take(10), "9999").first()
            .firstOrNull { it.transfer.id == transferId }?.toGlobalLedgerItem(emptyMap())
        val manual = detail.annotation?.categoryAssignment == AssignmentSource.MANUAL
        val rule = detail.annotation?.autoRuleId?.let { id -> db.ruleDao().observeAll().first().firstOrNull { it.rule.id == id }?.rule?.name }
        val currency = account?.currency ?: "TWD"
        val tone = item?.let(::globalLedgerAmountTone) ?: if (detail.transfer.amount > 0) GlobalLedgerAmountTone.POSITIVE else GlobalLedgerAmountTone.NEGATIVE
        val sign = if (detail.transfer.amount > 0) "+" else if (detail.transfer.amount < 0) "−" else ""
        return TxnDetailView(
            key = extensionKey(transferId),
            title = detail.transfer.description.ifBlank { detail.transfer.memo.ifBlank { "（無說明）" } },
            amount = sign + formatCurrencyAmount(abs(detail.transfer.amount), currency),
            tone = tone,
            dateTime = detail.transfer.txnDateTime.replace('T', ' ').take(16),
            account = account?.accountName.orEmpty(),
            cardLabel = item?.cardDisplayLabel,
            memo = detail.transfer.memo,
            status = detail.transfer.status,
            categories = categories.map { it.id to "${it.emoji} ${it.name}" },
            selectedCategory = detail.annotation?.categoryId,
            tags = db.tagDao().observeAll().first().sortedBy { it.name }.map { ChoiceView(it.id, it.name) },
            selectedTags = draft ?: detail.tags.mapTo(mutableSetOf()) { it.id },
            note = detail.annotation?.note.orEmpty(),
            isManual = manual,
            autoRule = rule,
            returnTo = back,
            error = error,
        )
    }

    private fun allowedGroups(amount: Double): Set<CategoryReportingGroup> = when {
        amount > 0.0 -> setOf(CategoryReportingGroup.INCOME, CategoryReportingGroup.EXCLUDED)
        amount < 0.0 -> setOf(CategoryReportingGroup.EXPENSE, CategoryReportingGroup.EXCLUDED)
        else -> setOf(CategoryReportingGroup.EXCLUDED)
    }

    private suspend fun RoutingContext.save(resume: Boolean) {
        val id = call.parameters["key"]?.let(::extensionId)
        val form = call.receiveParameters()
        val back = safeReturn(form["return"])
        val transfer = id?.let { db.transferDao().getByIds(listOf(it)).singleOrNull() }
        if (id == null || transfer == null) return call.respondHtml(HttpStatusCode.NotFound) { notFoundPage(back = back) }
        if (resume) {
            db.annotationDao().resumeAutomaticClassification(id)
            return call.seeOther(back)
        }
        val categoryId = form["category"]?.takeIf { it.isNotEmpty() }
        val category = categoryId?.let { db.categoryDao().getById(it) }
        val tagIds = form.getAll("tag").orEmpty().toSet()
        val validTags = db.tagDao().observeAll().first().mapTo(mutableSetOf()) { it.id }
        val error = when {
            categoryId != null && category == null -> "找不到這個分類"
            category != null && category.reportingGroup !in allowedGroups(transfer.amount) -> "這個分類不能用在這筆金額"
            !validTags.containsAll(tagIds) -> "找不到這個標籤"
            else -> null
        }
        if (error != null) {
            val view = detail(id, back, tagIds, error)!!.copy(selectedCategory = categoryId)
            return call.respondHtml(HttpStatusCode.UnprocessableEntity) { transactionDetailPage(view) }
        }
        db.annotationDao().saveManualAnnotation(
            TransferAnnotation(
                transferId = id,
                extensionId = transfer.extensionId,
                categoryId = categoryId,
                note = form["note"].orEmpty().trim(),
                categoryAssignment = AssignmentSource.MANUAL,
                manualOverride = true,
            ),
            tagIds,
        )
        call.seeOther(back)
    }
}
