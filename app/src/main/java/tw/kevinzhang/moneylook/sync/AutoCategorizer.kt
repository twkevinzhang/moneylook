package tw.kevinzhang.moneylook.sync

import com.google.gson.Gson
import tw.kevinzhang.moneylook.ai.*
import tw.kevinzhang.core.data.db.AiClassificationStore
import tw.kevinzhang.core.data.db.AI_UNCLASSIFIED_VERSION
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import tw.kevinzhang.core.data.classification.*
import tw.kevinzhang.core.data.db.LocalClassificationStore
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import tw.kevinzhang.core.data.db.AutoCategoryRuleDao
import tw.kevinzhang.core.data.db.AutoCategoryRuleWithTags
import tw.kevinzhang.core.data.db.CategoryDao
import tw.kevinzhang.core.data.db.TransferAnnotationDao
import tw.kevinzhang.core.data.db.TransferClassificationCandidate
import tw.kevinzhang.core.data.db.TransferDao
import tw.kevinzhang.core.data.db.AutoCategoryRuleSetDao
import tw.kevinzhang.core.data.db.AutomaticClassificationDecision
import tw.kevinzhang.core.data.db.AutomaticClassificationWriteResult
import tw.kevinzhang.core.data.db.ClassificationCatalogResetStore
import tw.kevinzhang.core.data.db.ClassificationDecisionSummary
import tw.kevinzhang.core.data.db.ClassificationTraceStore
import tw.kevinzhang.core.data.model.ClassificationOutcome
import tw.kevinzhang.core.data.model.ClassificationDetailState
import tw.kevinzhang.core.data.model.ClassificationTrigger
import tw.kevinzhang.core.data.model.AssignmentSource
import tw.kevinzhang.core.data.model.AutoCategoryRuleAction
import tw.kevinzhang.core.data.model.AutoCategoryRuleCondition
import tw.kevinzhang.core.data.model.AutoCategoryRuleConditionField
import tw.kevinzhang.core.data.model.AutoCategoryRuleConditionGroup
import tw.kevinzhang.core.data.model.AutoCategoryRuleConditionMatchMode
import tw.kevinzhang.core.data.model.AutoCategoryRuleDescriptionMatchMode
import tw.kevinzhang.core.data.model.AutoCategoryRuleAmountSign
import tw.kevinzhang.core.data.model.AutoCategoryRuleOrigin
import tw.kevinzhang.core.data.model.CategoryReportingGroup
import tw.kevinzhang.core.data.model.Transfer
import tw.kevinzhang.core.data.model.TransferAnnotation
import tw.kevinzhang.core.data.model.ClassificationRuleEvaluation
import tw.kevinzhang.core.data.model.ClassificationConditionEvaluation
import tw.kevinzhang.core.data.model.normalizeAutoCategoryRuleTextV2
import tw.kevinzhang.moneylook.schedule.ClassificationTraceMaintenanceScheduler
import java.text.Normalizer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

fun interface TransferAutoCategorizer {
    suspend fun categorizeTransferIds(transferIds: List<String>)

    /** Sync persistence overrides this to connect every decision to its ingestion run. */
    suspend fun categorizeTransferIds(transferIds: List<String>, ingestionRunId: String) {
        categorizeTransferIds(transferIds)
    }
}

/** Aggregate-only outcome for a bulk application; it intentionally contains no transaction data. */
data class AutoCategoryApplicationResult(
    val processedTransferCount: Int,
    val matchedTransferCount: Int,
    val preservedManualOverrideCount: Int,
    val pendingTransferCount: Int = 0,
    val stopReason: String? = null,
)

data class AutoCategoryApplicationProgress(
    val processedTransferCount: Int,
    val totalTransferCount: Int,
)

enum class ClassificationResetStage {
    RESETTING_CATALOG,
    RECLASSIFYING_TRANSACTIONS,
}

data class ClassificationResetProgress(
    val stage: ClassificationResetStage,
    val processedTransferCount: Int = 0,
    val totalTransferCount: Int = 0,
)

