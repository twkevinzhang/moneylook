package tw.kevinzhang.moneylook.ui.transactions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import tw.kevinzhang.core.data.db.GlobalTransferListItem
import tw.kevinzhang.core.data.db.TransferAnnotationDao
import tw.kevinzhang.core.network.exchange.TwdExchangeRateRepository
import java.time.LocalDate
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class GlobalLedgerViewModel @Inject constructor(
    private val transferAnnotationDao: TransferAnnotationDao,
    private val exchangeRateRepository: TwdExchangeRateRepository,
) : ViewModel() {
    private val today = LocalDate.now()
    private val initialRange = GlobalDateRange.thisMonth(today)
    private val periodSelection = MutableStateFlow(PeriodSelection(initialRange, initialRange))
    /** Conditions explicitly selected from the detail filter sheet. */
    private val filter = MutableStateFlow(GlobalLedgerFilter())
    private val activeTab = MutableStateFlow(GlobalLedgerTab.CATEGORY)
    private val categoryDirection = MutableStateFlow(GlobalLedgerDirection.EXPENSE)
    private val exchangeRateState = MutableStateFlow(ExchangeRateState())

    init {
        viewModelScope.launch {
            val latest = exchangeRateRepository.latestRates()
            exchangeRateState.value = ExchangeRateState(
                ratesPerTwd = latest?.rates.orEmpty() + ("TWD" to 1.0),
                loading = false,
            )
        }
    }

    private val rawItems = periodSelection
        .map { selection: PeriodSelection -> selection.range }
        .distinctUntilChanged()
        .flatMapLatest { range: GlobalDateRange ->
        transferAnnotationDao.observeGlobalBetween(range.startKey, range.endExclusiveKey).map { range to it }
    }
    private val rawHistoryItems = periodSelection
        .map { selection: PeriodSelection -> selection.range }
        .distinctUntilChanged()
        .flatMapLatest { range: GlobalDateRange ->
            val basis = comparisonBasis(range, today)
            if (basis == null) {
                flowOf(range to emptyList())
            } else {
                val history = baselineHistoryRange(basis)
                transferAnnotationDao.observeGlobalBetween(history.startKey, history.endExclusiveKey)
                    .map { range to it }
            }
        }

    val state: StateFlow<GlobalLedgerUiState> = combine(
        combine(rawItems, rawHistoryItems) { current, history -> current to history },
        periodSelection,
        filter,
        combine(activeTab, categoryDirection) { tab, direction -> tab to direction },
        exchangeRateState,
    ) { itemSets, currentPeriod, currentFilter, tabState, rates ->
        // The range is the one the rows were loaded for, so the title never runs ahead of the data.
        val (currentRange, currentRows) = itemSets.first
        val (historyRange, historyRows) = itemSets.second
        val allItems = currentRows.map { it.toGlobalLedgerItem(rates.ratesPerTwd) }
        val historyItems = historyRows.map { it.toGlobalLedgerItem(rates.ratesPerTwd) }
        val compared = ledgerComparison(
            current = allItems,
            history = historyItems,
            filter = currentFilter,
            basis = comparisonBasis(currentRange, today).takeIf { historyRange == currentRange },
            direction = tabState.second,
        )
        val sharedFilter = currentFilter.copy(direction = null)
        val sharedItems = filterGlobalLedger(allItems, sharedFilter)
        val reportItems = globalReportableTransactions(sharedItems)
        val directionFilter = sharedFilter.copy(direction = tabState.second)
        val visibleItems = filterGlobalLedger(allItems, directionFilter)
        GlobalLedgerUiState(
            dateRange = currentRange,
            datePagerAnchor = currentPeriod.anchor,
            filter = currentFilter,
            activeTab = tabState.first,
            categoryDirection = tabState.second,
            allItems = allItems,
            items = visibleItems,
            comparison = compared.comparison,
            categoryDifferences = compared.categoryDifferences,
            summary = globalLedgerSummary(sharedItems),
            categories = globalCategorySummaries(reportItems, tabState.second),
            missingExchangeCurrencies = missingExchangeCurrencies(reportItems),
            exchangeRatesLoading = rates.loading,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        GlobalLedgerUiState(
            dateRange = periodSelection.value.range,
            filter = filter.value,
            categoryDirection = GlobalLedgerDirection.EXPENSE,
        ),
    )

    fun previousMonth() {
        periodSelection.update { current ->
            val range = moveGlobalMonth(current.range, -1, today)
            PeriodSelection(range, range)
        }
    }
    fun nextMonth() {
        periodSelection.update { current ->
            val range = moveGlobalMonth(current.range, 1, today)
            PeriodSelection(range, range)
        }
    }
    fun setDateRange(start: LocalDate?, end: LocalDate?): Boolean {
        val range = customGlobalDateRange(start, end, today) ?: return false
        periodSelection.value = PeriodSelection(range, range)
        return true
    }
    fun selectDateRange(range: GlobalDateRange) {
        periodSelection.update { it.copy(range = range) }
    }
    fun resetToThisMonth() {
        val range = GlobalDateRange.thisMonth(today)
        periodSelection.value = PeriodSelection(range, range)
    }
    fun setCurrency(value: String) { filter.update { it.copy(currency = value) } }
    fun setQuery(value: String) { filter.update { it.copy(query = value) } }
    fun updateFilter(transform: (GlobalLedgerFilter) -> GlobalLedgerFilter) = filter.update(transform)
    fun clearFilters() {
        filter.value = GlobalLedgerFilter()
    }
    fun selectTab(value: GlobalLedgerTab) { activeTab.value = value }
    fun selectReportDirection(value: GlobalLedgerDirection) {
        if (value == GlobalLedgerDirection.INCOME || value == GlobalLedgerDirection.EXPENSE) {
            categoryDirection.value = value
        }
    }
}

private data class ExchangeRateState(
    val ratesPerTwd: Map<String, Double> = mapOf("TWD" to 1.0),
    val loading: Boolean = true,
)

private data class PeriodSelection(
    val range: GlobalDateRange,
    val anchor: GlobalDateRange,
)
