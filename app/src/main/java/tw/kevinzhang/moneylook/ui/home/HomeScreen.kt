package tw.kevinzhang.moneylook.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import tw.kevinzhang.moneylook.ui.components.color
import tw.kevinzhang.moneylook.ui.components.favorableColor
import tw.kevinzhang.moneylook.ui.components.unfavorableColor
import tw.kevinzhang.moneylook.ui.transactions.PeriodComparison
import tw.kevinzhang.moneylook.ui.transactions.comparisonText
import java.time.LocalDate

private val CHART_HEIGHT = 96.dp

@Composable
fun HomeScreen(
    bottomBar: @Composable () -> Unit = {},
    onNavigateToMarketplace: () -> Unit,
    onNavigateToBanks: () -> Unit,
    onNavigateToLedgerTab: () -> Unit,
    onNavigateToAiSettings: () -> Unit,
    viewModel: HomeViewModel = hiltViewModel(),
) {
    val extensions by viewModel.extensions.collectAsStateWithLifecycle()
    val dashboard by viewModel.dashboard.collectAsStateWithLifecycle()
    val syncRequester = rememberBackgroundSyncRequester(viewModel)
    val aiNotice by viewModel.aiNotice.collectAsStateWithLifecycle()
    val syncNotices by viewModel.syncNotices.collectAsStateWithLifecycle()

    HomeScaffoldLayout(bottomBar = bottomBar, onShowSyncDialog = syncRequester.requestAll) {
        if (extensions.isEmpty()) {
            item(key = "no-extensions") {
                EmptyState(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp),
                    onAddExtension = onNavigateToMarketplace,
                )
            }
        } else {
            homeDashboard(
                state = dashboard,
                today = LocalDate.now(),
                onOpenLedger = onNavigateToLedgerTab,
                onOpenBanks = onNavigateToBanks,
            )
            syncNotices.forEach { notice ->
                item(key = notice) { NoticeRow(notice, onNavigateToBanks) }
            }
            aiNotice?.let { message ->
                item(key = "ai-notice") { NoticeRow("AI 分類：$message", onNavigateToAiSettings) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeScaffoldLayout(
    bottomBar: @Composable () -> Unit = {},
    onShowSyncDialog: () -> Unit,
    content: LazyListScope.() -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Moneylook") },
                actions = {
                    IconButton(onClick = onShowSyncDialog, modifier = Modifier.testTag("home-sync-action")) {
                        Icon(Icons.Default.Sync, contentDescription = "全部同步")
                    }
                },
            )
        },
        bottomBar = bottomBar,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .testTag("home-content-list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
            content = content,
        )
    }
}

/** Net worth, this month against the past, six months of spending, then the banks. */
internal fun LazyListScope.homeDashboard(
    state: HomeDashboardState,
    today: LocalDate,
    onOpenLedger: () -> Unit,
    onOpenBanks: () -> Unit,
) {
    item(key = "net-worth") { NetWorthSection(state.netWorth, state.ratesLoading) }
    item(key = "month") { MonthCard(state, today) }
    item(key = "six-month") { SixMonthSection(state.sixMonth, onOpenLedger) }
    item(key = "banks") { BankRow(state.bank, onOpenBanks) }
}

@Composable
private fun NetWorthSection(netWorth: NetWorthPresentation, ratesLoading: Boolean) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("淨值", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (netWorth.perCurrency.isEmpty()) {
            Text("尚無帳戶資料", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            return@Column
        }
        Text(
            text = twd(netWorth.netWorthTwd),
            style = MaterialTheme.typography.displayMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClickLabel = "各幣別金額") { expanded = !expanded }
                .testTag("home-net-worth"),
        )
        if (expanded) {
            netWorth.perCurrency.forEach { summary ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(summary.currency, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        formatCurrencyAmount(summary.netWorth, summary.currency),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
        val assets = netWorth.assetsTwd.coerceAtLeast(0.0)
        val liabilities = netWorth.liabilitiesTwd.coerceAtLeast(0.0)
        val total = assets + liabilities
        if (total > 0.0) {
            Row(
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (assets > 0.0) {
                    Box(Modifier.weight((assets / total).toFloat()).fillMaxHeight().background(favorableColor()))
                }
                if (liabilities > 0.0) {
                    Box(Modifier.weight((liabilities / total).toFloat()).fillMaxHeight().background(unfavorableColor()))
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("資產 ${twd(netWorth.assetsTwd)}", style = MaterialTheme.typography.bodyMedium)
            Text(
                "負債 ${twd(netWorth.liabilitiesTwd)}",
                style = MaterialTheme.typography.bodyMedium,
                color = unfavorableColor(),
            )
        }
        if (netWorth.missingCurrencies.isNotEmpty()) {
            Text(
                text = if (ratesLoading) {
                    "正在取得最新匯率"
                } else {
                    "未計入：${netWorth.missingCurrencies.joinToString("、")}"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Attribution required by the exchange-rate provider.
        if (netWorth.perCurrency.any { it.currency != "TWD" }) {
            Text(
                "匯率資料：ExchangeRate-API",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MonthCard(state: HomeDashboardState, today: LocalDate) {
    Card(Modifier.fillMaxWidth().testTag("home-month-card")) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    "${today.monthValue} 月到今天",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "還有 ${state.daysLeft} 天",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(Modifier.fillMaxWidth()) {
                MonthAmount("支出", state.monthExpense, unfavorableColor(), Modifier.weight(1f))
                MonthAmount("收入", state.monthIncome, favorableColor(), Modifier.weight(1f))
            }
            state.comparison?.let { ComparisonMeter(it) }
        }
    }
}

@Composable
private fun MonthAmount(label: String, amount: Double, color: Color, modifier: Modifier) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(twd(amount), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = color)
    }
}

/** The bar is this month's spending; the tick is what had usually been spent by now. */
@Composable
private fun ComparisonMeter(comparison: PeriodComparison) {
    val scale = maxOf(comparison.current, comparison.baseline) * 1.25
    if (scale > 0.0) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(24.dp), contentAlignment = Alignment.CenterStart) {
            Box(
                Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )
            Box(
                Modifier.width(maxWidth * (comparison.current / scale).toFloat()).height(8.dp)
                    .clip(RoundedCornerShape(4.dp)).background(comparison.tone.color()),
            )
            Box(
                Modifier.offset(x = maxWidth * (comparison.baseline / scale).toFloat()).width(2.dp).height(24.dp)
                    .background(MaterialTheme.colorScheme.onSurface),
            )
        }
    }
    Text(comparisonText(comparison), style = MaterialTheme.typography.bodyLarge, color = comparison.tone.color())
}

@Composable
private fun SixMonthSection(sixMonth: SixMonthSpending, onClick: () -> Unit) {
    val peak = sixMonth.bars.maxOfOrNull { it.expense }?.takeIf { it > 0.0 }
    val averageColor = MaterialTheme.colorScheme.outline
    val averageFraction = sixMonth.average?.let { average -> peak?.let { (average / it).toFloat() } }
    Column(
        modifier = Modifier.fillMaxWidth()
            .clickable(onClickLabel = "開啟帳本", onClick = onClick)
            .testTag("home-six-month"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("近 6 個月支出", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            sixMonth.average?.let {
                Text(
                    "平均 ${twd(it)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().height(CHART_HEIGHT).drawBehind {
                averageFraction?.let {
                    val y = size.height * (1f - it.coerceIn(0f, 1f))
                    drawLine(
                        color = averageColor,
                        start = Offset(0f, y),
                        end = Offset(size.width, y),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)),
                    )
                }
            },
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            sixMonth.bars.forEach { bar ->
                val fraction = peak?.let { (bar.expense / it).toFloat() } ?: 0f
                Box(
                    Modifier.weight(1f)
                        .height(CHART_HEIGHT * fraction)
                        .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
                        .background(
                            if (bar.isCurrent) unfavorableColor() else MaterialTheme.colorScheme.secondaryContainer,
                        ),
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            sixMonth.bars.forEach { bar ->
                Text(
                    "${bar.month.monthValue}月",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun BankRow(bank: BankSummary, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = onClick).testTag("home-bank-row"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val dot = if (bank.hasFailure) MaterialTheme.colorScheme.error else favorableColor()
        Box(Modifier.size(8.dp).background(dot, CircleShape))
        val synced = bank.lastSyncAt?.let { "${relativeSyncLabel(it, System.currentTimeMillis())}同步" } ?: "尚未同步"
        Text(
            "${bank.bankCount} 家銀行，$synced",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (bank.hasFailure) {
            Text("同步失敗", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
    }
}

private fun twd(amount: Double): String = formatCurrencyAmount(amount, "TWD")

@Composable
internal fun EmptyState(modifier: Modifier, onAddExtension: () -> Unit) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("尚未新增任何銀行", style = MaterialTheme.typography.bodyLarge)
        Spacer(modifier = Modifier.height(16.dp))
        Button(onClick = onAddExtension) { Text("前往 Marketplace") }
    }
}
