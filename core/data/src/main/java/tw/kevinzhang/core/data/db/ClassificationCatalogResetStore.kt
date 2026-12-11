package tw.kevinzhang.core.data.db

import androidx.room.withTransaction
import tw.kevinzhang.core.data.model.ClassificationJob
import tw.kevinzhang.core.data.model.ClassificationOutcome
import tw.kevinzhang.core.data.model.ClassificationTrigger
import tw.kevinzhang.core.data.model.TransferAnnotationEvent
import java.util.UUID

/** Restores the bundled classification catalog without touching financial or provenance records. */
interface ClassificationCatalogResetStore {
    suspend fun resetToDefaults()
}

/** Room-backed, all-or-nothing implementation of [ClassificationCatalogResetStore]. */
class RoomClassificationCatalogResetStore(
    private val database: MoneylookDatabase,
    private val annotationDao: TransferAnnotationDao,
    private val provenanceDao: IngestionProvenanceDao,
) : ClassificationCatalogResetStore {
    override suspend fun resetToDefaults() {
        database.withTransaction {
            val annotations = annotationDao.getAll()
            val tagCountsByTransferId = annotationDao.getAllTagCrossRefs()
                .groupingBy { it.transferId }
                .eachCount()

            database.localClassificationDao().clearTokens()
            database.localClassificationDao().clearExamples()
            database.localClassificationDao().clearEvidence()
            annotationDao.resetClassificationState()
            DefaultClassificationSeeder.resetToDefaults(database.openHelper.writableDatabase)
            requireFullReclassification()

            if (annotations.isNotEmpty()) {
                val occurredAt = System.currentTimeMillis()
                annotations.forEach { annotation ->
                    provenanceDao.insertAnnotationEvent(
                        TransferAnnotationEvent(
                            id = UUID.randomUUID().toString(),
                            occurredAt = occurredAt,
                            runId = null,
                            transferId = annotation.transferId,
                            extensionId = annotation.extensionId,
                            trigger = ClassificationTrigger.CATALOG_RESET,
                            outcome = ClassificationOutcome.CATALOG_RESET,
                            previousCategoryId = annotation.categoryId,
                            newCategoryId = null,
                            ruleId = null,
                            ruleSetId = null,
                            ruleContentSha256 = null,
                            ruleSetContentSha256 = null,
                            matchScore = null,
                            classifierVersion = null,
                            tagRemovedCount = tagCountsByTransferId[annotation.transferId] ?: 0,
                        ),
                    )
                }
            }
        }
    }

    /**
     * Rule triggers only fire when there were rules to delete, and an AI "no idea" answer would
     * otherwise stay skipped, so the reset itself asks the next job to redo every transaction.
     */
    private suspend fun requireFullReclassification() {
        val dao = database.classificationJobDao()
        if (dao.allNonManual().isEmpty()) return
        val job = dao.current() ?: ClassificationJob().also { dao.initialize(it) }
        dao.put(job.copy(generation = job.generation + 1, preparedGeneration = -1, fullReclassification = true,
            status = "PAUSED", processed = 0, total = 0, message = "分類資料已重設，尚未重新分類"))
    }
}
