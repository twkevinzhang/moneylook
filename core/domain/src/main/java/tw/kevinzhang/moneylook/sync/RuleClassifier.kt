package tw.kevinzhang.moneylook.sync

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import tw.kevinzhang.core.data.db.AutoCategoryRuleWithTags
import tw.kevinzhang.core.data.db.TransferClassificationCandidate
import tw.kevinzhang.core.data.model.AssetKind
import tw.kevinzhang.core.data.model.AutoCategoryRuleAction
import tw.kevinzhang.core.data.model.AutoCategoryRuleAmountSign
import tw.kevinzhang.core.data.model.AutoCategoryRuleCondition
import tw.kevinzhang.core.data.model.AutoCategoryRuleConditionField
import tw.kevinzhang.core.data.model.AutoCategoryRuleConditionGroup
import tw.kevinzhang.core.data.model.AutoCategoryRuleConditionMatchMode
import tw.kevinzhang.core.data.model.AutoCategoryRuleDescriptionMatchMode
import tw.kevinzhang.core.data.model.AutoCategoryRuleOrigin
import tw.kevinzhang.core.data.model.CategoryReportingGroup
import tw.kevinzhang.core.data.model.Transfer
import tw.kevinzhang.core.data.model.normalizeAutoCategoryRuleText
import tw.kevinzhang.core.data.model.normalizeAutoCategoryRuleTextV2
import kotlin.math.abs

/**
 * Evaluates every matching rule before selecting an automatic action.  Rule priority only breaks
 * ties inside one category; it must never hide materially conflicting classifications.
 */
fun List<AutoCategoryRuleWithTags>.classificationDecision(
    candidate: TransferClassificationCandidate,
): ClassificationDecision? = evaluateClassification(candidate).decision

data class ClassificationEvaluation(
    val rules: List<EvaluatedRule>,
    val decision: ClassificationDecision?,
) {
    companion object {
        fun empty() = ClassificationEvaluation(emptyList(), null)
    }
}

enum class RuleEvaluationReason {
    MATCHED,
    UNUSABLE_RULE,
    SCOPE_MISMATCH,
    CONDITION_MISMATCH,
    CATEGORY_INCOMPATIBLE,
}

data class EvaluatedCondition(
    val condition: AutoCategoryRuleCondition,
    val candidateValues: List<String>,
    val match: ConditionMatch,
)

data class EvaluatedRule(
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
fun List<AutoCategoryRuleWithTags>.evaluateClassification(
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

fun AutoCategoryRuleWithTags.evaluateOnce(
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

fun List<RuleEvaluation>.classificationDecision(): ClassificationDecision? {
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

fun AutoCategoryRuleCondition.evaluateOnce(
    candidate: TransferClassificationCandidate,
): EvaluatedCondition {
    val candidateValues = candidate.facts(field)
    return EvaluatedCondition(
        condition = this,
        candidateValues = candidateValues,
        match = matches(candidateValues),
    )
}

sealed interface ClassificationDecision {
    data class AutoApply(val evaluation: RuleEvaluation) : ClassificationDecision
    data object Abstain : ClassificationDecision
}

data class RuleEvaluation(
    val ruleWithTags: AutoCategoryRuleWithTags,
    val score: Int,
)

val ruleEvaluationComparator = compareByDescending<RuleEvaluation> { it.score }
    .thenBy { it.ruleWithTags.rule.priority }
    .thenBy { it.ruleWithTags.rule.id }

fun AutoCategoryRuleWithTags.scopeMatches(candidate: TransferClassificationCandidate): Boolean {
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

fun AutoCategoryRuleWithTags.categoryIsCompatibleWith(transfer: Transfer): Boolean {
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

fun List<EvaluatedCondition>.matchScore(): Int? {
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

data class ConditionMatch(val matched: Boolean, val score: Int = 0)

fun AutoCategoryRuleCondition.matches(candidateValues: List<String>): ConditionMatch {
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

fun TransferClassificationCandidate.facts(field: AutoCategoryRuleConditionField): List<String> = when (field) {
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

fun String.tokensContain(expected: String): Boolean {
    val actualTokens = split(' ').filter(String::isNotBlank).toSet()
    return expected.split(' ').filter(String::isNotBlank).all(actualTokens::contains)
}

fun evidenceScore(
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

fun AutoCategoryRuleWithTags.legacyMatchScore(transfer: Transfer): Int? =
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
fun AutoCategoryRuleWithTags.matchesLegacy(transfer: Transfer): Boolean {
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
fun AutoCategoryRuleWithTags.matches(transfer: Transfer): Boolean = matchesLegacy(transfer)

/** v1 punctuation-removal behaviour is frozen for persisted legacy rules. */
fun normalizeLegacyAutoCategoryRuleText(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .filter(Char::isLetterOrDigit)

fun isUsableRule(ruleWithTags: AutoCategoryRuleWithTags): Boolean {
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

fun tw.kevinzhang.core.data.model.AutoCategoryRule.scopeScore(): Int =
    listOf(amountSign != AutoCategoryRuleAmountSign.ANY, accountKind != null, extensionId != null).count { it } * 5

fun tw.kevinzhang.core.data.model.AutoCategoryRule.originScore(): Int = when (origin) {
    AutoCategoryRuleOrigin.USER_CONFIRMED -> 30
    AutoCategoryRuleOrigin.PRIVATE_LEARNED -> 10
    else -> 0
}

/** Immutable evidence for the exact rule, conditions, and tags evaluated at decision time. */
fun AutoCategoryRuleWithTags.contentSha256(): String {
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

const val MIN_CATEGORY_MARGIN = 20
const val MAX_INCLUDE_ALL_BONUS = 15
const val CLASSIFIER_VERSION = "local-adaptive-v1"

