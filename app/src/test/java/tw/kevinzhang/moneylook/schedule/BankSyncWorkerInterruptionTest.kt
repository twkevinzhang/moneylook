package tw.kevinzhang.moneylook.schedule

import android.Manifest
import android.content.Context
import androidx.room.Room
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import tw.kevinzhang.core.data.db.MoneylookDatabase
import tw.kevinzhang.core.data.model.CredentialProfile
import tw.kevinzhang.core.data.model.InstalledExtension
import tw.kevinzhang.core.data.model.PendingSyncRequest
import tw.kevinzhang.core.data.model.SyncRequestTrigger
import tw.kevinzhang.extension_runtime.ExtensionCredential
import tw.kevinzhang.extension_runtime.ExtensionRunner
import tw.kevinzhang.extension_runtime.ExtensionSyncContext
import tw.kevinzhang.extension_runtime.data.SyncResult
import tw.kevinzhang.moneylook.sync.BankSyncCoordinator
import tw.kevinzhang.moneylook.sync.SyncResultPersister
import tw.kevinzhang.moneylook.ui.home.APP_ERROR_STATUS

/** A script that already ran has sent the password to the bank; running it again can lock the account. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BankSyncWorkerInterruptionTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var database: MoneylookDatabase
    private var scriptRuns = 0
    private val firstScriptRunning = CompletableDeferred<Unit>()
    private var hangFirstRun = false

    private val runner = object : ExtensionRunner {
        override suspend fun run(
            extension: InstalledExtension,
            credential: ExtensionCredential,
            syncContext: ExtensionSyncContext,
        ): SyncResult {
            scriptRuns += 1
            if (hangFirstRun && scriptRuns == 1) {
                firstScriptRunning.complete(Unit)
                awaitCancellation()
            }
            return SyncResult.Error("login failed")
        }
    }

    @Before
    fun setUp() = runBlocking {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        database = Room.inMemoryDatabaseBuilder(context, MoneylookDatabase::class.java)
            .allowMainThreadQueries().build()
        database.installedExtensionDao().insert(
            InstalledExtension(
                id = EXTENSION_ID,
                manifestId = EXTENSION_ID,
                name = "Bank",
                version = 1,
                repoUrl = "https://github.com/example/repo",
                syncTriggerCachePath = "/tmp/sync.js",
                iconUrl = null,
            ),
        )
        database.credentialProfileDao().upsert(
            CredentialProfile(
                extensionId = EXTENSION_ID,
                credential = """{"password":"fictional"}""",
                scheduleCron = "0 8 * * *",
                timezoneId = "Asia/Taipei",
            ),
        )
        database.pendingSyncRequestDao().insertIgnore(
            PendingSyncRequest(EXTENSION_ID, SyncRequestTrigger.USER, requestedAt = 10L),
        )
        Unit
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun `sync killed after the script started is not replayed and ends as app_error`() = runBlocking {
        hangFirstRun = true
        val killed = launch(Dispatchers.Default) { worker().doWork() }
        withTimeout(10_000) { firstScriptRunning.await() }
        killed.cancelAndJoin()

        withTimeout(10_000) { worker().doWork() }

        assertEquals(1, scriptRuns)
        assertEquals(APP_ERROR_STATUS, database.credentialProfileDao().getByExtensionId(EXTENSION_ID)?.lastRunStatus)
        assertTrue(database.pendingSyncRequestDao().getAll().isEmpty())
    }

    @Test
    fun `request claimed but killed before the script started still runs once`() = runBlocking {
        database.pendingSyncRequestDao().markRunning(EXTENSION_ID, 20L)

        withTimeout(10_000) { worker().doWork() }

        assertEquals(1, scriptRuns)
        assertTrue(database.pendingSyncRequestDao().getAll().isEmpty())
    }

    private fun worker(): BankSyncWorker = TestListenableWorkerBuilder<BankSyncWorker>(context)
        .setWorkerFactory(object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters,
            ): ListenableWorker = BankSyncWorker(
                appContext = appContext,
                workerParams = workerParameters,
                syncCoordinator = BankSyncCoordinator(runner, database.transferDao(), database.syncDiagnosticDao()),
                syncResultPersister = SyncResultPersister(database.syncResultDao()),
                installedExtensionDao = database.installedExtensionDao(),
                credentialProfileDao = database.credentialProfileDao(),
                pendingSyncRequestDao = database.pendingSyncRequestDao(),
                classificationTraceMaintenanceScheduler = object : ClassificationTraceMaintenanceScheduler {
                    override fun wake() = Unit
                    override fun continueAfter(continuation: Int) = Unit
                },
            )
        })
        .build()

    private companion object {
        const val EXTENSION_ID = "bank"
    }
}
