package tw.kevinzhang.core.data.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow
import tw.kevinzhang.core.data.model.*

/** AI judged the purpose unidentifiable: the row is done rather than pending, and counts by amount sign. */
const val AI_UNCLASSIFIED_VERSION = "ai-v1-unclassified"

@Dao
interface AiClassificationDao {
    @Query("SELECT * FROM ai_classification_state WHERE id=1") fun observeState(): Flow<AiClassificationState?>
    @Query("SELECT transferId FROM ai_classification_work WHERE completed=0 ORDER BY transferId") fun observePending(): Flow<List<String>>
    @Query("SELECT t.id FROM transfers t INNER JOIN accounts ac ON ac.id=t.accountId LEFT JOIN transfer_annotations a ON a.transferId=t.id WHERE a.categoryId IS NULL AND COALESCE(a.manualOverride,0)=0 AND COALESCE(a.classifierVersion,'')<>'$AI_UNCLASSIFIED_VERSION' ORDER BY t.id")
    fun observeUncategorized(): Flow<List<String>>
    @Query("SELECT * FROM ai_classification_state WHERE id=1") suspend fun state(): AiClassificationState?
    @Upsert suspend fun putState(state: AiClassificationState)
    @Query("SELECT * FROM ai_classification_work WHERE transferId=:id AND completed=0") suspend fun work(id: String): AiClassificationWork?
    @Query("SELECT transferId FROM ai_classification_work WHERE completed=0 ORDER BY transferId") suspend fun pending(): List<String>
    @Query("UPDATE ai_classification_work SET completed=1 WHERE transferId=:id") suspend fun complete(id: String)
    @Query("SELECT t.id FROM transfers t INNER JOIN accounts ac ON ac.id=t.accountId LEFT JOIN transfer_annotations a ON a.transferId=t.id WHERE a.categoryId IS NULL AND COALESCE(a.manualOverride,0)=0 AND COALESCE(a.classifierVersion,'')<>'$AI_UNCLASSIFIED_VERSION' ORDER BY t.id")
    suspend fun uncategorized(): List<String>
    @Query("SELECT * FROM ai_identity_decisions WHERE identity=:identity AND direction=:direction")
    suspend fun identityDecision(identity: String, direction: Int): AiIdentityDecision?
    @Upsert suspend fun putIdentityDecision(decision: AiIdentityDecision)
    @Query("DELETE FROM ai_identity_decisions") suspend fun clearIdentityDecisions()
    @Query("SELECT COUNT(*) FROM ai_identity_decisions") suspend fun identityDecisionCount(): Int
}
