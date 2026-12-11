package tw.kevinzhang.extension_runtime

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import tw.kevinzhang.core.data.model.AssetKind
import tw.kevinzhang.extension_runtime.data.AccountData
import tw.kevinzhang.extension_runtime.data.CardData
import tw.kevinzhang.extension_runtime.data.KindSyncResult
import tw.kevinzhang.extension_runtime.data.KindSyncStatus
import tw.kevinzhang.extension_runtime.data.SyncResult
import tw.kevinzhang.extension_runtime.data.TransferData
import tw.kevinzhang.extension_runtime.data.TransferSyncData
import tw.kevinzhang.extension_runtime.data.TransferSyncRangeData

fun parseAccounts(json: String, gson: Gson): SyncResult? = try {
    val type = object : TypeToken<Map<String, Any>>() {}.type
    val map: Map<String, Any> = gson.fromJson(json, type)
    val rawList = map["accounts"] as? List<*> ?: return null
    val accounts = rawList.map { item ->
        val account = item as? Map<*, *> ?: return SyncResult.Error("script result contains invalid account")
        val name = account["name"] as? String
            ?: return SyncResult.Error("script result contains invalid account")
        val balance = finiteNumber(account["balance"])
            ?: return SyncResult.Error("script result contains invalid account balance")
        val currency = account["currency"] as? String ?: "TWD"
        val kind = (if ("kind" in account) parseAssetKind(account["kind"]) else AssetKind.DEPOSIT)
            ?: return SyncResult.Error("script result contains invalid account kind")
        val no = optionalString(account, "no")
            ?: return SyncResult.Error("script result contains invalid account")
        val sourceAccountKey = optionalNonBlankString(account, "sourceAccountKey")
            ?: return SyncResult.Error("script result contains invalid source account key")
        if (sourceAccountKey.value != null &&
            (!SOURCE_ACCOUNT_KEY_PATTERN.matches(sourceAccountKey.value) || sourceAccountKey.value == no.value)
        ) {
            return SyncResult.Error("script result contains invalid source account key")
        }
        val branchName = optionalString(account, "branchName")
            ?: return SyncResult.Error("script result contains invalid account")
        val availableCredit = optionalFiniteNumber(account, "availableCredit")
            ?: return SyncResult.Error("script result contains invalid available credit")
        val creditLimit = optionalFiniteNumber(account, "creditLimit")
            ?: return SyncResult.Error("script result contains invalid credit limit")
        if (kind != AssetKind.CREDIT_CARD && (availableCredit.value != null || creditLimit.value != null)) {
            return SyncResult.Error("script result contains credit fields for a non-card account")
        }
        val cards = if ("cards" in account) {
            if (kind != AssetKind.CREDIT_CARD) {
                return SyncResult.Error("script result contains cards for a non-card account")
            }
            parseCards(account) ?: return SyncResult.Error("script result contains invalid card")
        } else {
            emptyList()
        }
        val cardsComplete = when {
            "cardsComplete" !in account -> null
            kind != AssetKind.CREDIT_CARD -> {
                return SyncResult.Error("script result contains card status for a non-card account")
            }
            "cards" !in account -> return SyncResult.Error("script result contains card status without cards")
            account["cardsComplete"] is Boolean -> account["cardsComplete"] as Boolean
            else -> return SyncResult.Error("script result contains invalid card status")
        }
        if (kind != AssetKind.DEPOSIT && balance < 0) {
            return SyncResult.Error("script result contains invalid debt balance")
        }
        val sourceRecord = optionalMap(account, "sourceRecord")
            ?: return SyncResult.Error("script result contains invalid account source record")
        val sourceFields = optionalMap(account, "sourceFields")
            ?: return SyncResult.Error("script result contains invalid account source fields")
        val sourceFacts = optionalMap(account, "sourceFacts")
            ?: return SyncResult.Error("script result contains invalid account source facts")
        val parserVersion = optionalNonBlankString(account, "parserVersion")
            ?: return SyncResult.Error("script result contains invalid account parser version")

        val transferSync = if ("transferSync" in account) {
            parseTransferSync(account) ?: return SyncResult.Error("script result contains invalid transfer sync")
        } else {
            null
        }
        val transfers = parseTransfers(account, requireIsoDate = transferSync != null, cards = cards)
            ?: return SyncResult.Error("script result contains invalid transfer")
        if (transferSync != null && transfers.any { transfer ->
                !transferDateInRequestedRange(transfer.txnDateTime, transferSync)
            }
        ) {
            return SyncResult.Error("script result contains transfer outside requested range")
        }
        AccountData(
            name = name,
            balance = balance,
            currency = currency,
            no = no.value,
            sourceAccountKey = sourceAccountKey.value,
            kind = kind,
            branchName = branchName.value,
            availableCredit = availableCredit.value,
            creditLimit = creditLimit.value,
            cards = cards,
            cardsComplete = cardsComplete,
            transfers = transfers,
            transferSync = transferSync,
            sourceRecord = sourceRecord.value,
            sourceFields = sourceFields.value,
            sourceFacts = sourceFacts.value,
            parserVersion = parserVersion.value,
        )
    }
    val kindSync = if ("kindSync" in map) {
        parseKindSync(map, accounts) ?: return SyncResult.Error("script result contains invalid kind sync")
    } else {
        null
    }
    val cursorIdentities = accounts.mapNotNull { account ->
        account.sourceAccountKey?.let { key -> listOf(key, account.kind.name, account.currency) }
    }
    if (cursorIdentities.size != cursorIdentities.distinct().size) {
        SyncResult.Error("script result contains duplicate source account key")
    } else {
        SyncResult.Success(accounts, kindSync)
    }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    SyncResult.Error(
        message = "failed to parse script result",
        origin = "PARSER",
        cause = e,
        rawMessage = e.message ?: e.toString(),
        rawStack = e.stackTraceToString(),
        rawDiagnosticJson = json,
    )
}