/** Evaluates enabled rules conservatively while preserving every explicit user transaction edit. */
@Singleton
class AutoCategorizer @Inject constructor(
    private val localStore: LocalClassificationStore,
    private val transferDao: TransferDao,
    private val annotationDao: TransferAnnotationDao,
    private val ruleDao: AutoCategoryRuleDao,
    private val categoryDao: CategoryDao,
    private val classificationTraceStore: ClassificationTraceStore,
    private val classificationCatalogResetStore: ClassificationCatalogResetStore,
    private val ruleSetDao: AutoCategoryRuleSetDao? = null,
    private val gson: Gson = Gson(),
    private val classificationTraceMaintenanceScheduler: ClassificationTraceMaintenanceScheduler,
    private val aiClassifier: AiClassifier? = null,
    private val aiStore: AiClassificationStore? = null,
    private val aiBatchClassifier: AiBatchClassifier? = null,
) : TransferAutoCategorizer {
    private val categorizationMutex = Mutex()

    override suspend fun categorizeTransferIds(transferIds: List<String>) =
        categorizeTransferIdsInternal(transferIds, ingestionRunId = null)

    override suspend fun categorizeTransferIds(transferIds: List<String>, ingestionRunId: String) =
        categorizeTransferIdsInternal(transferIds, ingestionRunId)

    private suspend fun categorizeTransferIdsInternal(transferIds: List<String>, ingestionRunId: String?) {
        if (transferIds.isEmpty()) return
        categorizationMutex.withLock {
            val result = runClassification(transferIds.distinct(), ingestionRunId, ClassificationTrigger.INGESTION)
            if (result.stopReason != null) throw IllegalStateException(result.stopReason)
        }
    }

    suspend fun applyToExistingTransactions(
        trigger: ClassificationTrigger = ClassificationTrigger.BULK_REAPPLY,
        onProgress: (AutoCategoryApplicationProgress) -> Unit = {},
    ): AutoCategoryApplicationResult = categorizationMutex.withLock {
        aiStore?.begin()
        val result = runClassification(aiStore?.pendingIds(), null, trigger, onProgress = onProgress)
        aiStore?.finish()
        result.copy(pendingTransferCount = aiStore?.pendingIds()?.size ?: result.pendingTransferCount)
    }

    suspend fun previewAutoClassification(): Pair<Int, Boolean> =
        (aiStore?.pendingIds()?.size ?: transferDao.classificationCount()) to (aiStore?.isFirst() == true)

    suspend fun applyBackgroundBatch(
        ids: List<String>, generation: Long, jobStore: tw.kevinzhang.core.data.db.ClassificationJobStore,
        budget: BackgroundClassificationBudget,
    ): AutoCategoryApplicationResult = categorizationMutex.withLock {
        require(ids.size <= 20)
        jobStore.requireGeneration(generation)
        check(aiBatchClassifier != null) { "Batch classifier unavailable" }
        aiStore?.begin()
        val context = BackgroundBatchContext(jobStore, generation, jobStore.current().fullReclassification, budget)
        val result = runClassification(ids, null, ClassificationTrigger.BULK_REAPPLY, background = context)
        jobStore.requireGeneration(generation)
        aiStore?.finish()
        result
    }

    suspend fun resetClassificationSystem(onProgress: (ClassificationResetProgress) -> Unit = {}): AutoCategoryApplicationResult =
        categorizationMutex.withLock {
            onProgress(ClassificationResetProgress(ClassificationResetStage.RESETTING_CATALOG))
            classificationCatalogResetStore.resetToDefaults()
            runClassification(null, null, ClassificationTrigger.CATALOG_RESET) {
                onProgress(ClassificationResetProgress(ClassificationResetStage.RECLASSIFYING_TRANSACTIONS,
                    it.processedTransferCount, it.totalTransferCount))
            }
        }

    suspend fun resumeAutomaticCategorization(transferId: String) = categorizationMutex.withLock {
        annotationDao.resumeAutomaticClassification(transferId)
        runClassification(listOf(transferId), null, ClassificationTrigger.RESUME)
        Unit
    }

    private suspend fun runClassification(
        requestedIds: List<String>?, runId: String?, trigger: ClassificationTrigger,
        background: BackgroundBatchContext? = null,
        onProgress: (AutoCategoryApplicationProgress) -> Unit = {},
    ): AutoCategoryApplicationResult = run {
        localStore.snapshot { localStore.refreshExamples() }
        val budget = ClassificationBudget()
        val owned = localStore.ownedAccounts()
        val sourceManifests = mutableMapOf<String, String?>()
        val canTransfer = categoryDao.getById(INTERNAL_TRANSFER_CATEGORY_ID)?.reportingGroup == CategoryReportingGroup.EXCLUDED
        val pairs = if (canTransfer) internalTransferPairs(transferDao.pairingFacts()) else emptyMap()
        // A newly synced side turns its already-classified counterpart into an own-account transfer too.
        val ids = if (requestedIds != null && trigger == ClassificationTrigger.INGESTION)
            (requestedIds + requestedIds.mapNotNull(pairs::get)).distinct() else requestedIds
        val rules = ruleDao.getEnabledInPriorityOrder().filter {
            it.rule.categoryId != INTERNAL_TRANSFER_CATEGORY_ID && !it.rule.isDefault && it.rule.origin != AutoCategoryRuleOrigin.PUBLIC_DEFAULT
        }
        val ruleContents = ruleSetDao?.getAll().orEmpty().associate { it.id to it.contentSha256 }
        val total = ids?.size ?: transferDao.classificationCount()
        var processed = 0
        var matched = 0
        var preserved = 0
        var after = ""
        var offset = 0
        onProgress(AutoCategoryApplicationProgress(0, total))
        while (true) {
            coroutineContext.ensureActive()
            val page = if (ids == null) transferDao.classificationPage(after, 250)
                else transferDao.classificationByIds(ids.subList(offset, minOf(offset + 250, ids.size)))
            if (page.isEmpty() && (ids == null || offset >= ids.size)) break
            if (ids != null) {
                val present = page.mapTo(mutableSetOf()) { it.transfer.id }
                ids.subList(offset, minOf(offset + 250, ids.size)).filterNot { it in present }.forEach { id ->
                    if (background == null) aiStore?.skip(id)
                    else background.store.guarded(background.generation, id) { aiStore?.skip(id) }
                }
            }
            for (extensionId in page.map { it.transfer.extensionId }.distinct()) {
                if (extensionId !in sourceManifests) sourceManifests[extensionId] = localStore.sourceManifestId(extensionId)
            }
            val ownIds = if (canTransfer) page.filter { it.transfer.id in pairs || matchesOwnedAccount(it.transfer, owned, sourceManifests[it.transfer.extensionId]) }.mapTo(mutableSetOf()) { it.transfer.id } else emptySet()
            val before = processed
            val result = categorize(page, ownIds, runId, trigger, ruleContents, rules, budget, background) {
                onProgress(AutoCategoryApplicationProgress(before + it, total))
            }
            processed += result.processedTransferCount
            matched += result.matchedTransferCount
            preserved += result.preservedManualOverrideCount
            if (budget.stopReason != null) break
            if (page.isNotEmpty()) after = page.last().transfer.id
            offset += 250
            if (ids != null && offset >= ids.size) break
        }
        AutoCategoryApplicationResult(processed, matched, preserved, stopReason = budget.stopReason ?: if (budget.failed > 0) "${budget.failed} 筆 AI 回應無效，仍待分類" else null)
    }

    private suspend fun categorize(
        candidates: List<TransferClassificationCandidate>,
        internalTransferIds: Set<String>,
        ingestionRunId: String?,
        trigger: ClassificationTrigger,
        ruleSetContentById: Map<String, String>,
        enabledRules: List<AutoCategoryRuleWithTags>,
        budget: ClassificationBudget,
        background: BackgroundBatchContext? = null,
        onProgress: ((processedTransferCount: Int) -> Unit)? = null,
    ): AutoCategoryApplicationResult {
        if (candidates.isEmpty()) {
            return AutoCategoryApplicationResult(
                processedTransferCount = 0,
                matchedTransferCount = 0,
                preservedManualOverrideCount = 0,
            )
        }
        val expectedSnapshots = mutableMapOf<String, TransferAnnotation?>()
        val batchInputs = mutableListOf<AiBatchItem>()
        val batchTransferIds = mutableMapOf<String, MutableList<String>>()
        val batchIdentities = mutableMapOf<Pair<String, Int>, String>()
        val rememberedResults = mutableMapOf<String, tw.kevinzhang.core.data.model.AiCategoryProposal>()
        if (background != null) {
            background.store.requireGeneration(background.generation)
            val catalog = categoryDao.observeAll().first()
            for (candidate in candidates) {
                val transfer = candidate.transfer
                val expected = annotationDao.getByTransferIds(listOf(transfer.id)).singleOrNull()
                expectedSnapshots[transfer.id] = expected
                val legacy = aiStore?.legacy(transfer.id)
                val staleLegacy = legacy != null && (expected?.categoryId != legacy.categoryId || expected?.autoRuleId != legacy.ruleId || expected?.autoRuleSetId != legacy.ruleSetId)
                if (expected?.manualOverride == true || transfer.id in internalTransferIds || staleLegacy) continue
                val forceAi = legacy != null && !background.fullReclassification
                val decision = if (forceAi) null else enabledRules.evaluateClassification(candidate).decision as? ClassificationDecision.AutoApply
                val learned = if (forceAi) null else localStore.learned(transfer)
                val local = learned ?: decision?.evaluation?.ruleWithTags?.rule?.categoryId
                val history = if (forceAi || local != null) null else localStore.history(transfer)
                if (local == null && history == null) {
                    val remembered = aiStore?.remembered(transfer)
                    val identity = aiIdentityKey(transfer)
                    val sameMerchant = identity?.let(batchIdentities::get)
                    when {
                        remembered != null -> rememberedResults[transfer.id] = remembered
                        sameMerchant != null -> batchTransferIds.getValue(sameMerchant).add(transfer.id)
                        else -> {
                            val opaqueId = "item-${batchInputs.size}"
                            batchTransferIds[opaqueId] = mutableListOf(transfer.id)
                            identity?.let { batchIdentities[it] = opaqueId }
                            batchInputs.add(AiBatchItem(opaqueId, aiInput(candidate, catalog)))
                        }
                    }
                }
            }
        }
        val batchResults = if (background != null && batchInputs.isNotEmpty()) {
            classifyBackgroundInputs(batchInputs, background).flatMap { (id, proposal) ->
                batchTransferIds[id].orEmpty().map { it to proposal }
            }.toMap() + rememberedResults
        } else rememberedResults
        var matchedTransferCount = 0
        var preservedManualOverrideCount = 0
        var processedTransferCount = 0

        for ((extensionId, extensionCandidates) in candidates.groupBy { it.transfer.extensionId }) {
            if (budget.stopReason != null) break
            val executionId = classificationTraceStore.startExecution(
                extensionId = extensionId,
                trigger = trigger,
                runId = ingestionRunId,
            )
            try {
                for (candidate in extensionCandidates) {
                    val transfer = candidate.transfer
                    val expected = if (background == null) annotationDao.getByTransferIds(listOf(transfer.id)).singleOrNull() else expectedSnapshots[transfer.id]
                    val legacy = aiStore?.legacy(transfer.id)
                    if (legacy != null && trigger == ClassificationTrigger.INGESTION) continue
                    if (legacy != null && (expected?.manualOverride == true || expected?.categoryId != legacy.categoryId ||
                            expected?.autoRuleId != legacy.ruleId || expected?.autoRuleSetId != legacy.ruleSetId)) {
                        if (background == null) aiStore?.skip(transfer.id)
                        else background.store.guarded(background.generation, transfer.id) { aiStore?.skip(transfer.id) }
                        processedTransferCount++
                        continue
                    }
                    val forceAi = legacy != null && background?.fullReclassification != true
                    val isInternalTransfer = transfer.id in internalTransferIds
                    val evaluation = if (isInternalTransfer || forceAi) {
                        ClassificationEvaluation.empty()
                    } else {
                        enabledRules.evaluateClassification(candidate)
                    }
                    val decision = evaluation.decision
                    val match = decision as? ClassificationDecision.AutoApply
                    val learned = if (!isInternalTransfer && !forceAi) localStore.learned(transfer) else null
                    val choice = when {
                        isInternalTransfer -> LocalCategoryChoice(INTERNAL_TRANSFER_CATEGORY_ID, LocalDecisionSource.OWN_ACCOUNT, "OWNED_ACCOUNT_MATCH")
                        learned != null -> learned
                        match?.evaluation?.ruleWithTags?.rule?.categoryId != null -> LocalCategoryChoice(
                            match.evaluation.ruleWithTags.rule.categoryId!!, LocalDecisionSource.RULE, "RULE_MATCH")
                        else -> if (forceAi) null else localStore.history(transfer)
                    }
                    var proposal: tw.kevinzhang.core.data.model.AiCategoryProposal? = null
                    if (background != null && choice == null && expected?.manualOverride != true) {
                        proposal = batchResults[transfer.id]
                        if (proposal == null) { budget.failed++; processedTransferCount++; onProgress?.invoke(processedTransferCount); continue }
                    } else if (choice == null && expected?.manualOverride != true && aiClassifier != null &&
                        aiStore?.remembered(transfer)?.also { proposal = it } == null) {
                        if (!budget.canRequest()) break
                        try {
                            budget.requests++
                            proposal = withTimeout(budget.remainingMillis().coerceAtMost(60_000L)) {
                                aiClassifier.classify(aiInput(candidate, categoryDao.observeAll().first()))
                            }
                        } catch (_: TimeoutCancellationException) {
                            budget.stopReason = "AI 連線逾時，已保存進度，可再次接續"
                            break
                        } catch (e: AiClassificationException) {
                            if (e.code != AiFailureCode.INVALID_RESPONSE) {
                                budget.stopReason = e.message
                                break
                            }
                            processedTransferCount++
                            budget.failed++
                            onProgress?.invoke(processedTransferCount)
                            continue
                        }
                    }
                    val outcome = if (choice != null || match != null || proposal != null) ClassificationOutcome.AUTO_APPLIED else ClassificationOutcome.NO_MATCH
                    val trace = evaluation.materializeTrace(
                        transfer = transfer,
                        selectedRuleId = match?.takeIf { choice?.source == LocalDecisionSource.RULE }?.evaluation?.ruleWithTags?.rule?.id,
                        ingestionRunId = ingestionRunId,
                        executionId = executionId,
                        trigger = trigger,
                    )
                    val automaticDecision = AutomaticClassificationDecision(
                            transferId = transfer.id,
                            extensionId = transfer.extensionId,
                            categoryId = choice?.categoryId,
                            localSource = choice?.source?.name ?: "UNCLASSIFIED",
                            localReason = choice?.reason ?: "INSUFFICIENT_EVIDENCE",
                            tagIds = if (
                                isInternalTransfer || outcome != ClassificationOutcome.AUTO_APPLIED
                            ) {
                                emptySet()
                            } else {
                                match?.evaluation?.ruleWithTags?.tags
                                    ?.mapTo(mutableSetOf()) { it.id }
                                    .orEmpty()
                            },
                            runId = ingestionRunId,
                            trigger = trigger,
                            outcome = outcome,
                            ruleId = match?.takeIf { choice?.source == LocalDecisionSource.RULE }?.evaluation?.ruleWithTags?.rule?.id,
                            ruleSetId = match?.takeIf { choice?.source == LocalDecisionSource.RULE }?.evaluation?.ruleWithTags?.rule?.ruleSetId,
                            ruleContentSha256 = match?.takeIf { choice?.source == LocalDecisionSource.RULE }?.evaluation?.ruleWithTags?.contentSha256(),
                            ruleSetContentSha256 = match?.takeIf { choice?.source == LocalDecisionSource.RULE }?.evaluation?.ruleWithTags?.rule?.ruleSetId
                                ?.let(ruleSetContentById::get),
                            matchScore = match?.takeIf { choice?.source == LocalDecisionSource.RULE }?.evaluation?.score,
                            classifierVersion = CLASSIFIER_VERSION,
                            classificationExecutionId = executionId,
                        )
                    suspend fun write(decision: AutomaticClassificationDecision) = classificationTraceStore.apply(
                        decision = decision,
                        summary = evaluation.summary(trace),
                        ruleEvaluations = trace.rules,
                        conditionEvaluations = trace.conditions,
                    )
                    suspend fun guardedWrite() = if (aiStore != null) aiStore.guarded(transfer, expected) {
                        val ai = proposal
                        if (ai != null) {
                            val categoryId = try { aiStore.resolve(ai) } catch (_: IllegalArgumentException) {
                                throw AiClassificationException(AiFailureCode.INVALID_RESPONSE)
                            }
                            write(automaticDecision.copy(categoryId = categoryId, localSource = "AI", localReason = listOfNotNull(ai.provider, ai.model, ai.reason).joinToString(" / "),
                                classifierVersion = if (categoryId == null) AI_UNCLASSIFIED_VERSION else "ai-v1"))
                                .also { if (it == AutomaticClassificationWriteResult.APPLIED) aiStore.remember(transfer, categoryId) }
                        } else write(automaticDecision)
                    } else write(automaticDecision)
                    val writeResult = try {
                        if (background == null) guardedWrite()
                        else background.store.guarded(background.generation, transfer.id) { guardedWrite() }
                    } catch (e: AiClassificationException) {
                        if (e.code != AiFailureCode.INVALID_RESPONSE) throw e
                        budget.failed++
                        processedTransferCount++
                        onProgress?.invoke(processedTransferCount)
                        continue
                    }
                    when (writeResult) {
                        AutomaticClassificationWriteResult.APPLIED -> matchedTransferCount += 1
                        AutomaticClassificationWriteResult.PRESERVED_MANUAL ->
                            preservedManualOverrideCount += 1
                        AutomaticClassificationWriteResult.RECORDED_ONLY -> Unit
                    }
                    processedTransferCount += 1
                    if (processedTransferCount % CLASSIFICATION_PROGRESS_BATCH_SIZE == 0 ||
                        processedTransferCount == candidates.size
                    ) {
                        onProgress?.invoke(processedTransferCount)
                    }
                }
                classificationTraceStore.completeExecution(executionId)
                wakeTraceMaintenance()
            } catch (e: CancellationException) {
                markExecutionFailed(executionId)
                throw e
            } catch (e: Exception) {
                markExecutionFailed(executionId)
                throw e
            }
        }
        return AutoCategoryApplicationResult(
            processedTransferCount = processedTransferCount,
            matchedTransferCount = matchedTransferCount,
            preservedManualOverrideCount = preservedManualOverrideCount,
        )
    }

    private suspend fun markExecutionFailed(executionId: String) {
        withContext(NonCancellable) {
            runCatching { classificationTraceStore.failExecution(executionId) }
            wakeTraceMaintenance()
        }
    }

    private suspend fun classifyBackgroundInputs(items: List<AiBatchItem>, context: BackgroundBatchContext): Map<String, tw.kevinzhang.core.data.model.AiCategoryProposal> {
        if (items.isEmpty() || !context.budget.reserveRequest()) return emptyMap()
        context.store.requireGeneration(context.generation)
        return try {
            withTimeout(context.budget.remainingMillis().coerceIn(1L, 60_000L)) {
                aiBatchClassifier!!.classifyBatch(items).proposals
            }
        } catch (error: BatchTooLargeException) {
            if (items.size == 1) emptyMap() else {
                val middle = items.size / 2
                classifyBackgroundInputs(items.take(middle), context) + classifyBackgroundInputs(items.drop(middle), context)
            }
        } catch (_: TimeoutCancellationException) {
            context.budget.stopReason = "AI 連線逾時，已保存進度，可再次接續"; emptyMap()
        } catch (error: AiClassificationException) {
            if (error.code == AiFailureCode.INVALID_RESPONSE && items.size > 1) {
                val middle = items.size / 2
                classifyBackgroundInputs(items.take(middle), context) + classifyBackgroundInputs(items.drop(middle), context)
            } else {
                if (error.code != AiFailureCode.INVALID_RESPONSE) context.budget.stopReason = error.code.message
                emptyMap()
            }
        }
    }

    private fun wakeTraceMaintenance() {
        runCatching { classificationTraceMaintenanceScheduler.wake() }
    }

    private fun ClassificationEvaluation.materializeTrace(
        transfer: Transfer,
        selectedRuleId: String?,
        ingestionRunId: String?,
        executionId: String,
        trigger: ClassificationTrigger,
    ): EvaluationTrace {
        val evaluatedAt = System.currentTimeMillis()
        val conditionRows = mutableListOf<ClassificationConditionEvaluation>()
        val ruleRows = rules.asSequence()
            .filter(EvaluatedRule::matched)
            .map { evaluatedRule ->
                val ruleWithTags = evaluatedRule.ruleWithTags
                val evaluationId = UUID.randomUUID().toString()
                evaluatedRule.conditionEvaluations.forEach { conditionEvaluation ->
                    val condition = conditionEvaluation.condition
                    conditionRows += ClassificationConditionEvaluation(
                        id = UUID.randomUUID().toString(),
                        ruleEvaluationId = evaluationId,
                        transferId = transfer.id,
                        evaluatedAt = evaluatedAt,
                        position = condition.position,
                        conditionGroup = condition.conditionGroup.name,
                        field = condition.field.name,
                        matchMode = condition.matchMode.name,
                        pattern = condition.pattern,
                        candidateValuesJson = gson.toJson(conditionEvaluation.candidateValues),
                        matched = conditionEvaluation.match.matched,
                    )
                }
                ClassificationRuleEvaluation(
                    id = evaluationId,
                    runId = ingestionRunId,
                    transferId = transfer.id,
                    extensionId = transfer.extensionId,
                    evaluatedAt = evaluatedAt,
                    trigger = trigger,
                    ruleId = ruleWithTags.rule.id,
                    ruleSetId = ruleWithTags.rule.ruleSetId,
                    ruleContentSha256 = ruleWithTags.contentSha256(),
                    scopeMatched = evaluatedRule.scopeMatched,
                    conditionsMatched = evaluatedRule.conditionsMatched,
                    categoryCompatible = evaluatedRule.categoryCompatible,
                    matched = evaluatedRule.matched,
                    selected = ruleWithTags.rule.id == selectedRuleId,
                    score = evaluatedRule.score,
                    reasonCode = if (ruleWithTags.rule.id == selectedRuleId) {
                        "SELECTED"
                    } else {
                        "MATCHED_NOT_SELECTED"
                    },
                    classifierVersion = CLASSIFIER_VERSION,
                    classificationExecutionId = executionId,
                )
            }
            .toList()
        return EvaluationTrace(ruleRows, conditionRows)
    }

    private fun ClassificationEvaluation.summary(trace: EvaluationTrace) =
        ClassificationDecisionSummary(
            evaluatedRuleCount = rules.size,
            matchedRuleCount = rules.count(EvaluatedRule::matched),
            retainedRuleCount = trace.rules.size,
            unusableRuleCount = rules.count { it.reason == RuleEvaluationReason.UNUSABLE_RULE },
            scopeMismatchCount = rules.count { it.reason == RuleEvaluationReason.SCOPE_MISMATCH },
            conditionMismatchCount = rules.count {
                it.reason == RuleEvaluationReason.CONDITION_MISMATCH
            },
            categoryIncompatibleCount = rules.count {
                it.reason == RuleEvaluationReason.CATEGORY_INCOMPATIBLE
            },
            evaluatedConditionCount = rules.sumOf { it.conditionEvaluations.size },
            matchedConditionCount = rules.sumOf { evaluatedRule ->
                evaluatedRule.conditionEvaluations.count { it.match.matched }
            },
            retainedConditionCount = trace.conditions.size,
            detailState = if (trace.rules.isEmpty()) {
                ClassificationDetailState.SUMMARY_ONLY
            } else {
                ClassificationDetailState.REDUCED
            },
        )

    private data class EvaluationTrace(
        val rules: List<ClassificationRuleEvaluation>,
        val conditions: List<ClassificationConditionEvaluation>,
    )


}

