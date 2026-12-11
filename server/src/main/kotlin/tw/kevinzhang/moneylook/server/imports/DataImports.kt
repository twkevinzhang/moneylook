package tw.kevinzhang.moneylook.server.imports

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.flow.first
import tw.kevinzhang.core.data.db.AutoCategoryRuleCsvCodec
import tw.kevinzhang.core.data.db.AutoCategoryRuleCsvDecodeResult
import tw.kevinzhang.core.data.db.AutoCategoryRuleCsvImport
import tw.kevinzhang.core.data.db.DataImportPreview
import tw.kevinzhang.core.data.db.TransactionImportCounters
import tw.kevinzhang.core.data.db.TransactionResolution
import tw.kevinzhang.core.data.db.TransactionResolver
import tw.kevinzhang.core.data.db.TransferCsvCodec
import tw.kevinzhang.core.data.db.TransferCsvDecodeResult
import tw.kevinzhang.core.data.db.validateAutoRuleImport
import tw.kevinzhang.core.data.model.InstalledExtension
import tw.kevinzhang.core.data.model.TransferTagCrossRef
import tw.kevinzhang.moneylook.server.ServerDatabase

/** Several writes either all land or none do. */
suspend fun <T> ServerDatabase.inTransaction(block: suspend () -> T): T =
    useWriterConnection { it.immediateTransaction { block() } }

private val random = SecureRandom()
private fun newId() = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(random::nextBytes))

/** Pending previews of one CSV family: in memory, an hour long, gone after a restart. */
abstract class Previews<T>(private val clock: () -> Long, private val ttlMs: Long) {
    protected class Entry<T>(val createdAt: Long, var state: ImportState, val preview: DataImportPreview, val payload: T)

    protected val entries = LinkedHashMap<String, Entry<T>>()

    protected open fun dispose(entry: Entry<T>) {}

    protected fun add(preview: DataImportPreview, payload: T): String {
        val id = newId()
        synchronized(entries) {
            expire()
            while (entries.size >= 8) entries.remove(entries.keys.first())?.let(::dispose)
            entries[id] = Entry(clock(), ImportState.PENDING, preview, payload)
        }
        return id
    }

    protected fun take(id: String): Entry<T>? = synchronized(entries) {
        expire()
        entries[id]?.takeIf { it.state == ImportState.PENDING }?.also { it.state = ImportState.COMMITTING }
    }

    protected fun release(id: String) = synchronized(entries) { entries[id]?.state = ImportState.PENDING }

    protected fun finish(id: String) = synchronized(entries) { entries[id]?.state = ImportState.COMMITTED }

    fun cancel(id: String) {
        synchronized(entries) { entries[id]?.takeIf { it.state == ImportState.PENDING }?.let { dispose(it); entries.remove(id) } }
    }

    protected fun view(id: String, kind: ImportKind): ImportPreview? = synchronized(entries) {
        expire()
        entries[id]?.let {
            ImportPreview(
                id = id,
                state = it.state,
                newCount = it.preview.newCount,
                updateCount = it.preview.overwriteCount,
                skipped = it.preview.warnings.map { reason -> SkippedItem(reason, "") },
                kind = kind,
                errors = it.preview.errors,
            )
        }
    }

    private fun expire() {
        val limit = clock() - ttlMs
        entries.entries.removeIf { (it.value.createdAt < limit).also { old -> if (old) dispose(it.value) } }
    }
}

class RuleImports(
    private val db: ServerDatabase,
    private val afterCommit: suspend () -> Unit = {},
    clock: () -> Long = System::currentTimeMillis,
    ttlMs: Long = 60 * 60 * 1000,
) : Previews<AutoCategoryRuleCsvImport>(clock, ttlMs), CsvImports {
    override val kind = ImportKind.RULES
    override val maxBytes = MAX_IMPORT_CHARS * 3L + 3

    override suspend fun prepare(file: Path): PrepareResult {
        val csv = Files.readString(file).removePrefix("﻿")
        if (csv.length > MAX_IMPORT_CHARS) return PrepareResult.Rejected
        val decoded = (AutoCategoryRuleCsvCodec.decode(csv) as? AutoCategoryRuleCsvDecodeResult.Success)?.value
            ?: return PrepareResult.Rejected
        val existing = db.ruleDao().observeAll().first().mapTo(mutableSetOf()) { it.rule.id }
        val preview = DataImportPreview(
            newCount = decoded.rules.count { it.id !in existing },
            overwriteCount = decoded.rules.count { it.id in existing },
            errors = validate(decoded),
        )
        return PrepareResult.Ready(add(preview, decoded))
    }

    override fun preview(id: String) = view(id, kind)

    override suspend fun commit(id: String): Boolean {
        val entry = take(id) ?: return false
        try {
            db.inTransaction {
                val errors = validate(entry.payload)
                require(errors.isEmpty()) { errors.joinToString("；") }
                entry.payload.rules.forEach { rule ->
                    db.ruleDao().upsertWithDetails(
                        rule = rule,
                        conditions = entry.payload.conditionsByRuleId[rule.id].orEmpty(),
                        tagIds = entry.payload.tagsByRuleId[rule.id].orEmpty().toSet(),
                    )
                }
            }
        } catch (e: Exception) {
            release(id)
            throw e
        }
        finish(id)
        afterCommit()
        return true
    }

    private suspend fun validate(import: AutoCategoryRuleCsvImport) = validateAutoRuleImport(
        import = import,
        categoryIds = db.categoryDao().observeAll().first().mapTo(mutableSetOf()) { it.id },
        tagIds = db.tagDao().observeAll().first().mapTo(mutableSetOf()) { it.id },
        accountIds = db.serverDao().accounts().mapTo(mutableSetOf()) { it.id },
        extensionIds = db.serverDao().extensions().mapTo(mutableSetOf()) { it.id },
    )
}

