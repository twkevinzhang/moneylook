package tw.kevinzhang.moneylook.server

import com.google.gson.Gson
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tw.kevinzhang.core.data.model.InstalledExtension
import tw.kevinzhang.marketplace.FetchedExtension
import tw.kevinzhang.marketplace.GitHubMarketplaceClient
import tw.kevinzhang.marketplace.data.ExtensionIndexEntry
import tw.kevinzhang.marketplace.data.ExtensionManifest
import tw.kevinzhang.marketplace.sha256

data class IndexRow(val entry: ExtensionIndexEntry, val installedVersion: Int?)

/** What the user is shown before confirming; [revision] and [sha256] are what the install re-checks. */
class ExtensionPreview(
    val repoUrl: String,
    val path: String,
    val revision: String,
    val sha256: String,
    val sizeBytes: Int,
    val manifest: ExtensionManifest,
    val installedVersion: Int?,
)

/**
 * Installs extension code from repositories the user registered. An extension reads the full
 * password, so an install is bound to the commit and script digest that were shown: the confirm
 * step fetches that exact commit again and refuses if the script is not byte-for-byte the same.
 */
class ExtensionInstaller(
    private val client: GitHubMarketplaceClient,
    private val dao: ServerDao,
    private val installDir: Path,
    private val gson: Gson = Gson(),
) {
    /** The registered repository for [repoUrl]; anything else is refused. */
    suspend fun registered(repoUrl: String): String {
        val canonical = client.canonicalRepoUrl(repoUrl)
        require(dao.repos().any { it.url == canonical }) { "尚未新增這個來源" }
        return canonical
    }

    /** Validates [repoUrl] and reads its index, for the add-source confirmation. */
    suspend fun inspect(repoUrl: String): Pair<String, List<ExtensionIndexEntry>> {
        val canonical = client.canonicalRepoUrl(repoUrl)
        return canonical to withContext(Dispatchers.IO) { client.fetchIndex(canonical) }
    }

    suspend fun addRepo(repoUrl: String, now: Long) {
        val canonical = client.canonicalRepoUrl(repoUrl)
        withContext(Dispatchers.IO) { client.fetchIndex(canonical) }
        dao.addRepo(ExtensionRepo(canonical, now))
    }

    suspend fun removeRepo(repoUrl: String) = dao.deleteRepo(client.canonicalRepoUrl(repoUrl))

    suspend fun browse(repoUrl: String): List<IndexRow> {
        val canonical = registered(repoUrl)
        val installed = dao.extensions().filter { it.repoUrl == canonical }.associateBy { it.manifestId }
        return withContext(Dispatchers.IO) { client.fetchIndex(canonical) }
            .map { IndexRow(it, installed[it.id]?.version) }
    }

    suspend fun preview(repoUrl: String, path: String): ExtensionPreview {
        val canonical = registered(repoUrl)
        val fetched = fetch(canonical, path, revision = null)
        return ExtensionPreview(
            repoUrl = canonical,
            path = path,
            revision = fetched.revision,
            sha256 = fetched.scriptSha256,
            sizeBytes = fetched.script.size,
            manifest = fetched.manifest,
            installedVersion = dao.extension(idOf(fetched.manifest.id, canonical))?.version,
        )
    }

    suspend fun install(repoUrl: String, path: String, revision: String, sha256: String): InstalledExtension {
        val canonical = registered(repoUrl)
        val fetched = fetch(canonical, path, revision)
        require(fetched.scriptSha256 == sha256) { "腳本內容和確認時不同，未安裝" }
        val manifest = fetched.manifest
        require(SAFE_ID.matches(manifest.id)) { "擴充 ID 含不允許的字元" }
        val target = withContext(Dispatchers.IO) { writeScript(manifest.id, fetched) }
        val id = idOf(manifest.id, canonical)
        val previous = dao.extension(id)
        val installed = InstalledExtension(
            id = id,
            manifestId = manifest.id,
            name = manifest.name,
            version = manifest.version,
            repoUrl = canonical,
            syncTriggerCachePath = target.toAbsolutePath().toString(),
            iconUrl = null,
            suggestedScheduleCron = manifest.schedule?.suggestedCron,
            suggestedScheduleTimezone = manifest.schedule?.suggestedTimezone ?: "Asia/Taipei",
            credentialFieldsJson = gson.toJson(manifest.credential.fields),
            artifactRevision = fetched.revision,
            artifactSha256 = fetched.scriptSha256,
        )
        dao.upsertExtension(installed)
        if (previous != null && previous.syncTriggerCachePath != installed.syncTriggerCachePath) {
            deleteInstalledScript(previous.syncTriggerCachePath)
        }
        return installed
    }

    /** Also deletes the bank's saved login, which is stored under the extension. */
    suspend fun remove(id: String) {
        val existing = dao.extension(id) ?: return
        dao.deleteExtension(id)
        deleteInstalledScript(existing.syncTriggerCachePath)
    }

    private suspend fun fetch(repoUrl: String, path: String, revision: String?): FetchedExtension {
        val source = if (revision == null) repoUrl else client.pinnedRepoUrl(repoUrl, revision)
        return withContext(Dispatchers.IO) { client.fetchExtension(source, path) }
    }

    private fun writeScript(manifestId: String, fetched: FetchedExtension): Path {
        val root = installDir.toAbsolutePath().normalize()
        val directory = root.resolve(manifestId).normalize()
        require(directory.startsWith(root) && directory != root) { "擴充目錄超出安裝位置" }
        Files.createDirectories(directory)
        val target = directory.resolve("${fetched.scriptSha256}.js")
        val temp = Files.createTempFile(directory, ".sync-trigger-", ".tmp")
        try {
            Files.write(temp, fetched.script)
            check(Files.readAllBytes(temp).sha256() == fetched.scriptSha256) { "寫入的腳本與下載內容不同" }
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temp)
        }
        return target
    }

    private fun deleteInstalledScript(path: String) {
        val file = Path.of(path).toAbsolutePath().normalize()
        if (file.startsWith(installDir.toAbsolutePath().normalize())) runCatching { Files.deleteIfExists(file) }
    }

    private fun idOf(manifestId: String, repoUrl: String) = "$manifestId::$repoUrl"

    private companion object {
        val SAFE_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    }
}
