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
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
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
import tw.kevinzhang.core.data.model.AssetKind
import tw.kevinzhang.core.data.model.CredentialProfile
import tw.kevinzhang.core.data.model.InstalledExtension
import tw.kevinzhang.extension_runtime.ExtensionCredential
import tw.kevinzhang.extension_runtime.ExtensionRunner
import tw.kevinzhang.extension_runtime.ExtensionSyncContext
import tw.kevinzhang.extension_runtime.data.CapturedSourceDocument
import tw.kevinzhang.extension_runtime.data.SyncResult
import tw.kevinzhang.extension_runtime.scriptSuccessResult
import tw.kevinzhang.moneylook.server.web.AllowedHosts
import tw.kevinzhang.moneylook.server.imports.CredentialImports
import tw.kevinzhang.moneylook.server.web.BankWeb
import tw.kevinzhang.moneylook.server.web.ImportWeb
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
            application { moneylook(AllowedHosts(8787, listOf("box.example.ts.net")), BankWeb(server.dao, server.box, server.sync), ImportWeb(CredentialImports(server.dao, server.box))) }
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
        assertFalse(BODY in storedBytes())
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
