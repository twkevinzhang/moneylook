package tw.kevinzhang.moneylook.sync

import tw.kevinzhang.core.data.db.TransferSyncCursor
import tw.kevinzhang.core.data.model.AssetKind
import tw.kevinzhang.extension_runtime.ExtensionTransferCursor

/** The history cursor an extension sees for one stored account. */
fun TransferSyncCursor.toExtensionCursor() = ExtensionTransferCursor(
    sourceAccountKey = sourceAccountKey,
    kind = kind.sdkValue(),
    currency = currency,
    latestTxnDateTime = latestTxnDateTime,
    earliestTxnDateTime = earliestTxnDateTime,
)

private fun AssetKind.sdkValue(): String = when (this) {
    AssetKind.DEPOSIT -> "deposit"
    AssetKind.TIME_DEPOSIT -> "time_deposit"
    AssetKind.CREDIT_CARD -> "credit_card"
    AssetKind.LOAN -> "loan"
}