/**
 * Returns both directions of every unambiguous internal-transfer pair.
 *
 * A candidate edge must be the only possible edge for both transactions. This mutual-uniqueness
 * rule intentionally leaves every one-to-many or many-to-many group unclassified instead of using
 * ordering or a greedy tie-breaker that could turn an ordinary payment into an account transfer.
 */
private const val INTERNAL_TRANSFER_CATEGORY_ID = "transfer-account"
private const val CLASSIFICATION_PROGRESS_BATCH_SIZE = 25

/**
 * Evaluates every matching rule before selecting an automatic action.  Rule priority only breaks
 * ties inside one category; it must never hide materially conflicting classifications.
 */
internal fun List<AutoCategoryRuleWithTags>.classificationDecision(
    candidate: TransferClassificationCandidate,
): ClassificationDecision? = evaluateClassification(candidate).decision

private data class ClassificationEvaluation(
    val rules: List<EvaluatedRule>,
    val decision: ClassificationDecision?,
) {
    companion object {
        fun empty() = ClassificationEvaluation(emptyList(), null)
    }
}

private enum class RuleEvaluationReason {
    MATCHED,
    UNUSABLE_RULE,
    SCOPE_MISMATCH,
    CONDITION_MISMATCH,
    CATEGORY_INCOMPATIBLE,
}

