package tw.kevinzhang.moneylook.server.web

import com.google.gson.Gson
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.io.StringWriter
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import tw.kevinzhang.core.data.db.AutoCategoryRuleCsvCodec
import tw.kevinzhang.core.data.db.AutoCategoryRuleCsvImport
import tw.kevinzhang.core.data.db.CredentialProfileCsvCodec
import tw.kevinzhang.core.data.db.CredentialProfileCsvExtension
import tw.kevinzhang.core.data.db.CredentialProfileCsvFieldDefinition
import tw.kevinzhang.core.data.db.TransferCsvAccountMetadata
import tw.kevinzhang.core.data.db.TransferCsvCodec
import tw.kevinzhang.core.data.db.TransferCsvRecord
import tw.kevinzhang.core.data.db.TransferCsvTagAssignment
import tw.kevinzhang.core.data.model.AutoCategoryRuleOrigin
import tw.kevinzhang.moneylook.server.SecretBox
import tw.kevinzhang.moneylook.server.ServerDatabase
import tw.kevinzhang.moneylook.server.imports.ImportKind
import tw.kevinzhang.moneylook.ui.home.CredentialJsonCodec

private const val PAGE = 500

/**
 * CSV downloads in the same layouts Android imports. Every export is a POST so the Origin check
 * applies: a page on another site cannot trigger a download of credentials.
 */
class ExportWeb(private val db: ServerDatabase, private val box: SecretBox) {
    private val credentialCodec = CredentialJsonCodec(Gson())

    fun install(application: Application) = application.routing {
        post("/exports/credentials") { call.respondCsv(ImportKind.CREDENTIALS) { credentials() } }
        post("/exports/transactions") { call.respondCsv(ImportKind.TRANSACTIONS) { transactions() } }
        post("/exports/rules") { call.respondCsv(ImportKind.RULES) { rules() } }
    }

    private suspend fun ApplicationCall.respondCsv(kind: ImportKind, build: suspend () -> String?) {
        val csv = build() ?: return respondText("沒有可匯出的資料", status = HttpStatusCode.UnprocessableEntity)
        response.header(
            HttpHeaders.ContentDisposition,
            ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "moneylook-${kind.path}-${LocalDate.now()}.csv").toString(),
        )
        respondText(csv, ContentType.Text.CSV.withCharset(Charsets.UTF_8))
    }

    private suspend fun rules(): String {
        val rules = db.ruleDao().observeAll().first().filter { !it.rule.isDefault && it.rule.origin != AutoCategoryRuleOrigin.PUBLIC_DEFAULT }
        return AutoCategoryRuleCsvCodec.encode(
            AutoCategoryRuleCsvImport(
                rules = rules.map { it.rule },
                conditionsByRuleId = rules.associate { it.rule.id to it.conditions },
                tagsByRuleId = rules.associate { it.rule.id to it.tags.map { tag -> tag.id } },
            ),
        )
    }

    private suspend fun credentials(): String? {
        val extensions = db.serverDao().extensions().associateBy { it.id }
        val rows = db.serverDao().profiles().mapNotNull { profile ->
            val extension = extensions[profile.extensionId] ?: return@mapNotNull null
            CredentialProfileCsvExtension(
                extensionId = extension.id,
                extensionName = extension.name,
                profile = profile.copy(credential = box.open(profile.credential)),
                fields = credentialCodec.parseFields(extension.credentialFieldsJson).map {
                    CredentialProfileCsvFieldDefinition(key = it.key, label = it.label, type = it.type, required = it.required)
                },
            )
        }
        return rows.takeIf { it.isNotEmpty() }?.let(CredentialProfileCsvCodec::encode)
    }

    private suspend fun transactions(): String? {
        val accounts = db.serverDao().accounts().associateBy { it.id }
        val extensions = db.serverDao().extensions().associateBy { it.id }
        val writer = StringWriter()
        val encoder = TransferCsvCodec.encoder(writer)
        var offset = 0
        var count = 0
        while (true) {
            val page = db.annotationDao().getAllDetailsPage(PAGE, offset)
            if (page.isEmpty()) break
            val sources = db.annotationDao().getTagCrossRefsForTransferIds(page.map { it.transfer.id }).associateBy { it.transferId to it.tagId }
            page.forEach { detail ->
                val account = accounts[detail.transfer.accountId] ?: return@forEach
                val sourceKey = account.sourceAccountKey?.takeIf(String::isNotBlank) ?: return@forEach
                val extension = extensions[account.extensionId] ?: return@forEach
                encoder.write(
                    TransferCsvRecord(
                        account = TransferCsvAccountMetadata(
                            exportedAccountId = account.id,
                            extensionId = account.extensionId,
                            sourceAccountKey = sourceKey,
                            kind = account.kind,
                            currency = account.currency,
                            accountName = account.accountName,
                            extensionName = extension.name,
                        ),
                        transfer = detail.transfer.copy(sourceRecordJson = null, sourceFieldsJson = null, sourceFactsJson = null),
                        annotation = detail.annotation,
                        category = detail.category,
                        tags = detail.tags.mapNotNull { tag ->
                            sources[detail.transfer.id to tag.id]?.let { TransferCsvTagAssignment(tag = tag, source = it.source) }
                        },
                    ),
                )
                count++
            }
            offset += page.size
        }
        encoder.finish()
        return writer.toString().takeIf { count > 0 }
    }
}
