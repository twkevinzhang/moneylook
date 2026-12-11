package tw.kevinzhang.core.data.db

import androidx.room.withTransaction
import tw.kevinzhang.core.data.model.*
import tw.kevinzhang.core.data.classification.*
import javax.inject.Inject

class LocalClassificationStore @Inject constructor(private val database: MoneylookDatabase) {
    private val local get() = LocalClassifier(database.localClassificationDao())
    /** A DB snapshot provides consistent learning/rules across pages; cancellation rolls it back. */
    suspend fun <T> snapshot(block: suspend () -> T): T = database.withTransaction { block() }

    suspend fun sourceManifestId(extensionId: String): String? = local.sourceManifestId(extensionId)
    suspend fun evidence(id: String): ClassificationLocalEvidence? = local.evidence(id)
    suspend fun refreshExamples() = local.refreshExamples()
    suspend fun learned(t: Transfer): LocalCategoryChoice? = local.learned(t)
    suspend fun history(t: Transfer): LocalCategoryChoice? = local.history(t)
    suspend fun ownedAccounts(): List<OwnedBankAccount> = local.ownedAccounts()
}
