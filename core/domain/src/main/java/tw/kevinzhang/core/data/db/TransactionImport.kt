package tw.kevinzhang.core.data.db

import java.util.Locale
import tw.kevinzhang.core.data.model.Account
import tw.kevinzhang.core.data.model.AutoCategoryRuleOrigin
import tw.kevinzhang.core.data.model.Category
import tw.kevinzhang.core.data.model.InstalledExtension
import tw.kevinzhang.core.data.model.Tag

data class DataImportPreview(
    val newCount: Int,
    val overwriteCount: Int,
    val skippedCount: Int = 0,
    val errors: List<String> = emptyList(),
    val warningCount: Int = 0,
    val warnings: List<String> = emptyList(),
) {
    val canCommit: Boolean get() = errors.isEmpty()
}

const val MAX_PREVIEW_WARNINGS = 20

/** Reference check shared by every host: a rule may only point at definitions that already exist. */
fun validateAutoRuleImport(
    import: AutoCategoryRuleCsvImport,
    categoryIds: Set<String>,
    tagIds: Set<String>,
    accountIds: Set<String>,
    extensionIds: Set<String>,
): List<String> = buildList {
    import.rules.forEach { rule ->
        if (rule.isDefault || rule.origin == AutoCategoryRuleOrigin.PUBLIC_DEFAULT) {
            add("規則「${rule.name}」是系統預設規則，不能由 CSV 覆蓋")
        }
        rule.categoryId?.takeIf { it !in categoryIds }?.let { add("規則「${rule.name}」找不到分類 $it") }
        rule.accountId?.takeIf { it !in accountIds }?.let { add("規則「${rule.name}」找不到帳戶 $it") }
        rule.extensionId?.takeIf { it !in extensionIds }?.let { add("規則「${rule.name}」找不到擴充 $it") }
        import.tagsByRuleId[rule.id].orEmpty().filterNot(tagIds::contains)
            .forEach { add("規則「${rule.name}」找不到標籤 $it") }
    }
}.distinct()