private data class OptionalValue<T>(val value: T?)

/** Source keys are deliberately constrained so raw account/card numbers cannot enter sdk.sync. */
private val SOURCE_ACCOUNT_KEY_PATTERN = Regex("[0-9a-f]{64}")
private val KIND_SYNC_CODE_PATTERN = Regex("[A-Z0-9_]{1,32}")
private val CARD_REF_PATTERN = Regex("[A-Za-z][A-Za-z0-9_.:-]{0,127}")
private val LAST_FOUR_PATTERN = Regex("[0-9]{4}")
private val MERCHANT_CATEGORY_CODE_PATTERN = Regex("[0-9]{4}")

private fun parseKindSync(
    root: Map<String, Any>,
    accounts: List<AccountData>,
): List<KindSyncResult>? {
    val rawResults = root["kindSync"] as? List<*> ?: return null
    val results = rawResults.map { raw ->
        val result = raw as? Map<*, *> ?: return null
        val kind = parseAssetKind(result["kind"]) ?: return null
        val status = parseKindSyncStatus(result["status"]) ?: return null
        val code = when {
            "code" !in result -> null
            result["code"] is String && KIND_SYNC_CODE_PATTERN.matches(result["code"] as String) -> result["code"] as String
            else -> return null
        }
        val rawMessage = optionalString(result, "rawMessage") ?: return null
        val rawStack = optionalString(result, "rawStack") ?: return null
        val rawDiagnosticJson = optionalString(result, "rawDiagnosticJson") ?: return null
        if (
            status == KindSyncStatus.FAILED &&
            (rawMessage.value == null || rawDiagnosticJson.value == null)
        ) {
            return null
        }
        KindSyncResult(
            kind = kind,
            status = status,
            code = code,
            rawMessage = rawMessage.value,
            rawStack = rawStack.value,
            rawDiagnosticJson = rawDiagnosticJson.value,
        )
    }
    if (results.map { it.kind }.distinct().size != results.size) return null
    if (results.none { it.status == KindSyncStatus.COMPLETE }) return null
    val completeKinds = results
        .filter { it.status == KindSyncStatus.COMPLETE }
        .map { it.kind }
        .toSet()
    if (accounts.any { it.kind !in completeKinds }) return null
    return results
}

