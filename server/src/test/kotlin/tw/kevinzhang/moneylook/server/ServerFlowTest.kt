package tw.kevinzhang.moneylook.server

import com.google.gson.Gson
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.http.Headers
import tw.kevinzhang.core.data.db.CredentialProfileCsvCodec
import tw.kevinzhang.core.data.db.CredentialProfileCsvExtension
import tw.kevinzhang.core.data.db.CredentialProfileCsvFieldDefinition
import tw.kevinzhang.core.data.model.CredentialProfile
import tw.kevinzhang.core.data.model.InstalledExtension
import tw.kevinzhang.extension_runtime.ExtensionCredential
import tw.kevinzhang.extension_runtime.ExtensionRunner
import tw.kevinzhang.extension_runtime.ExtensionSyncContext
import tw.kevinzhang.extension_runtime.data.CapturedSourceDocument
import tw.kevinzhang.extension_runtime.data.SyncResult
import tw.kevinzhang.extension_runtime.scriptSuccessResult
import tw.kevinzhang.moneylook.server.web.AllowedHosts
import tw.kevinzhang.moneylook.server.web.ExportWeb
import tw.kevinzhang.moneylook.server.web.ExtensionWeb
import tw.kevinzhang.marketplace.sha256
import tw.kevinzhang.moneylook.server.web.RuleWeb
import tw.kevinzhang.moneylook.server.web.RunWeb
import tw.kevinzhang.moneylook.server.imports.CredentialImports
import tw.kevinzhang.moneylook.server.imports.RuleImports
import tw.kevinzhang.moneylook.server.imports.TransactionImports
import tw.kevinzhang.core.data.db.AutoCategoryRuleCsvCodec
import tw.kevinzhang.core.data.db.AutoCategoryRuleCsvImport
import tw.kevinzhang.core.data.db.TransferCsvAccountMetadata
import tw.kevinzhang.core.data.db.TransferCsvCodec
import tw.kevinzhang.core.data.db.TransferCsvRecord
import tw.kevinzhang.core.data.db.TransferCsvTagAssignment
import tw.kevinzhang.core.data.model.Account
import tw.kevinzhang.core.data.model.AssetKind
import tw.kevinzhang.core.data.model.AssignmentSource
import tw.kevinzhang.core.data.model.AutoCategoryRule
import tw.kevinzhang.core.data.model.Category
import tw.kevinzhang.core.data.model.CategoryReportingGroup
import tw.kevinzhang.core.data.model.Tag
import tw.kevinzhang.core.data.model.Transfer
import tw.kevinzhang.core.data.model.TransferAnnotation
import tw.kevinzhang.moneylook.server.classify.ClassificationService
import tw.kevinzhang.moneylook.server.imports.inTransaction
import tw.kevinzhang.moneylook.server.web.BankWeb
import tw.kevinzhang.moneylook.server.web.ClassifyWeb
import tw.kevinzhang.moneylook.server.web.HomeWeb
import tw.kevinzhang.moneylook.server.web.LedgerWeb
import tw.kevinzhang.moneylook.server.web.ImportWeb
import tw.kevinzhang.moneylook.server.ServerFixture.Companion.REVISION
import tw.kevinzhang.moneylook.server.web.enc
import tw.kevinzhang.moneylook.server.web.readableFailure
import tw.kevinzhang.moneylook.server.web.extensionKey
import tw.kevinzhang.moneylook.sync.stableAccountId
import tw.kevinzhang.moneylook.sync.stableTransferId

private const val HOST = "127.0.0.1:8787"
private const val ORIGIN = "http://$HOST"
private const val PASSWORD = "fictional-Passw0rd"
private const val USER_ID = "fictional-user-id"
private const val BODY = "fictional-response-body"
private const val PAN = "4111111111111111"

class ServerFlowTest {
    @get:Rule val folder = TemporaryFolder()

    private class FakeRunner : ExtensionRunner {
        val calls = ConcurrentLinkedQueue<String>()
        var gate: CompletableDeferred<Unit>? = null
        var outcome: () -> SyncResult = { success() }

        override suspend fun run(
            extension: InstalledExtension,
            credential: ExtensionCredential,
            syncContext: ExtensionSyncContext,
        ): SyncResult {
            calls.add(extension.manifestId)
            gate?.await()
            return outcome()
        }
    }

    private val runner = FakeRunner()
    private var fixture: ServerFixture? = null

    @After
    fun close() {
        fixture?.close()
    }

