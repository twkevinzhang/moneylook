package tw.kevinzhang.moneylook.server.web

import com.google.gson.Gson
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.html.respondHtml
import io.ktor.server.request.header
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.html.body
import kotlinx.html.stream.createHTML
import tw.kevinzhang.core.data.model.Account
import tw.kevinzhang.core.data.model.AssetKind
import tw.kevinzhang.core.data.model.CredentialProfile
import tw.kevinzhang.core.data.model.InstalledExtension
import tw.kevinzhang.moneylook.server.SecretBox
import tw.kevinzhang.moneylook.server.ServerDao
import tw.kevinzhang.moneylook.server.sync.PERSIST_ERROR_STATUS
import tw.kevinzhang.moneylook.server.sync.SyncPhase
import tw.kevinzhang.moneylook.server.sync.SyncService
import tw.kevinzhang.moneylook.ui.home.APP_ERROR_STATUS
import tw.kevinzhang.moneylook.ui.home.APP_FAILURE_MESSAGE
import tw.kevinzhang.moneylook.ui.home.BANK_MAINTENANCE_MESSAGE
import tw.kevinzhang.moneylook.ui.home.BANK_MAINTENANCE_STATUS
import tw.kevinzhang.moneylook.ui.home.CREDENTIAL_REJECTED_MESSAGE
import tw.kevinzhang.moneylook.ui.home.CREDENTIAL_REJECTED_STATUS
import tw.kevinzhang.moneylook.ui.home.CredentialJsonCodec
import tw.kevinzhang.moneylook.ui.home.accountRowPresentation
import tw.kevinzhang.moneylook.ui.home.formatCurrencyAmount
import tw.kevinzhang.moneylook.ui.home.globalSyncNotices
import tw.kevinzhang.moneylook.ui.home.isBankRowProblem

private const val DEFAULT_CRON = "0 8 * * *"
private const val DEFAULT_TIMEZONE = "Asia/Taipei"

