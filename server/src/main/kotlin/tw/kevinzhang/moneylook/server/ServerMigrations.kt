package tw.kevinzhang.moneylook.server

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/** Version 2 adds the classification catalog, annotations and rules; existing tables are untouched. */
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(connection: SQLiteConnection) {
        STATEMENTS.forEach { connection.execSQL(it) }
    }

    private val STATEMENTS = listOf(
        """CREATE TABLE IF NOT EXISTS `categories` (`id` TEXT NOT NULL, `name` TEXT NOT NULL COLLATE NOCASE, `color` TEXT NOT NULL, `emoji` TEXT NOT NULL, `kind` TEXT NOT NULL, PRIMARY KEY(`id`))""",
        """CREATE UNIQUE INDEX IF NOT EXISTS `index_categories_name` ON `categories` (`name`)""",
        """CREATE INDEX IF NOT EXISTS `index_categories_kind` ON `categories` (`kind`)""",
        """CREATE TABLE IF NOT EXISTS `tags` (`id` TEXT NOT NULL, `name` TEXT NOT NULL COLLATE NOCASE, `color` TEXT NOT NULL, PRIMARY KEY(`id`))""",
        """CREATE UNIQUE INDEX IF NOT EXISTS `index_tags_name` ON `tags` (`name`)""",
        """CREATE TABLE IF NOT EXISTS `transfer_annotations` (`transferId` TEXT NOT NULL, `extensionId` TEXT NOT NULL, `categoryId` TEXT, `note` TEXT NOT NULL, `categoryAssignment` TEXT NOT NULL, `manualOverride` INTEGER NOT NULL, `autoRuleId` TEXT, `autoRuleSetId` TEXT, `autoMatchScore` INTEGER, `classifierVersion` TEXT, PRIMARY KEY(`transferId`), FOREIGN KEY(`categoryId`) REFERENCES `categories`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )""",
        """CREATE INDEX IF NOT EXISTS `index_transfer_annotations_extensionId` ON `transfer_annotations` (`extensionId`)""",
        """CREATE INDEX IF NOT EXISTS `index_transfer_annotations_categoryId` ON `transfer_annotations` (`categoryId`)""",
        """CREATE INDEX IF NOT EXISTS `index_transfer_annotations_autoRuleId` ON `transfer_annotations` (`autoRuleId`)""",
        """CREATE TABLE IF NOT EXISTS `transfer_annotation_events` (`id` TEXT NOT NULL, `occurredAt` INTEGER NOT NULL, `runId` TEXT, `transferId` TEXT NOT NULL, `extensionId` TEXT NOT NULL, `trigger` TEXT NOT NULL, `outcome` TEXT NOT NULL, `previousCategoryId` TEXT, `newCategoryId` TEXT, `ruleId` TEXT, `ruleSetId` TEXT, `ruleContentSha256` TEXT, `ruleSetContentSha256` TEXT, `matchScore` INTEGER, `classifierVersion` TEXT, `classificationExecutionId` TEXT, `evaluatedRuleCount` INTEGER NOT NULL DEFAULT 0, `matchedRuleCount` INTEGER NOT NULL DEFAULT 0, `retainedRuleCount` INTEGER NOT NULL DEFAULT 0, `unusableRuleCount` INTEGER NOT NULL DEFAULT 0, `scopeMismatchCount` INTEGER NOT NULL DEFAULT 0, `conditionMismatchCount` INTEGER NOT NULL DEFAULT 0, `categoryIncompatibleCount` INTEGER NOT NULL DEFAULT 0, `evaluatedConditionCount` INTEGER NOT NULL DEFAULT 0, `matchedConditionCount` INTEGER NOT NULL DEFAULT 0, `retainedConditionCount` INTEGER NOT NULL DEFAULT 0, `detailState` TEXT NOT NULL DEFAULT 'LEGACY_FULL', `tagAddedCount` INTEGER NOT NULL, `tagRemovedCount` INTEGER NOT NULL, PRIMARY KEY(`id`))""",
        """CREATE INDEX IF NOT EXISTS `index_transfer_annotation_events_transferId_occurredAt` ON `transfer_annotation_events` (`transferId`, `occurredAt`)""",
        """CREATE INDEX IF NOT EXISTS `index_transfer_annotation_events_runId` ON `transfer_annotation_events` (`runId`)""",
        """CREATE INDEX IF NOT EXISTS `index_transfer_annotation_events_outcome` ON `transfer_annotation_events` (`outcome`)""",
        """CREATE INDEX IF NOT EXISTS `index_transfer_annotation_events_classificationExecutionId` ON `transfer_annotation_events` (`classificationExecutionId`)""",
        """CREATE TABLE IF NOT EXISTS `transfer_tag_cross_refs` (`transferId` TEXT NOT NULL, `tagId` TEXT NOT NULL, `source` TEXT NOT NULL, PRIMARY KEY(`transferId`, `tagId`), FOREIGN KEY(`tagId`) REFERENCES `tags`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )""",
        """CREATE INDEX IF NOT EXISTS `index_transfer_tag_cross_refs_tagId` ON `transfer_tag_cross_refs` (`tagId`)""",
        """CREATE TABLE IF NOT EXISTS `auto_category_rules` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `descriptionContains` TEXT, `direction` TEXT NOT NULL, `minAbsoluteAmount` REAL, `maxAbsoluteAmount` REAL, `accountId` TEXT, `categoryId` TEXT, `enabled` INTEGER NOT NULL, `priority` INTEGER NOT NULL, `descriptionMatchMode` TEXT NOT NULL, `isDefault` INTEGER NOT NULL, `ruleSetId` TEXT, `extensionId` TEXT, `accountKind` TEXT, `origin` TEXT NOT NULL DEFAULT 'LEGACY', `action` TEXT NOT NULL DEFAULT 'AUTO_APPLY', PRIMARY KEY(`id`), FOREIGN KEY(`categoryId`) REFERENCES `categories`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )""",
        """CREATE INDEX IF NOT EXISTS `index_auto_category_rules_enabled_priority_id` ON `auto_category_rules` (`enabled`, `priority`, `id`)""",
        """CREATE INDEX IF NOT EXISTS `index_auto_category_rules_isDefault_enabled_priority_id` ON `auto_category_rules` (`isDefault`, `enabled`, `priority`, `id`)""",
        """CREATE INDEX IF NOT EXISTS `index_auto_category_rules_accountId` ON `auto_category_rules` (`accountId`)""",
        """CREATE INDEX IF NOT EXISTS `index_auto_category_rules_categoryId` ON `auto_category_rules` (`categoryId`)""",
        """CREATE INDEX IF NOT EXISTS `index_auto_category_rules_ruleSetId` ON `auto_category_rules` (`ruleSetId`)""",
        """CREATE INDEX IF NOT EXISTS `index_auto_category_rules_extensionId` ON `auto_category_rules` (`extensionId`)""",
        """CREATE INDEX IF NOT EXISTS `index_auto_category_rules_accountKind_extensionId` ON `auto_category_rules` (`accountKind`, `extensionId`)""",
        """CREATE INDEX IF NOT EXISTS `index_auto_category_rules_origin_action_enabled_priority_id` ON `auto_category_rules` (`origin`, `action`, `enabled`, `priority`, `id`)""",
        """CREATE TABLE IF NOT EXISTS `auto_category_rule_sets` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `origin` TEXT NOT NULL, `version` TEXT NOT NULL, `canonicalizerVersion` TEXT NOT NULL, `contentSha256` TEXT NOT NULL, `isActive` INTEGER NOT NULL, PRIMARY KEY(`id`))""",
        """CREATE INDEX IF NOT EXISTS `index_auto_category_rule_sets_origin` ON `auto_category_rule_sets` (`origin`)""",
        """CREATE INDEX IF NOT EXISTS `index_auto_category_rule_sets_isActive` ON `auto_category_rule_sets` (`isActive`)""",
        """CREATE TABLE IF NOT EXISTS `auto_category_rule_conditions` (`ruleId` TEXT NOT NULL, `position` INTEGER NOT NULL, `conditionGroup` TEXT NOT NULL, `field` TEXT NOT NULL, `matchMode` TEXT NOT NULL, `pattern` TEXT NOT NULL, PRIMARY KEY(`ruleId`, `position`), FOREIGN KEY(`ruleId`) REFERENCES `auto_category_rules`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )""",
        """CREATE INDEX IF NOT EXISTS `index_auto_category_rule_conditions_field_matchMode` ON `auto_category_rule_conditions` (`field`, `matchMode`)""",
        """CREATE INDEX IF NOT EXISTS `index_auto_category_rule_conditions_ruleId_conditionGroup_position` ON `auto_category_rule_conditions` (`ruleId`, `conditionGroup`, `position`)""",
        """CREATE TABLE IF NOT EXISTS `auto_category_rule_tag_cross_refs` (`ruleId` TEXT NOT NULL, `tagId` TEXT NOT NULL, PRIMARY KEY(`ruleId`, `tagId`), FOREIGN KEY(`ruleId`) REFERENCES `auto_category_rules`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`tagId`) REFERENCES `tags`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )""",
        """CREATE INDEX IF NOT EXISTS `index_auto_category_rule_tag_cross_refs_tagId` ON `auto_category_rule_tag_cross_refs` (`tagId`)""",
        """CREATE TABLE IF NOT EXISTS `classification_learning_examples` (`transferId` TEXT NOT NULL, `categoryId` TEXT NOT NULL, `accountId` TEXT NOT NULL, `direction` INTEGER NOT NULL, `identity` TEXT NOT NULL, `transactionType` TEXT NOT NULL, `tokenCount` INTEGER NOT NULL, `correctionSequence` INTEGER NOT NULL, PRIMARY KEY(`transferId`))""",
        """CREATE INDEX IF NOT EXISTS `index_classification_learning_examples_identity_direction_accountId_transactionType` ON `classification_learning_examples` (`identity`, `direction`, `accountId`, `transactionType`)""",
        """CREATE TABLE IF NOT EXISTS `classification_learning_tokens` (`token` TEXT NOT NULL, `transferId` TEXT NOT NULL, PRIMARY KEY(`token`, `transferId`))""",
        """CREATE INDEX IF NOT EXISTS `index_classification_learning_tokens_transferId` ON `classification_learning_tokens` (`transferId`)""",
        """CREATE TABLE IF NOT EXISTS `classification_learning_clock` (`id` INTEGER NOT NULL, `sequence` INTEGER NOT NULL, PRIMARY KEY(`id`))""",
        """CREATE TABLE IF NOT EXISTS `classification_fallback_roles` (`role` TEXT NOT NULL, `categoryId` TEXT NOT NULL, PRIMARY KEY(`role`))""",
        """CREATE TABLE IF NOT EXISTS `classification_local_evidence` (`transferId` TEXT NOT NULL, `source` TEXT NOT NULL, `reason` TEXT NOT NULL, PRIMARY KEY(`transferId`))""",
    )
}

/** Version 3 adds the list of trusted extension repositories, starting with the published one. */
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("CREATE TABLE IF NOT EXISTS `extension_repos` (`url` TEXT NOT NULL, `addedAt` INTEGER NOT NULL, PRIMARY KEY(`url`))")
        seedDefaultRepo(connection)
    }
}

internal fun seedDefaultRepo(connection: SQLiteConnection) {
    connection.execSQL("INSERT OR IGNORE INTO `extension_repos` (`url`, `addedAt`) VALUES ('$EXTENSION_REPO_URL', 0)")
}