class TransactionResolver(
    val extensions: Map<String, InstalledExtension>,
    accounts: List<Account>,
    categories: List<Category>,
    tags: List<Tag>,
    val existingTransferIds: Set<String>,
) {
    val originalCategoryIds = categories.mapTo(mutableSetOf(), Category::id)
    val originalTagIds = tags.mapTo(mutableSetOf(), Tag::id)
    val skippedExtensionIds = mutableSetOf<String>()
    private val accountsByKey = accounts.groupBy { account ->
        AccountMatchKey(
            extensionId = account.extensionId,
            sourceAccountKey = account.sourceAccountKey.orEmpty(),
            kind = account.kind.name,
            currency = account.currency,
        )
    }
    private val categoriesById = categories.associateByTo(linkedMapOf(), Category::id)
    private val categoriesByName = categories.associateByTo(linkedMapOf()) {
        it.name.lowercase(Locale.ROOT)
    }
    private val tagsById = tags.associateByTo(linkedMapOf(), Tag::id)
    private val tagsByName = tags.associateByTo(linkedMapOf()) {
        it.name.lowercase(Locale.ROOT)
    }
    private val resolvedTransferIds = mutableSetOf<String>()

    fun resolve(record: TransferCsvRecord): TransactionResolution {
        val account = record.account
        if (account.extensionId !in extensions) {
            skippedExtensionIds += account.extensionId
            return TransactionResolution.Skipped(
                "未安裝擴充「${account.extensionName}」，略過其交易",
            )
        }
        val candidates = accountsByKey[
            AccountMatchKey(
                extensionId = account.extensionId,
                sourceAccountKey = account.sourceAccountKey.orEmpty(),
                kind = account.kind.name,
                currency = account.currency,
            ),
        ].orEmpty()
        if (candidates.size != 1) {
            skippedExtensionIds += account.extensionId
            return TransactionResolution.Skipped(
                if (candidates.isEmpty()) {
                    "找不到相符帳戶「${account.accountName}」，略過其交易"
                } else {
                    "帳戶「${account.accountName}」匹配到多個候選，略過其交易"
                },
            )
        }
        val targetAccount = candidates.single()
        val targetTransferId = remapTransferId(
            exportedId = record.transfer.id,
            exportedAccountId = account.exportedAccountId,
            targetAccountId = targetAccount.id,
        ) ?: run {
            skippedExtensionIds += account.extensionId
            return TransactionResolution.Skipped(
                "帳戶「${account.accountName}」的交易識別無法安全映射",
            )
        }
        require(resolvedTransferIds.add(targetTransferId)) {
            "multiple imported transactions resolve to the same target id"
        }

        val mappedCategory = when (val mapped = mapCategory(record.category)) {
            is DefinitionResolution.Success -> mapped.value
            is DefinitionResolution.Conflict -> {
                skippedExtensionIds += account.extensionId
                return TransactionResolution.Skipped(mapped.reason)
            }
        }
        val mappedTags = mutableListOf<TransferCsvTagAssignment>()
        record.tags.forEach { assignment ->
            when (val mapped = mapTag(assignment.tag)) {
                is DefinitionResolution.Success -> mappedTags += assignment.copy(
                    tag = mapped.value,
                )
                is DefinitionResolution.Conflict -> {
                    skippedExtensionIds += account.extensionId
                    return TransactionResolution.Skipped(mapped.reason)
                }
            }
        }
        val mappedCardInstrumentId = record.transfer.cardInstrumentId?.let { cardId ->
            when {
                targetAccount.id == account.exportedAccountId -> cardId
                cardId.startsWith("${account.exportedAccountId}::card::") ->
                    targetAccount.id + cardId.removePrefix(account.exportedAccountId)
                else -> null
            }
        }
        val transfer = record.transfer.copy(
            id = targetTransferId,
            accountId = targetAccount.id,
            extensionId = targetAccount.extensionId,
            cardInstrumentId = mappedCardInstrumentId,
            sourceRecordJson = null,
            sourceFieldsJson = null,
            sourceFactsJson = null,
        )
        val annotation = record.annotation?.copy(
            transferId = targetTransferId,
            extensionId = targetAccount.extensionId,
            categoryId = mappedCategory?.id,
        )
        return TransactionResolution.Accepted(
            record.copy(
                account = account.copy(
                    exportedAccountId = targetAccount.id,
                    extensionId = targetAccount.extensionId,
                    sourceAccountKey = targetAccount.sourceAccountKey,
                    kind = targetAccount.kind,
                    currency = targetAccount.currency,
                    accountName = targetAccount.accountName,
                    extensionName = targetAccount.extensionName,
                ),
                transfer = transfer,
                annotation = annotation,
                category = mappedCategory,
                tags = mappedTags,
            ),
        )
    }

    private fun mapCategory(imported: Category?): DefinitionResolution<Category?> {
        if (imported == null) return DefinitionResolution.Success(null)
        categoriesById[imported.id]?.let { return DefinitionResolution.Success(it) }
        val nameKey = imported.name.lowercase(Locale.ROOT)
        categoriesByName[nameKey]?.let { sameName ->
            return if (sameName.reportingGroup == imported.reportingGroup) {
                DefinitionResolution.Success(sameName)
            } else {
                DefinitionResolution.Conflict(
                    "分類「${imported.name}」名稱相同但種類不同，略過受影響交易",
                )
            }
        }
        categoriesById[imported.id] = imported
        categoriesByName[nameKey] = imported
        return DefinitionResolution.Success(imported)
    }

    private fun mapTag(imported: Tag): DefinitionResolution<Tag> {
        tagsById[imported.id]?.let { return DefinitionResolution.Success(it) }
        val nameKey = imported.name.lowercase(Locale.ROOT)
        tagsByName[nameKey]?.let { return DefinitionResolution.Success(it) }
        tagsById[imported.id] = imported
        tagsByName[nameKey] = imported
        return DefinitionResolution.Success(imported)
    }

    private fun remapTransferId(
        exportedId: String,
        exportedAccountId: String,
        targetAccountId: String,
    ): String? = when {
        targetAccountId == exportedAccountId -> exportedId
        exportedId.startsWith("$exportedAccountId::txn::") ->
            targetAccountId + exportedId.removePrefix(exportedAccountId)
        else -> null
    }
}

class TransactionImportCounters {
    private var newCount = 0
    private var overwriteCount = 0
    private var skippedCount = 0
    private val warnings = linkedSetOf<String>()

    fun accept(overwrite: Boolean) {
        if (overwrite) overwriteCount++ else newCount++
    }

    fun skip(reason: String) {
        skippedCount++
        if (warnings.size < MAX_PREVIEW_WARNINGS) warnings += reason
    }

    fun preview() = DataImportPreview(
        newCount = newCount,
        overwriteCount = overwriteCount,
        skippedCount = skippedCount,
        warningCount = skippedCount,
        warnings = warnings.toList(),
    )
}

sealed interface TransactionResolution {
    data class Accepted(val record: TransferCsvRecord) : TransactionResolution
    data class Skipped(val reason: String) : TransactionResolution
}

sealed interface DefinitionResolution<out T> {
    data class Success<T>(val value: T) : DefinitionResolution<T>
    data class Conflict(val reason: String) : DefinitionResolution<Nothing>
}

data class AccountMatchKey(
    val extensionId: String,
    val sourceAccountKey: String,
    val kind: String,
    val currency: String,
)