private fun parseKindSyncStatus(value: Any?): KindSyncStatus? = when (value) {
    "complete" -> KindSyncStatus.COMPLETE
    "failed" -> KindSyncStatus.FAILED
    "not_applicable" -> KindSyncStatus.NOT_APPLICABLE
    else -> null
}

private fun optionalString(account: Map<*, *>, key: String): OptionalValue<String>? = when {
    key !in account -> OptionalValue(null)
    account[key] is String -> OptionalValue(account[key] as String)
    else -> null
}

private fun optionalNonBlankString(account: Map<*, *>, key: String): OptionalValue<String>? = when {
    key !in account -> OptionalValue(null)
    account[key] is String && (account[key] as String).isNotBlank() -> OptionalValue(account[key] as String)
    else -> null
}

private fun optionalFiniteNumber(account: Map<*, *>, key: String): OptionalValue<Double>? = when {
    key !in account -> OptionalValue(null)
    else -> finiteNumber(account[key])?.let(::OptionalValue)
}

private fun optionalInt(account: Map<*, *>, key: String): OptionalValue<Int>? = when {
    key !in account -> OptionalValue(null)
    else -> finiteNumber(account[key])
        ?.takeIf { it == it.toInt().toDouble() }
        ?.toInt()
        ?.let(::OptionalValue)
}

private fun optionalBoolean(account: Map<*, *>, key: String): OptionalValue<Boolean>? = when {
    key !in account -> OptionalValue(null)
    account[key] is Boolean -> OptionalValue(account[key] as Boolean)
    else -> null
}

@Suppress("UNCHECKED_CAST")
private fun optionalMap(account: Map<*, *>, key: String): OptionalValue<Map<String, Any?>>? = when {
    key !in account -> OptionalValue(null)
    account[key] is Map<*, *> && (account[key] as Map<*, *>).keys.all { it is String } ->
        OptionalValue(account[key] as Map<String, Any?>)
    else -> null
}

private fun finiteNumber(value: Any?): Double? =
    (value as? Number)?.toDouble()?.takeIf { it.isFinite() }

