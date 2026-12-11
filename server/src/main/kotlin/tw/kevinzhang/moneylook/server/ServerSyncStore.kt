package tw.kevinzhang.moneylook.server

import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
import tw.kevinzhang.core.data.db.AccountTransferRefresh
import tw.kevinzhang.core.data.db.IngestionContext
import tw.kevinzhang.core.data.db.LegacyAccountIdentity
import tw.kevinzhang.core.data.db.TransferSyncStore
import tw.kevinzhang.core.data.model.Account
import tw.kevinzhang.core.data.model.AssetKind
import tw.kevinzhang.core.data.model.CreditCardInstrument
import tw.kevinzhang.core.data.model.IngestionClassificationStatus
import tw.kevinzhang.core.data.model.SourceDocument
import tw.kevinzhang.core.data.model.Transfer
import tw.kevinzhang.core.data.model.TransferFieldObservation

/**
 * Seals response contents and failure diagnostics before they reach the database; the snapshot
 * merge itself stays in the shared DAO.
 */
class ServerSyncStore(
    private val delegate: TransferSyncStore,
    private val box: SecretBox,
) : TransferSyncStore by delegate {

    override suspend fun replaceSnapshot(
        extensionId: String,
        accounts: List<Account>,
        transfers: List<Transfer>,
        refreshes: List<AccountTransferRefresh>,
        cardInstruments: List<CreditCardInstrument>,
        replaceCardAccountIds: Set<String>,
        legacyIdentityByAccountId: Map<String, LegacyAccountIdentity>,
        replaceKinds: Set<AssetKind>?,
        ingestionContext: IngestionContext,
    ) = delegate.replaceSnapshot(
        extensionId, accounts, transfers, refreshes, cardInstruments.map { it.sealed() }, replaceCardAccountIds,
        legacyIdentityByAccountId, replaceKinds, ingestionContext.sealed(),
    )

    override suspend fun recordFailedIngestion(
        extensionId: String,
        ingestionContext: IngestionContext,
        accountCount: Int,
        transferCount: Int,
    ) = delegate.recordFailedIngestion(extensionId, ingestionContext.sealed(), accountCount, transferCount)

    /** No classifier runs on the server yet, so a run stays pending rather than claiming completion. */
    override suspend fun updateClassificationStatus(
        runId: String,
        status: IngestionClassificationStatus,
        completedAt: Long?,
    ) = Unit

    override suspend fun updateClassificationFailure(
        runId: String,
        completedAt: Long,
        origin: String,
        message: String,
        stack: String,
    ) = delegate.updateClassificationFailure(runId, completedAt, origin, box.seal(message), box.seal(stack))

    private fun IngestionContext.sealed(): IngestionContext = copy(
        sourceDocuments = sourceDocuments.map { it.sealed() },
        // Observations repeat raw bank values, including a full card number if one was returned.
        fieldObservations = fieldObservations.map { it.sealed() },
        failureMessage = failureMessage?.let(box::seal),
        failureStack = failureStack?.let(box::seal),
        failureDiagnosticJson = failureDiagnosticJson?.let(box::seal),
    )

    private fun CreditCardInstrument.sealed(): CreditCardInstrument = copy(
        sourceRecordJson = sourceRecordJson?.let(box::seal),
        sourceFieldsJson = sourceFieldsJson?.let(box::seal),
        sourceFactsJson = sourceFactsJson?.let(box::seal),
    )

    private fun TransferFieldObservation.sealed(): TransferFieldObservation = copy(
        valueJson = box.seal(valueJson),
        sourceRecordJson = sourceRecordJson?.let(box::seal),
        sourceFieldJson = sourceFieldJson?.let(box::seal),
    )

    private fun SourceDocument.sealed(): SourceDocument = copy(
        url = box.seal(url),
        responseHeadersJson = box.seal(responseHeadersJson),
        bodyGzip = box.sealBytes(bodyGzip),
    )
}

/** Reverses [ServerSyncStore] sealing for a stored response body. */
fun SecretBox.openBody(bodyGzip: ByteArray): ByteArray =
    GZIPInputStream(ByteArrayInputStream(openBytes(bodyGzip))).use { it.readBytes() }