/** The CSV stays on disk (a ledger can be large) and is read again, byte-identical, when committed. */
class TransactionImports(
    private val db: ServerDatabase,
    private val cacheDir: Path,
    private val afterCommit: suspend () -> Unit = {},
    clock: () -> Long = System::currentTimeMillis,
    ttlMs: Long = 60 * 60 * 1000,
) : Previews<TransactionImports.Cached>(clock, ttlMs), CsvImports {
    class Cached(val file: Path, val sha256: String)

    override val kind = ImportKind.TRANSACTIONS
    override val maxBytes = 64L * 1024 * 1024

    override fun dispose(entry: Entry<Cached>) {
        Files.deleteIfExists(entry.payload.file)
    }

    override suspend fun prepare(file: Path): PrepareResult {
        Files.createDirectories(cacheDir)
        val cached = Files.createTempFile(cacheDir, "tx-", ".csv")
        Files.copy(file, cached, StandardCopyOption.REPLACE_EXISTING)
        val sha = sha256(cached)
        val counters = TransactionImportCounters()
        val resolver = resolver()
        val decoded = cached.toFile().bufferedReader(Charsets.UTF_8).use { reader ->
            TransferCsvCodec.decode(reader) { record -> tally(resolver, counters, record) }
        }
        if (decoded !is TransferCsvDecodeResult.Success) {
            Files.deleteIfExists(cached)
            return PrepareResult.Rejected
        }
        return PrepareResult.Ready(add(counters.preview(), Cached(cached, sha)))
    }

    override fun preview(id: String) = view(id, kind)

    override suspend fun commit(id: String): Boolean {
        val entry = take(id) ?: return false
        try {
            check(sha256(entry.payload.file) == entry.payload.sha256) { "暫存 CSV 已變更" }
            db.inTransaction {
                val resolver = resolver()
                val counters = TransactionImportCounters()
                val newCategories = mutableSetOf<String>()
                val newTags = mutableSetOf<String>()
                val decoded = entry.payload.file.toFile().bufferedReader(Charsets.UTF_8).use { reader ->
                    TransferCsvCodec.decodeSuspending(reader) { record ->
                        when (val resolution = resolver.resolve(record)) {
                            is TransactionResolution.Skipped -> counters.skip(resolution.reason)
                            is TransactionResolution.Accepted -> {
                                val accepted = resolution.record
                                counters.accept(accepted.transfer.id in resolver.existingTransferIds)
                                accepted.category?.let {
                                    if (it.id !in resolver.originalCategoryIds && newCategories.add(it.id)) db.categoryDao().upsert(it)
                                }
                                accepted.tags.forEach {
                                    if (it.tag.id !in resolver.originalTagIds && newTags.add(it.tag.id)) db.tagDao().upsert(it.tag)
                                }
                                db.transferDao().upsertAll(listOf(accepted.transfer))
                                db.annotationDao().replaceImportedMetadata(
                                    transferId = accepted.transfer.id,
                                    annotation = accepted.annotation,
                                    tagCrossRefs = accepted.tags.map { TransferTagCrossRef(accepted.transfer.id, it.tag.id, it.source) },
                                )
                            }
                        }
                    }
                }
                require(decoded is TransferCsvDecodeResult.Success) { (decoded as TransferCsvDecodeResult.Failure).reason }
                require(counters.preview() == entry.preview) { "匯入期間資料狀態已變更，請重新預覽" }
            }
        } catch (e: Exception) {
            release(id)
            throw e
        }
        Files.deleteIfExists(entry.payload.file)
        finish(id)
        afterCommit()
        return true
    }

    private fun tally(resolver: TransactionResolver, counters: TransactionImportCounters, record: tw.kevinzhang.core.data.db.TransferCsvRecord) {
        when (val resolution = resolver.resolve(record)) {
            is TransactionResolution.Accepted -> counters.accept(resolution.record.transfer.id in resolver.existingTransferIds)
            is TransactionResolution.Skipped -> counters.skip(resolution.reason)
        }
    }

    private suspend fun resolver() = TransactionResolver(
        extensions = db.serverDao().extensions().associateBy(InstalledExtension::id),
        accounts = db.serverDao().accounts(),
        categories = db.categoryDao().observeAll().first(),
        tags = db.tagDao().observeAll().first(),
        existingTransferIds = db.transferDao().getAllIds().toSet(),
    )

    private fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