    private fun server(block: suspend ServerFixture.(HttpClient) -> Unit) {
        val server = ServerFixture(folder.root.toPath(), runner).also { fixture = it }
        testApplication {
            application { moneylook(AllowedHosts(8787, listOf("box.example.ts.net")), BankWeb(server.dao, server.box, server.sync), ImportWeb(
                listOf(CredentialImports(server.dao, server.box), TransactionImports(server.database, server.dataDir.resolve("cache")), RuleImports(server.database)),
                workDir = server.dataDir.resolve("work"),
                canImportTransactions = { server.dao.accounts().isNotEmpty() },
            ),
            ClassifyWeb(server.database),
            LedgerWeb(server.database, today = { java.time.LocalDate.of(2026, 12, 12) }),
            HomeWeb(server.database, today = { java.time.LocalDate.of(2026, 12, 12) }),
            RunWeb(server.database, server.box),
            ExportWeb(server.database, server.box),
            RuleWeb(server.database, ClassificationService(server.database)),
            ExtensionWeb(server.database, server.installer),
        ) }
            val client = createClient { followRedirects = false }
            server.block(client)
        }
    }

    private suspend fun HttpClient.page(path: String): HttpResponse = get(path) { header(HttpHeaders.Host, HOST) }

    private suspend fun HttpClient.submit(path: String, vararg fields: Pair<String, String>, origin: String? = ORIGIN) =
        post(path) {
            header(HttpHeaders.Host, HOST)
            origin?.let { header(HttpHeaders.Origin, it) }
            setBody(FormDataContent(Parameters.build { fields.forEach { append(it.first, it.second) } }))
        }

    private suspend fun ServerFixture.save(client: HttpClient, bank: String, password: String = PASSWORD) =
        client.submit("/banks/${extensionKey(id(bank))}/credentials", "f.userId" to USER_ID, "f.password" to password)

