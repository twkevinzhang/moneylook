package tw.kevinzhang.moneylook.sync

import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import tw.kevinzhang.core.data.db.*
import tw.kevinzhang.core.data.model.*
import tw.kevinzhang.moneylook.ai.*
import tw.kevinzhang.moneylook.schedule.ClassificationTraceMaintenanceScheduler

@RunWith(RobolectricTestRunner::class)
class OwnTransferAndAiConsistencyTest {
    private suspend fun fixture(): MoneylookDatabase {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), MoneylookDatabase::class.java)
            .addCallback(MoneylookDatabase.defaultClassificationSeedCallback()).allowMainThreadQueries().build()
        db.accountDao().upsertAll(listOf(Account("a", "e", "Bank", "A", 0.0, "TWD", 0), Account("b", "e", "Bank", "B", 0.0, "TWD", 0)))
        db.categoryDao().upsert(Category("food", "測試餐飲", "#000000"))
        db.aiClassificationDao().putState(AiClassificationState(started = true, complete = true))
        return db
    }
    private fun categorizer(db: MoneylookDatabase, single: AiClassifier, batch: AiBatchClassifier? = null) = AutoCategorizer(
        LocalClassificationStore(db), db.transferDao(), db.transferAnnotationDao(), db.autoCategoryRuleDao(), db.categoryDao(),
        RoomClassificationTraceStore(db, db.transferAnnotationDao(), db.ingestionProvenanceDao()),
        RoomClassificationCatalogResetStore(db, db.transferAnnotationDao(), db.ingestionProvenanceDao()),
        classificationTraceMaintenanceScheduler = object : ClassificationTraceMaintenanceScheduler {
            override fun wake() {}; override fun continueAfter(continuation: Int) {}
        }, aiClassifier = single, aiStore = AiClassificationStore(db), aiBatchClassifier = batch,
    )
    private fun transfer(id: String, account: String, amount: Double, time: String, description: String) =
        Transfer(id, account, "e", time, description, amount, null, "")
    private suspend fun category(db: MoneylookDatabase, id: String) =
        db.transferAnnotationDao().getByTransferIds(listOf(id)).singleOrNull()?.categoryId

    @Test fun pairedOppositeTransfersAcrossOwnAccountsAreExcludedWithoutAi() = runBlocking {
        val db = fixture()
        try {
            db.transferDao().upsertAll(listOf(
                transfer("out", "a", -4000.0, "2026-08-07 16:54:57", "網銀跨行轉帳"),
                transfer("in", "b", 4000.0, "2026-08-07T00:00:00+08:00", "CD轉入"),
            ))
            categorizer(db, AiClassifier { error("paired transfers must not reach AI") }).applyToExistingTransactions()
            assertEquals("transfer-account", category(db, "out"))
            assertEquals("transfer-account", category(db, "in"))
        } finally { db.close() }
    }

    @Test fun ingestingSecondSideReclassifiesEarlierAutomaticCounterpart() = runBlocking {
        val db = fixture()
        try {
            val service = categorizer(db, AiClassifier { AiCategoryProposal(AiCategorySelection.Existing("food"), "猜測") })
            db.transferDao().upsertAll(listOf(transfer("in", "b", 4000.0, "2026-08-07", "CD轉入")))
            service.categorizeTransferIds(listOf("in"))
            assertEquals("food", category(db, "in"))
            db.transferDao().upsertAll(listOf(transfer("out", "a", -4000.0, "2026-08-07 16:54:57", "網銀跨行轉帳")))
            service.categorizeTransferIds(listOf("out"))
            assertEquals("transfer-account", category(db, "out"))
            assertEquals("transfer-account", category(db, "in"))
        } finally { db.close() }
    }

    @Test fun unclassifiedAnswerLeavesCategoryEmptyAndIsNotAskedAgain() = runBlocking {
        val db = fixture()
        try {
            db.transferDao().upsertAll(listOf(transfer("cash", "a", -205800.0, "2026-03-02", "轉帳支取")))
            var calls = 0
            val service = categorizer(db, AiClassifier { calls++; AiCategoryProposal(AiCategorySelection.Unclassified, "看不出用途") })
            val first = service.applyToExistingTransactions()
            assertEquals(1, calls)
            assertEquals(0, first.pendingTransferCount)
            val annotation = db.transferAnnotationDao().getByTransferIds(listOf("cash")).single()
            assertNull(annotation.categoryId)
            assertEquals(AI_UNCLASSIFIED_VERSION, annotation.classifierVersion)
            assertEquals(0, ClassificationJobStore(db).preview().pendingTransferCount)
            service.applyToExistingTransactions()
            assertEquals(1, calls)
        } finally { db.close() }
    }

    @Test fun excludedCategoryProposalIsRejectedInsteadOfHidingMoney() = runBlocking {
        val db = fixture()
        try {
            db.categoryDao().upsert(Category("pending", "待確認款項", "#000000", reportingGroup = CategoryReportingGroup.EXCLUDED))
            db.transferDao().upsertAll(listOf(transfer("cd", "a", 50000.0, "2026-04-01", "CD轉入")))
            val result = categorizer(db, AiClassifier { AiCategoryProposal(AiCategorySelection.Existing("pending"), "排除") }).applyToExistingTransactions()
            assertEquals(1, result.pendingTransferCount)
            assertNull(category(db, "cd"))
        } finally { db.close() }
    }

    @Test fun sameMerchantReusesFirstAiDecisionPerDirection() = runBlocking {
        val db = fixture()
        try {
            db.transferDao().upsertAll(listOf(
                transfer("f1", "a", -60.0, "2026-05-01", "街口電支－全家"),
                transfer("f2", "b", -318.0, "2026-05-02", "街口電支－全家"),
                transfer("f3", "a", -10.0, "2026-05-03", "街口電支－全家"),
                transfer("refund", "a", 60.0, "2026-05-04", "街口電支－全家"),
            ))
            var calls = 0
            val service = categorizer(db, AiClassifier { input ->
                calls++
                if (input.amount > 0) AiCategoryProposal(AiCategorySelection.Unclassified, "退款")
                else AiCategoryProposal(AiCategorySelection.Existing("food"), "超商")
            })
            service.applyToExistingTransactions()
            assertEquals(2, calls)
            assertEquals(listOf("food", "food", "food"), listOf("f1", "f2", "f3").map { category(db, it) })
            assertNull(category(db, "refund"))
        } finally { db.close() }
    }

    @Test fun backgroundBatchSendsOneRepresentativePerMerchant() = runBlocking {
        val db = fixture()
        try {
            db.transferDao().upsertAll(listOf(
                transfer("f1", "a", -60.0, "2026-05-01", "街口電支－全家"),
                transfer("f2", "a", -80.0, "2026-05-02", "街口電支－全家"),
                transfer("f3", "a", -45.0, "2026-05-03", "街口電支－全家"),
                transfer("cafe", "a", -120.0, "2026-05-03", "路易莎咖啡"),
            ))
            val sizes = mutableListOf<Int>()
            val batch = AiBatchClassifier { items ->
                sizes.add(items.size)
                AiBatchResult(items.associate { it.id to AiCategoryProposal(AiCategorySelection.Existing("food"), "商家") }, emptySet())
            }
            val store = ClassificationJobStore(db)
            BackgroundClassificationRunner(store, categorizer(db, AiClassifier { error("batch only") }, batch)).run(store.enqueue()!!.attemptId!!)
            assertEquals(listOf(2), sizes)
            assertEquals(listOf("food", "food", "food", "food"), listOf("f1", "f2", "f3", "cafe").map { category(db, it) })
        } finally { db.close() }
    }

    @Test fun fullReclassificationForgetsEarlierAiDecisions() = runBlocking {
        val db = fixture()
        try {
            db.transferDao().upsertAll(listOf(transfer("f1", "a", -60.0, "2026-05-01", "街口電支－全家")))
            categorizer(db, AiClassifier { AiCategoryProposal(AiCategorySelection.Existing("food"), "超商") }).applyToExistingTransactions()
            assertEquals(1, db.aiClassificationDao().identityDecisionCount())
            db.autoCategoryRuleDao().upsert(AutoCategoryRule(id = "r", name = "新規則"))
            val store = ClassificationJobStore(db)
            store.prepare(store.enqueue()!!.attemptId!!)
            assertEquals(0, db.aiClassificationDao().identityDecisionCount())
        } finally { db.close() }
    }
}