private fun parseTransfers(
    account: Map<*, *>,
    requireIsoDate: Boolean,
    cards: List<CardData>,
): List<TransferData>? {
    if ("transfers" !in account) return emptyList()
    val rawTransfers = account["transfers"] as? List<*> ?: return null
    return rawTransfers.map { rawTransfer ->
        val transfer = rawTransfer as? Map<*, *> ?: return null
        val txnDateTime = (transfer["txnDateTime"] as? String)
            ?.takeIf { it.isNotBlank() && (!requireIsoDate || parseTransferDate(it) != null) }
            ?: return null
        val description = optionalString(transfer, "description") ?: return null
        val memo = optionalString(transfer, "memo") ?: return null
        val amount = finiteNumber(transfer["amount"]) ?: return null
        val balance = optionalFiniteNumber(transfer, "balance") ?: return null
        val id = optionalString(transfer, "id")?.value
        if (id != null && id.isBlank()) return null
        val type = optionalNonBlankString(transfer, "type") ?: return null
        val status = optionalNonBlankString(transfer, "status") ?: return null
        val postingDateTime = optionalNonBlankString(transfer, "postingDateTime") ?: return null
        if (postingDateTime.value != null && parseTransferDate(postingDateTime.value) == null) {
            return null
        }
        val cardRef = optionalNonBlankString(transfer, "cardRef") ?: return null
        if (cardRef.value != null && cardRef.value !in cards.map(CardData::ref).toSet()) return null
        val merchantName = optionalNonBlankString(transfer, "merchantName") ?: return null
        val merchantCategoryCode = optionalNonBlankString(transfer, "merchantCategoryCode") ?: return null
        if (merchantCategoryCode.value != null &&
            !MERCHANT_CATEGORY_CODE_PATTERN.matches(merchantCategoryCode.value)
        ) {
            return null
        }
        val counterpartyName = optionalNonBlankString(transfer, "counterpartyName") ?: return null
        val purpose = optionalNonBlankString(transfer, "purpose") ?: return null
        val authorizationDateTime = optionalNonBlankString(transfer, "authorizationDateTime") ?: return null
        val valueDateTime = optionalNonBlankString(transfer, "valueDateTime") ?: return null
        val referenceNumber = optionalNonBlankString(transfer, "referenceNumber") ?: return null
        val authorizationCode = optionalNonBlankString(transfer, "authorizationCode") ?: return null
        val channel = optionalNonBlankString(transfer, "channel") ?: return null
        val direction = optionalNonBlankString(transfer, "direction") ?: return null
        if (direction.value != null && direction.value !in setOf("debit", "credit")) return null
        val transactionCode = optionalNonBlankString(transfer, "transactionCode") ?: return null
        val originalAmount = optionalFiniteNumber(transfer, "originalAmount") ?: return null
        val originalCurrency = optionalNonBlankString(transfer, "originalCurrency") ?: return null
        val settlementAmount = optionalFiniteNumber(transfer, "settlementAmount") ?: return null
        val settlementCurrency = optionalNonBlankString(transfer, "settlementCurrency") ?: return null
        val exchangeRate = optionalFiniteNumber(transfer, "exchangeRate") ?: return null
        val feeAmount = optionalFiniteNumber(transfer, "feeAmount") ?: return null
        val feeCurrency = optionalNonBlankString(transfer, "feeCurrency") ?: return null
        val taxAmount = optionalFiniteNumber(transfer, "taxAmount") ?: return null
        val taxCurrency = optionalNonBlankString(transfer, "taxCurrency") ?: return null
        val merchantLocation = optionalNonBlankString(transfer, "merchantLocation") ?: return null
        val counterpartyAccount = optionalNonBlankString(transfer, "counterpartyAccount") ?: return null
        val counterpartyBank = optionalNonBlankString(transfer, "counterpartyBank") ?: return null
        val installmentNumber = optionalInt(transfer, "installmentNumber") ?: return null
        val installmentTotal = optionalInt(transfer, "installmentTotal") ?: return null
        if (
            installmentNumber.value != null &&
            (installmentNumber.value <= 0 || installmentTotal.value == null ||
                installmentTotal.value <= 0 || installmentNumber.value > installmentTotal.value)
        ) return null
        val isRefund = optionalBoolean(transfer, "isRefund") ?: return null
        val isReversal = optionalBoolean(transfer, "isReversal") ?: return null
        val originalTransactionSourceId =
            optionalNonBlankString(transfer, "originalTransactionSourceId") ?: return null
        val sourceRecord = optionalMap(transfer, "sourceRecord") ?: return null
        val sourceFields = optionalMap(transfer, "sourceFields") ?: return null
        val sourceFacts = optionalMap(transfer, "sourceFacts") ?: return null
        val parserVersion = optionalNonBlankString(transfer, "parserVersion") ?: return null
        TransferData(
            txnDateTime = txnDateTime,
            description = description.value ?: "",
            amount = amount,
            balance = balance.value,
            memo = memo.value ?: "",
            type = type.value,
            status = status.value,
            id = id,
            postingDateTime = postingDateTime.value,
            cardRef = cardRef.value,
            merchantName = merchantName.value,
            merchantCategoryCode = merchantCategoryCode.value,
            counterpartyName = counterpartyName.value,
            purpose = purpose.value,
            authorizationDateTime = authorizationDateTime.value,
            valueDateTime = valueDateTime.value,
            referenceNumber = referenceNumber.value,
            authorizationCode = authorizationCode.value,
            channel = channel.value,
            direction = direction.value,
            transactionCode = transactionCode.value,
            originalAmount = originalAmount.value,
            originalCurrency = originalCurrency.value,
            settlementAmount = settlementAmount.value,
            settlementCurrency = settlementCurrency.value,
            exchangeRate = exchangeRate.value,
            feeAmount = feeAmount.value,
            feeCurrency = feeCurrency.value,
            taxAmount = taxAmount.value,
            taxCurrency = taxCurrency.value,
            merchantLocation = merchantLocation.value,
            counterpartyAccount = counterpartyAccount.value,
            counterpartyBank = counterpartyBank.value,
            installmentNumber = installmentNumber.value,
            installmentTotal = installmentTotal.value,
            isRefund = isRefund.value,
            isReversal = isReversal.value,
            originalTransactionSourceId = originalTransactionSourceId.value,
            sourceRecord = sourceRecord.value,
            sourceFields = sourceFields.value,
            sourceFacts = sourceFacts.value,
            parserVersion = parserVersion.value,
        )
    }
}

