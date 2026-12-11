package tw.kevinzhang.moneylook.ui.transactions

import android.graphics.Bitmap
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import tw.kevinzhang.core.data.model.CategoryReportingGroup
import tw.kevinzhang.moneylook.ui.theme.MoneylookTheme
import java.io.File
import java.time.LocalDate

/** Captures the real Compose implementation with fictional data; no private database is read. */
@RunWith(AndroidJUnit4::class)
class DesignQaCaptureTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun captureCategoryAndDetailReferenceStates() {
        val items = listOf(
            item("salary", "2026-07-05", 68_000.0, "薪資", CategoryReportingGroup.INCOME, "#43B96D"),
            item("food", "2026-07-08", -18_420.0, "飲食", CategoryReportingGroup.EXPENSE, "#FB8C00"),
            item("shopping", "2026-07-12", -7_860.0, "購物", CategoryReportingGroup.EXPENSE, "#42A5F5"),
            item("cash", "2026-07-18", -3_240.0, "現金消費", CategoryReportingGroup.EXPENSE, "#66BB6A"),
            item("uncategorized", "2026-07-20", -1_180.0, null, null, null),
        )
        val base = GlobalLedgerUiState(
            dateRange = GlobalDateRange(LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 22)),
            activeTab = GlobalLedgerTab.CATEGORY,
            categoryDirection = GlobalLedgerDirection.EXPENSE,
            allItems = items,
            items = items,
            summary = globalLedgerSummary(items),
            categories = globalCategorySummaries(items, GlobalLedgerDirection.EXPENSE),
        )
        val state = mutableStateOf(base)

        composeRule.setContent {
            MoneylookTheme(darkTheme = false, dynamicColor = false) {
                GlobalLedgerContent(
                    state = state.value,
                    onNavigateToTransaction = {},
                    onSelectDateRange = {},
                    onResetToThisMonth = {},
                    onSetDateRange = { _, _ -> true },
                    onSetQuery = {},
                    onUpdateFilter = {},
                    onClearFilters = {},
                    onSelectTab = {},
                    onSelectReportDirection = {},
                    onCategoryClick = {},
                    bottomBar = { QaBottomBar() },
                )
            }
        }

        composeRule.waitForIdle()
        capture("design-qa-category.png")
        composeRule.runOnUiThread { state.value = base.copy(activeTab = GlobalLedgerTab.DETAILS) }
        composeRule.waitForIdle()
        capture("design-qa-details.png")
    }

    private fun capture(name: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val output = File(requireNotNull(context.getExternalFilesDir(null)), name)
        output.outputStream().use { stream ->
            composeRule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, stream)
        }
    }

    private fun item(
        id: String,
        date: String,
        amount: Double,
        categoryName: String?,
        categoryReportingGroup: CategoryReportingGroup?,
        categoryColor: String?,
    ) = GlobalLedgerItem(
        transferId = id,
        transactionDateTime = "${date}T12:00:00+08:00",
        description = categoryName ?: "一般交易",
        memo = "",
        amount = amount,
        userNote = "",
        categoryId = categoryName,
        categoryName = categoryName,
        categoryReportingGroup = categoryReportingGroup,
        categoryEmoji = null,
        categoryColor = categoryColor,
        tags = emptyList(),
        accountId = "qa-account",
        accountName = "日常帳戶",
        extensionId = "qa-bank",
        extensionName = "示範銀行",
        currency = "TWD",
    )
}

@androidx.compose.runtime.Composable
private fun QaBottomBar() {
    NavigationBar {
        NavigationBarItem(false, {}, { Icon(Icons.Default.Home, "首頁") }, label = { Text("首頁") })
        NavigationBarItem(true, {}, { Icon(Icons.AutoMirrored.Filled.List, "帳本") }, label = { Text("帳本") })
        NavigationBarItem(false, {}, { Icon(Icons.Default.Settings, "設定") }, label = { Text("設定") })
    }
}