private data class EvaluatedCondition(
    val condition: AutoCategoryRuleCondition,
    val candidateValues: List<String>,
    val match: ConditionMatch,
)

private data class EvaluatedRule(
    val ruleWithTags: AutoCategoryRuleWithTags,
    val scopeMatched: Boolean,
    val conditionsMatched: Boolean,
    val categoryCompatible: Boolean,
    val score: Int?,
    val reason: RuleEvaluationReason,
    val conditionEvaluations: List<EvaluatedCondition>,
) {
    val matched: Boolean = reason == RuleEvaluationReason.MATCHED
}

/**
 * Evaluates each rule and condition exactly once. Persistence retains only the aggregate reason
 * for non-matching rules and materializes details solely for matched candidates.
 */
private fun List<AutoCategoryRuleWithTags>.evaluateClassification(
    candidate: TransferClassificationCandidate,
): ClassificationEvaluation {
    val evaluatedRules = map { ruleWithTags -> ruleWithTags.evaluateOnce(candidate) }
    val matchedEvaluations = evaluatedRules.asSequence()
        .filter(EvaluatedRule::matched)
        .map { evaluatedRule ->
            RuleEvaluation(
                ruleWithTags = evaluatedRule.ruleWithTags,
                score = checkNotNull(evaluatedRule.score),
            )
        }
        .toList()
    return ClassificationEvaluation(
        rules = evaluatedRules,
        decision = matchedEvaluations.classificationDecision(),
    )
}

