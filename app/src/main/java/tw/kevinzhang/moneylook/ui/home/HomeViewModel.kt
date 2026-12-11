package tw.kevinzhang.moneylook.ui.home

import java.time.LocalDate
import java.time.YearMonth
import tw.kevinzhang.moneylook.ai.AiHealthStore
import tw.kevinzhang.moneylook.sync.SnapshotWriteException
import tw.kevinzhang.core.data.db.TransferAnnotationDao
import tw.kevinzhang.core.network.exchange.TwdExchangeRateRepository
import tw.kevinzhang.moneylook.ui.transactions.toGlobalLedgerItem
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.cronutils.model.CronType
import com.cronutils.model.definition.CronDefinitionBuilder
import com.cronutils.model.time.ExecutionTime
import com.cronutils.parser.CronParser
import com.google.gson.Gson
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tw.kevinzhang.core.data.db.AccountDao
import tw.kevinzhang.core.data.db.CreditCardInstrumentDao
import tw.kevinzhang.core.data.db.CredentialProfileDao
import tw.kevinzhang.core.data.db.InstalledExtensionDao
import tw.kevinzhang.core.data.db.PendingSyncRequestDao
import tw.kevinzhang.core.data.db.TransferDao
import tw.kevinzhang.core.data.db.IngestionProvenanceDao
import tw.kevinzhang.core.data.db.SourceDocumentSummary
import tw.kevinzhang.core.data.model.CredentialProfile
import tw.kevinzhang.core.data.model.InstalledExtension
import tw.kevinzhang.core.data.model.SyncRequestStatus
import tw.kevinzhang.extension_runtime.data.SyncResult
import tw.kevinzhang.moneylook.schedule.ScheduleStatus
import tw.kevinzhang.moneylook.schedule.ScheduleWorker
import tw.kevinzhang.moneylook.schedule.SchedulerManager
import tw.kevinzhang.moneylook.sync.appLastRunStatus
import tw.kevinzhang.moneylook.sync.hasPartialSyncFailure
import java.time.ZoneId
import java.time.ZonedDateTime
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
import java.security.MessageDigest
import android.util.Base64
import javax.inject.Inject

enum class SyncState { IDLE, QUEUED, SYNCING, SUCCESS, PARTIAL, ERROR }

internal const val PARTIAL_SYNC_MESSAGE = "部分資料同步失敗，已保留上次資料"
internal const val PERSISTENCE_FAILURE_MESSAGE = "同步資料儲存失敗"
internal const val SYNC_FAILURE_MESSAGE = "同步失敗，請查看同步紀錄"

/** `error` is reserved for failures the extension is responsible for. */
internal const val PERSIST_ERROR_STATUS = "persist_error"

internal fun persistFailureStatus(error: Exception): String =
    if (error is SnapshotWriteException) PERSIST_ERROR_STATUS else "error"

internal fun SyncResult.Success.homeSyncState(): SyncState =
    if (hasPartialSyncFailure) SyncState.PARTIAL else SyncState.SUCCESS

internal fun SyncResult.Success.homeSyncMessage(): String? =
    PARTIAL_SYNC_MESSAGE.takeIf { hasPartialSyncFailure }

internal fun persistedSyncState(lastRunStatus: String?): SyncState =
    when (lastRunStatus) {
        "partial" -> SyncState.PARTIAL
        "error", PERSIST_ERROR_STATUS, CREDENTIAL_REJECTED_STATUS, BANK_MAINTENANCE_STATUS,
        APP_ERROR_STATUS, NETWORK_ERROR_STATUS, OCR_ERROR_STATUS,
        -> SyncState.ERROR
        else -> SyncState.IDLE
    }

internal fun persistedSyncMessage(lastRunStatus: String?): String? =
    when (lastRunStatus) {
        "partial" -> PARTIAL_SYNC_MESSAGE
        "error" -> SYNC_FAILURE_MESSAGE
        PERSIST_ERROR_STATUS -> PERSISTENCE_FAILURE_MESSAGE
        CREDENTIAL_REJECTED_STATUS -> CREDENTIAL_REJECTED_MESSAGE
        BANK_MAINTENANCE_STATUS -> BANK_MAINTENANCE_MESSAGE
        APP_ERROR_STATUS -> APP_FAILURE_MESSAGE
        else -> null
    }

