package tw.kevinzhang.moneylook.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tw.kevinzhang.core.data.model.Account
import tw.kevinzhang.core.data.model.AssetKind
import tw.kevinzhang.core.data.model.CategoryReportingGroup
import tw.kevinzhang.core.data.model.InstalledExtension
import tw.kevinzhang.moneylook.ui.transactions.GlobalDateRange
import tw.kevinzhang.moneylook.ui.transactions.GlobalLedgerDirection
import tw.kevinzhang.moneylook.ui.transactions.GlobalLedgerFilter
import tw.kevinzhang.moneylook.ui.transactions.GlobalLedgerItem
import tw.kevinzhang.moneylook.ui.transactions.comparisonBasis
import tw.kevinzhang.moneylook.ui.transactions.globalLedgerSummary
import tw.kevinzhang.moneylook.ui.transactions.ledgerComparison
import java.time.LocalDate
import java.time.YearMonth

class HomeDashboardPresentationTest {
    private val today = LocalDate.parse("2026-12-11")

    @Test
    fun `net worth converts foreign balances to twd`() {
        val result = netWorthPresentation(
            accounts = listOf(
                account("twd", 20_000.0, "TWD"),
                account("usd", 100.0, "USD"),
                account("card", 2_000.0, "TWD", AssetKind.CREDIT_CARD),
            ),
            ratesPerTwd = mapOf("TWD" to 1.0, "USD" to 0.03125),
        )

        assertEquals(23_200.0, result.assetsTwd, 0.0)
        assertEquals(2_000.0, result.liabilitiesTwd, 0.0)
        assertEquals(21_200.0, result.netWorthTwd, 0.0)
        assertEquals(emptyList<String>(), result.missingCurrencies)
        assertEquals(listOf("TWD", "USD"), result.perCurrency.map { it.currency })
    }

    @Test
    fun `missing rate currency is excluded and listed`() {
        val result = netWorthPresentation(
            accounts = listOf(account("twd", 10.0, "TWD"), account("jpy", 9_999.0, "JPY")),
            ratesPerTwd = mapOf("TWD" to 1.0),
        )

        assertEquals(10.0, result.netWorthTwd, 0.0)
        assertEquals(listOf("JPY"), result.missingCurrencies)
        assertEquals(listOf("TWD", "JPY"), result.perCurrency.map { it.currency })
    }

    @Test
    fun `liabilities follow existing card and loan rule`() {
        val result = netWorthPresentation(
            accounts = listOf(account("card", -500.0, "TWD", AssetKind.CREDIT_CARD)),
            ratesPerTwd = mapOf("TWD" to 1.0),
        )

        assertEquals(0.0, result.liabilitiesTwd, 0.0)
        assertEquals(0.0, result.netWorthTwd, 0.0)
    }

    @Test
    fun `six month spending averages only counted full months`() {
        val items = listOf(
            item("oct", "2026-10-30", -300.0),
            item("nov", "2026-11-01", -100.0),
            item("now", "2026-12-02", -5_000.0),
            item("later", "2026-12-30", -1.0),
            item("skip", "2026-09-01", -999.0, CategoryReportingGroup.EXCLUDED),
        )

        val result = sixMonthSpending(items, today)

        assertEquals((7..12).map { YearMonth.of(2026, it) }, result.bars.map { it.month })
        assertEquals(listOf(0.0, 0.0, 0.0, 300.0, 100.0, 5_001.0), result.bars.map { it.expense })
        assertEquals(listOf(false, false, false, false, false, true), result.bars.map { it.isCurrent })
        assertEquals(200.0, result.average!!, 0.0)
    }

    @Test
    fun `six month average is absent without history`() {
        assertNull(sixMonthSpending(listOf(item("now", "2026-12-02", -5.0)), today).average)
    }

