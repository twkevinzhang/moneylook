package tw.kevinzhang.moneylook.server.imports

import com.google.gson.Gson
import java.security.SecureRandom
import java.util.Base64
import tw.kevinzhang.core.data.db.CredentialProfileCsvCodec
import tw.kevinzhang.core.data.db.CredentialProfileCsvDecodeResult
import tw.kevinzhang.core.data.db.CredentialProfileCsvExtension
import tw.kevinzhang.core.data.model.CredentialProfile
import tw.kevinzhang.moneylook.server.SecretBox
import tw.kevinzhang.moneylook.server.ServerDao
import tw.kevinzhang.moneylook.ui.home.CredentialJsonCodec

const val MAX_IMPORT_CHARS = 1_000_000

enum class ImportState { PENDING, COMMITTING, COMMITTED }

enum class ImportKind(val path: String, val title: String) {
    CREDENTIALS("credentials", "帳號密碼"),
    TRANSACTIONS("transactions", "交易明細"),
    RULES("rules", "自動化分類規則"),
}

/** One CSV family: a file becomes an in-memory preview, and is written only after confirmation. */
interface CsvImports {
    val kind: ImportKind
    val maxBytes: Long
    suspend fun prepare(file: java.nio.file.Path): PrepareResult
    fun preview(id: String): ImportPreview?
    suspend fun commit(id: String): Boolean
    fun cancel(id: String)
}

data class SkippedItem(val title: String, val reason: String)

/** What the preview page shows; never contains credential values. */
data class ImportPreview(
    val id: String,
    val state: ImportState,
    val newCount: Int,
    val updateCount: Int,
    val skipped: List<SkippedItem>,
    val kind: ImportKind = ImportKind.CREDENTIALS,
    val errors: List<String> = emptyList(),
) {
    val errorCount: Int get() = errors.size
    val importable: Int get() = newCount + updateCount
}

sealed interface PrepareResult {
    data class Ready(val id: String) : PrepareResult
    data object Rejected : PrepareResult
}

/**
 * Parses an Android credential backup into a preview, then writes it only after confirmation.
 * Previews live in memory (credentials sealed) for an hour and vanish on restart.
 */
class CredentialImports(
    private val dao: ServerDao,
    private val box: SecretBox,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = 60 * 60 * 1000,
) : CsvImports {
    override val kind = ImportKind.CREDENTIALS
    override val maxBytes = MAX_IMPORT_CHARS * 3L + 3

    override suspend fun prepare(file: java.nio.file.Path): PrepareResult {
        val text = java.nio.file.Files.readString(file)
        return if (text.length > MAX_IMPORT_CHARS) PrepareResult.Rejected else prepare(text)
    }

    private class Row(val extensionId: String, val sealedCredential: String, val cron: String, val timezone: String)

    private class Entry(
        val createdAt: Long,
        var state: ImportState,
        var rows: List<Row>,
        val newCount: Int,
        val updateCount: Int,
        val skipped: List<SkippedItem>,
    )

    private val codec = CredentialJsonCodec(Gson())
    private val random = SecureRandom()
    private val entries = LinkedHashMap<String, Entry>()

    suspend fun prepare(csv: String): PrepareResult {
        val decoded = CredentialProfileCsvCodec.decode(csv.removePrefix("﻿"))
        val rows = (decoded as? CredentialProfileCsvDecodeResult.Success)?.value ?: return PrepareResult.Rejected
        val existing = dao.profiles().map(CredentialProfile::extensionId).toSet()
        val importable = mutableListOf<Row>()
        val skipped = mutableListOf<SkippedItem>()
        rows.forEach { row ->
            when (val outcome = classify(row)) {
                is Outcome.Skip -> skipped += SkippedItem(outcome.title, outcome.reason)
                is Outcome.Import -> importable += outcome.row
            }
        }
        val id = ByteArray(16).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
        synchronized(entries) {
            expire()
            while (entries.size >= MAX_PENDING) entries.remove(entries.keys.first())
            entries[id] = Entry(
                createdAt = clock(),
                state = ImportState.PENDING,
                rows = importable,
                newCount = importable.count { it.extensionId !in existing },
                updateCount = importable.count { it.extensionId in existing },
                skipped = skipped,
            )
        }
        return PrepareResult.Ready(id)
    }

    override fun preview(id: String): ImportPreview? = synchronized(entries) {
        expire()
        entries[id]?.let { ImportPreview(id, it.state, it.newCount, it.updateCount, it.skipped) }
    }

    /** False when the preview is gone or already being committed. */
    override suspend fun commit(id: String): Boolean {
        val rows = synchronized(entries) {
            expire()
            val entry = entries[id]?.takeIf { it.state == ImportState.PENDING } ?: return false
            entry.state = ImportState.COMMITTING
            entry.rows
        }
        try {
            rows.forEach { row ->
                val previous = dao.profile(row.extensionId)
                dao.upsertProfile(
                    CredentialProfile(
                        extensionId = row.extensionId,
                        credential = row.sealedCredential,
                        // Imported schedules never start by themselves; the server has no scheduler yet.
                        scheduleEnabled = false,
                        scheduleCron = row.cron,
                        timezoneId = row.timezone,
                        lastRunAt = previous?.lastRunAt,
                        lastRunStatus = previous?.lastRunStatus,
                    ),
                )
            }
        } catch (e: Exception) {
            synchronized(entries) { entries[id]?.state = ImportState.PENDING }
            throw e
        }
        synchronized(entries) {
            entries[id]?.let {
                it.state = ImportState.COMMITTED
                it.rows = emptyList()
            }
        }
        return true
    }

    override fun cancel(id: String) {
        synchronized(entries) { entries[id]?.takeIf { it.state == ImportState.PENDING }?.let { entries.remove(id) } }
    }

    private sealed interface Outcome {
        data class Skip(val title: String, val reason: String) : Outcome
        data class Import(val row: Row) : Outcome
    }

    private suspend fun classify(row: CredentialProfileCsvExtension): Outcome {
        val extension = dao.extension(row.extensionId) ?: return Outcome.Skip(row.extensionName, "尚未安裝此擴充")
        val expected = codec.parseFields(extension.credentialFieldsJson)
        val imported = row.fields.associateBy { it.key }
        val schemaMatches = expected.size == imported.size && expected.all { field ->
            imported[field.key]?.let { it.label == field.label && it.type == field.type && it.required == field.required } == true
        }
        if (!schemaMatches) return Outcome.Skip(extension.name, "登入欄位已變更")
        val values = codec.parseCredential(row.profile.credential)
        if (values == null || values.keys != imported.keys) return Outcome.Skip(extension.name, "登入資料欄位不完整")
        val resolution = codec.resolveForSave(expected, values, emptyMap())
        resolution.missingRequiredField?.let { return Outcome.Skip(extension.name, "缺少${it.label}") }
        return Outcome.Import(
            Row(
                extensionId = extension.id,
                sealedCredential = box.seal(codec.encodeCredential(resolution.values)),
                cron = row.profile.scheduleCron.trim(),
                timezone = row.profile.timezoneId.trim(),
            ),
        )
    }

    private fun expire() {
        val limit = clock() - ttlMs
        entries.entries.removeIf { it.value.createdAt < limit }
    }

    private companion object {
        const val MAX_PENDING = 8
    }
}
