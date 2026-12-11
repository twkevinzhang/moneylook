package tw.kevinzhang.moneylook.server

import tw.kevinzhang.core.data.db.DefaultClassificationCatalog
import tw.kevinzhang.core.data.db.PublicMccRule

/**
 * Gives an empty catalog the bundled public categories and rule collections.
 * A catalog with any category is user-owned and never touched, so a deleted default stays deleted.
 */
suspend fun ServerDatabase.seedClassificationIfEmpty() {
    if (categoryDao().allNames().isNotEmpty()) return
    seedClassification()
}

/** Writes the bundled catalog; the caller has already decided the catalog is empty. */
suspend fun ServerDatabase.seedClassification() {
    DefaultClassificationCatalog.categories.forEach { categoryDao().upsert(it) }
    listOf(
        DefaultClassificationCatalog.publicMccRuleSet to DefaultClassificationCatalog.publicMccRules,
        DefaultClassificationCatalog.publicStructuralRuleSet to DefaultClassificationCatalog.publicStructuralRules,
        DefaultClassificationCatalog.publicGenericRuleSet to DefaultClassificationCatalog.publicGenericRules,
    ).forEach { (set, rules) ->
        ruleSetDao().upsert(set)
        rules.forEach { seed(it) }
    }
}

private suspend fun ServerDatabase.seed(rule: PublicMccRule) {
    if (rule.rule.categoryId != null && categoryDao().getById(rule.rule.categoryId!!) == null) return
    ruleDao().upsertWithDetails(rule.rule, rule.conditions, emptySet())
}