private fun AutoCategoryRuleWithTags.evaluateOnce(
    candidate: TransferClassificationCandidate,
): EvaluatedRule {
    if (!isUsableRule(this)) {
        return EvaluatedRule(
            ruleWithTags = this,
            scopeMatched = false,
            conditionsMatched = false,
            categoryCompatible = false,
            score = null,
            reason = RuleEvaluationReason.UNUSABLE_RULE,
            conditionEvaluations = emptyList(),
        )
    }
    if (!scopeMatches(candidate)) {
        return EvaluatedRule(
            ruleWithTags = this,
            scopeMatched = false,
            conditionsMatched = false,
            categoryCompatible = false,
            score = null,
            reason = RuleEvaluationReason.SCOPE_MISMATCH,
            conditionEvaluations = emptyList(),
        )
    }

    val conditionEvaluations = conditions.map { condition ->
        condition.evaluateOnce(candidate)
    }
    val conditionScore = if (conditions.isEmpty()) {
        legacyMatchScore(candidate.transfer)
    } else {
        conditionEvaluations.matchScore()
    }
    if (conditionScore == null) {
        return EvaluatedRule(
            ruleWithTags = this,
            scopeMatched = true,
            conditionsMatched = false,
            categoryCompatible = false,
            score = null,
            reason = RuleEvaluationReason.CONDITION_MISMATCH,
            conditionEvaluations = conditionEvaluations,
        )
    }

    val categoryCompatible = categoryIsCompatibleWith(candidate.transfer)
    if (!categoryCompatible) {
        return EvaluatedRule(
            ruleWithTags = this,
            scopeMatched = true,
            conditionsMatched = true,
            categoryCompatible = false,
            score = null,
            reason = RuleEvaluationReason.CATEGORY_INCOMPATIBLE,
            conditionEvaluations = conditionEvaluations,
        )
    }
    return EvaluatedRule(
        ruleWithTags = this,
        scopeMatched = true,
        conditionsMatched = true,
        categoryCompatible = true,
        score = conditionScore + rule.scopeScore() + rule.originScore(),
        reason = RuleEvaluationReason.MATCHED,
        conditionEvaluations = conditionEvaluations,
    )
}

