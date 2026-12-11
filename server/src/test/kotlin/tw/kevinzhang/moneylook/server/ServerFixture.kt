package tw.kevinzhang.moneylook.server

import com.google.gson.Gson
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import tw.kevinzhang.marketplace.GitHubMarketplaceClient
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

    /** Any GitHub repository serves one extension, `tw.example.gamma`, at [REVISION]; [script] can change. */
    @Volatile var script = "(async () => ({ accounts: [] }))()"
    val fetched = mutableListOf<String>()

    val installer = ExtensionInstaller(
        GitHubMarketplaceClient(
            OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                fetched += path
                val parts = path.trim('/').split('/')
                val body = when {
                    path.startsWith("/repos/") && path.endsWith("/git/ref/heads/main") -> """{"object":{"sha":"$REVISION"}}"""
                    parts.size > 3 && parts[2] == REVISION -> when (parts.drop(3).joinToString("/")) {
                        "index.min.json" ->
                            """[{"id":"tw.example.gamma","name":"範例 gamma","version":2,"versionName":"2.0.0","path":"tw.example.gamma"}]"""
                        "tw.example.gamma/manifest.json" ->
                            """{"id":"tw.example.gamma","name":"範例 gamma","version":2,"versionName":"2.0.0","description":"",
                               "credential":{"fields":[
                                 {"key":"userId","label":"使用者代號","type":"text","required":true,"summary":true},
                                 {"key":"password","label":"密碼","type":"password","required":true,"summary":false}]},
                               "syncTrigger":{"scriptPath":"s.js"}}"""
                        "tw.example.gamma/s.js" -> script
                        else -> null
                    }
                    else -> null
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(if (body == null) 404 else 200).message("x")
                    .body((body ?: "").toResponseBody()).build()
            }).build(),
            Gson(),
        ),
        dao,
        dataDir.resolve("extensions"),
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
        const val REVISION = "0123456789abcdef0123456789abcdef01234567"
    }
}
