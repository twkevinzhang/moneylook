package tw.kevinzhang.marketplace

import android.content.Context
import com.google.gson.Gson
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import tw.kevinzhang.marketplace.data.ExtensionIndexEntry
import tw.kevinzhang.marketplace.data.ExtensionManifest
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject

class MarketplaceRepositoryImpl @Inject constructor(
    @param:ApplicationContext private val context: Context,
    okHttpClient: OkHttpClient,
    gson: Gson,
) : MarketplaceRepository {

    private val client = GitHubMarketplaceClient(okHttpClient, gson)

    override suspend fun fetchIndex(repoUrl: String): List<ExtensionIndexEntry> =
        withContext(Dispatchers.IO) { client.fetchIndex(repoUrl) }

    override suspend fun fetchManifest(repoUrl: String, path: String): ExtensionManifest =
        withContext(Dispatchers.IO) { client.fetchManifest(repoUrl, path) }

    override suspend fun downloadSyncTriggerScript(
        repoUrl: String,
        path: String,
        extensionId: String,
    ): DownloadedExtensionArtifact = withContext(Dispatchers.IO) {
        val fetched = client.fetchExtension(repoUrl, path)
        val extensionsRoot = File(context.filesDir, "extensions").canonicalFile
        val scriptFile = File(
            extensionsRoot,
            "$extensionId/artifacts/${fetched.scriptSha256}.js",
        ).canonicalFile
        check(scriptFile.path.startsWith(extensionsRoot.path + File.separator)) {
            "Script path escapes extensions directory"
        }
        val parent = requireNotNull(scriptFile.parentFile)
        check(parent.mkdirs() || parent.isDirectory) { "Unable to create extension directory" }
        installAtomically(scriptFile, fetched.script, fetched.scriptSha256)
        DownloadedExtensionArtifact(
            path = scriptFile.absolutePath,
            immutableRevision = fetched.revision,
            sha256 = fetched.scriptSha256,
        )
    }

    internal fun toRawBase(repoUrl: String): String = client.toRawBase(repoUrl)

    internal fun buildRequest(url: String): Request = client.buildRequest(url)

    /**
     * Writes and fsyncs a same-directory temporary file before rename. Content-addressed targets
     * are immutable, so the InstalledExtension row continues pointing to its previous artifact
     * until the caller successfully persists the returned path.
     */
    private fun installAtomically(target: File, bytes: ByteArray, expectedSha256: String) {
        val parent = requireNotNull(target.parentFile)
        if (target.exists()) {
            check(target.readBytes().sha256() == expectedSha256) {
                "Existing content-addressed artifact digest mismatch"
            }
            return
        }
        val temp = File.createTempFile(".sync-trigger-", ".tmp", parent)
        try {
            FileOutputStream(temp).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            check(temp.readBytes().sha256() == expectedSha256) { "Downloaded artifact digest mismatch" }
            if (!temp.renameTo(target)) {
                // A concurrent installer may have won the same immutable digest.
                check(target.exists() && target.readBytes().sha256() == expectedSha256) {
                    "Unable to install content-addressed artifact"
                }
            }
            check(target.readBytes().sha256() == expectedSha256) { "Installed artifact digest mismatch" }
        } finally {
            temp.delete()
        }
    }
}
