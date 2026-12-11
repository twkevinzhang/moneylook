package tw.kevinzhang.moneylook.server.sync

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.slf4j.LoggerFactory
import tw.kevinzhang.core.data.db.TransferCursorStore
import tw.kevinzhang.extension_runtime.ExtensionCredential
import tw.kevinzhang.extension_runtime.ExtensionRunner
import tw.kevinzhang.extension_runtime.ExtensionSyncContext
import tw.kevinzhang.extension_runtime.data.SyncResult
import tw.kevinzhang.moneylook.server.SecretBox
import tw.kevinzhang.moneylook.server.ServerDao
import tw.kevinzhang.moneylook.server.host.ScriptNotStartedException
import tw.kevinzhang.moneylook.sync.SnapshotWriteException
import tw.kevinzhang.moneylook.sync.SyncResultPersister
import tw.kevinzhang.moneylook.sync.appLastRunStatus
import tw.kevinzhang.moneylook.sync.toExtensionCursor
import tw.kevinzhang.moneylook.ui.home.APP_ERROR_STATUS
import tw.kevinzhang.moneylook.ui.home.syncFailureStatus

enum class SyncPhase { QUEUED, RUNNING }

const val PERSIST_ERROR_STATUS = "persist_error"

/**
 * Manual syncs only: the queue lives in memory, so a restart drops it and never replays a run that
 * may already have sent credentials to a bank.
 */
class SyncService(
    private val dao: ServerDao,
    private val cursors: TransferCursorStore,
    private val persister: SyncResultPersister,
    private val runner: ExtensionRunner,
    private val box: SecretBox,
    private val scope: CoroutineScope,
    private val online: () -> Boolean,
    parallelBanks: Int = 3,
    /** Runs after a result is stored, e.g. to classify the new transactions; a failure never fails the sync. */
    private val afterStored: suspend () -> Unit = {},
) {
    private val phases = ConcurrentHashMap<String, SyncPhase>()
    private val permits = Semaphore(parallelBanks)

    fun phase(extensionId: String): SyncPhase? = phases[extensionId]

    val active: Boolean get() = phases.isNotEmpty()

    /** A request for a bank that is already queued or running joins that run. */
    fun request(extensionId: String) {
        if (phases.putIfAbsent(extensionId, SyncPhase.QUEUED) != null) return
        scope.launch {
            try {
                permits.withPermit {
                    phases[extensionId] = SyncPhase.RUNNING
                    sync(extensionId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Messages may quote bank responses, so only the type is logged.
                log.warn("sync failed: {}", e.javaClass.name)
            } finally {
                phases.remove(extensionId)
            }
        }
    }

    private suspend fun sync(extensionId: String) {
        val extension = dao.extension(extensionId) ?: return
        val profile = dao.profile(extensionId) ?: return
        val credential = ExtensionCredential(box.open(profile.credential))
        // Stands if the process dies mid-run, and is overwritten by every normal outcome.
        dao.updateLastRun(extensionId, System.currentTimeMillis(), APP_ERROR_STATUS)
        val context = ExtensionSyncContext(cursors.latestByExtension(extensionId).map { it.toExtensionCursor() })
        val result = runWithStartRetry { runner.run(extension, credential, context) }
        val status = when (result) {
            is SyncResult.Success -> try {
                persister.persist(extension, result)
                try {
                    afterStored()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("classification after sync failed: {}", e.javaClass.name)
                }
                result.appLastRunStatus
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("sync result was not stored: {}", e.javaClass.name)
                if (e is SnapshotWriteException) PERSIST_ERROR_STATUS else "error"
            }
            is SyncResult.Error -> {
                try {
                    persister.recordFailure(extension, failure = result,
                        sourceDocuments = result.sourceDocuments, sourceRunId = result.runId,
                        sourceRunStartedAt = result.runStartedAt)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("sync failure was not recorded: {}", e.javaClass.name)
                }
                syncFailureStatus(result, online())
            }
        }
        dao.updateLastRun(extensionId, System.currentTimeMillis(), status)
    }

    /** Only failures from before the script ran are retried; after that a login may have been sent. */
    private suspend fun runWithStartRetry(run: suspend () -> SyncResult): SyncResult {
        var last: ScriptNotStartedException? = null
        repeat(START_ATTEMPTS) {
            try {
                return run()
            } catch (e: ScriptNotStartedException) {
                last = e
            }
        }
        val cause = checkNotNull(last)
        return SyncResult.Error(
            message = "extension runtime failed",
            origin = "RUNTIME",
            rawMessage = cause.cause?.message,
            rawStack = cause.stackTraceToString(),
        )
    }

    private companion object {
        const val START_ATTEMPTS = 3
        val log = LoggerFactory.getLogger(SyncService::class.java)
    }
}
