package tw.kevinzhang.core.data.db

import androidx.room.Dao
import androidx.room.Query
import tw.kevinzhang.core.data.model.AssetKind

data class TransferSyncCursor(
    /** Opaque source identity; never an account/card number. */
    val sourceAccountKey: String,
    val kind: AssetKind,
    val currency: String,
    val latestTxnDateTime: String,
    val earliestTxnDateTime: String = "",
) {
    override fun toString(): String = "TransferSyncCursor([REDACTED])"
}

@Dao
interface TransferCursorStore {
    @Query(
        """
        SELECT a.sourceAccountKey AS sourceAccountKey,
               a.kind AS kind,
               a.currency AS currency,
               MAX(t.txnDateTime) AS latestTxnDateTime,
               MIN(t.txnDateTime) AS earliestTxnDateTime
        FROM accounts AS a
        INNER JOIN transfers AS t ON t.accountId = a.id
        WHERE a.extensionId = :extensionId
          AND a.sourceAccountKey IS NOT NULL
          AND length(trim(a.sourceAccountKey)) > 0
          AND length(t.txnDateTime) >= 10
          AND substr(t.txnDateTime, 5, 1) = '-'
          AND substr(t.txnDateTime, 8, 1) = '-'
        GROUP BY a.sourceAccountKey, a.kind, a.currency
        ORDER BY a.sourceAccountKey, a.kind, a.currency
        """,
    )
    suspend fun latestByExtension(extensionId: String): List<TransferSyncCursor>
}
