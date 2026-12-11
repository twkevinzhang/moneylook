package tw.kevinzhang.moneylook.ui.transactions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tw.kevinzhang.core.data.model.CategoryReportingGroup
import java.time.LocalDate
import java.time.YearMonth

class PeriodComparisonTest {
    private val today = LocalDate.parse("2026-12-11")
    private val thisMonth = GlobalDateRange.thisMonth(today)

    @Test
    fun `this month compares same period of previous six months`() {
        val basis = comparisonBasis(thisMonth, today)!!

        assertEquals((6..11).map { YearMonth.of(2026, it) }, basis.months)
        assertEquals(11, basis.dayLimit)
        assertEquals(
            GlobalDateRange(LocalDate.parse("2026-06-01"), LocalDate.parse("2026-11-30")),
            baselineHistoryRange(basis).copy(isCustom = false),
        )
    }

    @Test
    fun `past full month compares whole previous six months`() {
        val basis = comparisonBasis(GlobalDateRange.month(YearMonth.of(2026, 10)), today)!!

        assertEquals((4..9).map { YearMonth.of(2026, it) }, basis.months)
        assertNull(basis.dayLimit)
    }

    @Test
    fun `custom range has no basis`() {
        val custom = GlobalDateRange(LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-10"), isCustom = true)

        assertNull(comparisonBasis(custom, today))
    }

    @Test
    fun `day limit clamps to shorter months`() {
        val march31 = LocalDate.parse("2026-03-31")
        val basis = comparisonBasis(GlobalDateRange.thisMonth(march31), march31)!!
        val history = listOf(expense("feb", "2026-02-28", 100.0))

        val result = periodComparison(emptyList(), history, basis, GlobalLedgerDirection.EXPENSE)!!

        assertEquals(1, result.monthsCounted)
        assertEquals(100.0, result.baseline, 0.0)
    }

    @Test
    fun `months without reportable rows are not counted`() {
        val basis = comparisonBasis(thisMonth, today)!!
        val history = listOf(
            expense("a", "2026-10-03", 300.0),
            expense("b", "2026-11-04", 100.0),
            item("x", "2026-09-05", -999.0, group = CategoryReportingGroup.EXCLUDED),
        )

        val result = periodComparison(listOf(expense("now", "2026-12-02", 500.0)), history, basis, GlobalLedgerDirection.EXPENSE)!!

        assertEquals(2, result.monthsCounted)
        assertEquals(200.0, result.baseline, 0.0)
        assertEquals(500.0, result.current, 0.0)
        assertEquals(300.0, result.difference, 0.0)
        assertEquals(true, result.isSamePeriod)
    }

    @Test
    fun `no counted months yields no comparison`() {
        val basis = comparisonBasis(thisMonth, today)!!

        assertNull(periodComparison(listOf(expense("now", "2026-12-02", 1.0)), emptyList(), basis, GlobalLedgerDirection.EXPENSE))
    }

    @Test
    fun `month counts when its only rows fall outside the same period window`() {
        val basis = comparisonBasis(thisMonth, today)!!
        val history = listOf(expense("late", "2026-11-20", 400.0))

        val result = periodComparison(emptyList(), history, basis, GlobalLedgerDirection.EXPENSE)!!

        assertEquals(1, result.monthsCounted)
        assertEquals(0.0, result.baseline, 0.0)
    }

    @Test
    fun `income more is favorable and expense more is unfavorable`() {
        fun comparison(direction: GlobalLedgerDirection, current: Double) =
            PeriodComparison(direction, current, 100.0, 6, true)

        assertEquals(ComparisonTone.FAVORABLE, comparison(GlobalLedgerDirection.INCOME, 150.0).tone)
        assertEquals(ComparisonTone.UNFAVORABLE, comparison(GlobalLedgerDirection.INCOME, 50.0).tone)
        assertEquals(ComparisonTone.UNFAVORABLE, comparison(GlobalLedgerDirection.EXPENSE, 150.0).tone)
        assertEquals(ComparisonTone.FAVORABLE, comparison(GlobalLedgerDirection.EXPENSE, 50.0).tone)
        assertEquals(ComparisonTone.NEUTRAL, comparison(GlobalLedgerDirection.EXPENSE, 100.0).tone)
    }

    @Test
    fun `comparison text uses exact copy`() {
        assertEquals(
            "比過去 6 個月同期多花 $ 10,270",
            comparisonText(PeriodComparison(GlobalLedgerDirection.EXPENSE, 34_870.0, 24_600.0, 6, true)),
        )
        assertEquals(
            "比 6 個月平均少賺 $ 500",
            comparisonText(PeriodComparison(GlobalLedgerDirection.INCOME, 500.0, 1_000.0, 6, false)),
        )
        assertEquals(
            "與過去 6 個月同期相同",
            comparisonText(PeriodComparison(GlobalLedgerDirection.EXPENSE, 100.0, 100.0, 6, true)),
        )
        assertEquals(
            "與 3 個月平均相同",
            comparisonText(PeriodComparison(GlobalLedgerDirection.EXPENSE, 100.0, 100.0, 3, false)),
        )
    }

    @Test
    fun `sub dollar difference reads as same`() {
        val comparison = PeriodComparison(GlobalLedgerDirection.EXPENSE, 100.2, 100.0, 6, true)

        assertEquals(ComparisonTone.NEUTRAL, comparison.tone)
        assertEquals("與過去 6 個月同期相同", comparisonText(comparison))
    }

    @Test
    fun `category differences use global month count and skip absent categories`() {
        val basis = comparisonBasis(thisMonth, today)!!
        val history = listOf(
            expense("h1", "2026-10-01", 300.0, category = "food"),
            expense("h2", "2026-11-01", 100.0, category = "travel"),
        )
        val current = listOf(
            expense("c1", "2026-12-01", 500.0, category = "food"),
            expense("c2", "2026-12-02", 50.0),
        )

        val result = categoryDifferences(current, history, basis, GlobalLedgerDirection.EXPENSE)

        // N = 2; food baseline = 300 / 2, uncategorized baseline = 0, travel absent this month.
        assertEquals(setOf("food", null), result.keys)
        assertEquals(350.0, result.getValue("food"), 0.0)
        assertEquals(50.0, result.getValue(null), 0.0)
    }

    @Test
    fun `category differences are empty without counted months`() {
        val basis = comparisonBasis(thisMonth, today)!!

        assertEquals(
            emptyMap<String?, Double>(),
            categoryDifferences(listOf(expense("c", "2026-12-01", 1.0)), emptyList(), basis, GlobalLedgerDirection.EXPENSE),
        )
    }

    @Test
    fun `filters apply to both current period and baseline`() {
        val basis = comparisonBasis(thisMonth, today)!!
        // account ids are derived from the row id: "account-a" / "account-b"
        val history = listOf(expense("a", "2026-11-01", 100.0), expense("b", "2026-11-02", 9_000.0))
        val current = listOf(expense("a", "2026-12-01", 300.0), expense("b", "2026-12-02", 7_000.0))

        val result = ledgerComparison(
            current, history, GlobalLedgerFilter(accountId = "account-a"), basis, GlobalLedgerDirection.EXPENSE,
        )

        assertEquals(300.0, result.comparison!!.current, 0.0)
        assertEquals(100.0, result.comparison!!.baseline, 0.0)
        assertEquals(200.0, result.categoryDifferences.getValue(null), 0.0)
    }

    @Test
    fun `custom range has no ledger comparison`() {
        val result = ledgerComparison(
            listOf(expense("a", "2026-12-01", 1.0)), emptyList(), GlobalLedgerFilter(), null, GlobalLedgerDirection.EXPENSE,
        )

        assertNull(result.comparison)
        assertEquals(emptyMap<String?, Double>(), result.categoryDifferences)
    }

    @Test
    fun `month subtitle for current past and first day`() {
        assertEquals("12/1–12/11，還有 20 天", monthSubtitle(thisMonth, today))
        assertEquals("10/1–10/31", monthSubtitle(GlobalDateRange.month(YearMonth.of(2026, 10)), today))
        val first = LocalDate.parse("2026-12-01")
        assertEquals("12/1–12/1，還有 30 天", monthSubtitle(GlobalDateRange.thisMonth(first), first))
        assertEquals(1, comparisonBasis(GlobalDateRange.thisMonth(first), first)!!.dayLimit)
    }

    private fun expense(id: String, date: String, amount: Double, category: String? = null) =
        item(id, date, -amount, categoryId = category, group = category?.let { CategoryReportingGroup.EXPENSE })

    private fun item(
        id: String,
        date: String,
        amount: Double,
        categoryId: String? = null,
        group: CategoryReportingGroup? = null,
    ) = GlobalLedgerItem(
        transferId = id,
        transactionDateTime = date,
        description = "交易",
        memo = "",
        amount = amount,
        userNote = "",
        categoryId = categoryId,
        categoryName = categoryId,
        categoryReportingGroup = group,
        categoryEmoji = null,
        categoryColor = null,
        tags = emptyList(),
        accountId = "account-$id",
        accountName = "測試帳戶",
        extensionId = "extension",
        extensionName = "測試銀行",
        currency = "TWD",
        amountTwd = amount,
    )
}
