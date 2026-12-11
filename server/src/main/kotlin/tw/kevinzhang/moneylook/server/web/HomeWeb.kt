package tw.kevinzhang.moneylook.server.web

import io.ktor.server.application.Application
import io.ktor.server.html.respondHtml
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.first
import tw.kevinzhang.moneylook.server.ServerDatabase
import tw.kevinzhang.moneylook.ui.home.formatCurrencyAmount
import tw.kevinzhang.moneylook.ui.home.homeOverviewPresentation
import tw.kevinzhang.moneylook.ui.transactions.GlobalDateRange
import tw.kevinzhang.moneylook.ui.transactions.GlobalLedgerDirection
import tw.kevinzhang.moneylook.ui.transactions.GlobalLedgerFilter
import tw.kevinzhang.moneylook.ui.transactions.baselineHistoryRange
import tw.kevinzhang.moneylook.ui.transactions.comparisonBasis
import tw.kevinzhang.moneylook.ui.transactions.comparisonText
import tw.kevinzhang.moneylook.ui.transactions.globalLedgerDate
import tw.kevinzhang.moneylook.ui.transactions.globalLedgerSummary
import tw.kevinzhang.moneylook.ui.transactions.ledgerComparison
import tw.kevinzhang.moneylook.ui.transactions.missingExchangeCurrencies
import tw.kevinzhang.moneylook.ui.transactions.toGlobalLedgerItem

class HomeWeb(private val db: ServerDatabase, private val today: () -> LocalDate = { LocalDate.now(ZoneId.of("Asia/Taipei")) }) {
    fun install(application: Application) = application.routing {
        get("/") {
            val view = view()
            call.respondHtml { homePage(view) }
        }
    }

    private suspend fun view(): HomeView {
        val now = today()
        val accounts = db.serverDao().accounts()
        val overview = homeOverviewPresentation(accounts, hasPartialData = false)
        val twd = overview.currencies.firstOrNull { it.currency == "TWD" }
        val assets = twd?.assets ?: 0.0
        val liabilities = twd?.liabilities ?: 0.0
        val month = GlobalDateRange.thisMonth(now)
        val first = YearMonth.from(now).minusMonths(5)
        val items = db.annotationDao()
            .observeGlobalBetween(first.atDay(1).toString(), month.endExclusiveKey).first().map { it.toGlobalLedgerItem(emptyMap()) }
        val current = items.filter { globalLedgerDate(it.transactionDateTime)?.let { d -> YearMonth.from(d) == YearMonth.from(now) } == true }
        val summary = globalLedgerSummary(current)
        val basis = comparisonBasis(month, now)
        val comparison = basis?.let {
            val history = db.annotationDao().observeGlobalBetween(baselineHistoryRange(it).startKey, baselineHistoryRange(it).endExclusiveKey).first().map { row -> row.toGlobalLedgerItem(emptyMap()) }
            ledgerComparison(current, history, GlobalLedgerFilter(), it, GlobalLedgerDirection.EXPENSE).comparison
        }
        val months = (5 downTo 0).map { YearMonth.from(now).minusMonths(it.toLong()) }
        val expenses = months.map { m ->
            globalLedgerSummary(items.filter { globalLedgerDate(it.transactionDateTime)?.let(YearMonth::from) == m }).expense
        }
        val full = expenses.dropLast(1).filter { it > 0 }
        val average = if (full.isEmpty()) 0.0 else full.average()
        val max = (expenses + average).max().takeIf { it > 0 } ?: 1.0
        val profiles = db.serverDao().profiles()
        val banksWithAccounts = accounts.map { it.extensionId }.distinct().size
        val lastSync = accounts.maxOfOrNull { it.lastSyncAt }
        val failed = profiles.count { it.lastRunStatus != null && it.lastRunStatus != "success" }
        val ago = lastSync?.takeIf { it > 0 }?.let { (System.currentTimeMillis() - it).coerceAtLeast(0) / 60_000 }
        val daysLeft = YearMonth.from(now).lengthOfMonth() - now.dayOfMonth
        return HomeView(
            hasAccounts = accounts.isNotEmpty(),
            netWorth = formatCurrencyAmount(assets - liabilities, "TWD"),
            assets = formatCurrencyAmount(assets, "TWD"),
            liabilities = formatCurrencyAmount(liabilities, "TWD"),
            assetShare = if (assets + liabilities > 0) (assets / (assets + liabilities) * 100).roundToInt().coerceIn(0, 100) else 100,
            currencies = overview.currencies.map { CurrencyLine(it.currency, formatCurrencyAmount(it.netWorth, it.currency)) },
            monthTitle = "${now.monthValue} 月到今天",
            monthRemaining = "還有 $daysLeft 天",
            expense = formatCurrencyAmount(summary.expense, "TWD"),
            income = formatCurrencyAmount(summary.income, "TWD"),
            comparison = comparison?.let(::comparisonText),
            bars = months.mapIndexed { i, m -> MonthBar("${m.monthValue}月", formatCurrencyAmount(expenses[i], "TWD"), (expenses[i] / max * 100).roundToInt(), i == months.lastIndex) },
            averageText = "平均 ${formatCurrencyAmount(average, "TWD")}",
            averagePercent = (average / max * 100).roundToInt(),
            bankSummary = "$banksWithAccounts 家銀行" + (ago?.let { "，${if (it < 1) "剛剛" else if (it < 60) "$it 分鐘前" else if (it < 1440) "${it / 60} 小時前" else "${it / 1440} 天前"}同步" } ?: ""),
            bankFailed = failed,
            missingCurrencies = missingExchangeCurrencies(current),
        )
    }
}
