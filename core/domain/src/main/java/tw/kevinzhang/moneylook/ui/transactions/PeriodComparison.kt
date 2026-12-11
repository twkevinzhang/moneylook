package tw.kevinzhang.moneylook.ui.transactions

import tw.kevinzhang.moneylook.ui.home.formatCurrencyAmount
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import kotlin.math.abs

private const val BASELINE_MONTHS = 6L

/** Differences below this display as "$ 0", so they read as unchanged. */
private const val SAME_AMOUNT_THRESHOLD = 0.5

/** The months a range is compared with; [dayLimit] restricts each of them to the same period. */
data class ComparisonBasis(val months: List<YearMonth>, val dayLimit: Int?)

enum class ComparisonTone { FAVORABLE, UNFAVORABLE, NEUTRAL }

data class PeriodComparison(
    val direction: GlobalLedgerDirection,
    val current: Double,
    val baseline: Double,
    val monthsCounted: Int,
    val isSamePeriod: Boolean,
) {
    val difference: Double get() = current - baseline
    val tone: ComparisonTone get() = comparisonTone(difference, direction)
}

fun comparisonTone(difference: Double, direction: GlobalLedgerDirection): ComparisonTone = when {
    abs(difference) < SAME_AMOUNT_THRESHOLD -> ComparisonTone.NEUTRAL
    (difference > 0) == (direction == GlobalLedgerDirection.INCOME) -> ComparisonTone.FAVORABLE
    else -> ComparisonTone.UNFAVORABLE
}

fun comparisonBasis(range: GlobalDateRange, today: LocalDate): ComparisonBasis? {
    if (range.isCustom) return null
    val month = YearMonth.from(range.startInclusive)
    return ComparisonBasis(
        months = (BASELINE_MONTHS downTo 1L).map { month.minusMonths(it) },
        dayLimit = today.dayOfMonth.takeIf { month == YearMonth.from(today) },
    )
}

fun baselineHistoryRange(basis: ComparisonBasis): GlobalDateRange =
    GlobalDateRange(basis.months.first().atDay(1), basis.months.last().atEndOfMonth())

private data class ReportRow(
    val date: LocalDate,
    val direction: GlobalLedgerDirection,
    val categoryId: String?,
    val amount: Double,
)

private fun reportRows(items: List<GlobalLedgerItem>): List<ReportRow> = items.mapNotNull { item ->
    val direction = globalLedgerDirection(item)
        ?.takeIf { it != GlobalLedgerDirection.EXCLUDED }
        ?: return@mapNotNull null
    val amount = item.reportingAmountTwd() ?: return@mapNotNull null
    val date = globalLedgerDate(item.transactionDateTime) ?: return@mapNotNull null
    ReportRow(date, direction, item.categoryId, abs(amount))
}

/** A month counts toward the average when it has any reportable row anywhere in the month. */
fun countedMonths(history: List<GlobalLedgerItem>, basis: ComparisonBasis): List<YearMonth> {
    val present = reportRows(history).mapTo(mutableSetOf()) { YearMonth.from(it.date) }
    return basis.months.filter { it in present }
}

private fun windowRows(
    history: List<GlobalLedgerItem>,
    months: List<YearMonth>,
    basis: ComparisonBasis,
): List<ReportRow> = reportRows(history).filter { row ->
    YearMonth.from(row.date) in months && (basis.dayLimit == null || row.date.dayOfMonth <= basis.dayLimit)
}

private fun currentRows(current: List<GlobalLedgerItem>, basis: ComparisonBasis): List<ReportRow> =
    reportRows(current).filter { basis.dayLimit == null || it.date.dayOfMonth <= basis.dayLimit }

fun periodComparison(
    current: List<GlobalLedgerItem>,
    history: List<GlobalLedgerItem>,
    basis: ComparisonBasis,
    direction: GlobalLedgerDirection,
): PeriodComparison? {
    val months = countedMonths(history, basis)
    if (months.isEmpty()) return null
    return PeriodComparison(
        direction = direction,
        current = currentRows(current, basis).filter { it.direction == direction }.sumOf { it.amount },
        baseline = windowRows(history, months, basis).filter { it.direction == direction }.sumOf { it.amount } /
            months.size,
        monthsCounted = months.size,
        isSamePeriod = basis.dayLimit != null,
    )
}

/** Keyed by category id (null = uncategorized); only categories present in [current] are returned. */
fun categoryDifferences(
    current: List<GlobalLedgerItem>,
    history: List<GlobalLedgerItem>,
    basis: ComparisonBasis,
    direction: GlobalLedgerDirection,
): Map<String?, Double> {
    val months = countedMonths(history, basis)
    if (months.isEmpty()) return emptyMap()
    val baseline = windowRows(history, months, basis)
        .filter { it.direction == direction }
        .groupBy { it.categoryId }
        .mapValues { (_, rows) -> rows.sumOf { it.amount } / months.size }
    return currentRows(current, basis)
        .filter { it.direction == direction }
        .groupBy { it.categoryId }
        .mapValues { (categoryId, rows) -> rows.sumOf { it.amount } - (baseline[categoryId] ?: 0.0) }
}

fun comparisonText(comparison: PeriodComparison): String {
    val span = if (comparison.isSamePeriod) {
        "過去 ${comparison.monthsCounted} 個月同期"
    } else {
        "${comparison.monthsCounted} 個月平均"
    }
    if (comparison.tone == ComparisonTone.NEUTRAL) return "與${if (comparison.isSamePeriod) "" else " "}${span}相同"
    val more = comparison.difference > 0
    val verb = when (comparison.direction) {
        GlobalLedgerDirection.INCOME -> if (more) "多賺" else "少賺"
        else -> if (more) "多花" else "少花"
    }
    val prefix = if (comparison.isSamePeriod) "比" else "比 "
    return "$prefix$span$verb ${formatCurrencyAmount(abs(comparison.difference), "TWD")}"
}

fun monthSubtitle(range: GlobalDateRange, today: LocalDate): String {
    if (range.isCustom) return range.label()
    val start = range.startInclusive
    val end = range.endInclusive
    if (YearMonth.from(start) != YearMonth.from(today)) {
        return "${start.monthValue}/${start.dayOfMonth}–${end.monthValue}/${end.dayOfMonth}"
    }
    val daysLeft = ChronoUnit.DAYS.between(today, end)
    return "${start.monthValue}/${start.dayOfMonth}–${today.monthValue}/${today.dayOfMonth}，還有 $daysLeft 天"
}

data class LedgerComparison(
    val comparison: PeriodComparison? = null,
    val categoryDifferences: Map<String?, Double> = emptyMap(),
)

/** The ledger's filters apply to the baseline too, so like is compared with like. */
fun ledgerComparison(
    current: List<GlobalLedgerItem>,
    history: List<GlobalLedgerItem>,
    filter: GlobalLedgerFilter,
    basis: ComparisonBasis?,
    direction: GlobalLedgerDirection,
): LedgerComparison {
    if (basis == null) return LedgerComparison()
    val shared = filter.copy(direction = null)
    val filteredCurrent = filterGlobalLedger(current, shared)
    val filteredHistory = filterGlobalLedger(history, shared)
    return LedgerComparison(
        comparison = periodComparison(filteredCurrent, filteredHistory, basis, direction),
        categoryDifferences = categoryDifferences(filteredCurrent, filteredHistory, basis, direction),
    )
}
