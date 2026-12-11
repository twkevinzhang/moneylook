package tw.kevinzhang.moneylook.ui.home

import tw.kevinzhang.extension_runtime.data.SyncResult

/**
 * `lastRunStatus` values for failed runs. Plain `error` means the extension is responsible; every
 * other cause gets its own wording, on the bank row when it concerns one bank and once app-wide
 * when it does not.
 */
internal const val CREDENTIAL_REJECTED_STATUS = "credential_rejected"
internal const val BANK_MAINTENANCE_STATUS = "bank_maintenance"
internal const val APP_ERROR_STATUS = "app_error"
internal const val NETWORK_ERROR_STATUS = "network_error"
internal const val OCR_ERROR_STATUS = "ocr_error"

internal const val CREDENTIAL_REJECTED_MESSAGE = "帳號或密碼遭銀行拒絕"
internal const val BANK_MAINTENANCE_MESSAGE = "銀行系統維護中"
internal const val APP_FAILURE_MESSAGE = "App 同步失敗"
internal const val NETWORK_FAILURE_MESSAGE = "網路連線中斷"
internal const val OCR_FAILURE_MESSAGE = "驗證碼辨識服務無法使用"

internal fun syncFailureStatus(error: SyncResult.Error, online: Boolean): String = when {
    error.code == "CREDENTIAL_REJECTED" -> CREDENTIAL_REJECTED_STATUS
    error.code == "BANK_MAINTENANCE" -> BANK_MAINTENANCE_STATUS
    !online -> NETWORK_ERROR_STATUS
    error.code == "OCR_UNAVAILABLE" -> OCR_ERROR_STATUS
    // A script that runs out of time is still the extension's or the bank's doing.
    error.origin == "RUNTIME" && error.code != "SCRIPT_TIMEOUT" -> APP_ERROR_STATUS
    else -> "error"
}

internal fun isBankRowProblem(lastRunStatus: String?): Boolean =
    lastRunStatus != NETWORK_ERROR_STATUS && lastRunStatus != OCR_ERROR_STATUS

internal fun globalSyncNotices(lastRunStatuses: Iterable<String?>): List<String> = listOfNotNull(
    NETWORK_FAILURE_MESSAGE.takeIf { NETWORK_ERROR_STATUS in lastRunStatuses },
    OCR_FAILURE_MESSAGE.takeIf { OCR_ERROR_STATUS in lastRunStatuses },
)