private fun List<RuleEvaluation>.classificationDecision(): ClassificationDecision? {
    val evaluations = this
    if (evaluations.isEmpty()) return null
    if (evaluations.any { it.ruleWithTags.rule.action == AutoCategoryRuleAction.ABSTAIN }) {
        return ClassificationDecision.Abstain
    }

    val bestByCategory = evaluations
        .groupBy { it.ruleWithTags.rule.categoryId ?: "__tags:${it.ruleWithTags.rule.id}" }
        .values
        .map { choices -> choices.sortedWith(ruleEvaluationComparator).first() }
        .sortedWith(ruleEvaluationComparator)
    val winning = bestByCategory.first()
    val categoryChoices = bestByCategory.filter { it.ruleWithTags.rule.categoryId != null }
    if (
        categoryChoices.size > 1 &&
        categoryChoices[0].score - categoryChoices[1].score < MIN_CATEGORY_MARGIN
    ) {
        return ClassificationDecision.Abstain
    }
    return when (winning.ruleWithTags.rule.action) {
        AutoCategoryRuleAction.AUTO_APPLY -> ClassificationDecision.AutoApply(winning)
        AutoCategoryRuleAction.ABSTAIN -> ClassificationDecision.Abstain
    }
}

private fun AutoCategoryRuleCondition.evaluateOnce(
    candidate: TransferClassificationCandidate,
): EvaluatedCondition {
    val candidateValues = candidate.facts(field)
    return EvaluatedCondition(
        condition = this,
        candidateValues = candidateValues,
        match = matches(candidateValues),
    )
}

internal sealed interface ClassificationDecision {
    data class AutoApply(val evaluation: RuleEvaluation) : ClassificationDecision
    data object Abstain : ClassificationDecision
}

internal data class RuleEvaluation(
    val ruleWithTags: AutoCategoryRuleWithTags,
    val score: Int,
)

private val ruleEvaluationComparator = compareByDescending<RuleEvaluation> { it.score }
    .thenBy { it.ruleWithTags.rule.priority }
    .thenBy { it.ruleWithTags.rule.id }

private fun AutoCategoryRuleWithTags.scopeMatches(candidate: TransferClassificationCandidate): Boolean {
    val rule = rule
    val transfer = candidate.transfer
    val amountSignMatches = when (rule.amountSign) {
        AutoCategoryRuleAmountSign.ANY -> true
        AutoCategoryRuleAmountSign.POSITIVE -> transfer.amount > 0.0
        AutoCategoryRuleAmountSign.NEGATIVE -> transfer.amount < 0.0
    }
    val absoluteAmount = abs(transfer.amount)
    return amountSignMatches &&
        (rule.minAbsoluteAmount?.let { absoluteAmount >= it } ?: true) &&
        (rule.maxAbsoluteAmount?.let { absoluteAmount <= it } ?: true) &&
        (rule.accountId == null || transfer.accountId == rule.accountId) &&
        (rule.accountKind == null || rule.accountKind == candidate.accountKind) &&
        (rule.extensionId == null || rule.extensionId == transfer.extensionId)
}

private fun AutoCategoryRuleWithTags.categoryIsCompatibleWith(transfer: Transfer): Boolean {
    val categoryId = rule.categoryId ?: return true
    val category = category ?: return false
    return when {
        transfer.amount > 0.0 -> category.reportingGroup == CategoryReportingGroup.INCOME ||
            category.reportingGroup == CategoryReportingGroup.EXCLUDED
        transfer.amount < 0.0 -> category.reportingGroup == CategoryReportingGroup.EXPENSE ||
            category.reportingGroup == CategoryReportingGroup.EXCLUDED
        else -> category.reportingGroup == CategoryReportingGroup.EXCLUDED
    }
}

