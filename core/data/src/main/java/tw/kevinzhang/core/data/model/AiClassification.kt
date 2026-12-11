package tw.kevinzhang.core.data.model

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

sealed interface AiCategorySelection {
    data class Existing(val categoryId: String) : AiCategorySelection
    data class New(val name: String, val reportingGroup: CategoryReportingGroup) : AiCategorySelection
    /** The model saw no identifiable purpose; the row stays uncategorized and counts by amount sign. */
    data object Unclassified : AiCategorySelection
}
data class AiCategoryProposal(val selection: AiCategorySelection, val reason: String, val provider: String? = null, val model: String? = null)

@Entity(tableName = "ai_classification_state")
data class AiClassificationState(@PrimaryKey val id: Int = 1, val started: Boolean = false, val complete: Boolean = false)

/** Source snapshot survives removal of bundled rules. It never contains bank credentials. */
@Entity(tableName = "ai_classification_work")
data class AiClassificationWork(
    @PrimaryKey val transferId: String,
    val categoryId: String?,
    val ruleId: String?,
    val ruleSetId: String?,
    val completed: Boolean = false,
)

/**
 * The model's answer for one merchant/counterparty identity and amount direction, reused so the
 * same merchant is not re-asked and cannot drift between categories. A null category means the
 * model judged the purpose unidentifiable. Cleared whenever the whole ledger is reclassified.
 */
@Entity(
    tableName = "ai_identity_decisions",
    primaryKeys = ["identity", "direction"],
    foreignKeys = [ForeignKey(entity = Category::class, parentColumns = ["id"], childColumns = ["categoryId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["categoryId"])],
)
data class AiIdentityDecision(val identity: String, val direction: Int, val categoryId: String?)
