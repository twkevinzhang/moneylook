package tw.kevinzhang.moneylook.server

import io.ktor.server.application.Application
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.slf4j.LoggerFactory
import tw.kevinzhang.moneylook.server.classify.ClassificationService
import com.google.gson.Gson
import tw.kevinzhang.marketplace.GitHubMarketplaceClient
import tw.kevinzhang.moneylook.server.host.PlaywrightExtensionRunner
import tw.kevinzhang.moneylook.server.net.AddressPolicy
import tw.kevinzhang.moneylook.server.net.EgressProxy
import tw.kevinzhang.moneylook.server.sync.SyncService
import tw.kevinzhang.moneylook.server.web.AllowedHosts
import tw.kevinzhang.moneylook.server.imports.CredentialImports
import tw.kevinzhang.moneylook.server.imports.RuleImports
import tw.kevinzhang.moneylook.server.imports.TransactionImports
import tw.kevinzhang.moneylook.server.web.BankWeb
import tw.kevinzhang.moneylook.server.web.ClassifyWeb
import tw.kevinzhang.moneylook.server.web.HomeWeb
import tw.kevinzhang.moneylook.server.web.ExportWeb
import tw.kevinzhang.moneylook.server.web.ExtensionWeb
import tw.kevinzhang.moneylook.server.web.LedgerWeb
import tw.kevinzhang.moneylook.server.web.RuleWeb
import tw.kevinzhang.moneylook.server.web.RunWeb
import tw.kevinzhang.moneylook.server.web.ImportWeb
import tw.kevinzhang.moneylook.server.web.installWebGuard
import tw.kevinzhang.moneylook.sync.SyncResultPersister

/**
 * Extensions are installed from the web UI. Optional: MONEYLOOK_EXTENSIONS_DIR, a checkout of the
 * published repository whose bundled banks are installed at start, MONEYLOOK_DATA_DIR, MONEYLOOK_PORT, MONEYLOOK_ALLOWED_HOSTS (comma separated names that
 * `tailscale serve` forwards).
 */
fun main() {
    val checkout = System.getenv("MONEYLOOK_EXTENSIONS_DIR")
    val dataDir = Path.of(System.getenv("MONEYLOOK_DATA_DIR") ?: "${System.getProperty("user.home")}/.moneylook-server")
    val port = System.getenv("MONEYLOOK_PORT")?.toInt() ?: 8787
    val remoteHosts = System.getenv("MONEYLOOK_ALLOWED_HOSTS").orEmpty().split(',').map(String::trim).filter(String::isNotEmpty)

    Files.createDirectories(dataDir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
    val box = SecretBox(dataDir.resolve("master.key"))
    val database = ServerDatabase.open(dataDir.resolve("moneylook.db"))
    val dao = database.serverDao()
    runBlocking {
        database.seedClassificationIfEmpty()
        checkout?.let { LocalExtensions(Path.of(it), dataDir.resolve("extensions"), dao).install() }
    }

    val proxy = EgressProxy(AddressPolicy.PUBLIC_ONLY).start()
    val http = OkHttpClient.Builder()
        .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.port)))
        // A silent resend could submit a login twice (FR-13).
        .retryOnConnectionFailure(false)
        .build()
    val classification = ClassificationService(database)
    val classifyQuietly: suspend () -> Unit = {
        try {
            classification.applyAll()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            LoggerFactory.getLogger("classification").warn("classification failed: {}", e.javaClass.name)
        }
    }
    val sync = SyncService(
        dao = dao,
        cursors = database.transferCursorStore(),
        persister = SyncResultPersister(
            transferSyncStore = ServerSyncStore(database.syncResultDao(), box),
            cardPanProtector = ServerCardPanProtector(box),
            sourceFingerprintProtector = ServerFingerprintProtector(box),
        ),
        runner = PlaywrightExtensionRunner(http, "http://127.0.0.1:${proxy.port}"),
        box = box,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        online = ::hasNetwork,
        afterStored = classifyQuietly,
    )
    // Loopback only; `tailscale serve` provides the tailnet HTTPS front.
    embeddedServer(CIO, port = port, host = "127.0.0.1") {
        moneylook(AllowedHosts(port, remoteHosts), BankWeb(dao, box, sync), ImportWeb(
                listOf(CredentialImports(dao, box), TransactionImports(database, dataDir.resolve("imports"), classifyQuietly), RuleImports(database, classifyQuietly)),
                workDir = dataDir.resolve("imports"),
                canImportTransactions = { dao.accounts().isNotEmpty() },
            ),
            ClassifyWeb(database),
            LedgerWeb(database),
            HomeWeb(database),
            RunWeb(database, box),
            ExportWeb(database, box),
            RuleWeb(database, classification),
            ExtensionWeb(database, ExtensionInstaller(
                GitHubMarketplaceClient(
                    // A redirect could send the download to another host.
                    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build(),
                    Gson(),
                ),
                dao,
                dataDir.resolve("extensions"),
            )),
        )
    }.start(wait = true)
}

fun Application.moneylook(hosts: AllowedHosts, web: BankWeb, imports: ImportWeb, classify: ClassifyWeb, ledger: LedgerWeb, home: HomeWeb, runs: RunWeb, exports: ExportWeb, rules: RuleWeb, extensions: ExtensionWeb) {
    installWebGuard(hosts)
    web.install(this)
    imports.install(this)
    classify.install(this)
    ledger.install(this)
    home.install(this)
    runs.install(this)
    exports.install(this)
    rules.install(this)
    extensions.install(this)
}

private fun hasNetwork(): Boolean = runCatching { java.net.InetAddress.getByName("github.com") }.isSuccess
