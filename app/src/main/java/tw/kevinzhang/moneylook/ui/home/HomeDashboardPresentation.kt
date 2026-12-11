package tw.kevinzhang.moneylook.ui.home

import tw.kevinzhang.core.data.model.Account
import tw.kevinzhang.moneylook.ui.transactions.ComparisonBasis
import tw.kevinzhang.moneylook.ui.transactions.GlobalDateRange
import tw.kevinzhang.moneylook.ui.transactions.GlobalLedgerDirection
import tw.kevinzhang.moneylook.ui.transactions.GlobalLedgerItem
import tw.kevinzhang.moneylook.ui.transactions.PeriodComparison
import tw.kevinzhang.moneylook.ui.transactions.comparisonBasis
import tw.kevinzhang.moneylook.ui.transactions.countedMonths
import tw.kevinzhang.moneylook.ui.transactions.globalLedgerDate
import tw.kevinzhang.moneylook.ui.transactions.globalLedgerSummary
import tw.kevinzhang.moneylook.ui.transactions.periodComparison
import java.time.LocalDate
import java.time.YearMonth

private const val HISTORY_MONTHS = 5L

data class NetWorthPresentation(
    val netWorthTwd: Double,
    val assetsTwd: Double,
    val liabilitiesTwd: Double,
    val missingCurrencies: List<String>,
    val perCurrency: List<CurrencyOverviewPresentation>,
)

/** Currencies without a rate are left out of the totals and reported, never guessed. */
fun netWorthPresentation(accounts: List<Account>, ratesPerTwd: Map<String, Double>): NetWorthPresentation {
    val perCurrency = homeOverviewPresentation(accounts, hasPartialData = false).currencies
    var assets = 0.0
    var liabilities = 0.0
    val missing = mutableListOf<String>()
    perCurrency.forEach { summary ->
        val rate = if (summary.currency == "TWD") 1.0 else ratesPerTwd[summary.currency]
        if (rate == null || !rate.isFinite() || rate <= 0.0) {
            missing += summary.currency
        } else {
            assets += summary.assets / rate
            liabilities += summary.liabilities / rate
        }
    }
    return NetWorthPresentation(assets - liabilities, assets, liabilities, missing, perCurrency)
}

data class MonthSpending(val month: YearMonth, val expense: Double, val isCurrent: Boolean)

data class SixMonthSpending(val bars: List<MonthSpending>, val average: Double?)

/** Five full months plus the current one; the average covers only full months that have data. */
fun sixMonthSpending(items: List<GlobalLedgerItem>, today: LocalDate): SixMonthSpending {
    val current = YearMonth.from(today)
    val months = (HISTORY_MONTHS downTo 0L).map { current.minusMonths(it) }
    val byMonth = items.groupByMonth()
    val bars = months.map { month ->
        MonthSpending(month, globalLedgerSummary(byMonth[month].orEmpty()).expense, month == current)
    }
    val counted = countedMonths(items, ComparisonBasis(months.dropLast(1), dayLimit = null))
    val average = counted.takeIf { it.isNotEmpty() }
        ?.let { present -> bars.filter { it.month in present }.sumOf { it.expense } / present.size }
    return SixMonthSpending(bars, average)
}

data class BankSummary(val bankCount: Int, val lastSyncAt: Long?, val hasFailure: Boolean)

/** A bank without saved credentials, or never synced, is not a failure. */
fun bankSummary(
    extensionIds: List<String>,
    accounts: List<Account>,
    statuses: Map<String, ExtensionSyncStatus>,
): BankSummary = BankSummary(
    bankCount = extensionIds.size,
    lastSyncAt = accounts.maxOfOrNull(Account::lastSyncAt)?.takeIf { it > 0L },
    hasFailure = extensionIds.any { id ->
        val status = statuses[id]
        status?.hasCredentials == true && status.bankRowProblem &&
            (status.syncState == SyncState.PARTIAL || status.syncState == SyncState.ERROR)
    },
)

fun relativeSyncLabel(lastSyncAtMillis: Long, nowMillis: Long): String {
    val minutes = (nowMillis - lastSyncAtMillis).coerceAtLeast(0L) / 60_000L
    return when {
        minutes < 1 -> "剛剛"
        minutes < 60 -> "$minutes 分鐘前"
        minutes < 24 * 60 -> "${minutes / 60} 小時前"
        else -> "${minutes / (24 * 60)} 天前"
    }
}

private fun List<GlobalLedgerItem>.groupByMonth(): Map<YearMonth?, List<GlobalLedgerItem>> =
    groupBy { item -> globalLedgerDate(item.transactionDateTime)?.let(YearMonth::from) }

data class HomeDashboardState(
    val netWorth: NetWorthPresentation,
    val monthIncome: Double,
    val monthExpense: Double,
    val daysLeft: Int,
    val comparison: PeriodComparison?,
    val sixMonth: SixMonthSpending,
    val bank: BankSummary,
    val ratesLoading: Boolean,
)

/** [items] covers the six months before this one plus this month; no filters are applied. */
internal fun homeDashboardState(
    accounts: List<Account>,
    items: List<GlobalLedgerItem>,
    bank: BankSummary,
    ratesPerTwd: Map<String, Double>,
    ratesLoading: Boolean,
    today: LocalDate,
): HomeDashboardState {
    val month = YearMonth.from(today)
    val byMonth = items.groupByMonth()
    val current = byMonth[month].orEmpty()
    val history = byMonth.filterKeys { it != null && it < month }.values.flatten()
    val summary = globalLedgerSummary(current)
    return HomeDashboardState(
        netWorth = netWorthPresentation(accounts, ratesPerTwd),
        monthIncome = summary.income,
        monthExpense = summary.expense,
        daysLeft = month.lengthOfMonth() - today.dayOfMonth,
        comparison = comparisonBasis(GlobalDateRange.thisMonth(today), today)?.let { basis ->
            periodComparison(current, history, basis, GlobalLedgerDirection.EXPENSE)
        },
        sixMonth = sixMonthSpending(items, today),
        bank = bank,
        ratesLoading = ratesLoading,
    )
}