private fun List<EvaluatedCondition>.matchScore(): Int? {
    val byGroup = groupBy { it.condition.conditionGroup }
    val includeAll = byGroup[AutoCategoryRuleConditionGroup.INCLUDE_ALL].orEmpty()
    val includeAny = byGroup[AutoCategoryRuleConditionGroup.INCLUDE_ANY].orEmpty()
    val excludeAny = byGroup[AutoCategoryRuleConditionGroup.EXCLUDE_ANY].orEmpty()
    val allMatches = includeAll.map(EvaluatedCondition::match)
    if (allMatches.any { !it.matched }) return null
    val anyMatches = includeAny.map(EvaluatedCondition::match)
    if (includeAny.isNotEmpty() && anyMatches.none { it.matched }) return null
    if (excludeAny.any { it.match.matched }) return null

    val positiveMatches = allMatches + anyMatches.filter(ConditionMatch::matched)
    if (positiveMatches.isEmpty()) return null
    val evidence = positiveMatches.maxOf(ConditionMatch::score)
    val includeAllBonus = ((allMatches.count(ConditionMatch::matched) - 1).coerceAtLeast(0) * 5)
        .coerceAtMost(MAX_INCLUDE_ALL_BONUS)
    return evidence + includeAllBonus
}

private data class ConditionMatch(val matched: Boolean, val score: Int = 0)

private fun AutoCategoryRuleCondition.matches(candidateValues: List<String>): ConditionMatch {
    val normalize = if (field == AutoCategoryRuleConditionField.LEGACY_ANY_TEXT) {
        ::normalizeLegacyAutoCategoryRuleText
    } else {
        ::normalizeAutoCategoryRuleTextV2
    }
    val expected = normalize(pattern)
    if (expected.isBlank()) return ConditionMatch(false)
    val matched = candidateValues
        .asSequence()
        .map(normalize)
        .filter(String::isNotBlank)
        .any { actual ->
            when (matchMode) {
                AutoCategoryRuleConditionMatchMode.EXACT -> actual == expected
                AutoCategoryRuleConditionMatchMode.TOKEN -> actual.tokensContain(expected)
                AutoCategoryRuleConditionMatchMode.CONTAINS -> actual.contains(expected)
            }
        }
    return ConditionMatch(matched, if (matched) evidenceScore(field, matchMode) else 0)
}

private fun TransferClassificationCandidate.facts(field: AutoCategoryRuleConditionField): List<String> = when (field) {
    AutoCategoryRuleConditionField.LEGACY_ANY_TEXT ->
        listOf(transfer.description, transfer.memo, transfer.type.orEmpty())
    AutoCategoryRuleConditionField.SEARCHABLE_TEXT -> listOf(
        transfer.description,
        transfer.memo,
        transfer.type.orEmpty(),
        transfer.merchantName.orEmpty(),
        transfer.counterpartyName.orEmpty(),
        transfer.purpose.orEmpty(),
        transfer.channel.orEmpty(),
        transfer.referenceNumber.orEmpty(),
        transfer.merchantLocation.orEmpty(),
    )
    AutoCategoryRuleConditionField.DESCRIPTION -> listOf(transfer.description)
    AutoCategoryRuleConditionField.MEMO -> listOf(transfer.memo)
    AutoCategoryRuleConditionField.TYPE -> listOf(transfer.type.orEmpty())
    AutoCategoryRuleConditionField.STATUS -> listOf(transfer.status.orEmpty())
    AutoCategoryRuleConditionField.MERCHANT_NAME -> listOf(transfer.merchantName.orEmpty())
    AutoCategoryRuleConditionField.MERCHANT_CATEGORY_CODE -> listOf(transfer.merchantCategoryCode.orEmpty())
    AutoCategoryRuleConditionField.COUNTERPARTY_NAME -> listOf(transfer.counterpartyName.orEmpty())
    AutoCategoryRuleConditionField.PURPOSE -> listOf(transfer.purpose.orEmpty())
    AutoCategoryRuleConditionField.CHANNEL -> listOf(transfer.channel.orEmpty())
    AutoCategoryRuleConditionField.TRANSACTION_CODE -> listOf(
        transfer.transactionCode.orEmpty(),
        transfer.type.orEmpty(),
    )
    AutoCategoryRuleConditionField.REFERENCE_NUMBER -> listOf(transfer.referenceNumber.orEmpty())
    AutoCategoryRuleConditionField.MERCHANT_LOCATION -> listOf(transfer.merchantLocation.orEmpty())
}

private fun String.tokensContain(expected: String): Boolean {
    val actualTokens = split(' ').filter(String::isNotBlank).toSet()
    return expected.split(' ').filter(String::isNotBlank).all(actualTokens::contains)
}

private fun evidenceScore(
    field: AutoCategoryRuleConditionField,
    mode: AutoCategoryRuleConditionMatchMode,
): Int = when (field) {
    AutoCategoryRuleConditionField.MERCHANT_NAME,
    AutoCategoryRuleConditionField.MERCHANT_CATEGORY_CODE,
    AutoCategoryRuleConditionField.COUNTERPARTY_NAME,
    AutoCategoryRuleConditionField.PURPOSE,
    AutoCategoryRuleConditionField.CHANNEL,
    AutoCategoryRuleConditionField.TRANSACTION_CODE,
    AutoCategoryRuleConditionField.REFERENCE_NUMBER,
    AutoCategoryRuleConditionField.MERCHANT_LOCATION,
    -> when (mode) {
        AutoCategoryRuleConditionMatchMode.EXACT -> 100
        AutoCategoryRuleConditionMatchMode.TOKEN -> 80
        AutoCategoryRuleConditionMatchMode.CONTAINS -> 70
    }
    AutoCategoryRuleConditionField.SEARCHABLE_TEXT,
    AutoCategoryRuleConditionField.DESCRIPTION,
    AutoCategoryRuleConditionField.MEMO,
    AutoCategoryRuleConditionField.TYPE,
    AutoCategoryRuleConditionField.STATUS,
    -> when (mode) {
        AutoCategoryRuleConditionMatchMode.EXACT -> 90
        AutoCategoryRuleConditionMatchMode.TOKEN -> 70
        AutoCategoryRuleConditionMatchMode.CONTAINS -> 60
    }
    AutoCategoryRuleConditionField.LEGACY_ANY_TEXT -> when (mode) {
        AutoCategoryRuleConditionMatchMode.EXACT -> 65
        AutoCategoryRuleConditionMatchMode.TOKEN,
        AutoCategoryRuleConditionMatchMode.CONTAINS,
        -> 50
    }
}