internal fun mergedSyncState(
    active: SyncState?,
    inMemory: SyncState?,
    lastRunStatus: String?,
): SyncState = active ?: inMemory?.takeIf { it != SyncState.IDLE } ?: persistedSyncState(lastRunStatus)

internal fun activeWorkSyncState(states: Iterable<WorkInfo.State>): SyncState? = when {
    states.any { it == WorkInfo.State.RUNNING } -> SyncState.SYNCING
    states.any { it == WorkInfo.State.ENQUEUED || it == WorkInfo.State.BLOCKED } -> SyncState.QUEUED
    else -> null
}

internal fun pendingSyncState(status: SyncRequestStatus): SyncState? = when (status) {
    SyncRequestStatus.QUEUED -> SyncState.QUEUED
    SyncRequestStatus.RUNNING,
    SyncRequestStatus.SCRIPT_STARTED -> SyncState.SYNCING
    SyncRequestStatus.SUCCESS,
    SyncRequestStatus.PARTIAL,
    SyncRequestStatus.ERROR,
    SyncRequestStatus.SKIPPED,
    -> null
}

internal suspend fun handleSuccessfulSyncPersistence(
    result: SyncResult.Success,
    persist: suspend () -> Unit,
    updateLastRun: suspend (String) -> Unit,
    updateUi: (SyncState, String?) -> Unit,
) {
    try {
        persist()
        updateLastRun(result.appLastRunStatus)
        updateUi(result.homeSyncState(), result.homeSyncMessage())
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        updateLastRun("error")
        updateUi(SyncState.ERROR, PERSISTENCE_FAILURE_MESSAGE)
    }
}

private data class HomeExchangeRates(
    val ratesPerTwd: Map<String, Double> = mapOf("TWD" to 1.0),
    val loading: Boolean = true,
)

data class ExtensionSyncStatus(
    val extension: InstalledExtension,
    val syncState: SyncState = SyncState.IDLE,
    val errorMessage: String? = null,
    val hasCredentials: Boolean = false,
    /** False when the only problem is app-wide and shown as a notice instead of on this bank. */
    val bankRowProblem: Boolean = true,
)

