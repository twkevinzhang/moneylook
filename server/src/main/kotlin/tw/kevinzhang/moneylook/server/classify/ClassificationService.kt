package tw.kevinzhang.moneylook.server.classify

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tw.kevinzhang.core.data.classification.LocalCategoryChoice
import tw.kevinzhang.core.data.classification.LocalDecisionSource
import tw.kevinzhang.core.data.classification.internalTransferPairs
import tw.kevinzhang.core.data.classification.matchesOwnedAccount
import tw.kevinzhang.core.data.db.AutomaticClassificationDecision
import tw.kevinzhang.core.data.db.AutomaticClassificationWriteResult
import tw.kevinzhang.core.data.db.LocalClassifier
import tw.kevinzhang.core.data.model.AutoCategoryRuleOrigin
import tw.kevinzhang.core.data.model.CategoryReportingGroup
import tw.kevinzhang.core.data.model.ClassificationOutcome
import tw.kevinzhang.core.data.model.ClassificationTrigger
import tw.kevinzhang.moneylook.server.ServerDatabase
import tw.kevinzhang.moneylook.server.seedClassification
import tw.kevinzhang.moneylook.server.imports.inTransaction
import tw.kevinzhang.moneylook.sync.CLASSIFIER_VERSION
import tw.kevinzhang.moneylook.sync.ClassificationDecision
import tw.kevinzhang.moneylook.sync.ClassificationEvaluation
import tw.kevinzhang.moneylook.sync.contentSha256
import tw.kevinzhang.moneylook.sync.evaluateClassification

const val INTERNAL_TRANSFER_CATEGORY_ID = "transfer-account"
private const val PAGE = 250

data class ClassificationRun(val processed: Int, val matched: Int, val preservedManual: Int)

/**
 * The deterministic part of Android's classification: own-account transfers, the user's rules,
 * learned corrections and same-merchant history. It does not call an AI service, and it never
 * overrides a manual choice.
 */
class ClassificationService(private val db: ServerDatabase) {
    private val mutex = Mutex()
    private val local = LocalClassifier(db.localClassificationDao())

    suspend fun applyAll(): ClassificationRun = mutex.withLock { run(null) }

    suspend fun resume(transferId: String) = mutex.withLock {
        db.annotationDao().resumeAutomaticClassification(transferId)
        run(listOf(transferId))
    }

    /** Clears every category, tag, rule and automatic result, restores the bundled catalog, then classifies again. */
    suspend fun reset(): ClassificationRun = mutex.withLock {
        db.inTransaction {
            db.annotationDao().resetClassificationState()
            db.localClassificationDao().clearExamples()
            db.localClassificationDao().clearTokens()
            db.localClassificationDao().clearEvidence()
            db.serverDao().deleteAllTagAssignments()
            db.serverDao().deleteAllRules()
            db.serverDao().deleteAllRuleSets()
            db.serverDao().deleteAllCategories()
            db.serverDao().deleteAllTags()
            db.seedClassification()
        }
        run(null)
    }

    private suspend fun run(ids: List<String>?): ClassificationRun {
        local.refreshExamples()
        val owned = local.ownedAccounts()
        val canTransfer = db.categoryDao().getById(INTERNAL_TRANSFER_CATEGORY_ID)?.reportingGroup == CategoryReportingGroup.EXCLUDED
        val pairs = if (canTransfer) internalTransferPairs(db.transferDao().pairingFacts()) else emptyMap()
        val wanted = ids?.let { (it + it.mapNotNull(pairs::get)).distinct() }
        val rules = db.ruleDao().getEnabledInPriorityOrder().filter {
            it.rule.categoryId != INTERNAL_TRANSFER_CATEGORY_ID && !it.rule.isDefault && it.rule.origin != AutoCategoryRuleOrigin.PUBLIC_DEFAULT
        }
        val manifests = mutableMapOf<String, String?>()
        var processed = 0
        var matched = 0
        var preserved = 0
        var after = ""
        var offset = 0
        while (true) {
            val page = if (wanted == null) db.transferDao().classificationPage(after, PAGE)
            else db.transferDao().classificationByIds(wanted.subList(offset, minOf(offset + PAGE, wanted.size)))
            if (page.isEmpty() && (wanted == null || offset >= wanted.size)) break
            page.map { it.transfer.extensionId }.distinct().forEach { id ->
                if (id !in manifests) manifests[id] = local.sourceManifestId(id)
            }
            for (candidate in page) {
                val transfer = candidate.transfer
                val own = canTransfer && (transfer.id in pairs || matchesOwnedAccount(transfer, owned, manifests[transfer.extensionId]))
                val evaluation = if (own) ClassificationEvaluation.empty() else rules.evaluateClassification(candidate)
                val match = (evaluation.decision as? ClassificationDecision.AutoApply)?.evaluation
                val learned = if (own) null else local.learned(transfer)
                val ruleCategory = match?.ruleWithTags?.rule?.categoryId
                val choice = when {
                    own -> LocalCategoryChoice(INTERNAL_TRANSFER_CATEGORY_ID, LocalDecisionSource.OWN_ACCOUNT, "OWNED_ACCOUNT_MATCH")
                    learned != null -> learned
                    ruleCategory != null -> LocalCategoryChoice(ruleCategory, LocalDecisionSource.RULE, "RULE_MATCH")
                    else -> local.history(transfer)
                }
                val outcome = if (choice != null || match != null) ClassificationOutcome.AUTO_APPLIED else ClassificationOutcome.NO_MATCH
                val byRule = match.takeIf { choice?.source == LocalDecisionSource.RULE }
                val written = db.annotationDao().applyAutomaticDecision(
                    AutomaticClassificationDecision(
                        transferId = transfer.id,
                        extensionId = transfer.extensionId,
                        categoryId = choice?.categoryId,
                        localSource = choice?.source?.name ?: "UNCLASSIFIED",
                        localReason = choice?.reason ?: "INSUFFICIENT_EVIDENCE",
                        tagIds = if (own || outcome != ClassificationOutcome.AUTO_APPLIED) emptySet()
                        else match?.ruleWithTags?.tags?.mapTo(mutableSetOf()) { it.id }.orEmpty(),
                        runId = null,
                        trigger = if (ids == null) ClassificationTrigger.BULK_REAPPLY else ClassificationTrigger.INGESTION,
                        outcome = outcome,
                        ruleId = byRule?.ruleWithTags?.rule?.id,
                        ruleSetId = byRule?.ruleWithTags?.rule?.ruleSetId,
                        ruleContentSha256 = byRule?.ruleWithTags?.contentSha256(),
                        ruleSetContentSha256 = null,
                        matchScore = byRule?.score,
                        classifierVersion = CLASSIFIER_VERSION,
                    ),
                )
                processed++
                when (written) {
                    AutomaticClassificationWriteResult.APPLIED -> matched++
                    AutomaticClassificationWriteResult.PRESERVED_MANUAL -> preserved++
                    AutomaticClassificationWriteResult.RECORDED_ONLY -> Unit
                }
            }
            if (wanted == null) {
                if (page.isNotEmpty()) after = page.last().transfer.id
            } else {
                offset += PAGE
                if (offset >= wanted.size) break
            }
        }
        return ClassificationRun(processed, matched, preserved)
    }
}