    @Test
    fun `bank summary ignores extensions without credentials`() {
        val statuses = mapOf(
            "a" to status("a", SyncState.ERROR, hasCredentials = false),
            "b" to status("b", SyncState.SUCCESS, hasCredentials = true),
        )

        val summary = bankSummary(listOf("a", "b"), emptyList(), statuses)

        assertEquals(2, summary.bankCount)
        assertEquals(false, summary.hasFailure)
        assertNull(summary.lastSyncAt)
    }

    @Test
    fun `bank summary flags partial or error banks with credentials`() {
        listOf(SyncState.PARTIAL, SyncState.ERROR).forEach { state ->
            val summary = bankSummary(listOf("a"), emptyList(), mapOf("a" to status("a", state, true)))
            assertEquals(true, summary.hasFailure)
        }
    }

    @Test
    fun `bank summary uses latest account sync time`() {
        val accounts = listOf(account("a", 1.0, "TWD").copy(lastSyncAt = 5L), account("b", 1.0, "TWD").copy(lastSyncAt = 9L))

        assertEquals(9L, bankSummary(listOf("x"), accounts, emptyMap()).lastSyncAt)
    }

    @Test
    fun `relative sync label boundaries`() {
        val now = 10_000_000_000L
        assertEquals("剛剛", relativeSyncLabel(now - 59_000L, now))
        assertEquals("1 分鐘前", relativeSyncLabel(now - 60_000L, now))
        assertEquals("59 分鐘前", relativeSyncLabel(now - 59 * 60_000L, now))
        assertEquals("1 小時前", relativeSyncLabel(now - 61 * 60_000L, now))
        assertEquals("1 天前", relativeSyncLabel(now - 25 * 3_600_000L, now))
    }

    @Test
    fun `home and ledger agree on this month without filters`() {
        val history = listOf(item("oct", "2026-10-03", -300.0), item("nov", "2026-11-25", -100.0))
        val current = listOf(item("pay", "2026-12-01", 62_000.0), item("food", "2026-12-02", -500.0))

        val home = homeDashboardState(
            accounts = emptyList(),
            items = history + current,
            bank = BankSummary(0, null, false),
            ratesPerTwd = mapOf("TWD" to 1.0),
            ratesLoading = false,
            today = today,
        )

        val ledger = ledgerComparison(
            current = current,
            history = history,
            filter = GlobalLedgerFilter(),
            basis = comparisonBasis(GlobalDateRange.thisMonth(today), today),
            direction = GlobalLedgerDirection.EXPENSE,
        )
        assertEquals(globalLedgerSummary(current).income, home.monthIncome, 0.0)
        assertEquals(globalLedgerSummary(current).expense, home.monthExpense, 0.0)
        assertEquals(ledger.comparison, home.comparison)
        assertEquals(20, home.daysLeft)
    }

    private fun status(id: String, state: SyncState, hasCredentials: Boolean) = ExtensionSyncStatus(
        extension = InstalledExtension(
            id = id,
            manifestId = id,
            name = id,
            version = 1,
            repoUrl = "repo",
            syncTriggerCachePath = "path",
            iconUrl = null,
        ),
        syncState = state,
        hasCredentials = hasCredentials,
    )

    private fun account(id: String, balance: Double, currency: String, kind: AssetKind = AssetKind.DEPOSIT) = Account(
        id = id,
        extensionId = "extension",
        extensionName = "銀行",
        accountName = id,
        balance = balance,
        currency = currency,
        lastSyncAt = 0L,
        kind = kind,
    )

    private fun item(id: String, date: String, amount: Double, group: CategoryReportingGroup? = null) = GlobalLedgerItem(
        transferId = id,
        transactionDateTime = date,
        description = "交易",
        memo = "",
        amount = amount,
        userNote = "",
        categoryId = null,
        categoryName = null,
        categoryReportingGroup = group,
        categoryEmoji = null,
        categoryColor = null,
        tags = emptyList(),
        accountId = "account",
        accountName = "帳戶",
        extensionId = "extension",
        extensionName = "銀行",
        currency = "TWD",
        amountTwd = amount,
    )
}
