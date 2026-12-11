package tw.kevinzhang.moneylook.sync

/** Classifies the transactions a sync just stored. */
fun interface TransferAutoCategorizer {
    suspend fun categorizeTransferIds(transferIds: List<String>)

    /** Sync persistence overrides this to connect every decision to its ingestion run. */
    suspend fun categorizeTransferIds(transferIds: List<String>, ingestionRunId: String) {
        categorizeTransferIds(transferIds)
    }
}
