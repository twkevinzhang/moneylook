package tw.kevinzhang.moneylook.server

import com.google.gson.Gson
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import tw.kevinzhang.core.data.model.InstalledExtension

/** Must match Android's default source so both sides derive the same extension and account IDs. */
const val EXTENSION_REPO_URL = "https://github.com/twkevinzhang/moneylook-extensions"

/**
 * Installs the listed extensions from a local checkout of the published repository. The marketplace
 * replaces this; until then an update takes effect on the next server start.
 */
class LocalExtensions(
    private val checkout: Path,
    private val installDir: Path,
    private val dao: ServerDao,
    private val ids: List<String> = listOf("tw.com.chb", "tw.com.taishinbank"),
    private val gson: Gson = Gson(),
) {
    suspend fun install() {
        Files.createDirectories(installDir)
        ids.forEach { dao.upsertExtension(install(it)) }
    }

    private fun install(manifestId: String): InstalledExtension {
        val source = checkout.resolve(manifestId).normalize()
        val manifest = JsonParser.parseString(Files.readString(source.resolve("manifest.json"))).asJsonObject
        require(manifest.get("id").asString == manifestId) { "manifest id does not match $manifestId" }
        val scriptName = manifest.getAsJsonObject("syncTrigger").get("scriptPath").asString
        val script = source.resolve(scriptName).normalize()
        require(script.startsWith(source)) { "script path leaves the extension directory" }
        val target = installDir.resolve("$manifestId.js")
        Files.copy(script, target, StandardCopyOption.REPLACE_EXISTING)
        val schedule = manifest.getAsJsonObject("schedule")
        return InstalledExtension(
            id = "$manifestId::$EXTENSION_REPO_URL",
            manifestId = manifestId,
            name = manifest.get("name").asString,
            version = manifest.get("version").asInt,
            repoUrl = EXTENSION_REPO_URL,
            syncTriggerCachePath = target.toAbsolutePath().toString(),
            iconUrl = null,
            suggestedScheduleCron = schedule?.get("suggestedCron")?.asString,
            credentialFieldsJson = gson.toJson(manifest.getAsJsonObject("credential").getAsJsonArray("fields")),
            artifactSha256 = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(target))
                .joinToString("") { "%02x".format(it) },
        )
    }
}