class BankWeb(
    private val dao: ServerDao,
    private val box: SecretBox,
    private val sync: SyncService,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val codec = CredentialJsonCodec(Gson())

    fun install(application: Application) = application.routing {
        get("/") { call.respondRedirect("/banks") }
        get("/banks") {
            val view = banks()
            call.response.header(HttpHeaders.Vary, "HX-Request")
            if (call.isFragment()) call.respondFragment(view) else call.respondHtml { banksPage(view) }
        }
        get("/sync-jobs") {
            // 286 tells htmx to stop polling.
            call.respondFragment(banks(), if (sync.active) HttpStatusCode.OK else HttpStatusCode(286, "Stop Polling"))
        }
        post("/sync-jobs") {
            val form = call.receiveParameters()
            val configured = dao.profiles().map(CredentialProfile::extensionId).toSet()
            val requested = if (form["scope"] == "all") {
                configured
            } else {
                setOfNotNull(form["ext"]?.let(::extensionId)?.takeIf { it in configured })
            }
            requested.forEach(sync::request)
            if (call.isFragment()) call.respondFragment(banks(), HttpStatusCode.Accepted)
            else call.seeOther("/banks")
        }
        get("/banks/{extKey}/credentials") {
            val extension = extension() ?: return@get notFound()
            val profile = dao.profile(extension.id)
            val view = credentials(extension, profile, storedValues(profile))
            call.respondHtml { credentialsPage(view) }
        }
        post("/banks/{extKey}/credentials") {
            val extension = extension() ?: return@post notFound()
            val form = call.receiveParameters()
            val profile = dao.profile(extension.id)
            val fields = codec.parseFields(extension.credentialFieldsJson)
            val submitted = fields.associate { it.key to form["f.${it.key}"].orEmpty() }
            val resolution = codec.resolveForSave(fields, submitted, storedValues(profile))
            val missing = resolution.missingRequiredField
            if (missing != null) {
                val view = credentials(extension, profile, resolution.values).copy(invalidField = missing.key)
                return@post call.respondHtml(HttpStatusCode.UnprocessableEntity) { credentialsPage(view) }
            }
            dao.upsertProfile(
                CredentialProfile(
                    extensionId = extension.id,
                    credential = box.seal(codec.encodeCredential(resolution.values)),
                    scheduleEnabled = false,
                    scheduleCron = profile?.scheduleCron ?: extension.suggestedScheduleCron ?: DEFAULT_CRON,
                    timezoneId = profile?.timezoneId ?: extension.suggestedScheduleTimezone,
                    lastRunAt = profile?.lastRunAt,
                    lastRunStatus = profile?.lastRunStatus,
                ),
            )
            call.seeOther("/banks")
        }
        post("/banks/{extKey}/credentials/delete") {
            val extension = extension() ?: return@post notFound()
            dao.deleteProfile(extension.id)
            call.seeOther("/banks")
        }
        get("/static/{name}") {
            val name = call.parameters["name"]
            val type = STATIC_TYPES[name] ?: return@get notFound()
            val bytes = checkNotNull(BankWeb::class.java.getResourceAsStream("/static/$name")).use { it.readBytes() }
            call.respondBytes(bytes, type)
        }
    }.let {}

    private suspend fun RoutingContext.extension(): InstalledExtension? =
        call.parameters["extKey"]?.let(::extensionId)?.let { dao.extension(it) }

    private suspend fun RoutingContext.notFound() {
        call.respondHtml(HttpStatusCode.NotFound) { notFoundPage() }
    }

    private fun ApplicationCall.isFragment(): Boolean =
        request.header("HX-Request") == "true" && request.header("HX-History-Restore-Request") != "true"

    private suspend fun ApplicationCall.respondFragment(view: BanksView, status: HttpStatusCode = HttpStatusCode.OK) {
        val html = createHTML().body { banksList(view) }.substringAfter("<body>").substringBeforeLast("</body>")
        respondText(html, ContentType.Text.Html, status)
    }

    private suspend fun ApplicationCall.seeOther(location: String) {
        response.header(HttpHeaders.Location, location)
        respondText("", status = HttpStatusCode.SeeOther)
    }

    private fun storedValues(profile: CredentialProfile?): Map<String, String> =
        profile?.let { codec.parseCredential(box.open(it.credential)) }.orEmpty()

    private fun credentials(extension: InstalledExtension, profile: CredentialProfile?, values: Map<String, String>): CredentialsView {
        val fields = codec.parseFields(extension.credentialFieldsJson)
        return CredentialsView(
            key = extensionKey(extension.id),
            name = extension.name,
            fields = fields,
            values = values.filterKeys { key -> fields.any { it.key == key && !it.isPassword } },
            configured = profile != null,
            cron = profile?.scheduleCron ?: extension.suggestedScheduleCron ?: DEFAULT_CRON,
            timezone = profile?.timezoneId ?: DEFAULT_TIMEZONE,
        )
    }

    private suspend fun banks(): BanksView {
        val profiles = dao.profiles().associateBy(CredentialProfile::extensionId)
        val accounts = dao.accounts().groupBy(Account::extensionId)
        val cards = dao.cardCounts().associate { it.accountId to it.count }
        val banks = dao.extensions().map { extension ->
            val profile = profiles[extension.id]
            val phase = sync.phase(extension.id)
            // A run in progress outranks the previous outcome.
            val status = profile?.lastRunStatus?.takeIf { phase == null && isBankRowProblem(it) }
            BankView(
                key = extensionKey(extension.id),
                name = extension.name,
                summary = profile?.let { summary(extension, it) },
                busy = when (phase) {
                    SyncPhase.QUEUED -> "排隊中"
                    SyncPhase.RUNNING -> "同步中"
                    null -> null
                },
                problem = status?.let(::problemText),
                problemIsPartial = status == PARTIAL_STATUS,
                problemOpensCredentials = status == CREDENTIAL_REJECTED_STATUS,
                accounts = accounts[extension.id].orEmpty().map { account(it, cards[it.id] ?: 0) },
            )
        }
        val notices = globalSyncNotices(profiles.values.map(CredentialProfile::lastRunStatus))
        return BanksView(notices, banks, polling = sync.active)
    }

    private fun summary(extension: InstalledExtension, profile: CredentialProfile): String {
        val values = storedValues(profile)
        return codec.parseFields(extension.credentialFieldsJson)
            .filter { it.summary && !it.isPassword }
            .mapNotNull { values[it.key]?.takeIf(String::isNotBlank) }
            .joinToString(" · ")
            .ifBlank { "登入資料已設定" }
    }

    private fun account(account: Account, cardCount: Int): AccountView {
        val row = accountRowPresentation(account.kind, account.balance, account.currency, account.availableCredit, account.accountNo)
        val isCard = account.kind == AssetKind.CREDIT_CARD
        return AccountView(
            name = if (isCard && cardCount > 0) "信用卡 · $cardCount 張卡" else account.accountName,
            detail = if (isCard) row.supportingText else row.accountNumberText,
            kind = account.kind,
            row = row,
            synced = relativeTime(account.lastSyncAt),
        )
    }

    private fun problemText(status: String): String? = when (status) {
        "success" -> null
        PARTIAL_STATUS -> "部分資料同步失敗，已保留上次資料"
        PERSIST_ERROR_STATUS -> "同步資料儲存失敗"
        CREDENTIAL_REJECTED_STATUS -> CREDENTIAL_REJECTED_MESSAGE
        BANK_MAINTENANCE_STATUS -> BANK_MAINTENANCE_MESSAGE
        APP_ERROR_STATUS -> APP_FAILURE_MESSAGE
        else -> "同步失敗"
    }

    private fun relativeTime(at: Long): String {
        val minutes = (clock() - at) / 60_000
        return when {
            minutes >= 1440 -> "${minutes / 1440} 天前"
            minutes >= 60 -> "${minutes / 60} 小時前"
            minutes >= 1 -> "$minutes 分鐘前"
            else -> "剛剛"
        }
    }

    private companion object {
        const val PARTIAL_STATUS = "partial"
        val STATIC_TYPES = mapOf(
            "app.css" to ContentType.Text.CSS,
            "htmx.min.js" to ContentType.Text.JavaScript,
        )
    }
}