private fun AutoCategoryRuleWithTags.legacyMatchScore(transfer: Transfer): Int? =
    if (matchesLegacy(transfer)) {
        if (rule.descriptionContains.isNullOrBlank()) {
            0
        } else {
            when (rule.descriptionMatchMode) {
                AutoCategoryRuleDescriptionMatchMode.EXACT -> 65
                AutoCategoryRuleDescriptionMatchMode.CONTAINS -> 50
            }
        }
    } else {
        null
    }

/** Legacy rule rows preserve the historical description/memo/type matching contract. */
private fun AutoCategoryRuleWithTags.matchesLegacy(transfer: Transfer): Boolean {
    val candidateAmount = abs(transfer.amount)
    val descriptionMatches = rule.descriptionContains
        ?.takeIf(String::isNotBlank)
        ?.let { expected ->
            val normalizedExpected = normalizeLegacyAutoCategoryRuleText(expected)
            if (normalizedExpected.isEmpty()) return@let false
            val normalizedFields = listOf(transfer.description, transfer.memo, transfer.type.orEmpty())
                .map(::normalizeLegacyAutoCategoryRuleText)
            when (rule.descriptionMatchMode) {
                AutoCategoryRuleDescriptionMatchMode.CONTAINS ->
                    normalizedFields.any { it.contains(normalizedExpected) }
                AutoCategoryRuleDescriptionMatchMode.EXACT ->
                    normalizedFields.any { it == normalizedExpected }
            }
        }
        ?: true
    val amountSignMatches = when (rule.amountSign) {
        AutoCategoryRuleAmountSign.ANY -> true
        AutoCategoryRuleAmountSign.POSITIVE -> transfer.amount > 0.0
        AutoCategoryRuleAmountSign.NEGATIVE -> transfer.amount < 0.0
    }
    return descriptionMatches &&
        amountSignMatches &&
        (rule.minAbsoluteAmount?.let { candidateAmount >= it } ?: true) &&
        (rule.maxAbsoluteAmount?.let { candidateAmount <= it } ?: true) &&
        (rule.accountId == null || transfer.accountId == rule.accountId)
}

/** Retained for the v1 unit tests and callers while persisted v1 rows are migrated lazily. */
internal fun AutoCategoryRuleWithTags.matches(transfer: Transfer): Boolean = matchesLegacy(transfer)

/** v1 punctuation-removal behaviour is frozen for persisted legacy rules. */
internal fun normalizeLegacyAutoCategoryRuleText(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .filter(Char::isLetterOrDigit)

internal fun isUsableRule(ruleWithTags: AutoCategoryRuleWithTags): Boolean {
    val rule = ruleWithTags.rule
    val hasCondition = ruleWithTags.conditions.isNotEmpty() || !rule.descriptionContains.isNullOrBlank() ||
        rule.amountSign != AutoCategoryRuleAmountSign.ANY ||
        rule.minAbsoluteAmount != null ||
        rule.maxAbsoluteAmount != null ||
        rule.accountId != null ||
        rule.accountKind != null ||
        rule.extensionId != null
    val hasAction = rule.categoryId != null || ruleWithTags.tags.isNotEmpty() ||
        rule.action == AutoCategoryRuleAction.ABSTAIN
    return rule.enabled && hasCondition && hasAction
}

private fun tw.kevinzhang.core.data.model.AutoCategoryRule.scopeScore(): Int =
    listOf(amountSign != AutoCategoryRuleAmountSign.ANY, accountKind != null, extensionId != null).count { it } * 5

private fun tw.kevinzhang.core.data.model.AutoCategoryRule.originScore(): Int = when (origin) {
    AutoCategoryRuleOrigin.USER_CONFIRMED -> 30
    AutoCategoryRuleOrigin.PRIVATE_LEARNED -> 10
    else -> 0
}

/** Immutable evidence for the exact rule, conditions, and tags evaluated at decision time. */
private fun AutoCategoryRuleWithTags.contentSha256(): String {
    val canonicalParts = buildList {
        val value = rule
        add(value.id)
        add(value.name)
        add(value.descriptionContains.orEmpty())
        add(value.amountSign.name)
        add(value.minAbsoluteAmount?.toString().orEmpty())
        add(value.maxAbsoluteAmount?.toString().orEmpty())
        add(value.accountId.orEmpty())
        add(value.categoryId.orEmpty())
        add(value.enabled.toString())
        add(value.priority.toString())
        add(value.descriptionMatchMode.name)
        add(value.isDefault.toString())
        add(value.ruleSetId.orEmpty())
        add(value.extensionId.orEmpty())
        add(value.accountKind?.name.orEmpty())
        add(value.origin.name)
        add(value.action.name)
        conditions.sortedBy { it.position }.forEach { condition ->
            add(condition.position.toString())
            add(condition.conditionGroup.name)
            add(condition.field.name)
            add(condition.matchMode.name)
            add(condition.pattern)
        }
        tags.sortedBy { it.id }.forEach { tag -> add(tag.id) }
    }.joinToString("\u001f") { value -> "${value.length}:$value" }
    return MessageDigest.getInstance("SHA-256")
        .digest(canonicalParts.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
}

private const val MIN_CATEGORY_MARGIN = 20
private const val MAX_INCLUDE_ALL_BONUS = 15
private const val CLASSIFIER_VERSION = "local-adaptive-v1"

@Module
@InstallIn(SingletonComponent::class)
abstract class AutoCategorizerModule {
    @Binds
    abstract fun bindTransferAutoCategorizer(impl: AutoCategorizer): TransferAutoCategorizer
}
