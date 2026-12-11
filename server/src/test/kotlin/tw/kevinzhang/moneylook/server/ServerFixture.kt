package tw.kevinzhang.moneylook.server

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import tw.kevinzhang.extension_runtime.ExtensionRunner
import tw.kevinzhang.moneylook.server.sync.SyncService
import tw.kevinzhang.moneylook.sync.SyncResultPersister

/** A server on a temporary data directory with two fictional extensions installed. */
class ServerFixture(root: Path, runner: ExtensionRunner) : AutoCloseable {
    val dataDir: Path = Files.createDirectories(root.resolve("data"))
    val box = SecretBox(dataDir.resolve("master.key"))
    val database = ServerDatabase.open(dataDir.resolve("moneylook.db"))
    val dao = database.serverDao()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val sync = SyncService(
        dao = dao,
        cursors = database.transferCursorStore(),
        persister = SyncResultPersister(
            transferSyncStore = ServerSyncStore(database.syncResultDao(), box),
            cardPanProtector = ServerCardPanProtector(box),
            sourceFingerprintProtector = ServerFingerprintProtector(box),
        ),
        runner = runner,
        box = box,
        scope = scope,
        online = { true },
    )

    init {
        val checkout = root.resolve("checkout")
        BANKS.forEach { id ->
            val directory = Files.createDirectories(checkout.resolve(id))
            Files.writeString(
                directory.resolve("manifest.json"),
                """{"id":"$id","name":"範例銀行 $id","version":1,"syncTrigger":{"scriptPath":"s.js"},
                   "credential":{"fields":[
                     {"key":"userId","label":"使用者代號","type":"text","required":true,"summary":true},
                     {"key":"password","label":"密碼","type":"password","required":true,"summary":false}]}}""",
            )
            Files.writeString(directory.resolve("s.js"), "(async () => ({ accounts: [] }))()")
        }
        runBlocking { LocalExtensions(checkout, dataDir.resolve("extensions"), dao, BANKS).install() }
    }

    fun id(bank: String) = "$bank::$EXTENSION_REPO_URL"

    /** Everything SQLite wrote, including the write-ahead log. */
    fun storedBytes(): String = Files.list(dataDir).use { files ->
        files.filter { it.fileName.toString().startsWith("moneylook.db") }
            .toList().joinToString("") { Files.readAllBytes(it).toString(Charsets.ISO_8859_1) }
    }

    suspend fun awaitIdle() = withTimeout(10_000) {
        while (sync.active) delay(10)
    }

    override fun close() {
        scope.cancel()
        database.close()
    }

    companion object {
        val BANKS = listOf("tw.example.alpha", "tw.example.beta")
    }
}