private fun parseCards(account: Map<*, *>): List<CardData>? {
    val rawCards = account["cards"] as? List<*> ?: return null
    val cards = rawCards.map { rawCard ->
        val card = rawCard as? Map<*, *> ?: return null
        if (card.keys.any { key -> isForbiddenCardField(key as? String) }) return null
        val ref = (card["ref"] as? String)?.takeIf(CARD_REF_PATTERN::matches) ?: return null
        val sourceCardKey = optionalNonBlankString(card, "sourceCardKey") ?: return null
        if (sourceCardKey.value != null && !SOURCE_ACCOUNT_KEY_PATTERN.matches(sourceCardKey.value)) return null
        val pan = optionalNonBlankString(card, "pan") ?: return null
        if (pan.value != null && !isValidPan(pan.value)) return null
        val maskedPan = optionalNonBlankString(card, "maskedPan") ?: return null
        if (maskedPan.value != null && maskedPan.value.all(Char::isDigit)) return null
        val lastFour = optionalNonBlankString(card, "lastFour") ?: return null
        if (lastFour.value != null && !LAST_FOUR_PATTERN.matches(lastFour.value)) return null
        if (pan.value != null && lastFour.value != null && !pan.value.endsWith(lastFour.value)) return null
        val displayName = optionalNonBlankString(card, "displayName") ?: return null
        val network = optionalNonBlankString(card, "network") ?: return null
        val productType = optionalNonBlankString(card, "productType") ?: return null
        val holderRole = optionalNonBlankString(card, "holderRole") ?: return null
        if (holderRole.value != null && holderRole.value !in setOf("primary", "supplementary")) return null
        val holderName = optionalNonBlankString(card, "holderName") ?: return null
        val status = optionalNonBlankString(card, "status") ?: return null
        val expiryMonth = optionalInt(card, "expiryMonth") ?: return null
        val expiryYear = optionalInt(card, "expiryYear") ?: return null
        if ((expiryMonth.value == null) != (expiryYear.value == null)) return null
        if (expiryMonth.value != null && expiryMonth.value !in 1..12) return null
        if (expiryYear.value != null && expiryYear.value !in 2000..2200) return null
        val creditLimit = optionalFiniteNumber(card, "creditLimit") ?: return null
        val availableCredit = optionalFiniteNumber(card, "availableCredit") ?: return null
        if (creditLimit.value != null && creditLimit.value < 0.0) return null
        if (availableCredit.value != null && availableCredit.value < 0.0) return null
        val sourceRecord = optionalMap(card, "sourceRecord") ?: return null
        val sourceFields = optionalMap(card, "sourceFields") ?: return null
        val sourceFacts = optionalMap(card, "sourceFacts") ?: return null
        val parserVersion = optionalNonBlankString(card, "parserVersion") ?: return null
        CardData(
            ref = ref,
            sourceCardKey = sourceCardKey.value,
            pan = pan.value,
            maskedPan = maskedPan.value,
            lastFour = lastFour.value,
            displayName = displayName.value,
            network = network.value,
            productType = productType.value,
            holderRole = holderRole.value,
            holderName = holderName.value,
            status = status.value,
            expiryMonth = expiryMonth.value,
            expiryYear = expiryYear.value,
            creditLimit = creditLimit.value,
            availableCredit = availableCredit.value,
            sourceRecord = sourceRecord.value,
            sourceFields = sourceFields.value,
            sourceFacts = sourceFacts.value,
            parserVersion = parserVersion.value,
        )
    }
    val uniqueRefs = cards.map(CardData::ref).distinct().size == cards.size
    val sourceKeys = cards.mapNotNull(CardData::sourceCardKey)
    val uniqueSourceKeys = sourceKeys.distinct().size == sourceKeys.size
    val pans = cards.mapNotNull(CardData::pan)
    val uniquePans = pans.distinct().size == pans.size
    return cards.takeIf { uniqueRefs && uniqueSourceKeys && uniquePans }
}