data class CredentialSummary(
    val extensionId: String,
    val fields: List<CredentialFieldDefinition>,
    val visibleValues: Map<String, String>,
    val storedPasswordKeys: Set<String>,
    val summaryText: String,
    val isConfigured: Boolean,
    val scheduleEnabled: Boolean,
    val scheduleCron: String,
    val timezoneId: String,
    val lastRunAt: Long?,
    val lastRunStatus: String?,
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val installedExtensionDao: InstalledExtensionDao,
    private val accountDao: AccountDao,
    private val creditCardInstrumentDao: CreditCardInstrumentDao,
    private val transferDao: TransferDao,
    private val ingestionProvenanceDao: IngestionProvenanceDao,
    private val credentialProfileDao: CredentialProfileDao,
    private val pendingSyncRequestDao: PendingSyncRequestDao,
    private val schedulerManager: SchedulerManager,
    private val transferAnnotationDao: TransferAnnotationDao,
    private val exchangeRateRepository: TwdExchangeRateRepository,
    aiHealth: AiHealthStore,
    gson: Gson,
) : ViewModel() {

    private val workManager = WorkManager.getInstance(context)
    private val credentialJsonCodec = CredentialJsonCodec(gson)
    val aiNotice: StateFlow<String?> = aiHealth.notice

    private val cronParser = CronParser(
        CronDefinitionBuilder.instanceDefinitionFor(CronType.UNIX),
    )

    val accounts = accountDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Home receives only per-account counts; card metadata and PAN-related fields stay off it. */
    val creditCardCounts = creditCardInstrumentDao.observeCountsByAccount()
        .map { counts -> counts.associate { it.accountId to it.count } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    fun creditCardsForAccount(accountId: String) = creditCardInstrumentDao.observeByAccount(accountId)
    fun sourceDocumentsForAccount(accountId: String): Flow<List<SourceDocumentSummary>> = flow {
        emit(ingestionProvenanceDao.getSourceDocumentsForAsset("ACCOUNT", accountId))
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    fun fieldObservationsForLedger(accountId: String) =
        creditCardInstrumentDao.observeByAccount(accountId).mapLatest { cards ->
            ingestionProvenanceDao.getFieldObservationsForAsset("ACCOUNT", accountId) +
                cards.flatMap { card ->
                    ingestionProvenanceDao.getFieldObservationsForAsset("CARD", card.id)
                }
        }

    private val _sourceDocumentBodies = MutableStateFlow<Map<String, String>>(emptyMap())
    val sourceDocumentBodies: StateFlow<Map<String, String>> = _sourceDocumentBodies

    fun loadSourceDocumentBody(documentId: String) {
        if (documentId in _sourceDocumentBodies.value) return
        viewModelScope.launch {
            val document = ingestionProvenanceDao.getSourceDocument(documentId) ?: return@launch
            val body = tw.kevinzhang.moneylook.sync.readArchivedSourceBodyPreview(document)
            _sourceDocumentBodies.update { it + (documentId to body) }
        }
    }

    val extensions = installedExtensionDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val credentialProfiles = credentialProfileDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val credentialSummaries: StateFlow<Map<String, CredentialSummary>> =
        combine(credentialProfiles, installedExtensionDao.observeAll()) { profiles, exts ->
            val profilesById = profiles.associateBy { it.extensionId }
            exts.associate { extension ->
                val profile = profilesById[extension.id]
                val fields = credentialJsonCodec.parseFields(extension.credentialFieldsJson)
                val storedValues = profile?.credential
                    ?.let(credentialJsonCodec::parseCredential)
                    .orEmpty()
                val visibleValues = fields
                    .filterNot { it.isPassword }
                    .associate { it.key to storedValues[it.key].orEmpty() }
                val storedPasswordKeys = fields
                    .filter { it.isPassword && storedValues[it.key].orEmpty().isNotEmpty() }
                    .mapTo(mutableSetOf()) { it.key }
                val summaryText = fields
                    .filter { it.summary && !it.isPassword }
                    .mapNotNull { field ->
                        visibleValues[field.key]
                            ?.takeIf(String::isNotBlank)
                            ?.let { value -> "${field.label}: $value" }
                    }
                    .joinToString(" · ")
                extension.id to CredentialSummary(
                    extensionId = extension.id,
                    fields = fields,
                    visibleValues = visibleValues,
                    storedPasswordKeys = storedPasswordKeys,
                    summaryText = summaryText,
                    isConfigured = profile?.let(::hasStoredCredential) == true,
                    scheduleEnabled = profile?.scheduleEnabled ?: extension.suggestedScheduleEnabled,
                    scheduleCron = profile?.scheduleCron ?: extension.suggestedScheduleCron.orEmpty(),
                    timezoneId = profile?.timezoneId ?: extension.suggestedScheduleTimezone,
                    lastRunAt = profile?.lastRunAt,
                    lastRunStatus = profile?.lastRunStatus,
                )
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private val _syncStatuses = MutableStateFlow<Map<String, ExtensionSyncStatus>>(emptyMap())

    private val activeSyncStates: StateFlow<Map<String, SyncState>> = pendingSyncRequestDao.observeAll()
        .map { requests ->
            requests.mapNotNull { request ->
                pendingSyncState(request.status)?.let { request.extensionId to it }
            }.toMap()
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val syncNotices: StateFlow<List<String>> = credentialProfiles
        .map { profiles -> globalSyncNotices(profiles.map { it.lastRunStatus }) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val syncStatuses: StateFlow<Map<String, ExtensionSyncStatus>> =
        combine(
            _syncStatuses,
            credentialProfiles,
            installedExtensionDao.observeAll(),
            activeSyncStates,
        ) { mutable, profiles, exts, active ->
            val profilesById = profiles.associateBy { it.extensionId }
            val configuredIds = profiles
                .filter(::hasStoredCredential)
                .mapTo(mutableSetOf()) { it.extensionId }
            exts.associate { ext ->
                val current = mutable[ext.id]
                val lastRunStatus = profilesById[ext.id]?.lastRunStatus
                val activeState = active[ext.id]
                ext.id to ExtensionSyncStatus(
                    extension = ext,
                    syncState = mergedSyncState(activeState, current?.syncState, lastRunStatus),
                    errorMessage = if (activeState != null) {
                        null
                    } else {
                        current?.errorMessage ?: persistedSyncMessage(lastRunStatus)
                    },
                    hasCredentials = ext.id in configuredIds,
                    bankRowProblem = activeState != null || isBankRowProblem(lastRunStatus),
                )
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private val exchangeRates = MutableStateFlow(HomeExchangeRates())

    /** Restarts on resubscription, so a new month is picked up after the app is reopened. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val dashboardItems = flow { emit(LocalDate.now()) }.flatMapLatest { today ->
        val month = YearMonth.from(today)
        transferAnnotationDao.observeGlobalBetween(
            month.minusMonths(6).atDay(1).toString(),
            month.plusMonths(1).atDay(1).toString(),
        ).map { today to it }
    }

    val dashboard: StateFlow<HomeDashboardState> =
        combine(accounts, dashboardItems, extensions, syncStatuses, exchangeRates) {
                accounts, (today, rows), extensions, statuses, rates ->
            homeDashboardState(
                accounts = accounts,
                items = rows.map { it.toGlobalLedgerItem(rates.ratesPerTwd) },
                bank = bankSummary(extensions.map { it.id }, accounts, statuses),
                ratesPerTwd = rates.ratesPerTwd,
                ratesLoading = rates.loading,
                today = today,
            )
        }.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            homeDashboardState(
                accounts = emptyList(),
                items = emptyList(),
                bank = BankSummary(0, null, false),
                ratesPerTwd = HomeExchangeRates().ratesPerTwd,
                ratesLoading = true,
                today = LocalDate.now(),
            ),
        )

    init {
        viewModelScope.launch {
            val latest = exchangeRateRepository.latestRates()
            exchangeRates.value = HomeExchangeRates(latest?.rates.orEmpty() + ("TWD" to 1.0), loading = false)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val scheduleStatuses: StateFlow<Map<String, ScheduleStatus>> = credentialProfiles
        .flatMapLatest { profiles ->
            if (profiles.isEmpty()) return@flatMapLatest flowOf(emptyMap())
            val perProfile = profiles.map { profile ->
                workManager.getWorkInfosByTagFlow(ScheduleWorker.tag(profile.extensionId)).map { workInfos ->
                    val active = workInfos.any {
                        it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING
                    }
                    val status = when {
                        !profile.scheduleEnabled -> ScheduleStatus.Disabled
                        active -> ScheduleStatus.Active(nextExecMs(profile.scheduleCron, profile.timezoneId))
                        else -> ScheduleStatus.Disabled
                    }
                    profile.extensionId to status
                }
            }
            combine(perProfile) { pairs -> pairs.associate { it } }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private fun tickerFlow() = flow {
        while (true) {
            emit(Unit)
            delay(1_000L)
        }
    }

    val countdownMs: StateFlow<Map<String, Long>> =
        combine(scheduleStatuses, tickerFlow()) { statuses, _ ->
            statuses.mapValues { (_, status) ->
                when (status) {
                    is ScheduleStatus.Active -> (status.nextExecMs - System.currentTimeMillis()).coerceAtLeast(0L)
                    else -> 0L
                }
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    fun sync(extension: InstalledExtension) {
        viewModelScope.launch {
            val profile = credentialProfileDao.getByExtensionId(extension.id)
            if (profile == null || !hasStoredCredential(profile)) {
                updateStatus(extension.id) {
                    it.copy(syncState = SyncState.ERROR, errorMessage = "請先設定登入資料")
                }
                return@launch
            }
            updateStatus(extension.id) { it.copy(syncState = SyncState.IDLE, errorMessage = null) }
            schedulerManager.enqueueUserSync(extension.id)
        }
    }

    fun syncAll() {
        val profilesById = credentialProfiles.value.associateBy { it.extensionId }
        val runnable = extensions.value.mapNotNull { ext -> profilesById[ext.id]?.let { ext to it } }
            .filter { (_, profile) -> hasStoredCredential(profile) }
        if (runnable.isEmpty()) return

        viewModelScope.launch {
            _syncStatuses.update { current ->
                current.toMutableMap().also { statuses ->
                    runnable.forEach { (ext, _) ->
                        statuses[ext.id] = ExtensionSyncStatus(
                            extension = ext,
                            syncState = SyncState.IDLE,
                            hasCredentials = true,
                        )
                    }
                }
            }
            schedulerManager.enqueueUserSyncs(runnable.map { (ext, _) -> ext.id })
        }
    }

    fun saveCredentials(
        extension: InstalledExtension,
        values: Map<String, String>,
        scheduleEnabled: Boolean,
        scheduleCron: String,
        timezoneId: String,
    ) {
        viewModelScope.launch {
            val existing = credentialProfileDao.getByExtensionId(extension.id)
            val existingValues = existing?.credential
                ?.let(credentialJsonCodec::parseCredential)
                .orEmpty()
            val fields = credentialJsonCodec.parseFields(extension.credentialFieldsJson)
            val resolution = credentialJsonCodec.resolveForSave(fields, values, existingValues)
            val resolvedValues = resolution.values
            val missingRequiredField = resolution.missingRequiredField
            if (missingRequiredField != null) {
                updateStatus(extension.id) {
                    it.copy(
                        syncState = SyncState.ERROR,
                        errorMessage = "${missingRequiredField.label}不可空白",
                    )
                }
                return@launch
            }
            if (scheduleEnabled && !isValidSchedule(scheduleCron, timezoneId)) {
                updateStatus(extension.id) {
                    it.copy(syncState = SyncState.ERROR, errorMessage = "排程或時區格式不正確")
                }
                return@launch
            }
            val profile = CredentialProfile(
                extensionId = extension.id,
                credential = credentialJsonCodec.encodeCredential(resolvedValues),
                scheduleEnabled = scheduleEnabled,
                scheduleCron = scheduleCron.trim(),
                timezoneId = timezoneId.trim(),
                lastRunAt = existing?.lastRunAt,
                lastRunStatus = existing?.lastRunStatus,
            )
            credentialProfileDao.upsert(profile)
            if (scheduleEnabled) schedulerManager.scheduleProfile(profile)
            else schedulerManager.cancelSchedule(extension.id)
            updateStatus(extension.id) { it.copy(syncState = SyncState.IDLE, errorMessage = null) }
        }
    }

    fun deleteCredentials(extensionId: String) {
        viewModelScope.launch {
            schedulerManager.cancelExtension(extensionId)
            credentialProfileDao.deleteByExtensionId(extensionId)
            updateStatus(extensionId) { it.copy(syncState = SyncState.IDLE, errorMessage = null) }
        }
    }

    fun transfersForAccount(accountId: String) = transferDao.observeByAccount(accountId)

    private fun updateStatus(id: String, update: (ExtensionSyncStatus) -> ExtensionSyncStatus) {
        val ext = extensions.value.find { it.id == id } ?: return
        _syncStatuses.update { current ->
            current.toMutableMap().also { map ->
                map[id] = update(map[id] ?: ExtensionSyncStatus(ext))
            }
        }
    }

    private fun hasStoredCredential(profile: CredentialProfile): Boolean =
        credentialJsonCodec.parseCredential(profile.credential)?.isNotEmpty() == true

    private fun isValidSchedule(cron: String, timezoneId: String): Boolean = runCatching {
        ZoneId.of(timezoneId)
        cronParser.parse(cron).validate()
    }.isSuccess

    private fun nextExecMs(cron: String, timezoneId: String): Long {
        val zone = runCatching { ZoneId.of(timezoneId) }.getOrNull() ?: return System.currentTimeMillis()
        return runCatching {
            ExecutionTime.forCron(cronParser.parse(cron))
                .nextExecution(ZonedDateTime.now(zone))
                .orElse(null)
                ?.toInstant()
                ?.toEpochMilli()
        }.getOrNull() ?: System.currentTimeMillis()
    }
}
