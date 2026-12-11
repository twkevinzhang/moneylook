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

    /** Clears the catalog only; reclassifying is the background job's work. */
    suspend fun resetClassificationSystem() = categorizationMutex.withLock {
        classificationCatalogResetStore.resetToDefaults()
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

@Module
@InstallIn(SingletonComponent::class)
abstract class AutoCategorizerModule {
    @Binds
    abstract fun bindTransferAutoCategorizer(impl: AutoCategorizer): TransferAutoCategorizer
}