private fun isForbiddenCardField(key: String?): Boolean {
    val normalized = key?.lowercase() ?: return true
    return listOf("cvv", "cvc", "pin", "track", "magstripe", "securitycode")
        .any(normalized::contains)
}

private fun isValidPan(value: String): Boolean {
    if (value.length !in 12..19 || !value.all(Char::isDigit)) return false
    val sum = value.reversed().mapIndexed { index, character ->
        val digit = character.digitToInt()
        if (index % 2 == 1) (digit * 2).let { if (it > 9) it - 9 else it } else digit
    }.sum()
    return sum % 10 == 0
}

private fun parseTransferSync(account: Map<*, *>): TransferSyncData? {
    val rawSync = account["transferSync"] as? Map<*, *> ?: return null
    val requestedStart = rawSync["requestedStart"] as? String ?: return null
    val requestedEnd = rawSync["requestedEnd"] as? String ?: return null
    val requestedStartDate = parseCalendarDate(requestedStart) ?: return null
    val requestedEndDate = parseCalendarDate(requestedEnd) ?: return null
    if (requestedStartDate > requestedEndDate) return null
    val complete = rawSync["complete"] as? Boolean ?: return null
    val rawRanges = rawSync["completedRanges"] as? List<*> ?: return null
    val completedRanges = rawRanges.map { rawRange ->
        val range = rawRange as? Map<*, *> ?: return null
        val start = range["start"] as? String ?: return null
        val end = range["end"] as? String ?: return null
        val startDate = parseCalendarDate(start) ?: return null
        val endDate = parseCalendarDate(end) ?: return null
        if (startDate > endDate || startDate < requestedStartDate || endDate > requestedEndDate) return null
        TransferSyncRangeData(start, end)
    }
    if (complete && !rangesCoverRequest(completedRanges, requestedStartDate, requestedEndDate)) return null
    return TransferSyncData(requestedStart, requestedEnd, completedRanges, complete)
}

private fun parseTransferDate(value: String): LocalDate? =
    value.take(10).takeIf { it.length == 10 }?.let(::parseCalendarDate)

private fun parseCalendarDate(value: String): LocalDate? = try {
    LocalDate.parse(value)
} catch (_: Exception) {
    null
}

private fun transferDateInRequestedRange(
    txnDateTime: String,
    sync: TransferSyncData,
): Boolean {
    val date = parseTransferDate(txnDateTime) ?: return false
    val start = parseCalendarDate(sync.requestedStart) ?: return false
    val end = parseCalendarDate(sync.requestedEnd) ?: return false
    return date in start..end
}

private fun rangesCoverRequest(
    ranges: List<TransferSyncRangeData>,
    requestedStart: LocalDate,
    requestedEnd: LocalDate,
): Boolean {
    var nextRequired = requestedStart
    ranges.sortedBy { it.start }.forEach { range ->
        val start = parseCalendarDate(range.start) ?: return false
        val end = parseCalendarDate(range.end) ?: return false
        if (start > nextRequired) return false
        if (end >= requestedEnd) return true
        if (end >= nextRequired) nextRequired = end.plusDays(1)
    }
    return false
}

private fun parseAssetKind(value: Any?): AssetKind? = when (value) {
    "deposit" -> AssetKind.DEPOSIT
    "time_deposit" -> AssetKind.TIME_DEPOSIT
    "credit_card" -> AssetKind.CREDIT_CARD
    "loan" -> AssetKind.LOAN
    else -> null
}