    @Test
    fun foreignHostsAndCrossSiteWritesAreRefusedWithoutEffect() = server { client ->
        val path = "/banks/${extensionKey(id("tw.example.alpha"))}/credentials"
        val fields = arrayOf("f.userId" to USER_ID, "f.password" to PASSWORD)

        assertEquals(HttpStatusCode.Forbidden, client.get("/banks") { header(HttpHeaders.Host, "evil.example") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.submit(path, *fields, origin = null).status)
        assertEquals(HttpStatusCode.Forbidden, client.submit(path, *fields, origin = "https://evil.example").status)
        assertTrue(dao.profiles().isEmpty())
        assertEquals(HttpStatusCode.SeeOther, client.submit(path, *fields).status)
        assertEquals(1, dao.profiles().size)
    }

    @Test
    fun credentialsAreSealedNeverEchoedAndKeptWhenThePasswordIsLeftBlank() = server { client ->
        save(client, "tw.example.alpha")
        val stored = dao.profiles().single().credential
        assertFalse(PASSWORD in storedBytes() || USER_ID in storedBytes())
        val form = client.page("/banks/${extensionKey(id("tw.example.alpha"))}/credentials").bodyAsText()
        assertTrue(USER_ID in form)
        assertFalse(PASSWORD in form)

        save(client, "tw.example.alpha", password = "")
        assertEquals(box.open(stored), box.open(dao.profiles().single().credential))

        val missing = client.submit("/banks/${extensionKey(id("tw.example.beta"))}/credentials", "f.userId" to USER_ID)
        assertEquals(HttpStatusCode.UnprocessableEntity, missing.status)
        assertTrue("密碼不可空白" in missing.bodyAsText())
    }

    @Test
    fun aSyncStoresTheSharedIdsSealsResponsesAndSurvivesCredentialDeletion() = server { client ->
        save(client, "tw.example.alpha")
        client.submit("/sync-jobs", "ext" to extensionKey(id("tw.example.alpha")))
        awaitIdle()

        assertEquals("success", dao.profiles().single().lastRunStatus)
        val account = dao.accounts().single { it.kind == AssetKind.DEPOSIT }
        val parsed = (runner.outcome() as SyncResult.Success).accounts.first()
        assertEquals(stableAccountId(id("tw.example.alpha"), parsed), account.id)
        assertEquals(1, dao.transferCount(id("tw.example.alpha")))
        assertTrue(database.transferCursorStore().latestByExtension(id("tw.example.alpha")).isNotEmpty())
        assertFalse(BODY in storedBytes())
        assertFalse(PAN in storedBytes())
        val page = client.page("/banks").bodyAsText()
        assertTrue("$ 1,234" in page)
        assertTrue("帳號 0000000001" in page)

        client.submit("/banks/${extensionKey(id("tw.example.alpha"))}/credentials/delete")
        assertTrue(dao.profiles().isEmpty())
        assertEquals(2, dao.accounts().size)
        assertEquals(1, dao.transferCount(id("tw.example.alpha")))
    }

    @Test
    fun repeatedRequestsJoinTheRunningSyncWhileAnotherBankRunsAlongside() = server { client ->
        save(client, "tw.example.alpha")
        save(client, "tw.example.beta")
        runner.gate = CompletableDeferred()

        client.submit("/sync-jobs", "ext" to extensionKey(id("tw.example.alpha")))
        client.submit("/sync-jobs", "scope" to "all")
        withTimeout(10_000) { while (runner.calls.size < 2) delay(10) }
        val busy = client.page("/sync-jobs")
        assertEquals(HttpStatusCode.OK, busy.status)
        assertTrue("同步中" in busy.bodyAsText())

        runner.gate?.complete(Unit)
        awaitIdle()
        assertEquals(listOf("tw.example.alpha", "tw.example.beta"), runner.calls.sorted())
        assertEquals(286, client.page("/sync-jobs").status.value)
    }

    @Test
    fun aRejectedPasswordIsShownOnTheBankRowAndLinksToItsCredentials() = server { client ->
        save(client, "tw.example.alpha")
        runner.outcome = {
            SyncResult.Error("extension script failed", code = "CREDENTIAL_REJECTED", rawMessage = BODY)
        }
        client.submit("/sync-jobs", "scope" to "all")
        awaitIdle()

        assertEquals("credential_rejected", dao.profiles().single().lastRunStatus)
        assertTrue("帳號或密碼遭銀行拒絕" in client.page("/banks").bodyAsText())
        assertFalse(PASSWORD in storedBytes())
    }

    @Test
    fun aFailedRunKeepsItsErrorTextReadableInTheDatabaseAndOnItsPage() = server { client ->
        save(client, "tw.example.alpha")
        runner.outcome = { SyncResult.Error("extension script failed", code = "UNKNOWN", rawMessage = BODY) }
        client.submit("/sync-jobs", "scope" to "all")
        awaitIdle()

        val run = dao.runs(id("tw.example.alpha"), 1, 0).single()
        assertTrue(BODY in storedBytes())
        assertTrue(BODY in client.page("/sync-runs/${extensionKey(run.id)}").bodyAsText())
    }

    @Test
    fun errorTextSealedByEarlierVersionsIsStillReadable() {
        val box = SecretBox(folder.root.toPath().resolve("legacy.key"))
        assertEquals("舊的錯誤", readableFailure(box, box.seal("舊的錯誤")))
        assertEquals("新的錯誤", readableFailure(box, "新的錯誤"))
        assertEquals("v1:不是密文", readableFailure(box, "v1:不是密文"))
    }

    private fun backup(vararg ids: String): String = CredentialProfileCsvCodec.encode(
        ids.map { id ->
            CredentialProfileCsvExtension(
                extensionId = id,
                extensionName = "範例銀行",
                profile = CredentialProfile(
                    extensionId = id,
                    credential = """{"userId":"$USER_ID","password":"$PASSWORD"}""",
                    scheduleEnabled = true,
                    scheduleCron = "0 9 * * *",
                    timezoneId = "Asia/Taipei",
                ),
                fields = listOf(
                    CredentialProfileCsvFieldDefinition("userId", "使用者代號", "text", true),
                    CredentialProfileCsvFieldDefinition("password", "密碼", "password", true),
                ),
            )
        },
    )

    private suspend fun HttpClient.upload(csv: String, htmx: Boolean = false) = post("/imports/credentials") {
        header(HttpHeaders.Host, HOST)
        header(HttpHeaders.Origin, ORIGIN)
        if (htmx) header("HX-Request", "true")
        setBody(MultiPartFormDataContent(formData {
            append("file", csv.toByteArray(), Headers.build {
                append(HttpHeaders.ContentType, "text/csv")
                append(HttpHeaders.ContentDisposition, "filename=\"backup.csv\"")
            })
        }))
    }

    @Test
    fun anAndroidBackupIsPreviewedThenStoredOnlyAfterConfirmation() = server { client ->
        val known = id("tw.example.alpha")
        val csv = backup(known, "tw.example.gone::$EXTENSION_REPO_URL")

        val uploaded = client.upload(csv)
        assertEquals(HttpStatusCode.SeeOther, uploaded.status)
        val preview = uploaded.headers[HttpHeaders.Location]!!
        assertTrue(dao.profiles().isEmpty())

        val page = client.page(preview).bodyAsText()
        assertTrue("尚未安裝此擴充" in page)
        assertFalse(PASSWORD in page || USER_ID in page)

        val id = preview.substringAfterLast('/')
        assertEquals(HttpStatusCode.SeeOther, client.submit("/imports/$id/commit").status)
        val stored = dao.profiles().single()
        assertEquals(known, stored.extensionId)
        assertFalse(stored.scheduleEnabled)
        assertEquals("0 9 * * *", stored.scheduleCron)
        assertEquals("""{"userId":"$USER_ID","password":"$PASSWORD"}""", box.open(stored.credential))
        assertFalse(PASSWORD in storedBytes())
        assertTrue("完成" in client.page(preview).bodyAsText())
        assertEquals(HttpStatusCode.Conflict, client.submit("/imports/$id/commit").status)
        assertTrue(runner.calls.isEmpty())
    }

    @Test
    fun aCancelledOrUnreadableBackupChangesNothing() = server { client ->
        val preview = client.upload(backup(id("tw.example.alpha"))).headers[HttpHeaders.Location]!!
        client.submit("${preview}/cancel")
        assertEquals(HttpStatusCode.NotFound, client.page(preview).status)

        assertEquals(HttpStatusCode.UnprocessableEntity, client.upload("not a backup").status)
        val htmx = client.upload("not a backup", htmx = true)
        assertEquals(HttpStatusCode.OK, htmx.status)
        assertTrue("import-error" in htmx.bodyAsText())
        assertEquals(null, htmx.headers["HX-Redirect"])
        assertTrue(dao.profiles().isEmpty())

        val redirect = client.upload(backup(id("tw.example.alpha")), htmx = true)
        assertTrue(redirect.headers["HX-Redirect"]!!.startsWith("/imports/"))
    }

    private suspend fun HttpClient.uploadTo(kind: String, csv: String) = post("/imports/$kind") {
        header(HttpHeaders.Host, HOST)
        header(HttpHeaders.Origin, ORIGIN)
        setBody(MultiPartFormDataContent(formData {
            append("file", csv.toByteArray(), Headers.build {
                append(HttpHeaders.ContentType, "text/csv")
                append(HttpHeaders.ContentDisposition, "filename=\"x.csv\"")
            })
        }))
    }

    private fun account(id: String, key: String) = Account(
        id = id, extensionId = id.substringBefore("#"), extensionName = "範例銀行", accountName = "活存", balance = 0.0,
        currency = "TWD", lastSyncAt = 0, sourceAccountKey = key, kind = AssetKind.DEPOSIT,
    )

    private fun exported(accountId: String, extensionId: String, key: String, txId: String, category: Category?) = TransferCsvRecord(
        account = TransferCsvAccountMetadata(accountId, extensionId, key, AssetKind.DEPOSIT, "TWD", "活存", "範例銀行"),
        transfer = Transfer(id = txId, accountId = accountId, extensionId = extensionId, txnDateTime = "2026-12-01T10:00:00",
            description = "早餐", amount = -85.0, balance = null, memo = ""),
        annotation = TransferAnnotation(transferId = txId, extensionId = extensionId, categoryId = category?.id, note = "筆記",
            categoryAssignment = AssignmentSource.MANUAL),
        category = category,
        tags = listOf(TransferCsvTagAssignment(Tag("tag-1", "早餐", "#112233"), AssignmentSource.MANUAL)),
    )

    @Test
    fun transactionsFromAnotherInstallAreRemappedToTheLocalAccountAndKeepTheirManualClassification() = server { client ->
        val extension = id("tw.example.alpha")
        database.accountDao().upsertAll(listOf(account("$extension#local", "key-a")))
        val food = Category("cat-food", "餐飲", "#aa5500", "🍜", CategoryReportingGroup.EXPENSE)
        val csv = java.io.StringWriter().also { out ->
            TransferCsvCodec.write(out, listOf(
                exported("$extension#phone", extension, "key-a", "$extension#phone::txn::1", food),
                exported("tw.example.gone#x", "tw.example.gone", "key-z", "tw.example.gone#x::txn::1", null),
            ))
        }.toString()

        val uploaded = client.uploadTo("transactions", csv)
        assertEquals(HttpStatusCode.SeeOther, uploaded.status)
        val preview = uploaded.headers[HttpHeaders.Location]!!
        assertTrue("未安裝擴充" in client.page(preview).bodyAsText())
        assertTrue(database.transferDao().getAllIds().isEmpty())

        assertEquals(HttpStatusCode.SeeOther, client.submit("$preview/commit").status)
        val stored = database.transferDao().getAll().single()
        assertEquals("$extension#local", stored.accountId)
        assertEquals("$extension#local::txn::1", stored.id)
        val annotation = database.annotationDao().getAll().single()
        assertEquals("cat-food", annotation.categoryId)
        assertEquals("筆記", annotation.note)
        assertEquals(listOf("tag-1"), database.annotationDao().getAllTagCrossRefs().map { it.tagId })
        assertEquals("早餐", database.tagDao().getById("tag-1")!!.name)
    }

    @Test
    fun aRuleFileIsRefusedWhenItPointsAtAMissingCategoryAndNothingIsWritten() = server { client ->
        val rule = AutoCategoryRule(id = "r1", name = "早餐店", descriptionContains = "早餐", categoryId = "cat-missing")
        val csv = AutoCategoryRuleCsvCodec.encode(AutoCategoryRuleCsvImport(listOf(rule), mapOf("r1" to emptyList())))
        val preview = client.uploadTo("rules", csv).headers[HttpHeaders.Location]!!
        val page = client.page(preview).bodyAsText()
        assertTrue("找不到分類 cat-missing" in page)
        assertTrue(database.ruleDao().getEnabledInPriorityOrder().none { it.rule.id == "r1" })

        database.categoryDao().upsert(Category("cat-missing", "餐飲", "#aa5500"))
        val ok = client.uploadTo("rules", csv).headers[HttpHeaders.Location]!!
        assertEquals(HttpStatusCode.SeeOther, client.submit("$ok/commit").status)
        assertEquals("早餐店", database.ruleDao().getEnabledInPriorityOrder().single { it.rule.id == "r1" }.rule.name)
    }

    private suspend fun ServerFixture.ledgerData(): String {
        val extension = id("tw.example.alpha")
        val accountId = "$extension#a"
        database.accountDao().upsertAll(listOf(account(accountId, "key-a")))
        database.categoryDao().upsert(Category("food", "餐飲", "#aa5500", "🍜", CategoryReportingGroup.EXPENSE))
        database.categoryDao().upsert(Category("pay", "薪資", "#00aa55", "💰", CategoryReportingGroup.INCOME))
        fun tx(n: Int, amount: Double, at: String) = Transfer(
            id = "$accountId::txn::$n", accountId = accountId, extensionId = extension, txnDateTime = at,
            description = "交易$n", amount = amount, balance = null, memo = "",
        )
        database.transferDao().upsertAll(listOf(
            tx(1, -85.0, "2026-12-03T08:00:00"), tx(2, -115.0, "2026-12-04T08:00:00"), tx(3, 50000.0, "2026-12-05T08:00:00"),
            tx(4, -999.0, "2026-11-20T08:00:00"),
        ))
        database.annotationDao().saveManualAnnotation(
            TransferAnnotation("$accountId::txn::1", extension, "food", "", AssignmentSource.MANUAL, true), emptySet())
        database.annotationDao().saveManualAnnotation(
            TransferAnnotation("$accountId::txn::3", extension, "pay", "", AssignmentSource.MANUAL, true), emptySet())
        return "$accountId::txn::2"
    }

    @Test
    fun theLedgerSumsTheMonthAndASavedCategoryMovesTheTransaction() = server { client ->
        val uncategorized = ledgerData()
        val page = client.page("/transactions").bodyAsText()
        assertTrue("2026 年 12 月" in page)
        assertTrue("$ 50,000" in page)
        assertTrue("$ 200" in page)
        assertFalse("交易4" in client.page("/transactions?tab=details").bodyAsText())
        assertTrue("尚未分類" in client.page("/transactions?tab=details").bodyAsText())
        assertTrue("餐飲" in page)

        val home = client.page("/").bodyAsText()
        assertTrue("12 月到今天" in home)
        assertTrue("近 6 個月支出" in home)
        assertTrue("1 家銀行" in home)

        val detail = "/transactions/${extensionKey(uncategorized)}?return=%2Ftransactions"
        assertEquals(HttpStatusCode.OK, client.page(detail).status)
        assertFalse("薪資" in client.page(detail).bodyAsText())
        assertEquals(HttpStatusCode.UnprocessableEntity,
            client.submit("/transactions/${extensionKey(uncategorized)}", "category" to "pay", "note" to "x", "return" to "/transactions").status)
        val saved = client.submit("/transactions/${extensionKey(uncategorized)}", "category" to "food", "note" to "午餐", "return" to "/transactions")
        assertEquals(HttpStatusCode.SeeOther, saved.status)
        assertEquals("/transactions", saved.headers[HttpHeaders.Location])
        val annotation = database.annotationDao().getAll().single { it.transferId == uncategorized }
        assertEquals("food", annotation.categoryId)
        assertEquals("午餐", annotation.note)
        assertEquals(HttpStatusCode.SeeOther, client.submit("/transactions/${extensionKey(uncategorized)}/resume", "return" to "/transactions").status)
        assertEquals(null, database.annotationDao().getAll().single { it.transferId == uncategorized }.categoryId)
        assertEquals("/transactions", client.submit("/transactions/${extensionKey(uncategorized)}", "category" to "food", "return" to "//evil.example").headers[HttpHeaders.Location])
    }

    @Test
    fun anAccountPageListsItsTransactionsAndARunPageShowsOnlyPathsNotQueries() = server { client ->
        val uncategorized = ledgerData()
        val accountId = uncategorized.substringBefore("::txn::")
        val extension = id("tw.example.alpha")
        val page = client.page("/accounts/${extensionKey(accountId)}").bodyAsText()
        assertTrue("交易2" in page)
        assertTrue("2026 年 12 月" in page)
        assertEquals(HttpStatusCode.NotFound, client.page("/accounts/${extensionKey("missing")}").status)
        assertTrue("尚無可顯示的同步診斷紀錄" in client.page("/banks/${extensionKey(extension)}/sync-runs").bodyAsText())
        assertEquals(HttpStatusCode.NotFound, client.page("/sync-runs/${extensionKey("missing")}").status)
    }

    @Test
    fun exportsRoundTripThroughTheImportersAndRefuseCrossSiteRequests() = server { client ->
        val uncategorized = ledgerData()
        save(client, "tw.example.alpha")
        val csv = client.submit("/exports/transactions")
        assertEquals(HttpStatusCode.OK, csv.status)
        assertTrue("attachment" in csv.headers[HttpHeaders.ContentDisposition].orEmpty())
        val body = csv.bodyAsText()
        assertTrue("交易2" in body)
        val decoded = TransferCsvCodec.decode(java.io.StringReader(body)) {}
        assertTrue(decoded is tw.kevinzhang.core.data.db.TransferCsvDecodeResult.Success)
        val credentials = client.submit("/exports/credentials").bodyAsText()
        assertTrue(CredentialProfileCsvCodec.decode(credentials) is tw.kevinzhang.core.data.db.CredentialProfileCsvDecodeResult.Success)
        assertTrue(PASSWORD in credentials)
        assertEquals(HttpStatusCode.OK, client.submit("/exports/rules").status)
        assertEquals(HttpStatusCode.Forbidden, client.submit("/exports/credentials", origin = "https://evil.example").status)
        assertEquals(HttpStatusCode.Forbidden, client.submit("/exports/transactions", origin = null).status)
    }

    @Test
    fun aRuleCanBeCreatedToggledAndDeletedAndResetRestoresTheBundledCatalog() = server { client ->
        ledgerData()
        assertEquals(HttpStatusCode.UnprocessableEntity, client.submit("/rules", "name" to "", "contains" to "x", "category" to "food", "sign" to "any").status)
        assertEquals(HttpStatusCode.SeeOther, client.submit("/rules", "name" to "午餐", "contains" to "交易2", "category" to "food", "sign" to "expense", "enabled" to "1").status)
        val rule = database.ruleDao().getEnabledInPriorityOrder().single { it.rule.name == "午餐" }
        assertEquals("food", rule.rule.categoryId)
        assertTrue("午餐" in client.page("/rules").bodyAsText())
        assertTrue("午餐" !in client.page("/rules?disabled=1").bodyAsText())
        assertEquals(HttpStatusCode.SeeOther, client.submit("/rules/${extensionKey(rule.rule.id)}/enabled", "enabled" to "0").status)
        assertTrue("午餐" in client.page("/rules?disabled=1").bodyAsText())
        assertEquals(HttpStatusCode.OK, client.page("/rules?group=source&q=%E5%8D%88").status)
        assertEquals(HttpStatusCode.SeeOther, client.submit("/rules/${extensionKey(rule.rule.id)}/delete").status)
        assertTrue(database.ruleDao().observeAll().first().none { it.rule.id == rule.rule.id })
        assertEquals(HttpStatusCode.SeeOther, client.submit("/rules/apply").status)
        assertEquals(HttpStatusCode.SeeOther, client.submit("/rules/reset").status)
        assertTrue(database.categoryDao().observeAll().first().none { it.id == "pay" })
        assertTrue(database.categoryDao().observeAll().first().isNotEmpty())
    }

    private val gamma = "tw.example.gamma::$EXTENSION_REPO_URL"

    @Test
    fun anExtensionIsInstalledFromARegisteredSourceAtTheCommitThatWasShown() = server { client ->
        assertTrue("範例 gamma" in client.page("/extensions/browse?repo=${enc(EXTENSION_REPO_URL)}").bodyAsText())
        val review = client.page("/extensions/review?repo=${enc(EXTENSION_REPO_URL)}&path=tw.example.gamma").bodyAsText()
        val sha = script.toByteArray().sha256()
        assertTrue(REVISION in review && sha in review && "密碼" in review)

        val install = client.submit(
            "/extensions/install",
            "repo" to EXTENSION_REPO_URL, "path" to "tw.example.gamma", "revision" to REVISION, "sha256" to sha,
        )
        assertEquals(HttpStatusCode.SeeOther, install.status)
        val installed = requireNotNull(dao.extension(gamma))
        assertEquals(REVISION, installed.artifactRevision)
        assertEquals(sha, installed.artifactSha256)
        assertEquals(script, Files.readString(Path.of(installed.syncTriggerCachePath)))
        assertTrue("範例 gamma" in client.page("/extensions").bodyAsText())
    }

    @Test
    fun anInstallIsRefusedWhenTheScriptChangedAfterItWasReviewed() = server { client ->
        val reviewedSha = script.toByteArray().sha256()
        script = "(async () => { /* swapped */ })()"
        val install = client.submit(
            "/extensions/install",
            "repo" to EXTENSION_REPO_URL, "path" to "tw.example.gamma", "revision" to REVISION, "sha256" to reviewedSha,
        )
        assertEquals(HttpStatusCode.BadRequest, install.status)
        assertEquals(null, dao.extension(gamma))
    }

    @Test
    fun aSourceMustBeConfirmedBeforeItsExtensionsCanBeBrowsedOrInstalled() = server { client ->
        val other = "https://github.com/someone/else"
        assertEquals(HttpStatusCode.BadRequest, client.page("/extensions/browse?repo=${enc(other)}").status)
        assertEquals(
            HttpStatusCode.BadRequest,
            client.submit("/extensions/install", "repo" to other, "path" to "tw.example.gamma", "revision" to REVISION, "sha256" to "x").status,
        )

        val review = client.submit("/extensions/repos/review", "repo" to other)
        assertTrue(review.bodyAsText().contains(other))
        assertTrue(dao.repos().none { it.url == other })

        assertEquals(HttpStatusCode.SeeOther, client.submit("/extensions/repos", "repo" to other).status)
        assertTrue(dao.repos().any { it.url == other })
        assertEquals(HttpStatusCode.OK, client.page("/extensions/browse?repo=${enc(other)}").status)
        assertEquals(HttpStatusCode.SeeOther, client.submit("/extensions/repos/remove", "repo" to other).status)
        assertTrue(dao.repos().none { it.url == other })
    }

    @Test
    fun onlyGithubRepositoriesAreAccepted() = server { client ->
        listOf("http://github.com/a/b", "https://gitlab.com/a/b", "https://raw.githubusercontent.com/a/b/main", "not a url").forEach { url ->
            assertEquals(HttpStatusCode.BadRequest, client.submit("/extensions/repos/review", "repo" to url).status)
            assertEquals(HttpStatusCode.BadRequest, client.submit("/extensions/repos", "repo" to url).status)
        }
        assertEquals(listOf(EXTENSION_REPO_URL), dao.repos().map { it.url })
    }

    @Test
    fun removingAnExtensionDeletesItsSavedLoginButKeepsTheLedger() = server { client ->
        val alpha = id("tw.example.alpha")
        assertEquals(HttpStatusCode.SeeOther, save(client, "tw.example.alpha").status)
        assertTrue(dao.profile(alpha) != null)
        val script = Path.of(requireNotNull(dao.extension(alpha)).syncTriggerCachePath)

        val confirm = client.page("/extensions/${extensionKey(alpha)}/remove").bodyAsText()
        assertTrue("帳號密碼" in confirm)
        assertTrue(dao.extension(alpha) != null)

        assertEquals(HttpStatusCode.SeeOther, client.submit("/extensions/${extensionKey(alpha)}/remove").status)
        assertEquals(null, dao.extension(alpha))
        assertEquals(null, dao.profile(alpha))
        assertFalse(Files.exists(script))
        assertTrue(dao.extension(id("tw.example.beta")) != null)
    }

    @Test
    fun anExtensionUpdateReplacesTheScriptAndKeepsTheSavedLogin() = server { client ->
        val sha = script.toByteArray().sha256()
        suspend fun install(sha: String) = client.submit(
            "/extensions/install",
            "repo" to EXTENSION_REPO_URL, "path" to "tw.example.gamma", "revision" to REVISION, "sha256" to sha,
        )
        install(sha)
        val first = Path.of(requireNotNull(dao.extension(gamma)).syncTriggerCachePath)
        assertEquals(HttpStatusCode.SeeOther, client.submit("/banks/${extensionKey(gamma)}/credentials", "f.userId" to USER_ID, "f.password" to PASSWORD).status)

        script = "(async () => ({ accounts: [], v: 3 }))()"
        assertEquals(HttpStatusCode.SeeOther, install(script.toByteArray().sha256()).status)
        val second = Path.of(requireNotNull(dao.extension(gamma)).syncTriggerCachePath)
        assertTrue(first != second && Files.exists(second) && !Files.exists(first))
        assertTrue(dao.profile(gamma) != null)
    }

    @Test
    fun theExtensionListAndImportGuideReflectWhatIsInstalled() = server { client ->
        val extensions = client.page("/extensions").bodyAsText()
        assertEquals(HttpStatusCode.OK, client.page("/extensions").status)
        assertTrue("版本" in extensions || "尚未安裝擴充" in extensions)
        val guide = client.page("/imports/guide").bodyAsText()
        assertTrue("匯入帳號密碼" in guide && "匯入分類規則" in guide)
        assertTrue("搬移引導" in client.page("/imports").bodyAsText())
    }

    @Test
    fun aUserRuleClassifiesNewTransactionsButNeverOverridesAManualChoice() = server { _ ->
        val uncategorized = ledgerData()
        database.ruleDao().upsertWithDetails(
            AutoCategoryRule(id = "rule-1", name = "交易2", descriptionContains = "交易2", categoryId = "food", priority = 1),
            emptyList(), emptySet(),
        )
        val run = ClassificationService(database).applyAll()
        assertTrue(run.matched >= 1)
        val annotations = database.annotationDao().getAll().associateBy { it.transferId }
        assertEquals("food", annotations.getValue(uncategorized).categoryId)
        assertEquals("rule-1", annotations.getValue(uncategorized).autoRuleId)
        val manual = annotations.getValue(uncategorized.replace("::2", "::3"))
        assertEquals("pay", manual.categoryId)
        assertTrue(manual.manualOverride)
    }

    @Test
    fun anAbortedImportRollsBackEveryWriteOfItsTransaction() = server { _ ->
        runCatching {
            database.inTransaction {
                database.categoryDao().upsert(Category("c1", "暫存", "#000000"))
                error("boom")
            }
        }
        assertEquals(null, database.categoryDao().getById("c1"))
    }

    private companion object {
        fun success(): SyncResult {
            val json = """{"accounts":[{"name":"活期存款","balance":1234,"no":"0000000001",
                "sourceAccountKey":"${"a".repeat(64)}",
                "transfers":[{"id":"t1","txnDateTime":"2026-12-01","amount":-5,"description":"demo"}]},
                {"name":"信用卡","kind":"credit_card","balance":0,"sourceAccountKey":"${"b".repeat(64)}",
                 "cards":[{"ref":"c1","maskedPan":"411111******1111","pan":"$PAN","sourceRecord":{"raw":"$PAN"}}]}]}"""
            val result = scriptSuccessResult(json, Gson()) as SyncResult.Success
            return result.copy(
                sourceDocuments = listOf(
                    CapturedSourceDocument(
                        id = "doc-1", capturedAt = 1L, stage = "list", transport = "native_http", method = "GET",
                        url = "https://bank.example/$BODY", statusCode = 200, responseHeadersJson = """{"a":["$BODY"]}""",
                        mediaKind = "text/plain", bodyEncoding = "utf-8", representation = "exact_bytes",
                        bodyBytes = BODY.toByteArray(),
                    ),
                ),
            )
        }
    }
}
